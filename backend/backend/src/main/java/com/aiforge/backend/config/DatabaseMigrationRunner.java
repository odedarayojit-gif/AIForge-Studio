package com.aiforge.backend.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native Versioned Database Migration Runner.
 *
 * Guarantees:
 * 1. Mutual exclusion during concurrent node startups via PostgreSQL advisory locking.
 * 2. Strict SHA-256 migration checksum verification with fail-fast detection of altered scripts.
 * 3. Atomic, transactional execution of migrations and metadata history tracking.
 * 4. High precedence execution before application services start.
 */
@Component("databaseMigrationRunner")
public class DatabaseMigrationRunner implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(DatabaseMigrationRunner.class);
    private static final Pattern MIGRATION_PATTERN = Pattern.compile("V(\\d+)__(.+)\\.sql$");

    // Distributed advisory lock ID: 71829384756 (AIForge Migration Lock)
    private static final long MIGRATION_ADVISORY_LOCK_ID = 71829384756L;
    private static final AtomicBoolean SCHEMA_READY = new AtomicBoolean(false);

    private static final Set<String> REQUIRED_V7_COLUMNS = Set.of(
            "policy_id", "task_id", "project_id", "created_by_user_id", "authorized_by_user_id",
            "policy_version", "policy_hash", "allowed_paths_json", "protected_paths_json",
            "target_files_json", "validation_profile", "validation_command", "max_fix_iterations",
            "requires_approval", "allow_network", "allow_package_install",
            "created_at", "authorized_at", "audit_history_json"
    );

    private final DataSource dataSource;

    public DatabaseMigrationRunner(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void afterPropertiesSet() {
        runMigrations(this.dataSource);
    }

    public boolean isSchemaReady() {
        return SCHEMA_READY.get();
    }

    public static boolean isSchemaReadyStatic() {
        return SCHEMA_READY.get();
    }

    public static void setSchemaReadyForTests(boolean ready) {
        SCHEMA_READY.set(ready);
    }

    /**
     * Guarantees databaseMigrationRunner executes V1-V7 and schema verification
     * BEFORE Hibernate EntityManagerFactory initializes or inspects any tables.
     */
    @Bean
    public static BeanFactoryPostProcessor entityManagerFactoryDependsOnMigrationPostProcessor() {
        return (ConfigurableListableBeanFactory beanFactory) -> {
            if (beanFactory.containsBeanDefinition("entityManagerFactory")) {
                BeanDefinition emfDef = beanFactory.getBeanDefinition("entityManagerFactory");
                String[] existing = emfDef.getDependsOn();
                List<String> deps = existing == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(existing));
                if (!deps.contains("databaseMigrationRunner")) {
                    deps.add("databaseMigrationRunner");
                    emfDef.setDependsOn(deps.toArray(String[]::new));
                }
            }
        };
    }

    public static synchronized void runMigrations(DataSource ds) {
        SCHEMA_READY.set(false);
        try (Connection conn = ds.getConnection()) {
            runMigrationsOnConnection(conn);
            SCHEMA_READY.set(true);
        } catch (Exception e) {
            SCHEMA_READY.set(false);
            log.error("Database migration execution failed: {}", e.getMessage(), e);
            throw new IllegalStateException("Database migration failed: " + e.getMessage(), e);
        }
    }

    public static synchronized void runMigrationsOnConnection(Connection conn) throws Exception {
        // Acquire PostgreSQL distributed advisory lock to guarantee concurrent startup safety
        boolean lockAcquired = false;
        try {
            try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_lock(?)")) {
                ps.setLong(1, MIGRATION_ADVISORY_LOCK_ID);
                ps.execute();
                lockAcquired = true;
                log.debug("Acquired PostgreSQL migration advisory lock ({})", MIGRATION_ADVISORY_LOCK_ID);
            }

            // 1. Ensure schema_migrations table exists with checksum tracking column
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS schema_migrations (
                        version INT PRIMARY KEY,
                        description VARCHAR(255) NOT NULL,
                        checksum VARCHAR(64),
                        installed_on TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
                        execution_time_ms BIGINT NOT NULL,
                        success BOOLEAN NOT NULL
                    )
                """);
                stmt.execute("ALTER TABLE schema_migrations ADD COLUMN IF NOT EXISTS checksum VARCHAR(64)");
            }

            // 2. Query already installed migrations and recorded checksums
            Map<Integer, String> installedChecksums = new HashMap<>();
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT version, checksum FROM schema_migrations WHERE success = TRUE")) {
                while (rs.next()) {
                    installedChecksums.put(rs.getInt("version"), rs.getString("checksum"));
                }
            }

            // 3. Discover versioned migration scripts
            PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
            Resource[] resources = resolver.getResources("classpath*:db/migration/V*__*.sql");

            List<MigrationScript> scripts = new ArrayList<>();
            for (Resource res : resources) {
                String filename = res.getFilename();
                if (filename == null) continue;
                Matcher matcher = MIGRATION_PATTERN.matcher(filename);
                if (matcher.find()) {
                    int version = Integer.parseInt(matcher.group(1));
                    String description = matcher.group(2).replace('_', ' ');
                    scripts.add(new MigrationScript(version, description, res));
                }
            }

            scripts.sort(Comparator.comparingInt(MigrationScript::version));

            // 4. Verify checksums and apply pending migrations
            for (MigrationScript script : scripts) {
                String sql;
                try (InputStream is = script.resource().getInputStream()) {
                    sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                }

                String computedChecksum = computeSha256(sql);

                if (installedChecksums.containsKey(script.version())) {
                    String recordedChecksum = installedChecksums.get(script.version());
                    if (recordedChecksum != null && !recordedChecksum.equalsIgnoreCase(computedChecksum)) {
                        throw new IllegalStateException(String.format(
                                "Migration checksum mismatch for V%d ('%s')! Recorded: %s, Computed: %s. " +
                                "Applied database migrations must never be modified.",
                                script.version(), script.description(), recordedChecksum, computedChecksum
                        ));
                    }
                    if (recordedChecksum == null) {
                        // Backfill checksum for legacy entry
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE schema_migrations SET checksum = ? WHERE version = ?")) {
                            ps.setString(1, computedChecksum);
                            ps.setInt(2, script.version());
                            ps.executeUpdate();
                        }
                    }
                    log.debug("Migration V{} ('{}') verified with valid checksum {}", script.version(), script.description(), computedChecksum);
                    continue;
                }

                log.info("Applying database migration V{} ('{}') [checksum: {}]...",
                        script.version(), script.description(), computedChecksum);
                long startMs = System.currentTimeMillis();

                boolean autoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (Statement stmt = conn.createStatement()) {
                        stmt.execute(sql);
                    }

                    long duration = System.currentTimeMillis() - startMs;
                    try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO schema_migrations (version, description, checksum, execution_time_ms, success)
                        VALUES (?, ?, ?, ?, TRUE)
                        ON CONFLICT (version) DO UPDATE
                        SET description = EXCLUDED.description,
                            checksum = EXCLUDED.checksum,
                            execution_time_ms = EXCLUDED.execution_time_ms,
                            installed_on = clock_timestamp(),
                            success = TRUE
                    """)) {
                        ps.setInt(1, script.version());
                        ps.setString(2, script.description());
                        ps.setString(3, computedChecksum);
                        ps.setLong(4, duration);
                        ps.executeUpdate();
                    }

                    conn.commit();
                    log.info("Successfully applied database migration V{} in {} ms", script.version(), duration);
                } catch (Exception e) {
                    conn.rollback();
                    log.error("Failed to apply migration V{}: {}", script.version(), e.getMessage());
                    throw e;
                } finally {
                    conn.setAutoCommit(autoCommit);
                }
            }

            // 5. Verify required V7 schema integrity before releasing lock or allowing EntityManagerFactory startup
            verifyRequiredSchema(conn);
        } finally {
            if (lockAcquired) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                    ps.setLong(1, MIGRATION_ADVISORY_LOCK_ID);
                    ps.execute();
                    log.debug("Released PostgreSQL migration advisory lock ({})", MIGRATION_ADVISORY_LOCK_ID);
                } catch (Exception e) {
                    log.warn("Failed to release migration advisory lock: {}", e.getMessage());
                }
            }
        }
    }

    public static void verifyRequiredSchema(Connection conn) throws Exception {
        // 1. Verify V7 is recorded with success = TRUE
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT success FROM schema_migrations WHERE version = 7")) {
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !rs.getBoolean("success")) {
                    throw new IllegalStateException("V7 migration record missing or unsuccessful in schema_migrations");
                }
            }
        }

        // 2. Verify all required columns exist on engineering_task_policies
        Set<String> presentColumns = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT column_name
                FROM information_schema.columns
                WHERE table_schema = current_schema()
                  AND table_name = 'engineering_task_policies'
                """)) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    presentColumns.add(rs.getString("column_name").toLowerCase(Locale.ROOT));
                }
            }
        }
        if (!presentColumns.containsAll(REQUIRED_V7_COLUMNS)) {
            Set<String> missing = new TreeSet<>(REQUIRED_V7_COLUMNS);
            missing.removeAll(presentColumns);
            throw new IllegalStateException("Incomplete engineering_task_policies schema; missing columns: " + missing);
        }

        // 3. Verify UNIQUE(task_id) exists
        boolean hasUniqueTaskId = false;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1
                FROM pg_index ix
                JOIN pg_class tbl ON tbl.oid = ix.indrelid
                JOIN pg_namespace ns ON ns.oid = tbl.relnamespace
                JOIN pg_attribute att ON att.attrelid = tbl.oid AND att.attnum = ANY(ix.indkey)
                WHERE ns.nspname = current_schema()
                  AND tbl.relname = 'engineering_task_policies'
                  AND ix.indisunique = TRUE
                  AND array_length(ix.indkey, 1) = 1
                  AND att.attname = 'task_id'
                """)) {
            try (ResultSet rs = ps.executeQuery()) {
                hasUniqueTaskId = rs.next();
            }
        }
        if (!hasUniqueTaskId) {
            throw new IllegalStateException("Incomplete engineering_task_policies schema; UNIQUE(task_id) constraint/index missing");
        }

        // 4. Verify required foreign keys exist
        Set<String> fkColumns = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT att.attname
                FROM pg_constraint con
                JOIN pg_class tbl ON tbl.oid = con.conrelid
                JOIN pg_namespace ns ON ns.oid = tbl.relnamespace
                JOIN pg_attribute att ON att.attrelid = tbl.oid AND att.attnum = ANY(con.conkey)
                WHERE ns.nspname = current_schema()
                  AND tbl.relname = 'engineering_task_policies'
                  AND con.contype = 'f'
                """)) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    fkColumns.add(rs.getString("attname").toLowerCase(Locale.ROOT));
                }
            }
        }
        Set<String> requiredFks = Set.of("task_id", "project_id", "created_by_user_id", "authorized_by_user_id");
        if (!fkColumns.containsAll(requiredFks)) {
            Set<String> missingFks = new TreeSet<>(requiredFks);
            missingFks.removeAll(fkColumns);
            throw new IllegalStateException("Incomplete engineering_task_policies schema; missing foreign keys for: " + missingFks);
        }

        // 5. Verify idx_engineering_task_policies_project_id exists
        boolean hasProjectIdx = false;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1
                FROM pg_indexes
                WHERE schemaname = current_schema()
                  AND tablename = 'engineering_task_policies'
                  AND indexname = 'idx_engineering_task_policies_project_id'
                """)) {
            try (ResultSet rs = ps.executeQuery()) {
                hasProjectIdx = rs.next();
            }
        }
        if (!hasProjectIdx) {
            throw new IllegalStateException("Incomplete engineering_task_policies schema; missing index idx_engineering_task_policies_project_id");
        }
    }

    public static String computeSha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 algorithm not available", e);
        }
    }

    private record MigrationScript(int version, String description, Resource resource) {}

    /**
     * Isolated migration-only CLI entrypoint.
     * Runs DatabaseMigrationRunner without starting Spring Boot, Tomcat, Hibernate, Worker, Companion, or Voice.
     */
    public static void main(String[] args) throws Exception {
        Properties props = new Properties();
        try (InputStream is = DatabaseMigrationRunner.class.getClassLoader().getResourceAsStream("application.properties")) {
            if (is == null) {
                throw new IllegalStateException("application.properties not found on classpath");
            }
            props.load(is);
        }
        String url = props.getProperty("spring.datasource.url");
        String user = props.getProperty("spring.datasource.username");
        String pass = props.getProperty("spring.datasource.password");
        var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(url, user, pass);
        runMigrations(ds);
        boolean firstReady = isSchemaReadyStatic();
        // Second invocation verifies idempotency
        runMigrations(ds);
        boolean secondReady = isSchemaReadyStatic();
        System.out.println("ISOLATED_MIGRATION_DONE | firstReady=" + firstReady + " | secondReady=" + secondReady);
    }
}
