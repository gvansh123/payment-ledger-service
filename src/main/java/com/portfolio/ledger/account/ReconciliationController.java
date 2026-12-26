package com.portfolio.ledger.account;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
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

    public ReconciliationController(AccountReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public List<AccountReconciliationService.ReconciliationResult> reconcileAll() {
        return reconciliationService.reconcileAll();
    }
}
