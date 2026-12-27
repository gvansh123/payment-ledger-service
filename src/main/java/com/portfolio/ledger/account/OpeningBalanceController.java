package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.UserPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/accounts")
public class OpeningBalanceController {
    private final OpeningBalanceService service;

    public OpeningBalanceController(OpeningBalanceService service) {
        this.service = service;
    }

    @PostMapping("/{accountId}/opening-balance")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<OpeningBalanceService.OpeningBalanceResponse> open(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID accountId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String key,
            @Valid @RequestBody OpeningBalanceRequest request) {
        var result = service.open(principal, accountId, key, request.amount());
        return ResponseEntity.status(result.statusCode()).body(result.body());
    }

    public record OpeningBalanceRequest(
            @NotNull @Positive @Digits(integer = 15, fraction = 4) BigDecimal amount) {
    }
}
