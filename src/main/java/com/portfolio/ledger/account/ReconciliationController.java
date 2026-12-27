package com.portfolio.ledger.account;

import com.portfolio.ledger.exception.BadRequestException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

@RestController
@RequestMapping("/api/v1/admin/reconciliation")
@Tag(name = "Administration")
@SecurityRequirement(name = "bearerAuth")
public class ReconciliationController {
    private final AccountReconciliationService reconciliationService;
    private final JournalReconciliationService journalReconciliationService;

    public ReconciliationController(
            AccountReconciliationService reconciliationService,
            JournalReconciliationService journalReconciliationService) {
        this.reconciliationService = reconciliationService;
        this.journalReconciliationService = journalReconciliationService;
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Reconcile accounts", description = "Requires the ADMIN role.")
    @ApiResponse(responseCode = "200", description = "Account reconciliation results")
    @ApiResponse(responseCode = "401", description = "Authentication required")
    @ApiResponse(responseCode = "403", description = "ADMIN role required")
    @ApiResponse(responseCode = "503", description = "Authentication dependency unavailable")
    public List<AccountReconciliationService.ReconciliationResult> reconcileAll() {
        return reconciliationService.reconcileAll();
    }

    @GetMapping("/journals")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Reconcile journals", description = "Requires the ADMIN role.")
    @ApiResponse(responseCode = "200", description = "Journal integrity issues")
    @ApiResponse(responseCode = "400", description = "Invalid pagination")
    @ApiResponse(responseCode = "401", description = "Authentication required")
    @ApiResponse(responseCode = "403", description = "ADMIN role required")
    @ApiResponse(responseCode = "503", description = "Authentication dependency unavailable")
    public Page<ReconciliationRepository.IntegrityIssue> reconcileJournals(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BadRequestException("INVALID_PAGE_REQUEST");
        }
        return journalReconciliationService.reconcile(PageRequest.of(page, size));
    }
}
