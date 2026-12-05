package finance.repositories

import finance.domain.SmallBalance
import org.springframework.data.jpa.repository.JpaRepository
import java.util.Optional

interface SmallBalanceRepository : JpaRepository<SmallBalance, Long> {
    fun findByOwnerAndSmallBalanceId(
        owner: String,
        smallBalanceId: Long,
    ): Optional<SmallBalance>

    fun findByOwnerAndAccountId(
        owner: String,
        accountId: Long,
    ): Optional<SmallBalance>

    fun findByOwnerAndActiveStatusIsTrue(owner: String): List<SmallBalance>

    fun findByOwner(owner: String): List<SmallBalance>
}
