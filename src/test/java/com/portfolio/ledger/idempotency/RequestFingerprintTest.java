package com.portfolio.ledger.idempotency;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestFingerprintTest {
    private final RequestFingerprint fingerprint = new RequestFingerprint();

    @Test
    void canonicalizesAccountNumberCurrencyAndAmountScale() {
        String first = fingerprint.hash(" acc1001 ", "ACC1002", new BigDecimal("5"), "inr");
        String second = fingerprint.hash("ACC1001", " acc1002 ", new BigDecimal("5.0000"), "INR");
        assertEquals(first, second);
    }

    @Test
    void hashesMaterialPayloadDifferencesDifferently() {
        String first = fingerprint.hash("ACC1001", "ACC1002", new BigDecimal("5.0000"), "INR");
        String changedAmount = fingerprint.hash("ACC1001", "ACC1002", new BigDecimal("5.0001"), "INR");
        assertNotEquals(first, changedAmount);
    }

    @Test
    void doesNotRoundAmountsBeyondTheDatabaseScale() {
        assertThrows(ArithmeticException.class, () -> fingerprint.hash(
                "ACC1001", "ACC1002", new BigDecimal("5.00001"), "INR"));
    }

    @Test
    void transferFingerprintRemainsByteForByteCompatible() {
        assertEquals("1258c669b203fc0c7bd857f78e9c096f5f60370c6d355379f4f5a5d6bce13c50",
                fingerprint.hash(" acc1001 ", "ACC1002", new BigDecimal("5"), "inr"));
    }

    @Test
    void openingFingerprintCanonicalizesAmountAndIncludesAccount() {
        UUID accountId = UUID.randomUUID();
        String first = fingerprint.hashOpeningBalance(accountId, new BigDecimal("5"));
        assertEquals(first, fingerprint.hashOpeningBalance(accountId, new BigDecimal("5.0000")));
        assertNotEquals(first, fingerprint.hashOpeningBalance(accountId, new BigDecimal("5.0001")));
        assertNotEquals(first, fingerprint.hashOpeningBalance(UUID.randomUUID(), new BigDecimal("5")));
    }
}
