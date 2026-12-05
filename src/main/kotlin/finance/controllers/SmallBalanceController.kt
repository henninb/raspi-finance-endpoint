package finance.controllers

import finance.domain.SmallBalance
import finance.domain.toCreatedResponse
import finance.domain.toListOkResponse
import finance.domain.toOkResponse
import finance.services.SmallBalanceService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@Tag(name = "Small Balance Management", description = "Per-card small-balance settings")
@RestController
@RequestMapping("/api/small-balance")
@PreAuthorize("hasAuthority('USER')")
class SmallBalanceController(
    private val smallBalanceService: SmallBalanceService,
) : StandardizedBaseController(),
    StandardRestController<SmallBalance, Long> {
    @Operation(summary = "Get all active small-balance settings")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "Active small-balance settings retrieved"),
            ApiResponse(responseCode = "500", description = "Internal server error"),
        ],
    )
    @GetMapping("/active", produces = ["application/json"])
    override fun findAllActive(): ResponseEntity<List<SmallBalance>> = smallBalanceService.findAllActive().toListOkResponse()

    @Operation(summary = "Get all small-balance settings, including disabled ones")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "Small-balance settings retrieved"),
            ApiResponse(responseCode = "500", description = "Internal server error"),
        ],
    )
    @GetMapping("/all", produces = ["application/json"])
    fun findAll(): ResponseEntity<List<SmallBalance>> = smallBalanceService.findAll().toListOkResponse()

    @Operation(summary = "Get small-balance setting by id")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "Small-balance setting retrieved"),
            ApiResponse(responseCode = "404", description = "Small-balance setting not found"),
            ApiResponse(responseCode = "500", description = "Internal server error"),
        ],
    )
    @GetMapping("/{smallBalanceId}", produces = ["application/json"])
    override fun findById(
        @PathVariable("smallBalanceId") id: Long,
    ): ResponseEntity<SmallBalance> = smallBalanceService.findById(id).toOkResponse()

    @Operation(summary = "Create small-balance setting")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "201", description = "Small-balance setting created"),
            ApiResponse(responseCode = "400", description = "Validation error"),
            ApiResponse(responseCode = "409", description = "Conflict/duplicate"),
            ApiResponse(responseCode = "500", description = "Internal server error"),
        ],
    )
    @PostMapping(consumes = ["application/json"], produces = ["application/json"])
    override fun save(
        @Valid @RequestBody entity: SmallBalance,
    ): ResponseEntity<SmallBalance> = smallBalanceService.save(entity).toCreatedResponse()

    @Operation(summary = "Update small-balance setting")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "Small-balance setting updated"),
            ApiResponse(responseCode = "400", description = "Validation error"),
            ApiResponse(responseCode = "404", description = "Small-balance setting not found"),
            ApiResponse(responseCode = "409", description = "Conflict"),
            ApiResponse(responseCode = "500", description = "Internal server error"),
        ],
    )
    @PutMapping("/{smallBalanceId}", consumes = ["application/json"], produces = ["application/json"])
    override fun update(
        @PathVariable("smallBalanceId") id: Long,
        @Valid @RequestBody entity: SmallBalance,
    ): ResponseEntity<SmallBalance> {
        entity.smallBalanceId = id
        return smallBalanceService.update(entity).toOkResponse()
    }

    @Operation(summary = "Delete small-balance setting by id")
    @ApiResponses(
        value = [
            ApiResponse(responseCode = "200", description = "Small-balance setting deleted"),
            ApiResponse(responseCode = "404", description = "Small-balance setting not found"),
            ApiResponse(responseCode = "500", description = "Internal server error"),
        ],
    )
    @DeleteMapping("/{smallBalanceId}", produces = ["application/json"])
    override fun deleteById(
        @PathVariable("smallBalanceId") id: Long,
    ): ResponseEntity<SmallBalance> = smallBalanceService.deleteById(id).toOkResponse()
}
