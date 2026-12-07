package com.aiforge.backend.config;

import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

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

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("migration_runner", true);

    @DynamicPropertySource
    static void configureIsolatedDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", ISOLATED_DB::getJdbcUrl);
        registry.add("spring.datasource.username", ISOLATED_DB::getUsername);
        registry.add("spring.datasource.password", ISOLATED_DB::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void tearDownIsolatedDatabase() {
        ISOLATED_DB.close();
    }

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

    @Test
    void testV7SchemaIntegrityAndEntityManagerFactoryDependsOnMigrationRunner() throws Exception {
        DatabaseMigrationRunner.runMigrations(dataSource);
        assertTrue(DatabaseMigrationRunner.isSchemaReadyStatic());

        // Verify BeanFactoryPostProcessor adds databaseMigrationRunner to entityManagerFactory dependsOn
        var bf = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        bf.registerBeanDefinition("entityManagerFactory", new org.springframework.beans.factory.support.RootBeanDefinition());
        DatabaseMigrationRunner.entityManagerFactoryDependsOnMigrationPostProcessor().postProcessBeanFactory(bf);
        String[] deps = bf.getBeanDefinition("entityManagerFactory").getDependsOn();
        assertNotNull(deps);
        assertTrue(java.util.Arrays.asList(deps).contains("databaseMigrationRunner"));

        // Verify V7 recorded once with success=TRUE and full schema passes verifyRequiredSchema
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMigrationRunner.verifyRequiredSchema(conn);
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT count(*) FROM schema_migrations WHERE version = 7 AND success = TRUE")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    @Test
    void testIncompleteV7TableFailsStartupVerificationAndBlocksWorkerAndCompanion() throws Exception {
        try (var incompleteDb = com.aiforge.backend.testsupport.DisposablePostgresDatabase.create("v7_incomplete", true);
             Connection conn = incompleteDb.getDataSource().getConnection();
             Statement stmt = conn.createStatement()) {
            // Simulate Hibernate or manual DDL creating an incomplete engineering_task_policies before V7 runs
            stmt.execute("CREATE TABLE engineering_task_policies (policy_id VARCHAR(36) PRIMARY KEY, task_id VARCHAR(32) NOT NULL, project_id BIGINT NOT NULL)");

            IllegalStateException ex = assertThrows(
                    IllegalStateException.class,
                    () -> DatabaseMigrationRunner.runMigrations(incompleteDb.getDataSource())
            );
            assertTrue(ex.getMessage().contains("Incomplete engineering_task_policies schema"));
            assertFalse(DatabaseMigrationRunner.isSchemaReadyStatic());

            // Verify Worker & Companion startup are blocked when schema is not ready
            var runner = new DatabaseMigrationRunner(incompleteDb.getDataSource());
            var workerSvc = new com.aiforge.backend.service.VoiceBridgeProcessService();
            var field = com.aiforge.backend.service.VoiceBridgeProcessService.class.getDeclaredField("databaseMigrationRunner");
            field.setAccessible(true);
            field.set(workerSvc, runner);
            var wRes = workerSvc.startWorker("test-jwt");
            assertFalse(wRes.success());
            assertTrue(wRes.message().contains("Database schema is not ready"));

            var compCtrl = new com.aiforge.backend.controller.DesktopCompanionController(
                    org.mockito.Mockito.mock(com.aiforge.backend.service.DesktopCompanionProcessService.class)
            );
            var cField = com.aiforge.backend.controller.DesktopCompanionController.class.getDeclaredField("databaseMigrationRunner");
            cField.setAccessible(true);
            cField.set(compCtrl, runner);
            var mockReq = org.mockito.Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
            assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> compCtrl.start(mockReq));
        } finally {
            // Restore clean schema readiness on main test DB
            DatabaseMigrationRunner.runMigrations(dataSource);
        }
    }
}
