package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchFixSafetyEndpointTest {

    @Test
    void shouldRejectSpringEndpointPathChange()
            throws Exception {

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        String oldContent = """
                package test;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ProductController {

                    @GetMapping("/products/{id}")
                    public String getProduct() {
                        return "product";
                    }
                }
                """;

        String newContent = """
                package test;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ProductController {

                    @GetMapping("/customers/{id}")
                    public String getProduct() {
                        return "product";
                    }
                }
                """;

        Method method =
                BatchFixSafetyValidatorService.class
                        .getDeclaredMethod(
                                "validateFileChange",
                                String.class,
                                String.class,
                                String.class
                        );

        method.setAccessible(true);

        BatchFixSafetyValidatorService.ValidationResult result =
                (BatchFixSafetyValidatorService.ValidationResult)
                        method.invoke(
                                validator,
                                "backend/backend/src/main/java/test/ProductController.java",
                                oldContent,
                                newContent
                        );

        assertTrue(
                result.isRejected(),
                "Changing an existing Spring endpoint mapping must be rejected."
        );
    }


    @Test
    void shouldRejectSpringEndpointRemoval()
            throws Exception {

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        String oldContent = """
                package test;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.DeleteMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ProductController {

                    @GetMapping("/products")
                    public String getProducts() {
                        return "products";
                    }

                    @DeleteMapping("/products/{id}")
                    public String deleteProduct() {
                        return "deleted";
                    }
                }
                """;

        String newContent = """
                package test;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ProductController {

                    @GetMapping("/products")
                    public String getProducts() {
                        return "products";
                    }
                }
                """;

        Method method =
                BatchFixSafetyValidatorService.class
                        .getDeclaredMethod(
                                "validateFileChange",
                                String.class,
                                String.class,
                                String.class
                        );

        method.setAccessible(true);

        BatchFixSafetyValidatorService.ValidationResult result =
                (BatchFixSafetyValidatorService.ValidationResult)
                        method.invoke(
                                validator,
                                "backend/backend/src/main/java/test/ProductController.java",
                                oldContent,
                                newContent
                        );

        assertTrue(
                result.isRejected(),
                "Removing an existing Spring endpoint must be rejected."
        );
    }
}