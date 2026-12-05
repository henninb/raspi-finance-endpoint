package finance.domain

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import finance.utils.LowerCaseConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Digits
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.sql.Timestamp
import java.util.Calendar

/**
 * Small-balance settings for one card: the leftover amount the issuer writes
 * off each cycle, the usual day of the month it happens, and an optional
 * default small charge (merchant + category).
 */
@Entity
@Table(
    name = "t_small_balance",
    uniqueConstraints = [
        UniqueConstraint(
            columnNames = ["owner", "account_id"],
            name = "uk_small_balance_owner_account",
        ),
    ],
)
@JsonIgnoreProperties(ignoreUnknown = true)
data class SmallBalance(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "small_balance_id")
    var smallBalanceId: Long = 0L,
    @Column(name = "account_id", nullable = false)
    @field:Min(value = 1L, message = "accountId must be set")
    var accountId: Long = 0L,
    @Column(name = "owner", nullable = false)
    @field:Size(max = 100, message = "Owner must be 100 characters or less")
    @field:Convert(converter = LowerCaseConverter::class)
    var owner: String = "",
    @Column(name = "amount", nullable = false, precision = 8, scale = 2)
    @field:DecimalMin(value = "0.01", message = "Amount must be at least 0.01")
    @field:DecimalMax(value = "100.00", message = "Amount must be 100.00 or less")
    @field:Digits(integer = 6, fraction = 2, message = "Amount must have at most 2 decimal places")
    var amount: BigDecimal = BigDecimal("1.00"),
    @Column(name = "day_of_month")
    @field:Min(value = 1, message = "Day of month must be between 1 and 31")
    @field:Max(value = 31, message = "Day of month must be between 1 and 31")
    var dayOfMonth: Short? = null,
    @Column(name = "charge_description")
    @field:Size(max = 100, message = "Charge description must be 100 characters or less")
    var chargeDescription: String? = null,
    @Column(name = "charge_category")
    @field:Size(max = 50, message = "Charge category must be 50 characters or less")
    var chargeCategory: String? = null,
    @Column(name = "active_status", nullable = false, columnDefinition = "BOOLEAN DEFAULT TRUE")
    var activeStatus: Boolean = true,
) {
    @JsonCreator
    constructor() : this(0L, 0L, "", BigDecimal("1.00"), null, null, null, true)

    @JsonIgnore
    @Column(name = "date_added", nullable = false)
    var dateAdded: Timestamp = Timestamp(Calendar.getInstance().time.time)

    @JsonIgnore
    @Column(name = "date_updated", nullable = false)
    var dateUpdated: Timestamp = Timestamp(Calendar.getInstance().time.time)
}
