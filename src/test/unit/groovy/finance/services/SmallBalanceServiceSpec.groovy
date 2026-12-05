package finance.services

import finance.configurations.ResilienceComponents
import finance.domain.ServiceResult
import finance.domain.SmallBalance
import finance.repositories.SmallBalanceRepository

class SmallBalanceServiceSpec extends BaseServiceSpec {

    def smallBalanceRepositoryMock = Mock(SmallBalanceRepository)
    def service = new SmallBalanceService(smallBalanceRepositoryMock, meterService, validator, ResilienceComponents.noOp())

    private static SmallBalance build(Map args = [:]) {
        def sb = new SmallBalance()
        sb.smallBalanceId = (args.id ?: 0L) as Long
        sb.accountId = (args.accountId ?: 10L) as Long
        sb.owner = (args.owner ?: TEST_OWNER) as String
        sb.amount = (args.containsKey("amount") ? args.amount : new BigDecimal("1.00")) as BigDecimal
        sb.dayOfMonth = args.dayOfMonth as Short
        sb.chargeDescription = args.chargeDescription as String
        sb.chargeCategory = args.chargeCategory as String
        sb.activeStatus = args.containsKey("activeStatus") ? args.activeStatus as boolean : true
        sb
    }

    def "findAllActive returns the owner's active rows"() {
        given:
        def rows = [build(id: 1L), build(id: 2L, accountId: 11L)]

        when:
        def result = service.findAllActive()

        then:
        1 * smallBalanceRepositoryMock.findByOwnerAndActiveStatusIsTrue(TEST_OWNER) >> rows
        result instanceof ServiceResult.Success
        result.data*.smallBalanceId == [1L, 2L]
    }

    def "findAll includes inactive rows"() {
        given:
        def rows = [build(id: 1L), build(id: 2L, activeStatus: false)]

        when:
        def result = service.findAll()

        then:
        1 * smallBalanceRepositoryMock.findByOwner(TEST_OWNER) >> rows
        result instanceof ServiceResult.Success
        result.data.size() == 2
    }

    def "findById returns NotFound for another owner's or missing id"() {
        when:
        def result = service.findById(99L)

        then:
        1 * smallBalanceRepositoryMock.findByOwnerAndSmallBalanceId(TEST_OWNER, 99L) >> Optional.empty()
        result instanceof ServiceResult.NotFound
    }

    def "save sets the owner from the session, trims blanks to null, and saves"() {
        given:
        def input = build(owner: "someone_else", chargeDescription: "   ", chargeCategory: "  Utilities ")

        when:
        def result = service.save(input)

        then:
        1 * smallBalanceRepositoryMock.findByOwnerAndAccountId(TEST_OWNER, 10L) >> Optional.empty()
        1 * smallBalanceRepositoryMock.saveAndFlush({ SmallBalance s ->
            s.owner == TEST_OWNER && s.chargeDescription == null && s.chargeCategory == "utilities"
        }) >> { SmallBalance s -> s.smallBalanceId = 5L; s }
        result instanceof ServiceResult.Success
        result.data.smallBalanceId == 5L
    }

    def "save rejects a second row for the same card"() {
        when:
        def result = service.save(build())

        then:
        1 * smallBalanceRepositoryMock.findByOwnerAndAccountId(TEST_OWNER, 10L) >> Optional.of(build(id: 1L))
        0 * smallBalanceRepositoryMock.saveAndFlush(_)
        result instanceof ServiceResult.BusinessError
        result.errorCode == "DATA_INTEGRITY_VIOLATION"
    }

    def "save rejects a zero amount"() {
        when:
        def result = service.save(build(amount: BigDecimal.ZERO))

        then:
        0 * smallBalanceRepositoryMock.saveAndFlush(_)
        result instanceof ServiceResult.ValidationError
    }

    def "save rejects more than two decimal places"() {
        when:
        def result = service.save(build(amount: new BigDecimal("1.001")))

        then:
        0 * smallBalanceRepositoryMock.saveAndFlush(_)
        result instanceof ServiceResult.ValidationError
    }

    def "save rejects a day of month outside 1-31"() {
        when:
        def result = service.save(build(dayOfMonth: dayOfMonth))

        then:
        0 * smallBalanceRepositoryMock.saveAndFlush(_)
        result instanceof ServiceResult.ValidationError

        where:
        dayOfMonth << [0, 32]
    }

    def "update changes amount, charge defaults and status but never the card"() {
        given:
        def existing = build(id: 1L, accountId: 10L)
        def incoming = build(id: 1L, accountId: 999L, amount: new BigDecimal("1.99"), dayOfMonth: 5,
                chargeDescription: "city of ramsey", chargeCategory: "utilities", activeStatus: false)

        when:
        def result = service.update(incoming)

        then:
        1 * smallBalanceRepositoryMock.findByOwnerAndSmallBalanceId(TEST_OWNER, 1L) >> Optional.of(existing)
        1 * smallBalanceRepositoryMock.saveAndFlush(existing) >> existing
        result instanceof ServiceResult.Success
        result.data.accountId == 10L
        result.data.amount == new BigDecimal("1.99")
        result.data.dayOfMonth == 5
        result.data.chargeDescription == "city of ramsey"
        result.data.chargeCategory == "utilities"
        !result.data.activeStatus
    }

    def "update returns NotFound when the row does not belong to the owner"() {
        when:
        def result = service.update(build(id: 7L))

        then:
        1 * smallBalanceRepositoryMock.findByOwnerAndSmallBalanceId(TEST_OWNER, 7L) >> Optional.empty()
        0 * smallBalanceRepositoryMock.saveAndFlush(_)
        result instanceof ServiceResult.NotFound
    }

    def "deleteById removes the owner's row"() {
        given:
        def existing = build(id: 3L)

        when:
        def result = service.deleteById(3L)

        then:
        1 * smallBalanceRepositoryMock.findByOwnerAndSmallBalanceId(TEST_OWNER, 3L) >> Optional.of(existing)
        1 * smallBalanceRepositoryMock.delete(existing)
        result instanceof ServiceResult.Success
    }
}
