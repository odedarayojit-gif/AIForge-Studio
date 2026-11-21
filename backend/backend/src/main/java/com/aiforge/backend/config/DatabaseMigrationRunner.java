package com.aiforge.backend.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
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
@Component
public class DatabaseMigrationRunner implements ApplicationRunner, Ordered {

    private static final Logger log = LoggerFactory.getLogger(DatabaseMigrationRunner.class);
    private static final Pattern MIGRATION_PATTERN = Pattern.compile("V(\\d+)__(.+)\\.sql$");

    // Distributed advisory lock ID: 71829384756 (AIForge Migration Lock)
    private static final long MIGRATION_ADVISORY_LOCK_ID = 71829384756L;

    private final DataSource dataSource;

    public DatabaseMigrationRunner(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void run(ApplicationArguments args) {
        runMigrations(this.dataSource);
    }

    public static synchronized void runMigrations(DataSource ds) {
        try (Connection conn = ds.getConnection()) {
            runMigrationsOnConnection(conn);
        } catch (Exception e) {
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
}
