package com.aiforge.backend.testsupport;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that an ordinary @SpringBootTest context resolves strictly to an isolated
 * test database with Hibernate DDL set to validate and DatabaseMigrationRunner isolated.
 */
@SpringBootTest
class SpringContextIsolationVerificationTest {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Environment environment;

    @Test
    void springContextAndMigrationRunnerResolveOnlyToIsolatedDatabase() throws Exception {
        assertEquals("validate", environment.getProperty("spring.jpa.hibernate.ddl-auto"));
        assertEquals("false", environment.getProperty("spring.jpa.generate-ddl"));

        String configuredUrl = environment.getProperty("spring.datasource.url");
        TestDatabaseGuard.assertNotProductionUrl(configuredUrl, "SpringContextIsolationVerificationTest");

        try (Connection conn = dataSource.getConnection()) {
            TestDatabaseGuard.assertNotProductionConnection(conn, "SpringContextIsolationVerificationTest");
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT current_database()")) {
                assertTrue(rs.next());
                String dbName = rs.getString(1);
                assertNotEquals("aiforge_vector", dbName.toLowerCase());
            }
        }

        assertDoesNotThrow(() -> DatabaseMigrationRunner.runMigrations(dataSource));
    }
}
