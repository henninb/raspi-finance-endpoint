package finance.configurations

import io.micrometer.core.instrument.Clock
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.influx.InfluxConfig
import io.micrometer.influx.InfluxMeterRegistry
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.time.Duration

@Configuration
// TODO: ConditionalOnEnabledMetricsExport may have changed in Spring Boot 4.0.0-M1
// @ConditionalOnEnabledMetricsExport("influx")
@ConditionalOnProperty(name = ["management.metrics.export.influx.enabled"], havingValue = "true")
open class InfluxDbConfiguration {
    @Bean
    open fun influxConfig(environment: Environment): InfluxConfig = CustomInfluxConfig(environment)

    class CustomInfluxConfig(
        private val environment: Environment,
    ) : InfluxConfig {
        override fun get(key: String): String? {
            // Micrometer passes keys with "influx." prefix (e.g. "influx.apiVersion")
            return when (key) {
                "influx.apiVersion", "apiVersion" -> environment.getProperty("management.metrics.export.influx.api-version", "v2")
                else -> null
            }
        }

        override fun enabled(): Boolean = environment.getProperty("management.metrics.export.influx.enabled", Boolean::class.java, false)

        override fun uri(): String = environment.getProperty("management.metrics.export.influx.uri", "http://localhost:8086")

        override fun db(): String = environment.getProperty("management.metrics.export.influx.db", "metrics")

        override fun userName(): String? {
            val username = environment.getProperty("management.metrics.export.influx.user-name")
            return if (username.isNullOrBlank()) null else username
        }

        override fun password(): String? {
            val password = environment.getProperty("management.metrics.export.influx.password")
            return if (password.isNullOrBlank()) null else password
        }

        override fun autoCreateDb(): Boolean = environment.getProperty("management.metrics.export.influx.auto-create-db", Boolean::class.java, true)

        override fun compressed(): Boolean = environment.getProperty("management.metrics.export.influx.compressed", Boolean::class.java, true)

        override fun step(): Duration {
            val stepString = environment.getProperty("management.metrics.export.influx.step", "5m")
            return Duration.parse("PT$stepString")
        }

        @Deprecated("Deprecated in Micrometer InfluxConfig")
        override fun connectTimeout(): Duration {
            val timeoutString = environment.getProperty("management.metrics.export.influx.connect-timeout", "10s")
            return Duration.parse("PT$timeoutString")
        }

        @Deprecated("Deprecated in Micrometer InfluxConfig")
        override fun readTimeout(): Duration {
            val timeoutString = environment.getProperty("management.metrics.export.influx.read-timeout", "30s")
            return Duration.parse("PT$timeoutString")
        }

        override fun bucket(): String = environment.getProperty("management.metrics.export.influx.bucket", "")

        override fun org(): String? = environment.getProperty("management.metrics.export.influx.org")

        override fun token(): String? = environment.getProperty("management.metrics.export.influx.token")
    }

    // Only the filter below decides what reaches InfluxDB; Prometheus and /actuator/metrics keep every meter.
    // Exporting every meter made one InfluxDB 3 table per meter name, and with no compactor in Core the
    // resulting tiny parquet files grew to 32 GB and exhausted the host's memory (2026-12-14).
    @Bean
    open fun influxMeterRegistry(influxConfig: InfluxConfig): InfluxMeterRegistry =
        InfluxMeterRegistry(influxConfig, Clock.SYSTEM).also {
            it.config().meterFilter(influxExportFilter())
        }

    companion object {
        // Meter names starting with any of these prefixes are exported to InfluxDB; all others are denied.
        val INFLUX_EXPORT_PREFIXES: List<String> =
            listOf(
                // Application meters
                "graphql.",
                "authentication.",
                "security.",
                "exception.",
                "method.execution.time",
                "hikari.",
                "http.error.responses",
                // Framework meters
                "http.server.requests",
                "hikaricp.connections",
                "resilience4j.circuitbreaker.state",
                "jvm.memory.used",
                "jvm.memory.max",
                "jvm.gc.pause",
                "jvm.threads.live",
                "process.cpu.usage",
                "system.cpu.usage",
                "process.uptime",
            )

        @JvmStatic
        fun isExportedToInflux(id: Meter.Id): Boolean = INFLUX_EXPORT_PREFIXES.any { id.name.startsWith(it) }

        @JvmStatic
        fun influxExportFilter(): MeterFilter = MeterFilter.denyUnless { isExportedToInflux(it) }
    }
}
