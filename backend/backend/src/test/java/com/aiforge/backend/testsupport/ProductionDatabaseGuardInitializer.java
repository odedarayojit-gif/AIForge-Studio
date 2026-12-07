package com.aiforge.backend.testsupport;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Global Spring TestContext safety guard.
 *
 * Runs before DataSource, Hibernate EntityManagerFactory, and DatabaseMigrationRunner:
 * 1. Rejects any datasource targeting production {@code aiforge_vector}.
 * 2. Fails closed if no isolated test datasource (dynamic Testcontainers, {@code AIFORGE_TEST_DB_URL},
 *    or Docker Testcontainers) is available.
 * 3. Enforces {@code spring.jpa.hibernate.ddl-auto=validate} and {@code generate-ddl=false}.
 * 4. Bootstraps base schema + V1..V6 migrations on the isolated database before Hibernate validates.
 * 5. Verifies actual JDBC {@link DataSource} connection metadata does not point to {@code aiforge_vector}.
 */
public class ProductionDatabaseGuardInitializer
        implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        ConfigurableEnvironment env = applicationContext.getEnvironment();

        String externalUrl = System.getenv(TestDatabaseGuard.TEST_DB_URL_ENV);
        String explicitUrl = TestDatabaseGuard.inspectExplicitConfiguredUrl(env, externalUrl);

        String resolvedUrl;
        String resolvedUser;
        String resolvedPass;

        if (explicitUrl != null) {
            TestDatabaseGuard.assertNotProductionUrl(explicitUrl, "ConfiguredTestDatasource");
            resolvedUrl = explicitUrl;
            String envPropertyUrl = env.getProperty("spring.datasource.url");
            if (explicitUrl.equals(envPropertyUrl)) {
                resolvedUser = env.getProperty("spring.datasource.username", "aiforge_test");
                resolvedPass = env.getProperty("spring.datasource.password", "");
            } else {
                resolvedUser = firstNonBlank(System.getenv(TestDatabaseGuard.TEST_DB_USER_ENV), "aiforge_test");
                resolvedPass = firstNonBlank(System.getenv(TestDatabaseGuard.TEST_DB_PASSWORD_ENV), "");
            }
        } else {
            PostgreSQLContainer container = IsolatedTestDatabaseBootstrap.getOrStartSharedContainer();
            resolvedUrl = container.getJdbcUrl();
            resolvedUser = container.getUsername();
            resolvedPass = container.getPassword();
        }

        TestDatabaseGuard.assertNotProductionUrl(resolvedUrl, "FinalResolvedTestDatasource");

        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("spring.datasource.url", resolvedUrl);
        overrides.put("spring.datasource.username", resolvedUser);
        overrides.put("spring.datasource.password", resolvedPass);
        overrides.put("spring.datasource.driver-class-name", "org.postgresql.Driver");
        overrides.put("spring.jpa.hibernate.ddl-auto", "validate");
        overrides.put("spring.jpa.generate-ddl", "false");

        env.getPropertySources().addFirst(new MapPropertySource("isolatedTestDatabaseGuardOverrides", overrides));

        IsolatedTestDatabaseBootstrap.ensureBaseSchemaAndMigrations(resolvedUrl, resolvedUser, resolvedPass);

        applicationContext.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof DataSource ds) {
                    try (Connection conn = ds.getConnection()) {
                        TestDatabaseGuard.assertNotProductionConnection(conn, "SpringDataSource:" + beanName);
                    } catch (SQLException e) {
                        throw new IllegalStateException(
                                "FATAL TEST SAFETY GUARD: Unable to verify DataSource '" + beanName + "'", e
                        );
                    }
                }
                return bean;
            }
        });
    }

    private static String firstNonBlank(String a, String fallback) {
        return (a != null && !a.isBlank()) ? a : fallback;
    }
}
