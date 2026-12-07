package com.aiforge.backend.testsupport;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.sql.Connection;
import java.sql.DatabaseMetaData;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Verifies fail-closed test database isolation guards.
 */
class ProductionDatabaseGuardTest {

    @Test
    void rejectsProductionAiforgeVectorUrlVariants() {
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.assertNotProductionUrl("jdbc:postgresql://localhost:5433/aiforge_vector", "unit-test"));
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.assertNotProductionUrl("jdbc:postgresql://127.0.0.1:5433/AIFORGE_VECTOR?sslmode=disable", "unit-test"));
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.openGuardedConnection("jdbc:postgresql://localhost:5433/aiforge_vector", "u", "p", "unit-test"));
    }

    @Test
    void rejectsUnconfiguredSentinelAndMissingDatasourceFailClosed() {
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.assertNotProductionUrl(
                        "jdbc:postgresql://invalid-unconfigured-test-db.local:5433/unconfigured_test_db",
                        "unit-test"
                ));

        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.url",
                        "jdbc:postgresql://invalid-unconfigured-test-db.local:5433/unconfigured_test_db");
        assertNull(TestDatabaseGuard.inspectExplicitConfiguredUrl(env, null));

        MockEnvironment prodEnv = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://localhost:5433/aiforge_vector");
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.inspectExplicitConfiguredUrl(prodEnv, null));
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.inspectExplicitConfiguredUrl(env, "jdbc:postgresql://localhost:5433/aiforge_vector"));
    }

    @Test
    void selectsExplicitIsolatedTestDatasourceWhenConfigured() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.url",
                        "jdbc:postgresql://invalid-unconfigured-test-db.local:5433/unconfigured_test_db");

        String resolved = TestDatabaseGuard.inspectExplicitConfiguredUrl(
                env, "jdbc:postgresql://localhost:5433/aiforge_ci_isolated"
        );
        assertEquals("jdbc:postgresql://localhost:5433/aiforge_ci_isolated", resolved);
        assertDoesNotThrow(() -> TestDatabaseGuard.assertNotProductionUrl(resolved, "ci-env"));
    }

    @Test
    void rejectsJdbcConnectionMetadataPointingToProduction() throws Exception {
        Connection mockConn = mock(Connection.class);
        DatabaseMetaData mockMeta = mock(DatabaseMetaData.class);
        when(mockConn.getMetaData()).thenReturn(mockMeta);
        when(mockMeta.getURL()).thenReturn("jdbc:postgresql://localhost:5433/aiforge_vector");

        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.assertNotProductionConnection(mockConn, "metadata-check"));

        when(mockMeta.getURL()).thenReturn("jdbc:postgresql://localhost:5433/aiforge_test_isolated");
        when(mockConn.getCatalog()).thenReturn("aiforge_vector");
        assertThrows(IllegalStateException.class, () ->
                TestDatabaseGuard.assertNotProductionConnection(mockConn, "catalog-check"));
    }
}
