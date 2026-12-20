package finance.repositories

import finance.domain.Account
import finance.domain.AccountType
import jakarta.transaction.Transactional
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.math.BigDecimal
import java.util.Optional
// import javax.transaction.Transactional

interface AccountRepository : JpaRepository<Account, Long> {
    // Legacy non-owner-scoped methods — prefer owner-scoped variants below for all new code.
    // These can match multiple rows when the same accountNameOwner exists under different owners
    // or account types; callers that rely on single-result semantics must use findByOwnerAndAccountNameOwner.
    @Deprecated("Use findByOwnerAndAccountNameOwner instead", ReplaceWith("findByOwnerAndAccountNameOwner(owner, accountNameOwner)"))
    fun findByAccountNameOwner(accountNameOwner: String): Optional<Account>

    @Deprecated("Use findByOwnerAndAccountId instead", ReplaceWith("findByOwnerAndAccountId(owner, accountId)"))
    fun findByAccountId(accountId: Long): Optional<Account>

    @Deprecated("Use findByOwnerAndActiveStatusOrderByAccountNameOwner instead")
    fun findByActiveStatusOrderByAccountNameOwner(activeStatus: Boolean = true): List<Account>

    @Deprecated("Use findByOwnerAndActiveStatus instead")
    fun findByActiveStatus(activeStatus: Boolean): List<Account>

    @Deprecated("Use findByOwnerAndAccountType instead")
    fun findByAccountType(accountType: AccountType): List<Account>

    @Deprecated("Use findByOwnerAndActiveStatusAndAccountType instead")
    fun findByActiveStatusAndAccountType(
        activeStatus: Boolean,
        accountType: AccountType,
    ): List<Account>

    @Deprecated("Use findAllByOwnerAndActiveStatusOrderByAccountNameOwner instead")
    fun findAllByActiveStatusOrderByAccountNameOwner(
        activeStatus: Boolean = true,
        pageable: Pageable,
    ): Page<Account>

    @Modifying
    @Transactional
    @Query(
        "UPDATE t_account SET cleared = x.cleared, outstanding = x.outstanding, future = x.future, date_updated = now() FROM " +
            "(SELECT account_name_owner, SUM(case when transaction_state='cleared' THEN amount ELSE 0 END) AS cleared, sum(case when transaction_state='outstanding' THEN amount ELSE 0 END) AS outstanding, sum(CASE WHEN transaction_state='future' THEN amount ELSE 0 END) AS future FROM t_transaction WHERE active_status = true group by account_name_owner) " +
            "AS x WHERE t_account.account_name_owner = x.account_name_owner",
        nativeQuery = true,
    )
    fun updateTotalsForAllAccounts()

    @Query(
        value = """
            SELECT COALESCE(A.debits, 0.0) - COALESCE(B.credits, 0.0)
            FROM (
                SELECT SUM(amount) AS debits FROM t_transaction
                WHERE account_type IN (
                    'debit','checking','savings','certificate','money_market',
                    'brokerage','retirement_401k','retirement_ira','retirement_roth','pension',
                    'hsa','fsa','medical_savings','prepaid','gift_card',
                    'business_checking','business_savings','cash','escrow','trust'
                )
                AND transaction_state = :transactionState AND active_status = true
            ) A,
            (
                SELECT SUM(amount) AS credits FROM t_transaction
                WHERE account_type IN (
                    'credit','credit_card','mortgage','auto_loan','student_loan',
                    'personal_loan','line_of_credit','business_credit'
                )
                AND transaction_state = :transactionState AND active_status = true
            ) B
        """,
        nativeQuery = true,
    )
    fun sumOfAllTransactionsByTransactionState(
        @Param("transactionState") transactionState: String,
    ): BigDecimal

    @Query(
        value = """
            SELECT COALESCE(A.debits, 0.0) - COALESCE(B.credits, 0.0)
            FROM (
                SELECT SUM(amount) AS debits FROM t_transaction
                WHERE account_type IN (
                    'debit','checking','savings','certificate','money_market',
                    'brokerage','retirement_401k','retirement_ira','retirement_roth','pension',
                    'hsa','fsa','medical_savings','prepaid','gift_card',
                    'business_checking','business_savings','cash','escrow','trust'
                )
                AND transaction_state = :transactionState AND active_status = true
            ) A,
            (
                SELECT SUM(amount) AS credits FROM t_transaction
                WHERE account_type IN (
                    'credit','credit_card','mortgage','auto_loan','student_loan',
                    'personal_loan','line_of_credit','business_credit'
                )
                AND transaction_state = :transactionState AND active_status = true
            ) B
        """,
        nativeQuery = true,
    )
    fun sumOfAllTransactionsByTransactionStateJpql(
        @Param("transactionState") transactionState: String,
    ): BigDecimal

    @Query(
        """SELECT a FROM Account a
       WHERE a.activeStatus = :activeStatus
       AND a.accountType = :accountType
       AND (a.outstanding > 0 OR a.future > 0 OR a.cleared > 0)
       ORDER BY a.accountNameOwner""",
    )
    fun findAccountsThatRequirePayment(
        @Param("activeStatus") activeStatus: Boolean = true,
        @Param("accountType") accountType: AccountType = AccountType.Credit,
    ): List<Account>

    // Update validation_date for a single account from the newest t_validation_amount row
    @Modifying
    @Transactional
    @Query(
        value = """
            UPDATE t_account a
            SET validation_date = sub.max_validation_date,
                date_updated = now()
            FROM (
                SELECT va.account_id, MAX(va.validation_date) AS max_validation_date
                FROM t_validation_amount va
                WHERE va.active_status = TRUE
                GROUP BY va.account_id
            ) sub
            WHERE a.account_id = sub.account_id
            AND a.account_id = :accountId
        """,
        nativeQuery = true,
    )
    fun updateValidationDateForAccount(
        @Param("accountId") accountId: Long,
    ): Int

    // Bulk refresh of validation_date for all accounts from newest ValidationAmount
    @Modifying
    @Transactional
    @Query(
        value = """
            UPDATE t_account a
            SET validation_date = sub.max_validation_date,
                date_updated = now()
            FROM (
                SELECT va.account_id, MAX(va.validation_date) AS max_validation_date
                FROM t_validation_amount va
                WHERE va.active_status = TRUE
                GROUP BY va.account_id
            ) sub
            WHERE a.account_id = sub.account_id
        """,
        nativeQuery = true,
    )
    fun updateValidationDateForAllAccounts()

    // --- Owner-scoped methods for multi-tenancy (Phase 4) ---

    fun findByOwnerAndAccountNameOwner(
        owner: String,
        accountNameOwner: String,
    ): Optional<Account>

    fun findByOwnerAndAccountId(
        owner: String,
        accountId: Long,
    ): Optional<Account>

    fun findByOwnerAndActiveStatusOrderByAccountNameOwner(
        owner: String,
        activeStatus: Boolean = true,
    ): List<Account>

    fun findByOwnerAndActiveStatus(
        owner: String,
        activeStatus: Boolean,
    ): List<Account>

    fun findByOwnerAndAccountType(
        owner: String,
        accountType: AccountType,
    ): List<Account>

    fun findByOwnerAndActiveStatusAndAccountType(
        owner: String,
        activeStatus: Boolean,
        accountType: AccountType,
    ): List<Account>

    fun findAllByOwnerAndActiveStatusOrderByAccountNameOwner(
        owner: String,
        activeStatus: Boolean = true,
        pageable: Pageable,
    ): Page<Account>

    @Modifying
    @Transactional
    // Correlated subqueries (not UPDATE ... FROM an aggregate) so that every active account is
    // recalculated, including accounts with no remaining active transactions, whose totals
    // must drop to zero instead of keeping stale values.
    @Query(
        "UPDATE t_account SET " +
            "cleared = COALESCE((SELECT SUM(t.amount) FROM t_transaction t WHERE t.owner = :owner AND t.account_name_owner = t_account.account_name_owner AND t.active_status = true AND t.transaction_state = 'cleared'), 0), " +
            "outstanding = COALESCE((SELECT SUM(t.amount) FROM t_transaction t WHERE t.owner = :owner AND t.account_name_owner = t_account.account_name_owner AND t.active_status = true AND t.transaction_state = 'outstanding'), 0), " +
            "future = COALESCE((SELECT SUM(t.amount) FROM t_transaction t WHERE t.owner = :owner AND t.account_name_owner = t_account.account_name_owner AND t.active_status = true AND t.transaction_state = 'future'), 0), " +
            "date_updated = now() " +
            "WHERE t_account.owner = :owner AND t_account.active_status = true",
        nativeQuery = true,
    )
    fun updateTotalsForAllAccountsByOwner(
        @Param("owner") owner: String,
    )

    @Query(
        value = """
            SELECT COALESCE(A.debits, 0.0) - COALESCE(B.credits, 0.0)
            FROM (
                SELECT SUM(amount) AS debits FROM t_transaction
                WHERE account_type IN (
                    'debit','checking','savings','certificate','money_market',
                    'brokerage','retirement_401k','retirement_ira','retirement_roth','pension',
                    'hsa','fsa','medical_savings','prepaid','gift_card',
                    'business_checking','business_savings','cash','escrow','trust'
                )
                AND transaction_state = :transactionState AND active_status = true AND owner = :owner
            ) A,
            (
                SELECT SUM(amount) AS credits FROM t_transaction
                WHERE account_type IN (
                    'credit','credit_card','mortgage','auto_loan','student_loan',
                    'personal_loan','line_of_credit','business_credit'
                )
                AND transaction_state = :transactionState AND active_status = true AND owner = :owner
            ) B
        """,
        nativeQuery = true,
    )
    fun sumOfAllTransactionsByTransactionStateAndOwner(
        @Param("transactionState") transactionState: String,
        @Param("owner") owner: String,
    ): BigDecimal

    @Query(
        value = """
            SELECT COALESCE(A.debits, 0.0) - COALESCE(B.credits, 0.0)
            FROM (
                SELECT SUM(amount) AS debits FROM t_transaction
                WHERE account_type IN (
                    'debit','checking','savings','certificate','money_market',
                    'brokerage','retirement_401k','retirement_ira','retirement_roth','pension',
                    'hsa','fsa','medical_savings','prepaid','gift_card',
                    'business_checking','business_savings','cash','escrow','trust'
                )
                AND transaction_state = :transactionState AND active_status = true AND owner = :owner
            ) A,
            (
                SELECT SUM(amount) AS credits FROM t_transaction
                WHERE account_type IN (
                    'credit','credit_card','mortgage','auto_loan','student_loan',
                    'personal_loan','line_of_credit','business_credit'
                )
                AND transaction_state = :transactionState AND active_status = true AND owner = :owner
            ) B
        """,
        nativeQuery = true,
    )
    fun sumOfAllTransactionsByTransactionStateAndOwnerJpql(
        @Param("transactionState") transactionState: String,
        @Param("owner") owner: String,
    ): BigDecimal

    @Query(
        """SELECT a FROM Account a
       WHERE a.owner = :owner
       AND a.activeStatus = :activeStatus
       AND a.accountType = :accountType
       AND (a.outstanding > 0 OR a.future > 0 OR a.cleared > 0)
       ORDER BY a.accountNameOwner""",
    )
    fun findAccountsThatRequirePaymentByOwner(
        @Param("owner") owner: String,
        @Param("activeStatus") activeStatus: Boolean = true,
        @Param("accountType") accountType: AccountType = AccountType.Credit,
    ): List<Account>

    @Query(
        """SELECT a FROM Account a
       WHERE a.owner = :owner
       AND a.activeStatus = :activeStatus
       AND a.accountType IN :accountTypes
       AND (a.outstanding > 0 OR a.future > 0 OR a.cleared > 0)
       ORDER BY a.accountNameOwner""",
    )
    fun findAccountsThatRequirePaymentByOwnerAndTypes(
        @Param("owner") owner: String,
        @Param("activeStatus") activeStatus: Boolean = true,
        @Param("accountTypes") accountTypes: Collection<AccountType>,
    ): List<Account>

    @Modifying
    @Transactional
    @Query(
        value = """
            UPDATE t_account a
            SET validation_date = sub.max_validation_date,
                date_updated = now()
            FROM (
                SELECT va.account_id, MAX(va.validation_date) AS max_validation_date
                FROM t_validation_amount va
                WHERE va.active_status = TRUE AND va.owner = :owner
                GROUP BY va.account_id
            ) sub
            WHERE a.account_id = sub.account_id
            AND a.account_id = :accountId
            AND a.owner = :owner
        """,
        nativeQuery = true,
    )
    fun updateValidationDateForAccountByOwner(
        @Param("accountId") accountId: Long,
        @Param("owner") owner: String,
    ): Int

    @Modifying
    @Transactional
    @Query(
        value = """
            UPDATE t_account a
            SET validation_date = sub.max_validation_date,
                date_updated = now()
            FROM (
                SELECT va.account_id, MAX(va.validation_date) AS max_validation_date
                FROM t_validation_amount va
                WHERE va.active_status = TRUE AND va.owner = :owner
                GROUP BY va.account_id
            ) sub
            WHERE a.account_id = sub.account_id
            AND a.owner = :owner
        """,
        nativeQuery = true,
    )
    fun updateValidationDateForAllAccountsByOwner(
        @Param("owner") owner: String,
    )
}
