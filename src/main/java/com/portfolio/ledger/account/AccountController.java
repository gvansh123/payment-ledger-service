package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.UserPrincipal;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/v1/accounts")
@Tag(name = "Accounts")
@SecurityRequirement(name = "bearerAuth")
public class AccountController {
    private final AccountService accountService;

    public AccountController(AccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AccountService.AccountResponse create(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody AccountService.CreateAccountRequest request) {
        return accountService.create(principal, request);
    }

    @GetMapping
    public List<AccountService.AccountResponse> list(@AuthenticationPrincipal UserPrincipal principal) {
        return accountService.list(principal);
    }

    @GetMapping("/{id}")
    public AccountService.AccountResponse get(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable String id) {
        return accountService.get(principal, id);
    }

    @GetMapping("/{id}/statement")
    public Page<AccountService.StatementEntry> statement(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable String id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
            throw new com.portfolio.ledger.exception.BadRequestException("INVALID_PAGE_REQUEST");
        }
        return accountService.statement(principal, id, PageRequest.of(page, size));
    }
}
