package com.portfolio.ledger.idempotency;

import com.portfolio.ledger.exception.ConflictException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReplayExpiryTest {
    @Test
    void comparesFractionalEpochPreciselyAtTheDecisionInstant() {
        var expiry = new ReplayExpiry(Clock.fixed(Instant.parse("2026-01-01T00:00:00.123456Z"), ZoneOffset.UTC));
        assertDoesNotThrow(() -> expiry.requireUnexpired(new BigDecimal("1767225600.123457")));
        assertEquals("IDEMPOTENCY_RECORD_EXPIRED", assertThrows(ConflictException.class,
                () -> expiry.requireUnexpired(new BigDecimal("1767225600.123456"))).getCode());
        assertThrows(ConflictException.class,
                () -> expiry.requireUnexpired(new BigDecimal("1767225600.123455")));
    }

    @Test
    void comparesNegativeEpochsWithoutTruncation() {
        var expiry = new ReplayExpiry(Clock.fixed(Instant.ofEpochSecond(-1, 500_000_000), ZoneOffset.UTC));
        assertDoesNotThrow(() -> expiry.requireUnexpired(new BigDecimal("-0.499999")));
        assertThrows(ConflictException.class, () -> expiry.requireUnexpired(new BigDecimal("-0.500000")));
    }
}
