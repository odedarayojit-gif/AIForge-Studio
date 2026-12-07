package com.aiforge.backend.testsupport;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared Testcontainers / isolated PostgreSQL bootstrap helper for backend tests.
 */
public final class IsolatedTestDatabaseBootstrap {

    public static final String PGVECTOR_IMAGE = "pgvector/pgvector:pg18";

    private static volatile PostgreSQLContainer sharedContainer;
    private static final Set<String> BOOTSTRAPPED_URLS = ConcurrentHashMap.newKeySet();

    private IsolatedTestDatabaseBootstrap() {
    }

    public static PostgreSQLContainer newPgVectorContainer(String databaseName) {
        return new PostgreSQLContainer(
                DockerImageName.parse(PGVECTOR_IMAGE).asCompatibleSubstituteFor("postgres")
        )
                .withDatabaseName(databaseName)
                .withUsername("aiforge_test")
                .withPassword("aiforge_test");
    }

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static PostgreSQLContainer getOrStartSharedContainer() {
        PostgreSQLContainer current = sharedContainer;
        if (current != null && current.isRunning()) {
            return current;
        }
        synchronized (IsolatedTestDatabaseBootstrap.class) {
            if (sharedContainer != null && sharedContainer.isRunning()) {
                return sharedContainer;
            }
            if (!isDockerAvailable()) {
                throw new IllegalStateException(
                        "FATAL TEST SAFETY GUARD: No isolated test database configured (set "
                                + TestDatabaseGuard.TEST_DB_URL_ENV
                                + ") and Docker is unavailable for Testcontainers. "
                                + "Refusing to fall back to production application.properties."
                );
            }
            PostgreSQLContainer started = newPgVectorContainer("aiforge_test_shared");
            started.start();
            TestDatabaseGuard.assertNotProductionUrl(started.getJdbcUrl(), "SharedTestcontainer");
            sharedContainer = started;
            return started;
        }
    }

    public static void ensureBaseSchemaAndMigrations(String jdbcUrl, String username, String password) {
        TestDatabaseGuard.assertNotProductionUrl(jdbcUrl, "IsolatedTestDatabaseBootstrap");
        if (!BOOTSTRAPPED_URLS.add(jdbcUrl)) {
            return;
        }
        DriverManagerDataSource ds = new DriverManagerDataSource(jdbcUrl, username, password);
        try {
            applyBaseSchemaIfNeeded(ds);
            DatabaseMigrationRunner.runMigrations(ds);
        } catch (RuntimeException ex) {
            BOOTSTRAPPED_URLS.remove(jdbcUrl);
            throw ex;
        }
    }

    public static void applyBaseSchemaIfNeeded(DataSource ds) {
        try (Connection conn = ds.getConnection()) {
            TestDatabaseGuard.assertNotProductionConnection(conn, "applyBaseSchemaIfNeeded");
            boolean usersExists;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'users'")) {
                usersExists = rs.next();
            }
            if (!usersExists) {
                String sql = new String(
                        new ClassPathResource("test-base-schema.sql").getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8
                );
                try (Statement st = conn.createStatement()) {
                    st.execute(sql);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize isolated test base schema: " + e.getMessage(), e);
        }
    }
}
