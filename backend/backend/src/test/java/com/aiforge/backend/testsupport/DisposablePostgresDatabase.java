package com.aiforge.backend.testsupport;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * Provisioner for an isolated, disposable PostgreSQL database (never {@code aiforge_vector}).
 *
 * Uses a dedicated Testcontainers {@code pgvector/pgvector:pg18} container when Docker is available,
 * or creates/drops a disposable database on {@code AIFORGE_TEST_DB_URL} if externally provisioned.
 */
public final class DisposablePostgresDatabase implements AutoCloseable {

    private final PostgreSQLContainer container;
    private final String adminUrl;
    private final String dbName;
    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final DriverManagerDataSource dataSource;
    private volatile boolean closed = false;

    private DisposablePostgresDatabase(
            PostgreSQLContainer container,
            String adminUrl,
            String dbName,
            String jdbcUrl,
            String username,
            String password
    ) {
        TestDatabaseGuard.assertNotProductionUrl(jdbcUrl, "DisposablePostgresDatabase");
        this.container = container;
        this.adminUrl = adminUrl;
        this.dbName = dbName;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.dataSource = new DriverManagerDataSource(jdbcUrl, username, password);
    }

    public static DisposablePostgresDatabase create(String slug, boolean applyBaseSchema) {
        String safeSlug = slug.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        String dbName = "aiforge_disp_" + safeSlug + "_" + System.nanoTime();

        String externalUrl = System.getenv(TestDatabaseGuard.TEST_DB_URL_ENV);
        if (externalUrl != null && !externalUrl.isBlank()) {
            TestDatabaseGuard.assertNotProductionUrl(externalUrl, TestDatabaseGuard.TEST_DB_URL_ENV);
            String user = envOrDefault(TestDatabaseGuard.TEST_DB_USER_ENV, "postgres");
            String pass = envOrDefault(TestDatabaseGuard.TEST_DB_PASSWORD_ENV, "");
            String adminUrl = replaceDatabaseName(externalUrl, "postgres");
            String targetUrl = replaceDatabaseName(externalUrl, dbName);
            TestDatabaseGuard.assertNotProductionUrl(targetUrl, "DisposablePostgresDatabase.target");
            try (Connection adminConn = TestDatabaseGuard.openGuardedConnection(adminUrl, user, pass, "DisposableAdmin");
                 Statement st = adminConn.createStatement()) {
                st.execute("CREATE DATABASE " + dbName);
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to create disposable PostgreSQL DB " + dbName, e);
            }
            DisposablePostgresDatabase db = new DisposablePostgresDatabase(null, adminUrl, dbName, targetUrl, user, pass);
            if (applyBaseSchema) {
                IsolatedTestDatabaseBootstrap.applyBaseSchemaIfNeeded(db.dataSource);
            }
            return db;
        }

        if (!IsolatedTestDatabaseBootstrap.isDockerAvailable()) {
            throw new IllegalStateException(
                    "FATAL TEST SAFETY GUARD: Cannot create disposable PostgreSQL database; set "
                            + TestDatabaseGuard.TEST_DB_URL_ENV
                            + " or start Docker for Testcontainers."
            );
        }

        PostgreSQLContainer container = IsolatedTestDatabaseBootstrap.newPgVectorContainer(dbName);
        container.start();
        DisposablePostgresDatabase db = new DisposablePostgresDatabase(
                container,
                null,
                dbName,
                container.getJdbcUrl(),
                container.getUsername(),
                container.getPassword()
        );
        if (applyBaseSchema) {
            IsolatedTestDatabaseBootstrap.applyBaseSchemaIfNeeded(db.dataSource);
        }
        return db;
    }

    public DataSource getDataSource() {
        return dataSource;
    }

    public String getJdbcUrl() {
        return jdbcUrl;
    }

    public String getUsername() {
        return username;
    }

    public String getPassword() {
        return password;
    }

    public String getDatabaseName() {
        return dbName;
    }

    public Connection openConnection() throws SQLException {
        return TestDatabaseGuard.openGuardedConnection(jdbcUrl, username, password, "DisposablePostgresDatabase");
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (container != null) {
            container.stop();
            return;
        }
        if (adminUrl != null) {
            try (Connection admin = TestDatabaseGuard.openGuardedConnection(adminUrl, username, password, "DisposableDrop");
                 Statement st = admin.createStatement()) {
                st.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                        + dbName + "' AND pid <> pg_backend_pid()");
                st.execute("DROP DATABASE IF EXISTS " + dbName);
            } catch (Exception ignored) {
            }
        }
    }

    private static String replaceDatabaseName(String jdbcUrl, String newDbName) {
        int queryIdx = jdbcUrl.indexOf('?');
        String base = queryIdx >= 0 ? jdbcUrl.substring(0, queryIdx) : jdbcUrl;
        String query = queryIdx >= 0 ? jdbcUrl.substring(queryIdx) : "";
        int lastSlash = base.lastIndexOf('/');
        if (lastSlash < 0) {
            throw new IllegalArgumentException("Invalid JDBC URL: " + TestDatabaseGuard.redactUrlCredentials(jdbcUrl));
        }
        return base.substring(0, lastSlash + 1) + newDbName + query;
    }

    private static String envOrDefault(String name, String fallback) {
        String v = System.getenv(name);
        return (v != null && !v.isBlank()) ? v : fallback;
    }
}
