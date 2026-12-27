package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.BadRequestException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.idempotency.RequestFingerprint;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpeningBalanceServiceTest {
    private final OpeningBalanceTransaction transaction = mock(OpeningBalanceTransaction.class);
    private final RequestFingerprint fingerprint = new RequestFingerprint();
    private final OpeningBalanceService service = new OpeningBalanceService(transaction, fingerprint);
    private final UserPrincipal admin = new UserPrincipal(UUID.randomUUID(), "admin@example.test", "hash", UserRole.ADMIN);
    private final UUID accountId = UUID.randomUUID();

    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(admin, null, admin.getAuthorities()));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "0.00001", "1.00000", "1000000000000000", "1E+100"})
    void rejectsZeroNegativeExcessScaleAndOverflow(String amount) {
        assertThrows(BadRequestException.class,
                () -> service.open(admin, accountId, "key", new BigDecimal(amount)));
        verify(transaction, never()).execute(any(), any(), any(), any(), any());
    }

    @Test
    void acceptsMaximumDatabaseAmountWithoutRounding() {
        BigDecimal max = new BigDecimal("999999999999999.9999");
        var result = new OpeningBalanceService.OpeningBalanceResult(201,
                new OpeningBalanceService.OpeningBalanceResponse(accountId, UUID.randomUUID(), max, "INR", max));
        when(transaction.execute(eq(admin.id()), eq(accountId), eq("key"), eq(max), any())).thenReturn(result);
        assertSame(result, service.open(admin, accountId, " key ", max));
    }

    @Test
    void onlyReservationConflictUsesReplayAndSameCanonicalPayload() {
        var failure = new OpeningBalanceTransaction.ReservationConflict(new DataIntegrityViolationException("duplicate"));
        String hash = fingerprint.hashOpeningBalance(accountId, new BigDecimal("5.0000"));
        var result = new OpeningBalanceService.OpeningBalanceResult(201,
                new OpeningBalanceService.OpeningBalanceResponse(
                        accountId, UUID.randomUUID(), new BigDecimal("5.0000"), "INR", new BigDecimal("5.0000")));
        when(transaction.execute(admin.id(), accountId, "key", new BigDecimal("5.0000"), hash)).thenThrow(failure);
        when(transaction.replay(admin.id(), accountId, "key", new BigDecimal("5.0000"), hash)).thenReturn(result);
        assertSame(result, service.open(admin, accountId, "key", new BigDecimal("5")));
    }

    @Test
    void rejectsForgedOrMissingPrincipalAndInvalidKey() {
        var forged = new UserPrincipal(UUID.randomUUID(), "other@example.test", "hash", UserRole.ADMIN);
        assertThrows(ForbiddenException.class, () -> service.open(forged, accountId, "key", BigDecimal.ONE));
        assertThrows(BadRequestException.class, () -> service.open(admin, accountId, " ", BigDecimal.ONE));
        assertThrows(BadRequestException.class, () -> service.open(admin, accountId, "x".repeat(256), BigDecimal.ONE));
        SecurityContextHolder.clearContext();
        assertThrows(ForbiddenException.class, () -> service.open(admin, accountId, "key", BigDecimal.ONE));
        verify(transaction, never()).execute(any(), any(), any(), any(), any());
    }
}
