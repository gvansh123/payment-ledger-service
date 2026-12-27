package com.portfolio.ledger.idempotency;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.math.RoundingMode;
import java.util.UUID;

@Component
public class RequestFingerprint {
    public String hash(String sourceAccountId, String destinationAccountId, BigDecimal amount, String currency) {
        String source = canonicalAccountId(sourceAccountId);
        String destination = canonicalAccountId(destinationAccountId);
        String normalizedAmount = amount.setScale(4, RoundingMode.UNNECESSARY).toPlainString();
        String normalizedCurrency = currency.trim().toUpperCase(Locale.ROOT);
        String canonical = field(source) + field(destination) + field(normalizedAmount) + field(normalizedCurrency);
        return digest(canonical);
    }

    public String hashOpeningBalance(UUID accountId, BigDecimal amount) {
        String normalizedAmount = amount.setScale(4, RoundingMode.UNNECESSARY).toPlainString();
        return digest(field("OPENING_BALANCE") + field(accountId.toString()) + field(normalizedAmount));
    }

    private String digest(String canonical) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", exception);
        }
    }

    private String field(String value) {
        return value.length() + ":" + value;
    }

    private String canonicalAccountId(String identifier) {
        String trimmed = identifier.trim();
        try {
            return UUID.fromString(trimmed).toString();
        } catch (IllegalArgumentException ignored) {
            return trimmed.toUpperCase(Locale.ROOT);
        }
    }
}
