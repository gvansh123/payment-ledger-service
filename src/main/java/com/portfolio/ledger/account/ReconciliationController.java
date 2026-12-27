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
    public List<AccountReconciliationService.ReconciliationResult> reconcileAll() {
        return reconciliationService.reconcileAll();
    }

    @GetMapping("/journals")
    @PreAuthorize("hasRole('ADMIN')")
    public Page<ReconciliationRepository.IntegrityIssue> reconcileJournals(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BadRequestException("INVALID_PAGE_REQUEST");
        }
        return journalReconciliationService.reconcile(PageRequest.of(page, size));
    }
}
