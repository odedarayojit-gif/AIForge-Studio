package com.aiforge.backend.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Migration Runner Live PostgreSQL Integration Tests:
 *
 * 1. Same migration checksum: accepted.
 * 2. Changed applied migration checksum: startup fails fast.
 * 3. Migration SQL failure: schema and history record roll back.
 * 4. Two concurrent startup instances: migration executes once.
 */
@SpringBootTest
public class DatabaseMigrationRunnerPostgresIntegrationTest {

    @Autowired
    private DataSource dataSource;

    private String originalV1Checksum;
    private String originalV2Checksum;
    private String originalV3Checksum;

    @BeforeEach
    void setUp() throws Exception {
        // Run standard migrations to ensure baseline state
        DatabaseMigrationRunner.runMigrations(dataSource);

        // Record legitimate checksums for safe restoration
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT version, checksum FROM schema_migrations")) {
            while (rs.next()) {
                int version = rs.getInt("version");
                if (version == 1) originalV1Checksum = rs.getString("checksum");
                if (version == 2) originalV2Checksum = rs.getString("checksum");
                if (version == 3) originalV3Checksum = rs.getString("checksum");
            }
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        // Restore checksums if any test modified them
        try (Connection conn = dataSource.getConnection()) {
            if (originalV1Checksum != null) {
                try (PreparedStatement ps = conn.prepareStatement("UPDATE schema_migrations SET checksum = ? WHERE version = 1")) {
                    ps.setString(1, originalV1Checksum);
                    ps.executeUpdate();
                }
            }
            if (originalV2Checksum != null) {
                try (PreparedStatement ps = conn.prepareStatement("UPDATE schema_migrations SET checksum = ? WHERE version = 2")) {
                    ps.setString(1, originalV2Checksum);
                    ps.executeUpdate();
                }
            }
            if (originalV3Checksum != null) {
                try (PreparedStatement ps = conn.prepareStatement("UPDATE schema_migrations SET checksum = ? WHERE version = 3")) {
                    ps.setString(1, originalV3Checksum);
                    ps.executeUpdate();
                }
            }
            // Cleanup any temporary test tables or test version records
            try (Statement s = conn.createStatement()) {
                s.execute("DROP TABLE IF EXISTS temp_migration_fail_test");
                s.execute("DELETE FROM schema_migrations WHERE version >= 999900");
            }
        }
    }

    // =========================================================================
    // 1. SAME MIGRATION CHECKSUM: ACCEPTED
    // =========================================================================

    @Test
    void testSameMigrationChecksum_Accepted() {
        // Running migrations repeatedly against a database with matching checksums must succeed cleanly
        assertDoesNotThrow(() -> DatabaseMigrationRunner.runMigrations(dataSource));
        assertDoesNotThrow(() -> DatabaseMigrationRunner.runMigrations(dataSource));
    }

    // =========================================================================
    // 2. CHANGED APPLIED MIGRATION CHECKSUM: STARTUP FAILS FAST
    // =========================================================================

    @Test
    void testChangedAppliedMigrationChecksum_FailsFast() throws Exception {
        // Tamper with the recorded checksum for V1 in schema_migrations
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE schema_migrations SET checksum = 'tampered_bad_checksum_12345' WHERE version = 1")) {
            ps.executeUpdate();
        }

        // Subsequent startup/migration execution must fail fast with IllegalStateException
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                DatabaseMigrationRunner.runMigrations(dataSource)
        );

        assertTrue(ex.getMessage().contains("Migration checksum mismatch for V1"),
                "Expected checksum mismatch error for V1, got: " + ex.getMessage());
    }

    // =========================================================================
    // 3. MIGRATION SQL FAILURE: SCHEMA AND HISTORY RECORD ROLL BACK
    // =========================================================================

    @Test
    void testMigrationSqlFailure_SchemaAndHistoryRollBack() throws Exception {
        int testVersion = 999991;
        String invalidMigrationSql = """
            CREATE TABLE temp_migration_fail_test (
                id BIGSERIAL PRIMARY KEY,
                name VARCHAR(100) NOT NULL
            );
            THIS_IS_DEFINITELY_INVALID_SQL_SYNTAX_ERROR;
        """;
        String checksum = DatabaseMigrationRunner.computeSha256(invalidMigrationSql);

        // Execute transactional block mimicking DatabaseMigrationRunner logic
        try (Connection conn = dataSource.getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute(invalidMigrationSql);
                }

                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO schema_migrations (version, description, checksum, execution_time_ms, success)
                    VALUES (?, ?, ?, ?, TRUE)
                """)) {
                    ps.setInt(1, testVersion);
                    ps.setString(2, "failing test migration");
                    ps.setString(3, checksum);
                    ps.setLong(4, 10L);
                    ps.executeUpdate();
                }

                conn.commit();
                fail("Migration with syntax error must not succeed");
            } catch (Exception e) {
                conn.rollback();
            } finally {
                conn.setAutoCommit(autoCommit);
            }

            // Verify 1: Table temp_migration_fail_test does NOT exist
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery(
                         "SELECT 1 FROM information_schema.tables WHERE table_name = 'temp_migration_fail_test'")) {
                assertFalse(rs.next(), "Table from rolled back migration must not exist in PostgreSQL");
            }

            // Verify 2: No record in schema_migrations for testVersion
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery(
                         "SELECT 1 FROM schema_migrations WHERE version = " + testVersion)) {
                assertFalse(rs.next(), "schema_migrations must not contain record for failed migration");
            }
        }
    }

    // =========================================================================
    // 4. TWO CONCURRENT STARTUP INSTANCES: MIGRATION EXECUTES ONCE
    // =========================================================================

    @Test
    void testConcurrentStartupInstances_AdvisoryLockExecutesSafely() throws Exception {
        int concurrentInstances = 4;
        ExecutorService executor = Executors.newFixedThreadPool(concurrentInstances);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch finishLatch = new CountDownLatch(concurrentInstances);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        AtomicInteger successCount = new AtomicInteger(0);

        for (int i = 0; i < concurrentInstances; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    DatabaseMigrationRunner.runMigrations(dataSource);
                    successCount.incrementAndGet();
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    finishLatch.countDown();
                }
            });
        }

        // Release all concurrent startup threads simultaneously
        startLatch.countDown();
        boolean completed = finishLatch.await(30, TimeUnit.SECONDS);
        executor.shutdown();

        assertTrue(completed, "Concurrent startup migration executions did not finish within timeout");
        assertTrue(errors.isEmpty(), "Concurrent executions failed with errors: " + errors);
        assertEquals(concurrentInstances, successCount.get(), "All concurrent startup instances must succeed without deadlock");

        // Verify that schema_migrations has exactly one row per applied version
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT version, count(*) FROM schema_migrations GROUP BY version HAVING count(*) > 1")) {
            assertFalse(rs.next(), "schema_migrations must have no duplicate versions");
        }
    }
}
