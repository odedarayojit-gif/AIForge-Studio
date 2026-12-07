package com.aiforge.backend.service;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

import java.time.Instant;
import java.util.Map;

/**
 * Isolated maintenance-only CLI runner for ExpiredTaskReconciliationService.
 * Excludes web server, Companion, Worker, Voice, scheduling, and provider onboarding.
 * Uses @Configuration (NOT @SpringBootConfiguration) so @SpringBootTest always resolves BackendApplication.
 */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EntityScan("com.aiforge.backend.entity")
@EnableJpaRepositories("com.aiforge.backend.repository")
@Import(ExpiredTaskReconciliationService.class)
public class ExpiredTaskReconciliationCli {

    public static void main(String[] args) {
        String batchId = args != null && args.length > 0 && !args[0].isBlank()
                ? args[0].trim()
                : "prod-pre-49g-r8";

        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ExpiredTaskReconciliationCli.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.jpa.hibernate.ddl-auto=validate",
                        "spring.main.banner-mode=off",
                        "logging.level.root=WARN"
                )
                .run()) {

            ExpiredTaskReconciliationService svc = ctx.getBean(ExpiredTaskReconciliationService.class);
            Instant execAt = Instant.now();
            var summary = svc.reconcileAllEligible(batchId, execAt);

            System.out.println(String.format(
                    "RECONCILE_SUMMARY | batch=%s | timestamp=%s | eligibleFound=%d | reconciledCount=%d | idempotentCount=%d | skippedCount=%d",
                    batchId, execAt, summary.eligibleFound(), summary.reconciledCount(),
                    summary.idempotentCount(), summary.skippedCount()
            ));
            for (Map.Entry<String, String> e : summary.outcomesByTaskId().entrySet()) {
                String tid = e.getKey();
                String prefix = tid != null && tid.length() > 12 ? tid.substring(0, 12) : tid;
                System.out.println("TASK_OUTCOME | ref=" + prefix + " | outcome=" + e.getValue());
            }
        }
    }
}
