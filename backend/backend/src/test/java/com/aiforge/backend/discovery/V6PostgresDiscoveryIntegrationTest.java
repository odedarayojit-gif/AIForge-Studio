package com.aiforge.backend.discovery;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real isolated PostgreSQL V6 migration & persistence validation.
 * Creates and drops a disposable database (never touches aiforge_vector).
 */
class V6PostgresDiscoveryIntegrationTest {

    private static DisposablePostgresDatabase isolatedDb;
    private static DataSource isolatedDs;

    @BeforeAll
    static void createIsolatedDatabase() {
        isolatedDb = DisposablePostgresDatabase.create("v6_discovery", true);
        isolatedDs = isolatedDb.getDataSource();
    }

    @AfterAll
    static void dropIsolatedDatabase() {
        if (isolatedDb != null) {
            isolatedDb.close();
        }
    }

    private static LocalContainerEntityManagerFactoryBean buildEmf() {
        LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(isolatedDs);
        emf.setPackagesToScan("com.aiforge.backend.discovery");
        emf.setPersistenceUnitPostProcessors(pui -> {
            pui.getManagedClassNames().clear();
            pui.getManagedClassNames().add(DiscoveredProvider.class.getName());
            pui.getManagedClassNames().add(UserProviderConnection.class.getName());
            pui.getManagedClassNames().add(User.class.getName());
        });
        HibernateJpaVendorAdapter adapter = new HibernateJpaVendorAdapter();
        adapter.setShowSql(false);
        emf.setJpaVendorAdapter(adapter);
        Properties props = new Properties();
        props.setProperty("hibernate.hbm2ddl.auto", "validate");
        emf.setJpaProperties(props);
        emf.afterPropertiesSet();
        return emf;
    }

    @Test
    void v6MigrationRollbackRetrySchemaAndPersistenceAcrossRestart() throws Exception {
        // 1. Simulate a failed V6 migration transaction and verify clean rollback
        try (Connection conn = isolatedDs.getConnection()) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE discovered_providers (provider_id VARCHAR(100) PRIMARY KEY);");
                st.execute("INVALID SQL TO FORCE ROLLBACK;");
                conn.commit();
                fail("Expected SQL error");
            } catch (SQLException expected) {
                conn.rollback();
            }
        }
        try (Connection conn = isolatedDs.getConnection();
             ResultSet rs = conn.getMetaData().getTables(null, "public", "discovered_providers", null)) {
            assertFalse(rs.next(), "Rolled-back migration must leave no partial discovered_providers table");
        }

        // 2. Run actual production DatabaseMigrationRunner (V1-V6) and verify idempotent re-run
        DatabaseMigrationRunner.runMigrations(isolatedDs);
        DatabaseMigrationRunner.runMigrations(isolatedDs);

        try (Connection conn = isolatedDs.getConnection();
             Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT version, success FROM schema_migrations ORDER BY version")) {
                List<Integer> versions = new ArrayList<>();
                while (rs.next()) {
                    assertTrue(rs.getBoolean("success"));
                    versions.add(rs.getInt("version"));
                }
                assertEquals(List.of(1, 2, 3, 4, 5, 6), versions);
            }

            // Verify zero secret columns exist on user_provider_connections
            Set<String> connCols = new HashSet<>();
            try (ResultSet rs = conn.getMetaData().getColumns(null, "public", "user_provider_connections", null)) {
                while (rs.next()) {
                    connCols.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            for (String forbidden : List.of("password", "jwt", "cookie", "session_token", "access_token", "refresh_token")) {
                assertFalse(connCols.contains(forbidden), "Forbidden secret column found: " + forbidden);
            }

            // Verify unique constraint/index ux_user_provider_connections_user_provider
            Set<String> indexes = new HashSet<>();
            try (ResultSet rs = conn.getMetaData().getIndexInfo(null, "public", "user_provider_connections", true, false)) {
                while (rs.next()) {
                    String idx = rs.getString("INDEX_NAME");
                    if (idx != null) indexes.add(idx.toLowerCase(Locale.ROOT));
                }
            }
            assertTrue(indexes.contains("ux_user_provider_connections_user_provider"));
        }

        // 3. Boot JPA EntityManagerFactory with hibernate.hbm2ddl.auto=validate (proves exact entity-to-DDL match!)
        LocalContainerEntityManagerFactoryBean emfBean1 = buildEmf();
        EntityManagerFactory emf1 = emfBean1.getObject();
        assertNotNull(emf1);
        Long user1Id;
        try {
            var em1 = SharedEntityManagerCreator.createSharedEntityManager(emf1);
            JpaTransactionManager txMgr = new JpaTransactionManager(emf1);
            TransactionTemplate tx = new TransactionTemplate(txMgr);

            User user1 = tx.execute(status -> {
                JpaRepositoryFactory factory = new JpaRepositoryFactory(em1);
                UserRepository uRepo = factory.getRepository(UserRepository.class);
                User u = new User();
                u.setEmail("isolated_u1@aiforge.test");
                u.setName("Isolated U1");
                u.setPassword("hashed");
                u.setRole(com.aiforge.backend.entity.Role.USER);
                return uRepo.save(u);
            });
            assertNotNull(user1);
            user1Id = user1.getId();

            tx.executeWithoutResult(status -> {
                JpaRepositoryFactory factory = new JpaRepositoryFactory(em1);
                DiscoveredProviderRepository pRepo = factory.getRepository(DiscoveredProviderRepository.class);
                UserProviderConnectionRepository cRepo = factory.getRepository(UserProviderConnectionRepository.class);
                DynamicCapabilityRegistry reg = new DynamicCapabilityRegistry(pRepo, cRepo);
                UniversalDiscoveryEngine engine = new UniversalDiscoveryEngine(reg);

                engine.discoverCandidate(
                        "deepseek-pg", "DeepSeek Web", "DeepSeek", "https://chat.deepseek.com",
                        List.of("https://api-docs.deepseek.com"), "official_directory",
                        "ai_provider", Set.of("coding_ide_assistance"),
                        List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI),
                        "browser_session", "unverified", false
                );
                engine.evaluateCandidate("deepseek-pg", true, "deepseek-adapter");
                engine.authorizeConnection(user1, "deepseek-pg");
            });
        } finally {
            emfBean1.destroy();
        }

        // 4. Recreate fresh EntityManagerFactory (simulates Backend restart) and verify durable PostgreSQL persistence
        LocalContainerEntityManagerFactoryBean emfBean2 = buildEmf();
        EntityManagerFactory emf2 = emfBean2.getObject();
        assertNotNull(emf2);
        try {
            var em2 = emf2.createEntityManager();
            JpaRepositoryFactory factory2 = new JpaRepositoryFactory(em2);
            DiscoveredProviderRepository pRepo2 = factory2.getRepository(DiscoveredProviderRepository.class);
            UserProviderConnectionRepository cRepo2 = factory2.getRepository(UserProviderConnectionRepository.class);
            DynamicCapabilityRegistry reg2 = new DynamicCapabilityRegistry(pRepo2, cRepo2);

            CapabilityManifest loaded = reg2.findById("deepseek-pg").orElseThrow();
            assertEquals("DeepSeek Web", loaded.name());
            assertEquals(DiscoveryLifecycleState.SUPPORTED, loaded.lifecycleState());
            assertTrue(loaded.capabilities().contains("coding_ide_assistance"));

            List<Map<String, Object>> userView = reg2.listForUser(user1Id);
            assertEquals("CONNECTED", userView.get(0).get("user_connection_status"));
            em2.close();
        } finally {
            emfBean2.destroy();
        }

        // 5. Verify hardened IDN / punycode / CGNAT / metadata SSRF protections
        assertFalse(UniversalDiscoveryEngine.isSafeOfficialUrl("https://xn--e1afmkfd.xn--p1ai"));
        assertFalse(UniversalDiscoveryEngine.isSafeOfficialUrl("https://169.254.169.254/latest/meta-data"));
        assertFalse(UniversalDiscoveryEngine.isSafeOfficialUrl("https://100.64.0.1/api"));
        assertFalse(UniversalDiscoveryEngine.isSafeOfficialUrl("https://user:pass@example.com"));
    }
}
