package com.portfolio.ledger.account;

import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AccountBalanceTest {
    @Test
    void debitCannotOverdrawAndLeavesBalanceUnchanged() {
        Account account = new Account("ACC1001", new User("owner@example.com", "hash", UserRole.CUSTOMER), "INR");
        account.credit(new BigDecimal("10.0000"));

        assertThrows(ConflictException.class, () -> account.debit(new BigDecimal("10.0001")));
        assertEquals(new BigDecimal("10.0000"), account.getBalance());
    }

    @Test
    void equalDebitAndCreditPreserveTheAccountProjection() {
        Account account = new Account("ACC1001", new User("owner@example.com", "hash", UserRole.CUSTOMER), "INR");
        account.credit(new BigDecimal("10.0000"));
        account.debit(new BigDecimal("3.2500"));

        assertEquals(new BigDecimal("6.7500"), account.getBalance());
    }
}
