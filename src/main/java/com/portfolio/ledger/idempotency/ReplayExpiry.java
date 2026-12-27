package com.portfolio.ledger.idempotency;

import com.portfolio.ledger.exception.ConflictException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.Objects;

@Component
public class ReplayExpiry {
    private final Clock clock;

    public ReplayExpiry() {
        this(Clock.systemUTC());
    }

    public ReplayExpiry(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public void requireUnexpired(BigDecimal expiresAtEpoch) {
        if (expiresAtEpoch == null) {
            throw new IllegalStateException("Idempotency expiry is missing");
        }
        Instant now = clock.instant();
        BigDecimal nowEpoch = BigDecimal.valueOf(now.getEpochSecond()).add(BigDecimal.valueOf(now.getNano(), 9));
        if (expiresAtEpoch.compareTo(nowEpoch) <= 0) {
            throw new ConflictException("IDEMPOTENCY_RECORD_EXPIRED");
        }
    }
}
