package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BatchFixSafetyValidatorServiceTest {

    @TempDir
    Path tempDir;


    @Test
    void shouldAcceptSafeJavaEdit() throws Exception {

        Path file =
                createFile(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {

                            public String getName() {
                                return "old";
                            }

                            public int getCount() {
                                return 1;
                            }
                        }
                        """
                );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {

                            public String getName() {
                                return "new";
                            }

                            public int getCount() {
                                return 2;
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Safe Java edit",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isAccepted(),
                result.getMessage()
        );
    }


    @Test
    void shouldRejectPublicMethodRemoval() throws Exception {

        createFile(
                "src/main/java/TestService.java",
                """
                public class TestService {

                    public String getName() {
                        return "name";
                    }

                    public int getCount() {
                        return 1;
                    }
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {

                            public String getName() {
                                return "name";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove method",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "method was removed"
                        )
        );
    }


    @Test
    void shouldRejectPrivateMethodRemoval() throws Exception {

        createFile(
                "src/main/java/TestService.java",
                """
                public class TestService {

                    public String getName() {
                        return buildName();
                    }

                    private String buildName() {
                        return "name";
                    }
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {

                            public String getName() {
                                return "name";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove private helper",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "method was removed"
                        )
        );
    }


    @Test
    void shouldRejectPublicMethodReturnTypeChange() throws Exception {

        createFile(
                "src/main/java/TestService.java",
                """
                public class TestService {

                    public String getName() {
                        return "name";
                    }
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {

                            public int getName() {
                                return 10;
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change return type",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "return type was changed"
                        )
        );
    }
    @Test
    void shouldRejectPublicMethodVisibilityChange() throws Exception {

        createFile(
                "src/main/java/TestService.java",
                """
                public class TestService {
    
                    public String getName() {
                        return "name";
                    }
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {
    
                            private String getName() {
                                return "name";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change public method visibility",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected(),
                "Public method visibility downgrade must be rejected."
        );
    }

    @Test
    void shouldAcceptJavaCommentRemoval() throws Exception {

        createFile(
                "src/main/java/TestService.java",
                """
                public class TestService {
    
                    // private String fakeMethod(String value) {
                    //     return value;
                    // }
    
                    public String getName() {
                        return "old";
                    }
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {
    
                            public String getName() {
                                return "new";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove obsolete comment",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isAccepted(),
                result.getMessage()
        );
    }

    @Test
    void shouldRejectMultiplePublicFieldRemoval() throws Exception {

        createFile(
                "src/main/java/TestModel.java",
                """
                public class TestModel {
    
                    public String name, email, phone;
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestModel.java",
                        """
                        public class TestModel {
    
                            public String name, email;
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove public field",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected(),
                "Removing one field from a multiple-field declaration must be rejected."
        );
    }

    @Test
    void shouldRejectPublicTypeVisibilityChange() throws Exception {

        createFile(
                "src/main/java/TestModel.java",
                """
                public class TestModel {
    
                    public String name;
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestModel.java",
                        """
                        private class TestModel {
    
                            public String name;
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change public type visibility",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected(),
                "Public Java type visibility downgrade must be rejected."
        );
    }

    @Test
    void shouldRejectSpringHttpMethodChange() throws Exception {

        createFile(
                "src/main/java/TestController.java",
                """
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;
    
                @RestController
                public class TestController {
    
                    @GetMapping("/users/{id}")
                    public String getUser() {
                        return "user";
                    }
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestController.java",
                        """
                        import org.springframework.web.bind.annotation.PostMapping;
                        import org.springframework.web.bind.annotation.RestController;
    
                        @RestController
                        public class TestController {
    
                            @PostMapping("/users/{id}")
                            public String getUser() {
                                return "user";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change endpoint HTTP method",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected(),
                "Changing an existing Spring endpoint HTTP method must be rejected."
        );
    }

    @Test
    void shouldAcceptJavaScriptCommentRemoval() throws Exception {

        createFile(
                "frontend/src/test.js",
                """
                // export function fakeFunction() {
                //     return "fake";
                // }
    
                export function getUser() {
                    return "user";
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/test.js",
                        """
                        export function getUser() {
                            return "updated";
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove obsolete comment",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isAccepted(),
                result.getMessage()
        );
    }

    @Test
    void shouldRejectJavaScriptReExportSourceChange() throws Exception {

        createFile(
                "frontend/src/index.js",
                """
                export { getUser } from "./userService";
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/index.js",
                        """
                        export { getUser } from "./adminService";
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change re-export source",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected(),
                "Changing JavaScript re-export source must be rejected."
        );
    }

    @Test
    void shouldRejectJavaScriptNamespaceReExportRemoval() throws Exception {

        createFile(
                "frontend/src/index.js",
                """
                export * as utils from "./utils";
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/index.js",
                        """
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove namespace re-export",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected(),
                "Removing namespace re-export must be rejected."
        );
    }

    @Test
    void shouldRejectPublicFieldTypeChange() throws Exception {

        createFile(
                "src/main/java/TestModel.java",
                """
                public class TestModel {

                    public String name;
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestModel.java",
                        """
                        public class TestModel {

                            public Long name;
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change field type",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "public Java field type was changed"
                        )
        );
    }

    @Test
    void shouldRejectPublicFieldVisibilityChange() throws Exception {

        createFile(
                "src/main/java/TestModel.java",
                """
                public class TestModel {
    
                    public String name;
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestModel.java",
                        """
                        public class TestModel {
    
                            private String name;
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change public field visibility",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected(),
                "Public field visibility downgrade must be rejected."
        );
    }

    @Test
    void shouldRejectSpringEndpointMappingChange() throws Exception {

        createFile(
                "src/main/java/TestController.java",
                """
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class TestController {

                    @GetMapping("/users/{id}")
                    public String getUser() {
                        return "user";
                    }
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestController.java",
                        """
                        import org.springframework.web.bind.annotation.GetMapping;
                        import org.springframework.web.bind.annotation.RestController;

                        @RestController
                        public class TestController {

                            @GetMapping("/customers/{id}")
                            public String getUser() {
                                return "user";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Change endpoint path",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "Spring endpoint mapping"
                        )
        );
    }


    @Test
    void shouldRejectJavaScriptExportRemoval() throws Exception {

        createFile(
                "frontend/src/test.js",
                """
                export function getUser() {
                    return "user";
                }

                export const API_URL = "/api";
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/test.js",
                        """
                        export function getUser() {
                            return "user";
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove exported constant",
                        List.of(edit)
                );

        BatchFixSafetyValidatorService.ValidationResult result =
                validator.validateProposal(
                        tempDir.toString(),
                        proposal
                );

        assertTrue(
                result.isRejected()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "exported API was removed"
                        )
        );
    }


    @Test
    void shouldRejectPathTraversal() throws Exception {

        createFile(
                "src/main/java/TestService.java",
                """
                public class TestService {
                }
                """
        );

        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "../outside.java",
                        """
                        public class Outside {
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Path traversal test",
                        List.of(edit)
                );

        assertThrows(
                SecurityException.class,
                () ->
                        validator.validateProposal(
                                tempDir.toString(),
                                proposal
                        )
        );
    }


    private Path createFile(
            String relativePath,
            String content
    ) throws Exception {

        Path file =
                tempDir.resolve(
                        relativePath
                );

        Files.createDirectories(
                file.getParent()
        );

        Files.writeString(
                file,
                content
        );

        return file;
    }
}