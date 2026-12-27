package com.portfolio.ledger.transfer;

import com.portfolio.ledger.PaymentLedgerApplication;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.Configuration;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentAcceptanceDatabaseGuardTest {
    private static final String SAFE_URL =
            "jdbc:postgresql://localhost:5432/payment_ledger_v6_test";

    @Test
    void acceptsOnlyTheDedicatedDatabaseAndUser() {
        PaymentAcceptanceIntegrationTest.TestDatabaseTarget target =
                PaymentAcceptanceIntegrationTest.TestDatabaseTarget.parse(
                        SAFE_URL, "payment_ledger_test", null);

        assertEquals(SAFE_URL, target.url());
        assertEquals("payment_ledger_test", target.username());
    }

    @Test
    void rejectsMissingDatabaseUrl() {
        assertThrows(IllegalArgumentException.class, () ->
                PaymentAcceptanceIntegrationTest.TestDatabaseTarget.parse(
                        null, "payment_ledger_test", null));
    }

    @Test
    void rejectsMalformedDatabaseUrl() {
        assertThrows(IllegalArgumentException.class, () ->
                PaymentAcceptanceIntegrationTest.TestDatabaseTarget.parse(
                        "jdbc:postgresql:payment_ledger_v6_test", "payment_ledger_test", null));
    }

    @Test
    void rejectsApplicationDatabaseUrl() {
        assertThrows(IllegalArgumentException.class, () ->
                PaymentAcceptanceIntegrationTest.TestDatabaseTarget.parse(
                        "jdbc:postgresql://localhost:5432/payment_ledger", "payment_ledger_test", null));
    }

    @Test
    void rejectsNonDedicatedDatabaseUser() {
        assertThrows(IllegalArgumentException.class, () ->
                PaymentAcceptanceIntegrationTest.TestDatabaseTarget.parse(
                        SAFE_URL, "payment_ledger", null));
    }

    @Test
    void rejectsCredentialsEmbeddedInDatabaseUrl() {
        assertThrows(IllegalArgumentException.class, () ->
                PaymentAcceptanceIntegrationTest.TestDatabaseTarget.parse(
                        SAFE_URL + "?user=payment_ledger_test", "payment_ledger_test", null));
    }

    @Test
    void rejectsJndiAndHibernateConnectionOverrides() {
        MockEnvironment jndi = new MockEnvironment()
                .withProperty("spring.datasource.jndi-name", "java:comp/env/jdbc/production");
        MockEnvironment hibernate = new MockEnvironment()
                .withProperty("spring.jpa.properties.hibernate.connection.datasource", "unsafe");
        MockEnvironment standard = new MockEnvironment()
                .withProperty("spring.jpa.properties.hibernate.jdbc.time_zone", "UTC");

        assertThrows(IllegalStateException.class,
                () -> PaymentAcceptanceIntegrationTest.rejectUnsafeConfiguration(jndi));
        assertThrows(IllegalStateException.class,
                () -> PaymentAcceptanceIntegrationTest.rejectUnsafeConfiguration(hibernate));
        assertDoesNotThrow(() -> PaymentAcceptanceIntegrationTest.rejectUnsafeConfiguration(standard));
    }

    @Test
    void rejectsAdditionalDatasourceBeforeCreatingBeans() {
        new ApplicationContextRunner()
                .withInitializer(context -> context.addBeanFactoryPostProcessor(beanFactory ->
                        PaymentAcceptanceIntegrationTest.rejectAlternativeDatabaseBeans(
                                beanFactory, context.getEnvironment())))
                .withUserConfiguration(PaymentAcceptanceIntegrationTest.TestDatabaseConfiguration.class)
                .withBean("unsafeDataSource", DataSource.class, () -> {
                    throw new AssertionError("Unsafe datasource must never be instantiated");
                })
                .run(context -> {
                    assertTrue(context.getStartupFailure() != null);
                    assertTrue(context.getStartupFailure().getMessage().contains("Unexpected datasource beans"));
                });
    }

    @Test
    void acceptsDefaultApplicationBeanWiringBeforeAnyConnections() {
        new ApplicationContextRunner()
                .withInitializer(context -> context.addBeanFactoryPostProcessor(beanFactory -> {
                    PaymentAcceptanceIntegrationTest.rejectAlternativeDatabaseBeans(
                            beanFactory, context.getEnvironment());
                    throw new IllegalStateException("guard passed without opening a connection");
                }))
                .withPropertyValues("spring.jpa.properties.hibernate.jdbc.time_zone=UTC")
                .withUserConfiguration(PaymentLedgerApplication.class,
                        PaymentAcceptanceIntegrationTest.TestDatabaseConfiguration.class)
                .run(context -> assertEquals("guard passed without opening a connection",
                        context.getStartupFailure().getMessage()));
    }

    @Test
    void rejectsAdditionalFlywayBeforeCreatingBeans() {
        new ApplicationContextRunner()
                .withInitializer(context -> context.addBeanFactoryPostProcessor(beanFactory ->
                        PaymentAcceptanceIntegrationTest.rejectAlternativeDatabaseBeans(
                                beanFactory, context.getEnvironment())))
                .withUserConfiguration(PaymentAcceptanceIntegrationTest.TestDatabaseConfiguration.class)
                .withBean("unsafeFlyway", Flyway.class, () -> {
                    throw new AssertionError("Unsafe Flyway must never be instantiated");
                })
                .run(context -> assertTrue(context.getStartupFailure().getMessage().contains("Unexpected Flyway beans")));
    }

    @Test
    void rejectsCustomEntityManagerFactoryBeforeCreatingBeans() {
        new ApplicationContextRunner()
                .withInitializer(context -> context.addBeanFactoryPostProcessor(beanFactory ->
                        PaymentAcceptanceIntegrationTest.rejectAlternativeDatabaseBeans(
                                beanFactory, context.getEnvironment())))
                .withUserConfiguration(PaymentLedgerApplication.class,
                        PaymentAcceptanceIntegrationTest.TestDatabaseConfiguration.class)
                .withBean("unsafeEntityManagerFactory", EntityManagerFactory.class, () -> {
                    throw new AssertionError("Unsafe entity manager factory must never be instantiated");
                })
                .run(context -> assertTrue(context.getStartupFailure().getMessage()
                        .contains("Unexpected EntityManagerFactory beans")));
    }

    @Test
    void flywayUsesTheGuardedDatasource() {
        HikariDataSource delegate = mock(HikariDataSource.class);
        var guarded = new PaymentAcceptanceIntegrationTest.GuardedDataSource(delegate);
        Flyway flyway = new PaymentAcceptanceIntegrationTest.TestDatabaseConfiguration()
                .testDatabaseFlyway(guarded);

        assertSame(guarded, flyway.getConfiguration().getDataSource());
    }

    @Test
    void validatesEveryBorrowedConnectionAndRejectsMismatches() throws SQLException {
        HikariDataSource delegate = mock(HikariDataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(delegate.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT current_database(), current_user")).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("payment_ledger");
        when(resultSet.getString(2)).thenReturn("payment_ledger_test");

        var guarded = new PaymentAcceptanceIntegrationTest.GuardedDataSource(delegate);
        assertThrows(SQLException.class, guarded::getConnection);
        verify(connection).close();
    }

    @Test
    void acceptsVerifiedConnectionsWithoutExposingThePool() throws SQLException {
        HikariDataSource delegate = mock(HikariDataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(delegate.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT current_database(), current_user")).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("payment_ledger_v6_test");
        when(resultSet.getString(2)).thenReturn("payment_ledger_test");

        var guarded = new PaymentAcceptanceIntegrationTest.GuardedDataSource(delegate);
        assertSame(connection, guarded.getConnection());
        assertThrows(SQLException.class, () -> guarded.unwrap(HikariDataSource.class));
        assertThrows(SQLException.class, () -> guarded.getConnection("other", "other"));
    }

    @Test
    void verifiesIdentityAndFreshnessOnTheSameConnection() throws SQLException {
        Connection connection = mock(Connection.class);
        Statement identityStatement = mock(Statement.class);
        Statement freshStatement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        ResultSet freshResult = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(identityStatement, freshStatement);
        when(identityStatement.executeQuery("SELECT current_database(), current_user")).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("payment_ledger_v6_test");
        when(resultSet.getString(2)).thenReturn("payment_ledger_test");
        when(freshStatement.executeQuery(contains("SELECT EXISTS"))).thenReturn(freshResult);
        when(freshResult.next()).thenReturn(true);
        when(freshResult.getBoolean(1)).thenReturn(false);

        PaymentAcceptanceIntegrationTest.verifyFreshDatabase(connection);

        InOrder order = inOrder(connection, identityStatement, freshStatement);
        order.verify(connection).createStatement();
        order.verify(identityStatement).executeQuery("SELECT current_database(), current_user");
        order.verify(connection).createStatement();
        order.verify(freshStatement).executeQuery(contains("SELECT EXISTS"));
    }

    @Test
    void neverChecksFreshnessWhenConnectedUserIsWrong() throws SQLException {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT current_database(), current_user")).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("payment_ledger_v6_test");
        when(resultSet.getString(2)).thenReturn("payment_ledger");

        assertThrows(SQLException.class, () -> PaymentAcceptanceIntegrationTest.verifyFreshDatabase(connection));
        verify(statement, never()).executeQuery(contains("SELECT EXISTS"));
    }

    @Test
    void rejectsNonFreshTestDatabaseWithoutDeletingRecords() throws SQLException {
        Connection connection = mock(Connection.class);
        Statement identityStatement = mock(Statement.class);
        Statement freshStatement = mock(Statement.class);
        ResultSet identity = mock(ResultSet.class);
        ResultSet fresh = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(identityStatement, freshStatement);
        when(identityStatement.executeQuery("SELECT current_database(), current_user")).thenReturn(identity);
        when(identity.next()).thenReturn(true);
        when(identity.getString(1)).thenReturn("payment_ledger_v6_test");
        when(identity.getString(2)).thenReturn("payment_ledger_test");
        when(freshStatement.executeQuery(contains("SELECT EXISTS"))).thenReturn(fresh);
        when(fresh.next()).thenReturn(true);
        when(fresh.getBoolean(1)).thenReturn(true);

        assertThrows(SQLException.class, () -> PaymentAcceptanceIntegrationTest.verifyFreshDatabase(connection));
        verify(freshStatement, never()).execute(contains("TRUNCATE"));
    }

    @Test
    void rejectsExistingSchemaBeforeMigrationsOnTheVerifiedConnection() throws SQLException {
        Connection connection = mock(Connection.class);
        Statement identityStatement = mock(Statement.class);
        Statement schemaStatement = mock(Statement.class);
        ResultSet identity = mock(ResultSet.class);
        ResultSet schema = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(identityStatement, schemaStatement);
        when(identityStatement.executeQuery("SELECT current_database(), current_user")).thenReturn(identity);
        when(identity.next()).thenReturn(true);
        when(identity.getString(1)).thenReturn("payment_ledger_v6_test");
        when(identity.getString(2)).thenReturn("payment_ledger_test");
        when(schemaStatement.executeQuery(contains("pg_catalog.pg_class"))).thenReturn(schema);
        when(schema.next()).thenReturn(true);
        when(schema.getString(1)).thenReturn("relation");
        when(schema.getString(2)).thenReturn("public.accounts");

        SQLException failure = assertThrows(SQLException.class,
                () -> PaymentAcceptanceIntegrationTest.verifyUninitializedDatabase(connection));
        assertTrue(failure.getMessage().contains("relation public.accounts"));
        InOrder order = inOrder(connection, identityStatement, schemaStatement);
        order.verify(connection).createStatement();
        order.verify(identityStatement).executeQuery("SELECT current_database(), current_user");
        order.verify(connection).createStatement();
        order.verify(schemaStatement).executeQuery(contains("pg_catalog.pg_class"));
    }

    @ParameterizedTest
    @CsvSource({"routine,public.old_function", "type,public.old_type",
            "extension,old_extension", "schema,old_schema"})
    void reportsUnexpectedObjectsBeforeMigration(String kind, String name) throws SQLException {
        Connection connection = mock(Connection.class);
        Statement identityStatement = mock(Statement.class);
        Statement objectStatement = mock(Statement.class);
        ResultSet identity = mock(ResultSet.class);
        ResultSet objects = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(identityStatement, objectStatement);
        when(identityStatement.executeQuery("SELECT current_database(), current_user")).thenReturn(identity);
        when(identity.next()).thenReturn(true);
        when(identity.getString(1)).thenReturn("payment_ledger_v6_test");
        when(identity.getString(2)).thenReturn("payment_ledger_test");
        when(objectStatement.executeQuery(any(String.class))).thenReturn(objects);
        when(objects.next()).thenReturn(true);
        when(objects.getString(1)).thenReturn(kind);
        when(objects.getString(2)).thenReturn(name);

        SQLException failure = assertThrows(SQLException.class,
                () -> PaymentAcceptanceIntegrationTest.verifyUninitializedDatabase(connection));
        assertTrue(failure.getMessage().contains(kind + " " + name));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(objectStatement).executeQuery(sql.capture());
        for (String catalog : new String[] {"pg_namespace", "pg_class", "pg_proc", "pg_type",
                "pg_extension", "pg_event_trigger", "pg_foreign_server", "pg_publication"}) {
            assertTrue(sql.getValue().contains(catalog), catalog);
        }
    }

    @Test
    void lifecycleStateIsSharedWithinOneRunButNotAcrossRuns() throws SQLException {
        var extension = new PaymentAcceptanceIntegrationTest.DatabaseLifecycleExtension();
        ExtensionContext firstRun = contextWithStore();
        ExtensionContext secondRun = contextWithStore();
        ExtensionContext thirdRun = contextWithStore();
        Flyway firstContext = freshFlyway(false);
        Flyway secondContext = freshFlyway(false);
        Flyway staleNextRun = freshFlyway(true);
        Flyway freshNextRun = freshFlyway(false);

        extension.beforeAll(firstRun);
        try {
            PaymentAcceptanceIntegrationTest.migrateTestDatabase(firstContext);
            PaymentAcceptanceIntegrationTest.migrateTestDatabase(secondContext);
            verify(firstContext).migrate();
            verify(secondContext).migrate();
            verify(secondContext.getConfiguration().getDataSource(), never()).getConnection();
        } finally {
            extension.afterAll(firstRun);
        }

        extension.beforeAll(secondRun);
        try {
            assertThrows(IllegalStateException.class,
                    () -> PaymentAcceptanceIntegrationTest.migrateTestDatabase(staleNextRun));
            verify(staleNextRun, never()).migrate();
        } finally {
            extension.afterAll(secondRun);
        }

        extension.beforeAll(thirdRun);
        try {
            PaymentAcceptanceIntegrationTest.migrateTestDatabase(freshNextRun);
            verify(freshNextRun).migrate();
            verify(freshNextRun.getConfiguration().getDataSource(), org.mockito.Mockito.times(2)).getConnection();
        } finally {
            extension.afterAll(thirdRun);
        }
        assertThrows(IllegalStateException.class, PaymentAcceptanceIntegrationTest.DatabaseLifecycleExtension::currentRun);
    }

    @Test
    void integrationClassesUseTheSameExclusiveLockAndRunMethodsSequentially() {
        ResourceLock acceptance = PaymentAcceptanceIntegrationTest.class.getAnnotation(ResourceLock.class);
        ResourceLock opening = OpeningBalanceIntegrationTest.class.getAnnotation(ResourceLock.class);
        assertEquals(acceptance.value(), opening.value());
        assertEquals(org.junit.jupiter.api.parallel.ResourceAccessMode.READ_WRITE, acceptance.mode());
        assertEquals(org.junit.jupiter.api.parallel.ResourceAccessMode.READ_WRITE, opening.mode());
        assertEquals(ExecutionMode.SAME_THREAD,
                PaymentAcceptanceIntegrationTest.class.getAnnotation(Execution.class).value());
        assertEquals(ExecutionMode.SAME_THREAD,
                OpeningBalanceIntegrationTest.class.getAnnotation(Execution.class).value());
    }

    @Test
    void triggerSetupFailureStillRemovesTheCreatedFunction() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RuntimeException failure = new IllegalStateException("trigger creation failed");
        doThrow(failure).when(jdbc).execute(contains("CREATE TRIGGER"));

        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                PaymentAcceptanceIntegrationTest.withLedgerInsertFailure(
                        jdbc, UUID.randomUUID(), UUID.randomUUID(), () -> {})));
        verify(jdbc).execute("DROP FUNCTION reject_test_ledger_insert()");
        verify(jdbc, never()).execute(contains("DROP TRIGGER"));
    }

    @Test
    void cleanupFailuresAreSuppressedWithoutMaskingTheTestFailure() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RuntimeException testFailure = new IllegalStateException("test failed");
        RuntimeException triggerFailure = new IllegalStateException("trigger cleanup failed");
        RuntimeException functionFailure = new IllegalStateException("function cleanup failed");
        doThrow(triggerFailure).when(jdbc).execute(contains("DROP TRIGGER"));
        doThrow(functionFailure).when(jdbc).execute(contains("DROP FUNCTION"));

        RuntimeException result = assertThrows(IllegalStateException.class, () ->
                PaymentAcceptanceIntegrationTest.withLedgerInsertFailure(
                        jdbc, UUID.randomUUID(), UUID.randomUUID(), () -> { throw testFailure; }));
        assertSame(testFailure, result);
        assertEquals(2, result.getSuppressed().length);
        assertSame(triggerFailure, result.getSuppressed()[0]);
        assertSame(functionFailure, result.getSuppressed()[1]);
    }

    @Nested
    @ExtendWith({PaymentAcceptanceIntegrationTest.DatabaseLifecycleExtension.class, SpringExtension.class})
    @SpringJUnitConfig(LifecycleOrderingConfiguration.class)
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class LifecycleOrderingTest {
        @Autowired
        String initializedWithActiveLifecycle;

        @Test
        void lifecycleIsActiveDuringSpringContextInitialization() {
            assertEquals("active", initializedWithActiveLifecycle);
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    static class LifecycleOrderingConfiguration {
        @Bean
        String initializedWithActiveLifecycle() {
            PaymentAcceptanceIntegrationTest.DatabaseLifecycleExtension.currentRun();
            return "active";
        }
    }

    private ExtensionContext contextWithStore() {
        ExtensionContext context = mock(ExtensionContext.class);
        ExtensionContext.Store store = mock(ExtensionContext.Store.class);
        Map<Object, Object> values = new HashMap<>();
        when(context.getRoot()).thenReturn(context);
        when(context.getStore(any())).thenReturn(store);
        when(store.getOrComputeIfAbsent(eq(PaymentAcceptanceIntegrationTest.DatabaseBootstrap.class),
                any(), eq(PaymentAcceptanceIntegrationTest.DatabaseBootstrap.class)))
                .thenAnswer(invocation -> {
                    Object key = invocation.getArgument(0);
                    Function<Object, Object> factory = invocation.getArgument(1);
                    return values.computeIfAbsent(key, factory);
                });
        return context;
    }

    private Flyway freshFlyway(boolean existingObject) throws SQLException {
        Flyway flyway = mock(Flyway.class);
        Configuration configuration = mock(Configuration.class);
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet identity = mock(ResultSet.class);
        ResultSet objects = mock(ResultSet.class);
        ResultSet fresh = mock(ResultSet.class);
        when(flyway.getConfiguration()).thenReturn(configuration);
        when(configuration.getDataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT current_database(), current_user")).thenReturn(identity);
        when(identity.next()).thenReturn(true);
        when(identity.getString(1)).thenReturn("payment_ledger_v6_test");
        when(identity.getString(2)).thenReturn("payment_ledger_test");
        when(statement.executeQuery(contains("pg_catalog.pg_class"))).thenReturn(objects);
        when(objects.next()).thenReturn(existingObject);
        when(statement.executeQuery(contains("SELECT EXISTS"))).thenReturn(fresh);
        when(fresh.next()).thenReturn(true);
        when(fresh.getBoolean(1)).thenReturn(false);
        return flyway;
    }
}
