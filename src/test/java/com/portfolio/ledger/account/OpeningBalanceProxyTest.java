package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.idempotency.RequestFingerprint;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.persistence.OptimisticLockException;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringJUnitConfig(OpeningBalanceProxyTest.Config.class)
class OpeningBalanceProxyTest {
    @Autowired OpeningBalanceService service;
    @Autowired OpeningBalanceTransaction worker;
    @Autowired TestTransactionManager transactionManager;
    private OpeningBalanceTransaction rawWorker;
    private final UUID accountId = UUID.randomUUID();
    private final UserPrincipal admin =
            new UserPrincipal(UUID.randomUUID(), "admin@example.test", "hash", UserRole.ADMIN);

    @BeforeEach
    void setUp() {
        rawWorker = AopTestUtils.getUltimateTargetObject(worker);
        reset(rawWorker);
        transactionManager.commits = 0;
        transactionManager.rollbacks = 0;
        transactionManager.failNextCommit = false;
        authenticate(admin);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void facadeRejectsExistingTransactionBeforeWorkerRuns() {
        assertTrue(AopUtils.isAopProxy(service));
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                assertThrows(IllegalTransactionStateException.class,
                        () -> service.open(admin, accountId, "key", BigDecimal.ONE)));
        verify(rawWorker, never()).execute(any(), any(), any(), any(), any());
    }

    @Test
    void workerCommitCompletesBeforeFacadeReturnsAndCommitFailurePropagates() {
        assertTrue(AopUtils.isAopProxy(worker));
        var result = new OpeningBalanceService.OpeningBalanceResult(201,
                new OpeningBalanceService.OpeningBalanceResponse(
                        accountId, UUID.randomUUID(), BigDecimal.ONE, "INR", BigDecimal.ONE));
        when(rawWorker.execute(any(), any(), any(), any(), any())).thenReturn(result);
        assertEquals(result, service.open(admin, accountId, "key", BigDecimal.ONE));
        assertEquals(1, transactionManager.commits);

        transactionManager.failNextCommit = true;
        assertThrows(TransactionSystemException.class,
                () -> service.open(admin, accountId, "other-key", BigDecimal.ONE));
        verify(rawWorker, never()).replay(any(), any(), any(), any(), any());
    }

    @Test
    void serviceProxyRejectsCustomer() {
        var customer = new UserPrincipal(UUID.randomUUID(), "customer@example.test", "hash", UserRole.CUSTOMER);
        authenticate(customer);
        assertThrows(AccessDeniedException.class, () -> service.open(customer, accountId, "key", BigDecimal.ONE));
        verify(rawWorker, never()).execute(any(), any(), any(), any(), any());
    }

    @Test
    void workerCannotBeInvokedDirectlyEvenByAdminOrFromAnAmbientTransaction() {
        assertThrows(AccessDeniedException.class,
                () -> worker.execute(admin.id(), accountId, "key", BigDecimal.ONE, "hash"));
        assertThrows(AccessDeniedException.class, () -> worker.replay(admin.id(), accountId, "key", BigDecimal.ONE, "hash"));
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                assertThrows(AccessDeniedException.class,
                        () -> worker.execute(admin.id(), accountId, "key", BigDecimal.ONE, "hash")));
        verify(rawWorker, never()).execute(any(), any(), any(), any(), any());
        verify(rawWorker, never()).replay(any(), any(), any(), any(), any());
    }

    @Test
    void workerCannotJoinAnAmbientTransactionEvenInsideTheFacadeScope() {
        var result = new OpeningBalanceService.OpeningBalanceResult(201,
                new OpeningBalanceService.OpeningBalanceResponse(
                        accountId, UUID.randomUUID(), BigDecimal.ONE, "INR", BigDecimal.ONE));
        when(rawWorker.execute(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertThrows(AccessDeniedException.class, () -> worker.replay(admin.id(), accountId, "key", BigDecimal.ONE, "hash"));
            return result;
        });
        assertEquals(result, service.open(admin, accountId, "key", BigDecimal.ONE));
        verify(rawWorker, never()).replay(any(), any(), any(), any(), any());
    }

    @Test
    void duplicateReservationRollsBackBeforeReplayTransactionCommits() {
        var result = new OpeningBalanceService.OpeningBalanceResult(201,
                new OpeningBalanceService.OpeningBalanceResponse(
                        accountId, UUID.randomUUID(), BigDecimal.ONE, "INR", BigDecimal.ONE));
        when(rawWorker.execute(any(), any(), any(), any(), any())).thenThrow(
                new OpeningBalanceTransaction.ReservationConflict(new DataIntegrityViolationException("duplicate")));
        when(rawWorker.replay(any(), any(), any(), any(), any())).thenReturn(result);
        assertEquals(result, service.open(admin, accountId, "key", BigDecimal.ONE));
        assertEquals(1, transactionManager.rollbacks);
        assertEquals(1, transactionManager.commits);
        assertThrows(AccessDeniedException.class, () -> worker.replay(admin.id(), accountId, "key", BigDecimal.ONE, "hash"));
    }

    @Test
    void wrappedOptimisticFailurePropagatesOnlyAfterWorkerRollback() {
        var failure = new TransactionSystemException("transaction failed",
                new OptimisticLockException("concurrent update"));
        when(rawWorker.execute(any(), any(), any(), any(), any())).thenThrow(failure);
        assertEquals(failure, assertThrows(TransactionSystemException.class,
                () -> service.open(admin, accountId, "key", BigDecimal.ONE)));
        assertEquals(1, transactionManager.rollbacks);
        assertEquals(0, transactionManager.commits);
    }

    private void authenticate(UserPrincipal principal) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableMethodSecurity
    static class Config {
        @Bean TestTransactionManager transactionManager() {
            return new TestTransactionManager();
        }

        @Bean OpeningBalanceTransaction worker() {
            return mock(OpeningBalanceTransaction.class);
        }

        @Bean OpeningBalanceService openingBalanceService(OpeningBalanceTransaction worker) {
            return new OpeningBalanceService(worker, new RequestFingerprint());
        }
    }

    static class TestTransactionManager extends AbstractPlatformTransactionManager {
        private final ThreadLocal<Boolean> active = ThreadLocal.withInitial(() -> false);
        private int commits;
        private int rollbacks;
        private boolean failNextCommit;

        @Override
        protected Object doGetTransaction() throws TransactionException {
            return active.get();
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) throws TransactionException {
            return (Boolean) transaction;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
            active.set(true);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
            if (failNextCommit) {
                failNextCommit = false;
                throw new TransactionSystemException("injected commit failure");
            }
            commits++;
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
            rollbacks++;
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            active.remove();
        }
    }
}
