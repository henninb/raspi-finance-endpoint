package finance.controller

import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import finance.Application
import finance.config.TestSecurityConfig
import finance.domain.Category
import finance.domain.Description
import finance.repositories.CategoryRepository
import finance.repositories.DescriptionRepository
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.http.*
import org.springframework.test.context.ActiveProfiles
import groovy.util.logging.Slf4j
import org.spockframework.spring.EnableSharedInjection
import org.spockframework.runtime.ConditionNotSatisfiedError
import spock.lang.Retry
import spock.lang.Shared
import spock.lang.Specification

import javax.crypto.SecretKey
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Slf4j
@ActiveProfiles("perf")
@SpringBootTest(classes = Application, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import([TestSecurityConfig])
@EnableSharedInjection
// Latency thresholds are absolute wall-clock limits, so a burst of load on the build machine
// can fail a single attempt. Retry only latency assertion failures (Spock conditions); failed
// requests throw IllegalStateException and are never retried. A real regression fails every attempt.
@Retry(count = 2, delay = 2000, exceptions = [ConditionNotSatisfiedError])
class ReferenceDataPerfSpec extends Specification {

    static final int THREAD_COUNT = 10
    static final int TOTAL_REQUESTS = 200
    static final int WARMUP_REQUESTS = 100
    static final long P95_THRESHOLD_MS = 500
    static final long P99_THRESHOLD_MS = 1000

    @Shared
    @Autowired
    CategoryRepository categoryRepository

    @Shared
    @Autowired
    DescriptionRepository descriptionRepository

    @Shared
    @Autowired
    Environment environment

    @LocalServerPort
    int port

    // Own tenant: all perf specs share one in-memory database, so a shared user would make
    // results depend on which spec ran first.
    @Shared
    String username = "perf_refdata_user"

    @Shared
    ObjectMapper mapper = JsonMapper.builderWithJackson2Defaults().findAndAddModules().build()

    @Shared
    org.springframework.web.client.RestTemplate restTemplate

    String jwtToken

    def setupSpec() {
        restTemplate = new org.springframework.web.client.RestTemplate()
        restTemplate.errorHandler = new org.springframework.web.client.NoOpResponseErrorHandler()

        (0..19).each { i ->
            Category cat = new Category()
            cat.categoryName = "perf_cat_${i}"
            cat.owner = username
            categoryRepository.save(cat)

            Description desc = new Description()
            desc.descriptionName = "perf_desc_${i}"
            desc.owner = username
            descriptionRepository.save(desc)
        }
    }

    def setup() {
        String jwtKey = environment.getProperty("custom.project.jwt.key")
        jwtToken = generateJwtToken(username, jwtKey)
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = new HttpHeaders()
        headers.setContentType(MediaType.APPLICATION_JSON)
        headers.add("Authorization", "Bearer " + jwtToken)
        return headers
    }

    private static String generateJwtToken(String user, String jwtKey) {
        SecretKey key = Keys.hmacShaKeyFor(jwtKey.bytes)
        long now = System.currentTimeMillis()
        return Jwts.builder()
            .issuer("raspi-finance-endpoint")
            .audience().add("raspi-finance-endpoint").and()
            .subject(user)
            .claim("username", user)
            .issuedAt(new Date(now))
            .notBefore(new Date(now))
            .expiration(new Date(now + 3600000L))
            .signWith(key)
            .compact()
    }

    private String url(String uri) {
        "http://localhost:${port}${uri}"
    }

    private List<Long> runConcurrent(Closure<ResponseEntity> requestFn) {
        List<Long> latencies = Collections.synchronizedList([])
        AtomicInteger errors = new AtomicInteger(0)
        AtomicReference<String> firstError = new AtomicReference<>()
        ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT)
        CyclicBarrier barrier = new CyclicBarrier(THREAD_COUNT)
        int requestsPerThread = TOTAL_REQUESTS / THREAD_COUNT
        List<Future> futures = []

        THREAD_COUNT.times {
            futures << pool.submit({
                barrier.await()
                requestsPerThread.times {
                    long start = System.nanoTime()
                    try {
                        ResponseEntity response = requestFn()
                        if (!response.statusCode.is2xxSuccessful()) {
                            if (errors.incrementAndGet() == 1) {
                                firstError.set("status=${response.statusCode} body=${response.body}".toString())
                            }
                        }
                    } catch (Exception ex) {
                        if (errors.incrementAndGet() == 1) {
                            firstError.set("${ex.class.simpleName}: ${ex.message}".toString())
                        }
                    } finally {
                        latencies << TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    }
                }
            } as Callable)
        }

        futures.each { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        if (errors.get() != 0) {
            throw new IllegalStateException("${errors.get()} requests failed during load test; first failure: ${firstError.get()}")
        }
        return latencies.sort()
    }

    private static Map<String, Long> percentiles(List<Long> sorted) {
        [
            p50: sorted[(int) (sorted.size() * 0.50)],
            p95: sorted[(int) (sorted.size() * 0.95)],
            p99: sorted[(int) (sorted.size() * 0.99)],
            max: sorted.last(),
            min: sorted.first(),
        ]
    }

    private static void printReport(String label, List<Long> sorted, long wallMs) {
        def p = percentiles(sorted)
        double rps = TOTAL_REQUESTS / (wallMs / 1000.0)
        log.info("\n=== ${label} ===")
        log.info("  threads=${THREAD_COUNT}  requests=${TOTAL_REQUESTS}  wall=${wallMs}ms  throughput=${String.format('%.1f', rps)} req/sec")
        log.info("  min=${p.min}ms  p50=${p.p50}ms  p95=${p.p95}ms  p99=${p.p99}ms  max=${p.max}ms")
    }

    void "GET /api/category/active - concurrent list latency"() {
        given:
        WARMUP_REQUESTS.times {
            restTemplate.exchange(url("/api/category/active"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }

        when:
        long wallStart = System.currentTimeMillis()
        List<Long> latencies = runConcurrent {
            restTemplate.exchange(url("/api/category/active"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }
        printReport("GET /api/category/active", latencies, System.currentTimeMillis() - wallStart)

        then:
        def p = percentiles(latencies)
        p.p95 < P95_THRESHOLD_MS
        p.p99 < P99_THRESHOLD_MS
    }

    void "GET /api/category/active/paged - concurrent paginated list latency"() {
        given:
        WARMUP_REQUESTS.times {
            restTemplate.exchange(url("/api/category/active/paged?page=0&size=10"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }

        when:
        long wallStart = System.currentTimeMillis()
        List<Long> latencies = runConcurrent {
            restTemplate.exchange(url("/api/category/active/paged?page=0&size=10"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }
        printReport("GET /api/category/active/paged", latencies, System.currentTimeMillis() - wallStart)

        then:
        def p = percentiles(latencies)
        p.p95 < P95_THRESHOLD_MS
        p.p99 < P99_THRESHOLD_MS
    }

    void "GET /api/category/{categoryName} - concurrent point lookup latency"() {
        given:
        WARMUP_REQUESTS.times {
            restTemplate.exchange(url("/api/category/perf_cat_0"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }

        when:
        AtomicInteger counter = new AtomicInteger(0)
        long wallStart = System.currentTimeMillis()
        List<Long> latencies = runConcurrent {
            int idx = counter.getAndIncrement() % 20
            restTemplate.exchange(url("/api/category/perf_cat_${idx}"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }
        printReport("GET /api/category/{name}", latencies, System.currentTimeMillis() - wallStart)

        then:
        def p = percentiles(latencies)
        p.p95 < P95_THRESHOLD_MS
        p.p99 < P99_THRESHOLD_MS
    }

    void "GET /api/description/active - concurrent list latency"() {
        given:
        WARMUP_REQUESTS.times {
            restTemplate.exchange(url("/api/description/active"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }

        when:
        long wallStart = System.currentTimeMillis()
        List<Long> latencies = runConcurrent {
            restTemplate.exchange(url("/api/description/active"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }
        printReport("GET /api/description/active", latencies, System.currentTimeMillis() - wallStart)

        then:
        def p = percentiles(latencies)
        p.p95 < P95_THRESHOLD_MS
        p.p99 < P99_THRESHOLD_MS
    }

    void "GET /api/description/active/paged - concurrent paginated list latency"() {
        given:
        WARMUP_REQUESTS.times {
            restTemplate.exchange(url("/api/description/active/paged?page=0&size=10"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }

        when:
        long wallStart = System.currentTimeMillis()
        List<Long> latencies = runConcurrent {
            restTemplate.exchange(url("/api/description/active/paged?page=0&size=10"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }
        printReport("GET /api/description/active/paged", latencies, System.currentTimeMillis() - wallStart)

        then:
        def p = percentiles(latencies)
        p.p95 < P95_THRESHOLD_MS
        p.p99 < P99_THRESHOLD_MS
    }

    void "GET /api/description/{descriptionName} - concurrent point lookup latency"() {
        given:
        WARMUP_REQUESTS.times {
            restTemplate.exchange(url("/api/description/perf_desc_0"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }

        when:
        AtomicInteger counter = new AtomicInteger(0)
        long wallStart = System.currentTimeMillis()
        List<Long> latencies = runConcurrent {
            int idx = counter.getAndIncrement() % 20
            restTemplate.exchange(url("/api/description/perf_desc_${idx}"), HttpMethod.GET,
                new HttpEntity<>(authHeaders()), String.class)
        }
        printReport("GET /api/description/{name}", latencies, System.currentTimeMillis() - wallStart)

        then:
        def p = percentiles(latencies)
        p.p95 < P95_THRESHOLD_MS
        p.p99 < P99_THRESHOLD_MS
    }
}
