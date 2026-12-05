package finance.services

import finance.configurations.ResilienceComponents
import finance.domain.ServiceResult
import finance.domain.SmallBalance
import finance.repositories.SmallBalanceRepository
import finance.utils.TenantContext
import finance.utils.orThrowNotFound
import jakarta.validation.Validator
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service

@Service
class SmallBalanceService
    constructor(
        private val smallBalanceRepository: SmallBalanceRepository,
        meterService: MeterService,
        validator: Validator,
        resilienceComponents: ResilienceComponents,
    ) : CrudBaseService<SmallBalance, Long>(meterService, validator, resilienceComponents) {
        override fun getEntityName(): String = "SmallBalance"

        override fun findAllActive(): ServiceResult<List<SmallBalance>> =
            handleServiceOperation("findAllActive", null) {
                smallBalanceRepository.findByOwnerAndActiveStatusIsTrue(TenantContext.getCurrentOwner())
            }

        /** Every row, inactive included, so the settings dialog can re-enable a card. */
        fun findAll(): ServiceResult<List<SmallBalance>> =
            handleServiceOperation("findAll", null) {
                smallBalanceRepository.findByOwner(TenantContext.getCurrentOwner())
            }

        override fun findById(id: Long): ServiceResult<SmallBalance> =
            handleServiceOperation("findById", id) {
                smallBalanceRepository
                    .findByOwnerAndSmallBalanceId(TenantContext.getCurrentOwner(), id)
                    .orThrowNotFound("SmallBalance", id)
            }

        override fun save(entity: SmallBalance): ServiceResult<SmallBalance> =
            handleServiceOperation("save", entity.smallBalanceId) {
                val owner = TenantContext.getCurrentOwner()
                entity.owner = owner
                normalize(entity)
                validateOrThrow(entity)
                if (smallBalanceRepository.findByOwnerAndAccountId(owner, entity.accountId).isPresent) {
                    throw DataIntegrityViolationException(
                        "SmallBalance already exists for accountId ${entity.accountId}",
                    )
                }
                smallBalanceRepository.saveAndFlush(entity)
            }

        override fun update(entity: SmallBalance): ServiceResult<SmallBalance> =
            handleServiceOperation("update", entity.smallBalanceId) {
                val owner = TenantContext.getCurrentOwner()
                normalize(entity)
                validateOrThrow(entity)
                val existing =
                    smallBalanceRepository
                        .findByOwnerAndSmallBalanceId(owner, entity.smallBalanceId)
                        .orThrowNotFound("SmallBalance", entity.smallBalanceId)
                // accountId and owner are fixed once created.
                existing.amount = entity.amount
                existing.dayOfMonth = entity.dayOfMonth
                existing.chargeDescription = entity.chargeDescription
                existing.chargeCategory = entity.chargeCategory
                existing.activeStatus = entity.activeStatus
                existing.dateUpdated = nowTimestamp()
                smallBalanceRepository.saveAndFlush(existing)
            }

        override fun deleteById(id: Long): ServiceResult<SmallBalance> =
            handleServiceOperation("deleteById", id) {
                val owner = TenantContext.getCurrentOwner()
                val smallBalance =
                    smallBalanceRepository
                        .findByOwnerAndSmallBalanceId(owner, id)
                        .orThrowNotFound("SmallBalance", id)
                smallBalanceRepository.delete(smallBalance)
                smallBalance
            }

        /** Blank optional text becomes null so "no default charge" is stored one way. */
        private fun normalize(entity: SmallBalance) {
            entity.chargeDescription = entity.chargeDescription?.trim()?.ifBlank { null }
            entity.chargeCategory =
                entity.chargeCategory
                    ?.trim()
                    ?.lowercase()
                    ?.ifBlank { null }
        }
    }
