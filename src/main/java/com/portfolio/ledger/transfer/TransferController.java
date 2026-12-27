package com.portfolio.ledger.transfer;

import com.portfolio.ledger.auth.UserPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.HttpStatus;
import java.util.UUID;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/v1/transfers")
@Tag(name = "Transfers")
@SecurityRequirement(name = "bearerAuth")
public class TransferController {
    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping
    @ApiResponse(responseCode = "201", description = "Transfer created or replayed")
    @ApiResponse(responseCode = "400", description = "Invalid request or idempotency key")
    @ApiResponse(responseCode = "401", description = "Authentication required")
    @ApiResponse(responseCode = "403", description = "SOURCE_ACCOUNT_ACCESS_DENIED")
    @ApiResponse(responseCode = "404", description = "ACCOUNT_NOT_FOUND or USER_NOT_FOUND")
    @ApiResponse(responseCode = "409", description = "INSUFFICIENT_FUNDS, CURRENCY_MISMATCH, "
            + "IDEMPOTENCY_RECORD_EXPIRED, or IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD")
    @ApiResponse(responseCode = "503", description = "TRANSFER_LOCK_UNAVAILABLE or AUTHENTICATION_SERVICE_UNAVAILABLE")
    public ResponseEntity<TransferResponse> create(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String idempotencyKey,
            @Valid @RequestBody TransferRequest request) {
        TransferService.TransferResult result = transferService.create(principal, idempotencyKey.trim(), request);
        return ResponseEntity.status(result.statusCode()).body(result.body());
    }

    @GetMapping
    public Page<TransferResponse> list(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        validatePage(page, size);
        return transferService.list(principal, PageRequest.of(page, size));
    }

    @GetMapping("/{id}")
    public TransferResponse get(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id) {
        return transferService.get(principal, id);
    }

    @PostMapping("/{id}/reverse")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Reverse a transfer", description = "Requires the ADMIN role.")
    @ApiResponse(responseCode = "201", description = "Compensating transfer created")
    @ApiResponse(responseCode = "400", description = "Invalid transfer identifier")
    @ApiResponse(responseCode = "401", description = "Authentication required")
    @ApiResponse(responseCode = "403", description = "ADMIN role required")
    @ApiResponse(responseCode = "404", description = "Transfer not found")
    @ApiResponse(responseCode = "409", description = "TRANSFER_NOT_REVERSIBLE, INSUFFICIENT_FUNDS, "
            + "or ACCOUNT_NOT_ACTIVE")
    @ApiResponse(responseCode = "503", description = "TRANSFER_LOCK_UNAVAILABLE or AUTHENTICATION_SERVICE_UNAVAILABLE")
    public ResponseEntity<TransferResponse> reverse(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id) {
        TransferService.TransferResult result = transferService.reverse(principal, id);
        return ResponseEntity.status(HttpStatus.CREATED).body(result.body());
    }

    private void validatePage(int page, int size) {
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
            throw new com.portfolio.ledger.exception.BadRequestException("INVALID_PAGE_REQUEST");
        }
    }
}
