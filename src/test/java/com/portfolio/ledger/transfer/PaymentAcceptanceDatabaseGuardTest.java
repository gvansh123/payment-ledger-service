package com.portfolio.ledger.transfer;

import com.portfolio.ledger.PaymentLedgerApplication;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.contains;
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
    void verifiesAndTruncatesOnTheSameConnection() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement identityStatement = mock(Statement.class);
        Statement truncateStatement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(identityStatement, truncateStatement);
        when(identityStatement.executeQuery("SELECT current_database(), current_user")).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("payment_ledger_v6_test");
        when(resultSet.getString(2)).thenReturn("payment_ledger_test");

        PaymentAcceptanceIntegrationTest.truncateDatabase(new JdbcTemplate(dataSource));

        InOrder order = inOrder(connection, identityStatement, truncateStatement);
        order.verify(connection).createStatement();
        order.verify(identityStatement).executeQuery("SELECT current_database(), current_user");
        order.verify(connection).createStatement();
        order.verify(truncateStatement).execute(contains("TRUNCATE TABLE"));
        verify(dataSource).getConnection();
    }

    @Test
    void neverTruncatesWhenConnectedUserIsWrong() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery("SELECT current_database(), current_user")).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn("payment_ledger_v6_test");
        when(resultSet.getString(2)).thenReturn("payment_ledger");

        assertThrows(RuntimeException.class,
                () -> PaymentAcceptanceIntegrationTest.truncateDatabase(new JdbcTemplate(dataSource)));
        verify(statement, never()).execute(contains("TRUNCATE TABLE"));
    }

}
