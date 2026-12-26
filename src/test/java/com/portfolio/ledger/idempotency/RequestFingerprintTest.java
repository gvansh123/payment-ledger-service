package com.portfolio.ledger.idempotency;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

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
}
