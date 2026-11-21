package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;

class BatchFixExecutorUnauthorizedFileTest {

    @Test
    void shouldRejectUnauthorizedEditFile()
            throws Exception {

        BatchFixContextService.BatchContext context =
                new BatchFixContextService.BatchContext(
                        "App.java",
                        "test error",
                        new ArrayList<>(),
                        List.of("App.java"),
                        null,
                        null
                );


        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        null
                );


        Method method =
                BatchFixExecutorService.class
                        .getDeclaredMethod(
                                "parseProposal",
                                String.class,
                                BatchFixContextService.BatchContext.class
                        );

        method.setAccessible(true);


        String maliciousResponse = """
                ROOT_CAUSE=unsafe change

                EDIT_FILE=Secret.java
                <<<CONTENT
                public class Secret {
                }
                CONTENT>>>

                END
                """;


        assertThrows(
                Exception.class,
                () -> method.invoke(
                        executor,
                        maliciousResponse,
                        context
                ),
                "Unauthorized file edit must be rejected."
        );
    }
}