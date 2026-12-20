package finance.services

import finance.configurations.ResilienceComponents
import finance.domain.Account
import finance.domain.AccountType
import finance.domain.AccountValidationException
import finance.domain.BonusProgress
import finance.domain.Category
import finance.domain.Description
import finance.domain.DomainException
import finance.domain.ImageFormatType
import finance.domain.InvalidReoccurringTypeException
import finance.domain.InvalidTransactionStateException
import finance.domain.ReceiptImage
import finance.domain.ReceiptImageException
import finance.domain.ReoccurringType
import finance.domain.ServiceResult
import finance.domain.Totals
import finance.domain.Transaction
import finance.domain.TransactionNotFoundException
import finance.domain.TransactionState
import finance.domain.TransactionType
import finance.domain.TransactionValidationException
import finance.repositories.PaymentRepository
import finance.repositories.TransactionRepository
import finance.repositories.TransactionSpecifications
import finance.utils.TenantContext
import jakarta.validation.Validator
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.interceptor.TransactionAspectSupport
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

@Service
class TransactionService
    constructor(
        private val transactionRepository: TransactionRepository,
        private val accountService: AccountService,
        private val categoryService: CategoryService,
        private val descriptionService: DescriptionService,
        private val receiptImageService: ReceiptImageService,
        private val imageProcessingService: ImageProcessingService,
        private val calculationService: CalculationService,
        private val paymentRepository: PaymentRepository,
        private val rewardService: RewardService,
        private val rewardsCalculationService: RewardsCalculationService,
        meterService: MeterService,
        validator: Validator,
        resilienceComponents: ResilienceComponents,
    ) : CrudBaseService<Transaction, String>(meterService, validator, resilienceComponents) {
        override fun getEntityName(): String = "Transaction"

        // ===== New Standardized ServiceResult Methods =====

        override fun findAllActive(): ServiceResult<List<Transaction>> =
            handleServiceOperation("findAllActive", null) {
                val owner = TenantContext.getCurrentOwner()
                transactionRepository.findByOwnerAndActiveStatus(owner, true, Pageable.unpaged()).content
            }

        override fun findById(id: String): ServiceResult<Transaction> =
            handleServiceOperation("findById", id) {
                val owner = TenantContext.getCurrentOwner()
                val optionalTransaction = transactionRepository.findByOwnerAndGuid(owner, id)
                if (optionalTransaction.isPresent) {
                    optionalTransaction.get()
                } else {
                    throw jakarta.persistence.EntityNotFoundException("Transaction not found: $id")
                }
            }

        @org.springframework.transaction.annotation.Transactional
        override fun save(entity: Transaction): ServiceResult<Transaction> =
            handleTransactionalOperation("save", entity.guid) {
                val owner = TenantContext.getCurrentOwner()
                entity.owner = owner

                val violations = validator.validate(entity)
                if (violations.isNotEmpty()) {
                    throw jakarta.validation.ConstraintViolationException("Validation failed", violations)
                }

                if (entity.transactionState == TransactionState.Undefined) {
                    throw TransactionValidationException("transactionState cannot be Undefined")
                }
                if (entity.transactionType == TransactionType.Undefined) {
                    throw TransactionValidationException("transactionType cannot be Undefined")
                }

                // Check for existing transaction
                val existingOptional = transactionRepository.findByOwnerAndGuid(owner, entity.guid)
                if (existingOptional.isPresent) {
                    throw org.springframework.dao.DataIntegrityViolationException("Transaction already exists: ${entity.guid}")
                }

                // Process related entities
                processAccount(entity)
                processCategory(entity)
                processDescription(entity)

                // Set timestamps
                val timestamp = Timestamp(System.currentTimeMillis())
                entity.dateUpdated = timestamp
                entity.dateAdded = timestamp

                val saved = transactionRepository.saveAndFlush(entity)
                accountService.updateTotalsForAllAccounts()
                saved
            }

        override fun update(entity: Transaction): ServiceResult<Transaction> =
            handleServiceOperation("update", entity.guid) {
                val owner = TenantContext.getCurrentOwner()
                entity.owner = owner
                val existingTransaction = transactionRepository.findByOwnerAndGuid(owner, entity.guid)
                if (existingTransaction.isEmpty) {
                    throw jakarta.persistence.EntityNotFoundException("Transaction not found: ${entity.guid}")
                }

                val violations = validator.validate(entity)
                if (violations.isNotEmpty()) {
                    throw jakarta.validation.ConstraintViolationException("Validation failed", violations)
                }

                if (entity.transactionState == TransactionState.Undefined) {
                    throw TransactionValidationException("transactionState cannot be Undefined")
                }
                if (entity.transactionType == TransactionType.Undefined) {
                    entity.transactionType = existingTransaction.get().transactionType
                }

                // Use existing masterTransactionUpdater logic
                val updated = masterTransactionUpdater(existingTransaction.get(), entity)
                accountService.updateTotalsForAllAccounts()
                updated
            }

        override fun deleteById(id: String): ServiceResult<Transaction> =
            handleServiceOperation("deleteById", id) {
                val owner = TenantContext.getCurrentOwner()
                val optionalTransaction = transactionRepository.findByOwnerAndGuid(owner, id)
                if (optionalTransaction.isEmpty) {
                    throw jakarta.persistence.EntityNotFoundException("Transaction not found: $id")
                }

                val transaction = optionalTransaction.get()

                // Check if transaction is referenced by any payments
                val referencingPayments = paymentRepository.findByOwnerAndGuidSourceOrOwnerAndGuidDestination(owner, transaction.guid, owner, transaction.guid)

                if (referencingPayments.isNotEmpty()) {
                    val paymentCount = referencingPayments.size
                    val paymentWord = if (paymentCount == 1) "payment" else "payments"
                    throw org.springframework.dao.DataIntegrityViolationException(
                        "Cannot delete transaction ${transaction.guid} because it is referenced by " +
                            "$paymentCount $paymentWord. Please delete the related payments first.",
                    )
                }

                transactionRepository.delete(transaction)
                accountService.updateTotalsForAllAccounts()
                transaction
            }

        /**
         * Internal delete method for cascade operations - bypasses payment reference check
         * This method should only be called from payment cascade delete logic
         */
        fun deleteByIdInternal(id: String): ServiceResult<Transaction> =
            handleServiceOperation("deleteByIdInternal", id) {
                val owner = TenantContext.getCurrentOwner()
                val optionalTransaction = transactionRepository.findByOwnerAndGuid(owner, id)
                if (optionalTransaction.isEmpty) {
                    throw jakarta.persistence.EntityNotFoundException("Transaction not found: $id")
                }

                val transaction = optionalTransaction.get()
                transactionRepository.delete(transaction)
                // Flush to surface FK violations immediately and ensure operation order
                transactionRepository.flush()
                logger.info("Transaction deleted (cascade): ${transaction.guid}")
                transaction
            }

        // ===== Business-Specific ServiceResult Methods =====

        fun findByAccountNameOwnerOrderByTransactionDateStandardized(accountNameOwner: String): ServiceResult<List<Transaction>> {
            return handleServiceOperation("findByAccountNameOwnerOrderByTransactionDate", accountNameOwner) {
                val owner = TenantContext.getCurrentOwner()
                val transactions =
                    executeWithResilienceSync(
                        operation = {
                            transactionRepository.findByOwnerAndAccountNameOwnerAndActiveStatusOrderByTransactionDateDesc(owner, accountNameOwner)
                        },
                        operationName = "findByAccountNameOwnerOrderByTransactionDate-$accountNameOwner",
                        timeoutSeconds = 60,
                    )

                if (transactions.isEmpty()) {
                    logger.error("No active transactions found for account owner: $accountNameOwner")
                    meterService.incrementAccountListIsEmpty("non-existent-accounts")
                    return@handleServiceOperation emptyList<Transaction>()
                }

                transactions.sortedWith(
                    compareByDescending<Transaction> { it.transactionState }
                        .thenByDescending { it.transactionDate },
                )
            }
        }

        fun findTransactionsByCategoryStandardized(categoryName: String): ServiceResult<List<Transaction>> =
            handleServiceOperation("findTransactionsByCategory", categoryName) {
                val owner = TenantContext.getCurrentOwner()
                val transactions = transactionRepository.findByOwnerAndCategoryAndActiveStatusOrderByTransactionDateDesc(owner, categoryName)
                transactions.ifEmpty { emptyList() }
            }

        fun findTransactionsByDescriptionStandardized(descriptionName: String): ServiceResult<List<Transaction>> =
            handleServiceOperation("findTransactionsByDescription", descriptionName) {
                val owner = TenantContext.getCurrentOwner()
                val transactions = transactionRepository.findByOwnerAndDescriptionAndActiveStatusOrderByTransactionDateDesc(owner, descriptionName)
                transactions.ifEmpty { emptyList() }
            }

        fun findTransactionsByDateRangeStandardized(
            startDate: LocalDate,
            endDate: LocalDate,
            pageable: Pageable,
        ): ServiceResult<Page<Transaction>> =
            handleServiceOperation("findTransactionsByDateRange", null) {
                val owner = TenantContext.getCurrentOwner()
                if (startDate.isAfter(endDate)) {
                    throw IllegalStateException("startDate must be before or equal to endDate")
                }
                val page = transactionRepository.findByOwnerAndTransactionDateBetween(owner, startDate, endDate, pageable)
                val tiersByAccount = rewardService.loadAllTiersGrouped()
                page.content.forEach { transaction ->
                    val tiers = tiersByAccount[transaction.accountId] ?: emptyList()
                    transaction.cashback = rewardsCalculationService.calculateCashback(transaction, tiers)
                }
                page
            }

        // ===== Paginated ServiceResult Methods =====

        /**
         * Find all active transactions with pagination.
         * Applies two-tier sorting: transactionState DESC, transactionDate DESC.
         */
        fun findAllActive(pageable: Pageable): ServiceResult<Page<Transaction>> =
            handleServiceOperation("findAllActive-paginated", null) {
                val owner = TenantContext.getCurrentOwner()
                val sortedPageable = applyTransactionSort(pageable)
                transactionRepository.findByOwnerAndActiveStatus(owner, true, sortedPageable)
            }

        /**
         * Find transactions by account name owner with pagination.
         * Applies two-tier sorting: transactionState DESC, transactionDate DESC.
         */
        fun findByAccountNameOwnerOrderByTransactionDateStandardized(
            accountNameOwner: String,
            pageable: Pageable,
        ): ServiceResult<Page<Transaction>> =
            handleServiceOperation("findByAccountNameOwner-paginated", accountNameOwner) {
                val owner = TenantContext.getCurrentOwner()
                val sortedPageable = applyTransactionSort(pageable)
                val page =
                    executeWithResilienceSync(
                        operation = {
                            transactionRepository.findByOwnerAndAccountNameOwnerAndActiveStatus(
                                owner,
                                accountNameOwner,
                                true,
                                sortedPageable,
                            )
                        },
                        operationName = "findByAccountNameOwner-paginated-$accountNameOwner",
                        timeoutSeconds = 60,
                    )

                if (page.isEmpty) {
                    logger.warn("No active transactions found for account owner: $accountNameOwner")
                    meterService.incrementAccountListIsEmpty("non-existent-accounts")
                }

                val account = accountService.account(accountNameOwner)
                if (account.isPresent) {
                    val tiers = rewardService.findByAccountId(account.get().accountId).getDataOrNull() ?: emptyList()
                    page.content.forEach { it.cashback = rewardsCalculationService.calculateCashback(it, tiers) }
                }
                page
            }

        /**
         * Find transactions for an account with server-side search and filter params.
         * Falls back to the optimised non-spec query when no filters are active.
         */
        fun findByAccountNameOwnerWithFiltersStandardized(
            accountNameOwner: String,
            pageable: Pageable,
            search: String? = null,
            states: List<TransactionState>? = null,
            transactionTypes: List<TransactionType>? = null,
            reoccurringTypes: List<ReoccurringType>? = null,
            startDate: LocalDate? = null,
            endDate: LocalDate? = null,
            minAmount: BigDecimal? = null,
            maxAmount: BigDecimal? = null,
        ): ServiceResult<Page<Transaction>> =
            handleServiceOperation("findByAccountNameOwnerWithFilters", accountNameOwner) {
                val owner = TenantContext.getCurrentOwner()
                val sortedPageable = applyTransactionSort(pageable)
                val isFiltered =
                    !search.isNullOrBlank() ||
                        !states.isNullOrEmpty() ||
                        !transactionTypes.isNullOrEmpty() ||
                        !reoccurringTypes.isNullOrEmpty() ||
                        startDate != null ||
                        endDate != null ||
                        minAmount != null ||
                        maxAmount != null

                val page =
                    if (!isFiltered) {
                        executeWithResilienceSync(
                            operation = {
                                transactionRepository.findByOwnerAndAccountNameOwnerAndActiveStatus(
                                    owner,
                                    accountNameOwner,
                                    true,
                                    sortedPageable,
                                )
                            },
                            operationName = "findByAccountNameOwner-paginated-$accountNameOwner",
                            timeoutSeconds = 60,
                        )
                    } else {
                        val spec =
                            TransactionSpecifications.searchSpec(
                                owner = owner,
                                accountNameOwner = accountNameOwner,
                                search = search,
                                states = states,
                                transactionTypes = transactionTypes,
                                reoccurringTypes = reoccurringTypes,
                                startDate = startDate,
                                endDate = endDate,
                                minAmount = minAmount,
                                maxAmount = maxAmount,
                            )
                        executeWithResilienceSync(
                            operation = { transactionRepository.findAll(spec, sortedPageable) },
                            operationName = "findByAccountNameOwnerFiltered-$accountNameOwner",
                            timeoutSeconds = 60,
                        )
                    }

                val account = accountService.account(accountNameOwner)
                if (account.isPresent) {
                    val tiers = rewardService.findByAccountId(account.get().accountId).getDataOrNull() ?: emptyList()
                    page.content.forEach { it.cashback = rewardsCalculationService.calculateCashback(it, tiers) }
                }
                page
            }

        /**
         * Find transactions by category with pagination.
         * Applies two-tier sorting: transactionState DESC, transactionDate DESC.
         */
        fun findTransactionsByCategoryStandardized(
            categoryName: String,
            pageable: Pageable,
        ): ServiceResult<Page<Transaction>> =
            handleServiceOperation("findTransactionsByCategory-paginated", categoryName) {
                val owner = TenantContext.getCurrentOwner()
                val sortedPageable = applyTransactionSort(pageable)
                transactionRepository.findByOwnerAndCategoryAndActiveStatus(owner, categoryName, true, sortedPageable)
            }

        /**
         * Find transactions by description with pagination.
         * Applies two-tier sorting: transactionState DESC, transactionDate DESC.
         */
        fun findTransactionsByDescriptionStandardized(
            descriptionName: String,
            pageable: Pageable,
        ): ServiceResult<Page<Transaction>> =
            handleServiceOperation("findTransactionsByDescription-paginated", descriptionName) {
                val owner = TenantContext.getCurrentOwner()
                val sortedPageable = applyTransactionSort(pageable)
                transactionRepository.findByOwnerAndDescriptionAndActiveStatus(owner, descriptionName, true, sortedPageable)
            }

        /**
         * Apply two-tier sorting to Pageable for transactions.
         * Enforces: transactionState DESC, transactionDate DESC
         * This preserves the existing transaction ordering logic at database level.
         */
        private fun applyTransactionSort(pageable: Pageable): Pageable =
            PageRequest.of(
                pageable.pageNumber,
                pageable.pageSize,
                Sort.by(
                    Sort.Order.desc("transactionState"),
                    Sort.Order.desc("transactionDate"),
                ),
            )

        fun updateTransactionStateStandardized(
            guid: String,
            transactionState: TransactionState,
        ): ServiceResult<Transaction> =
            handleServiceOperation("updateTransactionState", guid) {
                val owner = TenantContext.getCurrentOwner()
                val transactionOptional = transactionRepository.findByOwnerAndGuid(owner, guid)
                if (transactionOptional.isEmpty) {
                    throw jakarta.persistence.EntityNotFoundException("Transaction not found: $guid")
                }

                val transaction = transactionOptional.get()
                if (transactionState == transaction.transactionState) {
                    throw InvalidTransactionStateException("Cannot update transactionState to the same for guid = '$guid'")
                }

                if (transactionState == TransactionState.Cleared &&
                    transaction.transactionDate.isAfter(LocalDate.now())
                ) {
                    throw InvalidTransactionStateException("Cannot set cleared status on a future dated transaction: ${transaction.transactionDate}.")
                }

                meterService.incrementTransactionUpdateClearedCounter(transaction.accountNameOwner)
                transaction.transactionState = transactionState
                transaction.dateUpdated = Timestamp(System.currentTimeMillis())
                transactionRepository.saveAndFlush(transaction)
            }

        fun changeAccountNameOwnerStandardized(
            accountNameOwner: String,
            guid: String,
        ): ServiceResult<Transaction> =
            handleServiceOperation("changeAccountNameOwner", guid) {
                val owner = TenantContext.getCurrentOwner()
                val accountOptional = accountService.account(accountNameOwner)
                val transactionOptional = transactionRepository.findByOwnerAndGuid(owner, guid)

                if (transactionOptional.isEmpty || accountOptional.isEmpty) {
                    throw AccountValidationException("Cannot change accountNameOwner for a transaction that does not exist, guid='$guid'.")
                }

                val account = accountOptional.get()
                val transaction = transactionOptional.get()
                transaction.accountNameOwner = account.accountNameOwner
                transaction.accountId = account.accountId
                transaction.dateUpdated = Timestamp(System.currentTimeMillis())
                transactionRepository.saveAndFlush(transaction)
            }

        @org.springframework.transaction.annotation.Transactional
        fun updateTransactionReceiptImageByGuidStandardized(
            guid: String,
            imageBase64Payload: String,
        ): ServiceResult<ReceiptImage> {
            val owner = TenantContext.getCurrentOwner()
            // 5 MB decoded → ~6.67 MB base64; reject oversized payloads before allocating heap
            val maxBase64Length = 5 * 1024 * 1024 * 4 / 3 + 1024
            if (imageBase64Payload.length > maxBase64Length) {
                return ServiceResult.ValidationError.of(mapOf("image" to "Image payload exceeds the maximum allowed size of 5 MB"))
            }
            return try {
                val imageBase64String = imageBase64Payload.replace("^data:image/[a-z]+;base64,[ ]?".toRegex(), "")
                val rawImage = Base64.getDecoder().decode(imageBase64String)
                if (!imageProcessingService.validateImageSize(rawImage)) {
                    return ServiceResult.ValidationError.of(mapOf("image" to "Decoded image exceeds the maximum allowed size of 5 MB"))
                }
                val imageFormatType = imageProcessingService.getImageFormatType(rawImage)
                val thumbnail = imageProcessingService.createThumbnail(rawImage, imageFormatType)

                val optionalTransaction = transactionRepository.findByOwnerAndGuid(owner, guid)
                if (optionalTransaction.isEmpty) {
                    return ServiceResult.NotFound.of("Transaction not found: $guid")
                }
                val transaction = optionalTransaction.get()

                if (transaction.receiptImageId != null) {
                    val receiptImageResult = receiptImageService.findById(transaction.receiptImageId!!)
                    return when (receiptImageResult) {
                        is ServiceResult.Success -> {
                            val existingReceiptImage = receiptImageResult.data
                            existingReceiptImage.thumbnail = thumbnail
                            existingReceiptImage.image = rawImage
                            existingReceiptImage.imageFormatType = imageFormatType
                            when (val updateResult = receiptImageService.save(existingReceiptImage)) {
                                is ServiceResult.Success -> {
                                    ServiceResult.Success.of(updateResult.data)
                                }

                                else -> {
                                    TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
                                    ServiceResult.SystemError.of(RuntimeException("Failed to update receipt image for transaction ${transaction.guid}: $updateResult"))
                                }
                            }
                        }

                        else -> {
                            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
                            ServiceResult.SystemError.of(RuntimeException("Receipt image not found for transaction ${transaction.guid}: $receiptImageResult"))
                        }
                    }
                }

                val receiptImage = ReceiptImage()
                receiptImage.transactionId = transaction.transactionId
                receiptImage.image = rawImage
                receiptImage.thumbnail = thumbnail
                receiptImage.imageFormatType = imageFormatType
                val insertResult = receiptImageService.save(receiptImage)
                val response =
                    when (insertResult) {
                        is ServiceResult.Success -> {
                            insertResult.data
                        }

                        else -> {
                            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
                            return ServiceResult.SystemError.of(RuntimeException("Failed to insert receipt image for transaction ${transaction.guid}: $insertResult"))
                        }
                    }
                transaction.receiptImageId = response.receiptImageId
                transaction.dateUpdated = Timestamp(System.currentTimeMillis())
                transactionRepository.saveAndFlush(transaction)
                meterService.incrementTransactionReceiptImageInserted(transaction.accountNameOwner)
                ServiceResult.Success.of(response)
            } catch (ex: DomainException) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
                ServiceResult.BusinessError.of(ex.message ?: "Domain error", "DOMAIN_RULE_VIOLATION")
            } catch (ex: IllegalArgumentException) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
                ServiceResult.ValidationError.of(mapOf("image" to (ex.message ?: "Validation error")))
            } catch (ex: RuntimeException) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
                logger.error("Failed to update receipt image for transaction $guid", ex)
                ServiceResult.SystemError.of(ex)
            }
        }

        fun deleteReceiptImageForTransactionByGuidStandardized(guid: String): ServiceResult<Unit> =
            handleServiceOperation("deleteReceiptImageForTransaction", guid) {
                val owner = TenantContext.getCurrentOwner()
                val optionalTransaction = transactionRepository.findByOwnerAndGuid(owner, guid)
                if (optionalTransaction.isEmpty) {
                    throw TransactionNotFoundException("Cannot delete receipt image for a transaction that does not exist with guid = '$guid'.")
                }
                val transaction = optionalTransaction.get()
                val receiptImageId =
                    transaction.receiptImageId
                        ?: throw ReceiptImageException("Transaction '$guid' has no receipt image to delete.")
                transaction.receiptImageId = null
                transaction.dateUpdated = Timestamp(System.currentTimeMillis())
                transactionRepository.saveAndFlush(transaction)
                when (val deleteResult = receiptImageService.deleteById(receiptImageId)) {
                    is ServiceResult.Success -> Unit
                    else -> throw ReceiptImageException("Failed to delete receipt image $receiptImageId for transaction '$guid': $deleteResult")
                }
            }

        @org.springframework.transaction.annotation.Transactional
        fun createAndSaveFutureTransaction(transaction: Transaction): ServiceResult<Transaction> {
            val futureResult = createFutureTransactionStandardized(transaction)
            if (futureResult !is ServiceResult.Success) return futureResult
            return save(futureResult.data)
        }

        fun createFutureTransactionStandardized(transaction: Transaction): ServiceResult<Transaction> =
            handleServiceOperation("createFutureTransaction", transaction.guid) {
                val txOwner = TenantContext.getCurrentOwner()
                val futureTransactionDate = calculateFutureLocalDate(transaction, transaction.transactionDate)
                val timestamp = nowTimestamp()
                val transactionFuture =
                    Transaction().apply {
                        owner = txOwner
                        transaction.dueDate?.let { dueDate = calculateFutureLocalDate(transaction, it) }
                        guid = UUID.randomUUID().toString()
                        account = transaction.account
                        accountId = transaction.accountId
                        accountNameOwner = transaction.accountNameOwner
                        accountType = transaction.accountType
                        transactionType = transaction.transactionType
                        activeStatus = transaction.activeStatus
                        amount = transaction.amount
                        category = transaction.category
                        description = transaction.description
                        receiptImageId = null
                        notes = ""
                        reoccurringType = transaction.reoccurringType
                        transactionState = TransactionState.Future
                        transactionDate = futureTransactionDate
                        dateUpdated = timestamp
                        dateAdded = timestamp
                    }
                if (transactionFuture.reoccurringType == ReoccurringType.Undefined) {
                    throw InvalidReoccurringTypeException("TransactionState cannot be undefined for reoccurring transactions.")
                }
                transactionFuture
            }

        // ===== Legacy Method Compatibility =====

        fun calculateActiveTotalsByAccountNameOwner(accountNameOwner: String): Totals = calculationService.calculateActiveTotalsByAccountNameOwner(accountNameOwner)

        fun calculateBonusProgressStandardized(
            accountNameOwner: String,
            startDate: LocalDate,
            targetAmount: BigDecimal,
            bonusAmount: BigDecimal,
            windowDays: Long = 90,
        ): ServiceResult<BonusProgress> =
            handleServiceOperation("calculateBonusProgress", accountNameOwner) {
                val owner = TenantContext.getCurrentOwner()
                val windowEndDate = startDate.plusDays(windowDays - 1)
                val today = LocalDate.now()
                val spent =
                    transactionRepository.sumSpendingInWindow(
                        owner,
                        accountNameOwner,
                        startDate,
                        windowEndDate,
                        TransactionState.Cleared,
                        TransactionType.Transfer,
                        "payment",
                    )
                val spentPending =
                    transactionRepository.sumPendingSpendingInWindow(
                        owner,
                        accountNameOwner,
                        startDate,
                        windowEndDate,
                        listOf(TransactionState.Outstanding, TransactionState.Future),
                        TransactionType.Transfer,
                        "payment",
                    )
                val remaining = (targetAmount - spent).max(BigDecimal.ZERO)
                val percentComplete =
                    if (targetAmount > BigDecimal.ZERO) {
                        (spent.toDouble() / targetAmount.toDouble() * 100.0).coerceAtMost(100.0)
                    } else {
                        0.0
                    }
                val daysRemaining =
                    if (today.isAfter(windowEndDate)) 0L else ChronoUnit.DAYS.between(today, windowEndDate)
                BonusProgress(
                    accountNameOwner = accountNameOwner,
                    spent = spent,
                    spentPending = spentPending,
                    target = targetAmount,
                    remaining = remaining,
                    percentComplete = Math.round(percentComplete * 10.0) / 10.0,
                    bonusAmount = bonusAmount,
                    bonusEarned = spent >= targetAmount,
                    windowStartDate = startDate,
                    windowEndDate = windowEndDate,
                    daysRemaining = daysRemaining,
                )
            }

        private fun masterTransactionUpdater(
            transactionFromDatabase: Transaction,
            transaction: Transaction,
        ): Transaction {
            logger.debug("Updating transaction: ${transaction.guid}")
            if (transactionFromDatabase.guid == transaction.guid) {
                processCategory(transaction)
                val accountOptional = accountService.account(transaction.accountNameOwner)
                if (accountOptional.isEmpty) {
                    logger.error("Account not found for transaction update: ${transaction.accountNameOwner}")
                    meterService.incrementExceptionThrownCounter("AccountNotFoundOnUpdate")
                    throw AccountValidationException("Account not found: ${transaction.accountNameOwner}")
                }
                val account = accountOptional.get()
                transaction.transactionId = transactionFromDatabase.transactionId
                transaction.accountId = account.accountId
                transaction.dateAdded = transactionFromDatabase.dateAdded
                transaction.dateUpdated = Timestamp(System.currentTimeMillis())
                transaction.receiptImageId = transactionFromDatabase.receiptImageId
                processDescription(transaction)
                logger.info("Successfully updated transaction: ${transaction.guid}")
                return transactionRepository.saveAndFlush(transaction)
            }
            logger.warn("guid did not match any database records to update ${transaction.guid}.")
            meterService.incrementExceptionThrownCounter("TransactionGuidMismatch")
            throw TransactionValidationException("guid did not match any database records to update ${transaction.guid}.")
        }

        fun createThumbnail(
            rawImage: ByteArray,
            imageFormatType: ImageFormatType,
        ): ByteArray = imageProcessingService.createThumbnail(rawImage, imageFormatType)

        fun getImageFormatType(rawImage: ByteArray): ImageFormatType = imageProcessingService.getImageFormatType(rawImage)

        // ===== Preserved Business Logic Methods =====

        private fun processAccount(transaction: Transaction) {
            logger.debug("Processing account for transaction: ${transaction.guid}, accountNameOwner: ${transaction.accountNameOwner}")
            var accountOptional = accountService.account(transaction.accountNameOwner)
            if (accountOptional.isPresent) {
                val existingAccount = accountOptional.get()
                transaction.accountId = existingAccount.accountId
                transaction.accountType = existingAccount.accountType
                meterService.incrementTransactionAlreadyExistsCounter(transaction.accountNameOwner)
                logger.info("Using existing account: ${transaction.accountNameOwner} with accountId: ${existingAccount.accountId}")
            } else {
                logger.info("Account not found, creating new account: ${transaction.accountNameOwner}")
                try {
                    val account = createDefaultAccount(transaction.accountNameOwner, transaction.accountType)
                    val savedAccount = accountService.insertAccount(account)
                    meterService.incrementExceptionThrownCounter("AccountCreated")
                    logger.info("Created new account: ${transaction.accountNameOwner} with ID: ${savedAccount.accountId}")
                    transaction.accountId = savedAccount.accountId
                    transaction.accountType = savedAccount.accountType
                } catch (ex: Exception) {
                    logger.error("Failed to create account: ${transaction.accountNameOwner}", ex)
                    meterService.incrementExceptionCaughtCounter("AccountCreationFailed")
                    throw AccountValidationException("Failed to create account: ${transaction.accountNameOwner}: ${ex.message}")
                }
            }
        }

        private fun processCategory(transaction: Transaction) {
            if (transaction.category.isNotEmpty()) {
                when (val result = categoryService.findByCategoryNameStandardized(transaction.category)) {
                    is ServiceResult.Success -> {
                        transaction.categories.add(result.data)
                        logger.info("Using existing category: ${transaction.category}")
                    }

                    is ServiceResult.NotFound, is ServiceResult.BusinessError, is ServiceResult.SystemError, is ServiceResult.ValidationError -> {
                        logger.info("Creating new category: ${transaction.category}")
                        val category = createDefaultCategory(transaction.category)
                        when (val saveResult = categoryService.save(category)) {
                            is ServiceResult.Success -> {
                                logger.info("Created new category: ${transaction.category}")
                                transaction.categories.add(saveResult.data)
                            }

                            else -> {
                                logger.error("Failed to create category: ${transaction.category}")
                            }
                        }
                    }
                }
            }
        }

        private fun processDescription(transaction: Transaction) {
            if (transaction.description.isNotEmpty()) {
                when (val findResult = descriptionService.findByDescriptionNameStandardized(transaction.description)) {
                    is ServiceResult.Success -> {
                        // Found existing description; nothing to do here
                    }

                    is ServiceResult.NotFound, is ServiceResult.BusinessError, is ServiceResult.SystemError, is ServiceResult.ValidationError -> {
                        logger.info("Creating new description: ${transaction.description}")
                        val description = createDefaultDescription(transaction.description)
                        val saveResult = descriptionService.save(description)
                        if (saveResult is ServiceResult.Success) {
                            logger.info("Created new description: ${transaction.description}")
                        } else {
                            logger.warn("Failed to create description: ${transaction.description} -> $saveResult")
                        }
                    }
                }
            }
        }

        private fun createDefaultCategory(categoryName: String) = Category(categoryName = categoryName)

        private fun createDefaultDescription(descriptionName: String) = Description(descriptionName = descriptionName)

        // ===== Private Helper Methods =====

        private fun calculateFutureLocalDate(
            transaction: Transaction,
            date: LocalDate,
        ): LocalDate =
            when (transaction.reoccurringType) {
                ReoccurringType.FortNightly -> {
                    date.plusDays(14)
                }

                ReoccurringType.Monthly -> {
                    date.plusMonths(1)
                }

                ReoccurringType.Quarterly -> {
                    date.plusMonths(3)
                }

                ReoccurringType.BiAnnually -> {
                    date.plusMonths(6)
                }

                ReoccurringType.Annually -> {
                    date.plusYears(1)
                }

                else -> {
                    logger.warn("Invalid reoccurring type for future transaction: ${transaction.reoccurringType}")
                    throw InvalidReoccurringTypeException("ReoccurringType '${transaction.reoccurringType}' is not valid for future transactions.")
                }
            }
    }
