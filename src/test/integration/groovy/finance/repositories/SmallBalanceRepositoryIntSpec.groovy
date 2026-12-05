package finance.repositories

import finance.BaseIntegrationSpec
import finance.domain.AccountType
import finance.domain.SmallBalance
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import spock.lang.Shared

/**
 * Reads t_small_balance rows back through Hibernate. Rows are inserted with
 * plain SQL so the entity is built from the table, not from the session cache:
 * that is how a column/type mapping mistake shows up.
 */
class SmallBalanceRepositoryIntSpec extends BaseIntegrationSpec {

    @Autowired
    SmallBalanceRepository smallBalanceRepository

    @Autowired
    JdbcTemplate jdbcTemplate

    @Autowired
    EntityManager entityManager

    @Shared
    def repositoryContext

    def setupSpec() {
        repositoryContext = testFixtures.createRepositoryTestContext(testOwner)
    }

    private Long insertRow(Long accountId, String amount, Integer dayOfMonth,
                           String chargeDescription, String chargeCategory, boolean active = true) {
        jdbcTemplate.update(
                "INSERT INTO t_small_balance (account_id, owner, amount, day_of_month, charge_description, charge_category, active_status) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?)",
                accountId, testOwner, new BigDecimal(amount), dayOfMonth, chargeDescription, chargeCategory, active)
        jdbcTemplate.queryForObject(
                "SELECT small_balance_id FROM t_small_balance WHERE owner = ? AND account_id = ?",
                Long, testOwner, accountId)
    }

    void 'reads a row whose optional fields are all null'() {
        given:
        Long accountId = repositoryContext.createTestAccount("sbnull", AccountType.CreditCard)
        Long id = insertRow(accountId, "1.00", null, null, null)
        entityManager.clear()

        when:
        Optional<SmallBalance> found = smallBalanceRepository.findByOwnerAndSmallBalanceId(testOwner, id)

        then:
        found.isPresent()
        found.get().accountId == accountId
        found.get().amount == new BigDecimal("1.00")
        found.get().dayOfMonth == null
        found.get().chargeDescription == null
        found.get().chargeCategory == null
        found.get().activeStatus
    }

    void 'reads a fully filled row including the day of month'() {
        given:
        Long accountId = repositoryContext.createTestAccount("sbfull", AccountType.CreditCard)
        insertRow(accountId, "1.99", 6, "sample utility", "utilities")
        entityManager.clear()

        when:
        Optional<SmallBalance> found = smallBalanceRepository.findByOwnerAndAccountId(testOwner, accountId)

        then:
        found.isPresent()
        found.get().amount == new BigDecimal("1.99")
        found.get().dayOfMonth == (short) 6
        found.get().chargeDescription == "sample utility"
        found.get().chargeCategory == "utilities"
    }

    void 'saves through the entity and reads it back from the table'() {
        given:
        Long accountId = repositoryContext.createTestAccount("sbsave", AccountType.CreditCard)
        SmallBalance sb = new SmallBalance()
        sb.accountId = accountId
        sb.owner = testOwner
        sb.amount = new BigDecimal("1.00")
        sb.dayOfMonth = (short) 4

        when:
        SmallBalance saved = smallBalanceRepository.saveAndFlush(sb)
        entityManager.clear()
        List<SmallBalance> active = smallBalanceRepository.findByOwnerAndActiveStatusIsTrue(testOwner)
        List<SmallBalance> all = smallBalanceRepository.findByOwner(testOwner)

        then:
        saved.smallBalanceId > 0
        active*.smallBalanceId.contains(saved.smallBalanceId)
        all.find { it.smallBalanceId == saved.smallBalanceId }.dayOfMonth == (short) 4
        all.find { it.smallBalanceId == saved.smallBalanceId }.chargeCategory == null
    }

    void 'inactive rows are left out of the active list'() {
        given:
        Long accountId = repositoryContext.createTestAccount("sbinactive", AccountType.CreditCard)
        Long id = insertRow(accountId, "1.00", null, null, null, false)
        entityManager.clear()

        expect:
        !smallBalanceRepository.findByOwnerAndActiveStatusIsTrue(testOwner)*.smallBalanceId.contains(id)
        smallBalanceRepository.findByOwner(testOwner)*.smallBalanceId.contains(id)
    }
}
