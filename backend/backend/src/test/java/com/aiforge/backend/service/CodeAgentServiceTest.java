package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CodeAgentServiceTest {

    private String invokeMethodCallRenameGuard(
            String originalContent,
            String correctedContent,
            String filePath,
            String userRequest
    ) throws Exception {

        CodeAgentService service =
                mock(
                        CodeAgentService.class,
                        CALLS_REAL_METHODS
                );

        Method method =
                CodeAgentService.class.getDeclaredMethod(
                        "validateUnrequestedJavaMethodCallRenames",
                        String.class,
                        String.class,
                        String.class,
                        String.class
                );

        method.setAccessible(true);

        return (String) method.invoke(
                service,
                originalContent,
                correctedContent,
                filePath,
                userRequest
        );
    }

    private String invokeApiContractGuard(
            String originalContent,
            String correctedContent,
            String filePath,
            String userRequest
    ) throws Exception {

        CodeAgentService service =
                mock(
                        CodeAgentService.class,
                        CALLS_REAL_METHODS
                );

        Method method =
                CodeAgentService.class.getDeclaredMethod(
                        "validateUnrequestedSpringApiContractChanges",
                        String.class,
                        String.class,
                        String.class,
                        String.class
                );

        method.setAccessible(true);

        return (String) method.invoke(
                service,
                originalContent,
                correctedContent,
                filePath,
                userRequest
        );
    }

    @Test
    void blocksUnrequestedJavaMethodCallRename() throws Exception {

        String originalContent = """
                public Product getProductInfo(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String correctedContent = """
                public Product getProductInfo(Long id) {
                    return productService.getProductByIdd(id);
                }
                """;

        String result =
                invokeMethodCallRenameGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the addProduct request body parameter from newProduct to productToSave"
                );

        assertNotNull(result);
    }

    @Test
    void allowsRequestedParameterRename() throws Exception {

        String originalContent = """
                public Product addProduct(Product newProduct) {
                    return productService.saveProduct(newProduct);
                }
                """;

        String correctedContent = """
                public Product addProduct(Product productToSave) {
                    return productService.saveProduct(productToSave);
                }
                """;

        String result =
                invokeMethodCallRenameGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the addProduct request body parameter from newProduct to productToSave"
                );

        assertNull(result);
    }

    @Test
    void allowsExplicitRequestedMethodCallRename() throws Exception {

        String originalContent = """
                public Product getProductInfo(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String correctedContent = """
                public Product getProductInfo(Long id) {
                    return productService.getProductDetails(id);
                }
                """;

        String result =
                invokeMethodCallRenameGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the method call getProductById to getProductDetails"
                );

        assertNull(result);
    }

    @Test
    void blocksMethodCallRenameWithThisReference() throws Exception {

        String originalContent = """
                public Product loadProduct(Long id) {
                    return this.productService.getProductById(id);
                }
                """;

        String correctedContent = """
                public Product loadProduct(Long id) {
                    return this.productService.getProductByIdd(id);
                }
                """;

        String result =
                invokeMethodCallRenameGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename request body parameter newProduct to productToSave"
                );

        assertNotNull(result);
    }

    @Test
    void blocksHttpMethodChange() throws Exception {

        String originalContent = """
                @GetMapping("/products/{id}")
                public Product getProduct(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String correctedContent = """
                @PostMapping("/products/{id}")
                public Product getProduct(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String result =
                invokeApiContractGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the request body parameter from newProduct to productToSave"
                );

        assertNotNull(
                result,
                "HTTP method changes must be blocked"
        );
    }

    @Test
    void blocksEndpointPathChange() throws Exception {

        String originalContent = """
                @GetMapping("/products/{id}")
                public Product getProduct(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String correctedContent = """
                @GetMapping("/catalog/products/{id}")
                public Product getProduct(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String result =
                invokeApiContractGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the request body parameter from newProduct to productToSave"
                );

        assertNotNull(
                result,
                "Endpoint path changes must be blocked"
        );
    }

    @Test
    void blocksRequestMappingChange() throws Exception {

        String originalContent = """
                @RestController
                @RequestMapping("/products")
                public class ProductController {

                    @GetMapping("/{id}")
                    public Product getProduct(Long id) {
                        return productService.getProductById(id);
                    }
                }
                """;

        String correctedContent = """
                @RestController
                @RequestMapping("/product")
                public class ProductController {

                    @GetMapping("/{id}")
                    public Product getProduct(Long id) {
                        return productService.getProductById(id);
                    }
                }
                """;

        String result =
                invokeApiContractGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the request body parameter from newProduct to productToSave"
                );

        assertNotNull(
                result,
                "Class-level request mapping changes must be blocked"
        );
    }

    @Test
    void blocksRequestBodyContractChange() throws Exception {

        String originalContent = """
                @PostMapping("/products")
                public Product addProduct(
                        @RequestBody Product product
                ) {
                    return productService.saveProduct(product);
                }
                """;

        String correctedContent = """
                @PostMapping("/products")
                public Product addProduct(
                        @RequestParam Product product
                ) {
                    return productService.saveProduct(product);
                }
                """;

        String result =
                invokeApiContractGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the local parameter product to productToSave"
                );

        assertNotNull(
                result,
                "Request body binding changes must be blocked"
        );
    }

    @Test
    void allowsParameterRenameWithSameApiContract() throws Exception {

        String originalContent = """
                @PostMapping("/products")
                public Product addProduct(
                        @RequestBody Product newProduct
                ) {
                    return productService.saveProduct(newProduct);
                }
                """;

        String correctedContent = """
                @PostMapping("/products")
                public Product addProduct(
                        @RequestBody Product productToSave
                ) {
                    return productService.saveProduct(productToSave);
                }
                """;

        String result =
                invokeApiContractGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "rename the request body parameter from newProduct to productToSave"
                );

        assertNull(
                result,
                "A parameter-only rename must not be blocked"
        );
    }

    @Test
    void allowsExplicitEndpointChangeRequest() throws Exception {

        String originalContent = """
                @GetMapping("/products/{id}")
                public Product getProduct(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String correctedContent = """
                @PostMapping("/catalog/products/{id}")
                public Product getProduct(Long id) {
                    return productService.getProductById(id);
                }
                """;

        String result =
                invokeApiContractGuard(
                        originalContent,
                        correctedContent,
                        "ProductController.java",
                        "change the GET /products/{id} endpoint to POST /catalog/products/{id}"
                );

        assertNull(
                result,
                "Explicit endpoint changes must be allowed"
        );
    }

    private String invokeFileScopeGuard(
            String primaryFile,
            List<String> proposedFilePaths,
            List<String> editableFiles,
            String userRequest
    ) throws Exception {
        CodeAgentService service =
                mock(CodeAgentService.class, CALLS_REAL_METHODS);

        Method method =
                CodeAgentService.class.getDeclaredMethod(
                        "validateRequestedFileScope",
                        String.class,
                        List.class,
                        List.class,
                        String.class
                );

        method.setAccessible(true);

        return (String) method.invoke(
                service,
                primaryFile,
                proposedFilePaths,
                editableFiles,
                userRequest
        );
    }
    @Test
    void blocksUnrequestedSecondaryFile() throws Exception {
        String result =
                invokeFileScopeGuard(
                        "src/main/java/com/example/ProductController.java",
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java"
                        ),
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java"
                        ),
                        "Rename the addProduct request body parameter from newProduct to productToSave"
                );

        assertNotNull(result);
    }

    @Test
    void allowsPrimaryFileForSingleFileRequest() throws Exception {
        String result =
                invokeFileScopeGuard(
                        "src/main/java/com/example/ProductController.java",
                        List.of(
                                "src/main/java/com/example/ProductController.java"
                        ),
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java"
                        ),
                        "Rename the addProduct request body parameter from newProduct to productToSave"
                );

        assertNull(result);
    }

    @Test
    void allowsExplicitTwoFileRequest() throws Exception {
        String result =
                invokeFileScopeGuard(
                        "src/main/java/com/example/ProductController.java",
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java"
                        ),
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java",
                                "src/main/java/com/example/StudentController.java"
                        ),
                        "Update ProductController and ProductService for the requested change"
                );

        assertNull(result);
    }

    @Test
    void allowsControllerAndServiceOfSameResourceFamily() throws Exception {
        String result =
                invokeFileScopeGuard(
                        "src/main/java/com/example/ProductController.java",
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java"
                        ),
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java",
                                "src/main/java/com/example/StudentService.java"
                        ),
                        "Update the ProductController and service layer for this change"
                );

        assertNull(result);
    }

    @Test
    void blocksDifferentResourceFamilyDuringMultiFileRequest() throws Exception {
        String result =
                invokeFileScopeGuard(
                        "src/main/java/com/example/ProductController.java",
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/StudentService.java"
                        ),
                        List.of(
                                "src/main/java/com/example/ProductController.java",
                                "src/main/java/com/example/ProductService.java",
                                "src/main/java/com/example/StudentService.java"
                        ),
                        "Update ProductController and service layer for this change"
                );

        assertNotNull(result);
    }

    @Test
    void testApplyEditWithUserDelegatesToGuardedUpdateFile() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = spy(new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        ));

        CodeAgentService.CodeEditPlan plan = new CodeAgentService.CodeEditPlan(
                "src/App.java",
                "class App { int a = 1; }",
                "class App { int a = 2; }"
        );
        doReturn(plan).when(service).prepareEdit(anyString(), anyString(), anyString());

        when(buildService.buildProject(anyString()))
                .thenReturn(new ProjectBuildService.BuildResult(true, "BUILD SUCCESS"));

        String expectedHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        when(editService.updateFile(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "backup123.bak", expectedHash));

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                1L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        CodeAgentService.CodeEditResult result = service.applyEdit(
                user,
                99L,
                "project/path",
                "src/App.java",
                "change a to 2"
        );

        assertNotNull(result);
        assertEquals("src/App.java", result.getFilePath());
        assertEquals("backup123.bak", result.getBackupId());
        assertTrue(result.isSuccess(), "Successful contextual guarded edit must set success == true");
        assertEquals(expectedHash, result.getAppliedContentHash(),
                "Successful contextual guarded edit must expose the exact applied content hash");

        // Verify guarded updateFile was called
        verify(editService, times(1)).updateFile(
                eq(user), eq(99L), eq("project/path"), eq("src/App.java"), eq("class App { int a = 2; }")
        );
        // Verify legacy unguarded updateFile was NOT called
        verify(editService, never()).updateFile(anyString(), anyString(), anyString());
    }

    @Test
    void testApplyEditWithoutUserDelegatesToLegacyUpdateFile() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = spy(new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        ));

        CodeAgentService.CodeEditPlan plan = new CodeAgentService.CodeEditPlan(
                "src/App.java",
                "class App { int a = 1; }",
                "class App { int a = 2; }"
        );
        doReturn(plan).when(service).prepareEdit(anyString(), anyString(), anyString());

        when(buildService.buildProject(anyString()))
                .thenReturn(new ProjectBuildService.BuildResult(true, "BUILD SUCCESS"));

        when(editService.updateFile(anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "legacy_backup.bak"));

        CodeAgentService.CodeEditResult result = service.applyEdit(
                "project/path",
                "src/App.java",
                "change a to 2"
        );

        assertNotNull(result);
        org.junit.jupiter.api.Assertions.assertEquals("legacy_backup.bak", result.getBackupId());
        assertNull(result.getAppliedContentHash(), "Legacy edit without guarded context must not fabricate a hash");

        // Verify legacy updateFile was called
        verify(editService, times(1)).updateFile(
                eq("project/path"), eq("src/App.java"), eq("class App { int a = 2; }")
        );
        // Verify guarded updateFile was NEVER called
        verify(editService, never()).updateFile(
                any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString()
        );
    }

    @Test
    void testCodeAgentControllerApplyEditPassesAuthenticatedUserAndProjectId() {
        CodeAgentService codeAgentService = mock(CodeAgentService.class);
        ProjectService projectService = mock(ProjectService.class);
        com.aiforge.backend.repository.UserRepository userRepository = mock(com.aiforge.backend.repository.UserRepository.class);

        com.aiforge.backend.controller.CodeAgentController controller =
                new com.aiforge.backend.controller.CodeAgentController(
                        codeAgentService,
                        projectService,
                        mock(ProjectDiagnosticService.class),
                        mock(MultiErrorFixService.class),
                        mock(ImportDependencyService.class),
                        mock(DependencyGraphService.class),
                        mock(BatchFixPlannerService.class),
                        mock(BatchFixContextService.class),
                        mock(BatchFixExecutorService.class),
                        mock(BatchFixApplyService.class),
                        mock(CodeAgentProgressService.class),
                        mock(CodeAgentSessionService.class),
                        mock(ChatService.class),
                        mock(UniversalAgentService.class),
                        mock(DesktopCommandService.class),
                        userRepository
                );

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                42L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        org.springframework.security.core.Authentication auth = mock(org.springframework.security.core.Authentication.class);
        when(auth.isAuthenticated()).thenReturn(true);
        when(auth.getName()).thenReturn("alice@example.com");
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);

        String appliedHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        when(userRepository.findByEmail("alice@example.com")).thenReturn(java.util.Optional.of(user));
        when(projectService.resolveProjectPath(123L)).thenReturn("/path/to/project");
        when(codeAgentService.applyEdit(eq(user), eq(123L), eq("/path/to/project"), eq("src/App.java"), eq("fix bug")))
                .thenReturn(new CodeAgentService.CodeEditResult("src/App.java", "success", "backup123.bak", appliedHash));

        try {
            com.aiforge.backend.controller.CodeAgentController.CodeEditRequest req =
                    new com.aiforge.backend.controller.CodeAgentController.CodeEditRequest();
            req.setProjectId(123L);
            req.setRelativeFilePath("src/App.java");
            req.setRequest("fix bug");

            CodeAgentService.CodeEditResult result = controller.applyEdit(req);

            assertNotNull(result);
            org.junit.jupiter.api.Assertions.assertEquals("backup123.bak", result.getBackupId());
            org.junit.jupiter.api.Assertions.assertEquals(appliedHash, result.getAppliedContentHash(),
                    "Controller response must preserve and expose appliedContentHash");

            verify(codeAgentService, times(1)).applyEdit(
                    eq(user), eq(123L), eq("/path/to/project"), eq("src/App.java"), eq("fix bug")
            );
            verify(codeAgentService, never()).applyEdit(anyString(), anyString(), anyString());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void testCodeAgentControllerApplyEditRejectsUnauthenticated() {
        CodeAgentService codeAgentService = mock(CodeAgentService.class);
        com.aiforge.backend.repository.UserRepository userRepository = mock(com.aiforge.backend.repository.UserRepository.class);

        com.aiforge.backend.controller.CodeAgentController controller =
                new com.aiforge.backend.controller.CodeAgentController(
                        codeAgentService,
                        mock(ProjectService.class),
                        mock(ProjectDiagnosticService.class),
                        mock(MultiErrorFixService.class),
                        mock(ImportDependencyService.class),
                        mock(DependencyGraphService.class),
                        mock(BatchFixPlannerService.class),
                        mock(BatchFixContextService.class),
                        mock(BatchFixExecutorService.class),
                        mock(BatchFixApplyService.class),
                        mock(CodeAgentProgressService.class),
                        mock(CodeAgentSessionService.class),
                        mock(ChatService.class),
                        mock(UniversalAgentService.class),
                        mock(DesktopCommandService.class),
                        userRepository
                );

        org.springframework.security.core.context.SecurityContextHolder.clearContext();

        com.aiforge.backend.controller.CodeAgentController.CodeEditRequest req =
                new com.aiforge.backend.controller.CodeAgentController.CodeEditRequest();
        req.setProjectId(123L);
        req.setRelativeFilePath("src/App.java");
        req.setRequest("fix bug");

        org.springframework.web.server.ResponseStatusException ex =
                org.junit.jupiter.api.Assertions.assertThrows(
                        org.springframework.web.server.ResponseStatusException.class,
                        () -> controller.applyEdit(req)
                );

        org.junit.jupiter.api.Assertions.assertEquals(
                org.springframework.http.HttpStatus.UNAUTHORIZED, ex.getStatusCode()
        );
        verifyNoInteractions(codeAgentService);
    }

    // =========================================================
    // GUARDED ROLLBACK TESTS (STAGE 5B.2B)
    // =========================================================

    @Test
    void testApplyEditBuildFailureInvokesGuardedRestoreBackup() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = spy(new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        ));

        CodeAgentService.CodeEditPlan plan = new CodeAgentService.CodeEditPlan(
                "src/App.java",
                "class App { int a = 1; }",
                "class App { int a = 2; }"
        );
        doReturn(plan).when(service).prepareEdit(anyString(), anyString(), anyString());

        when(editService.updateFile(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "backup123.bak", "hash_abc_123"));

        when(buildService.buildProject(anyString()))
                .thenReturn(new ProjectBuildService.BuildResult(false, "Compilation error on line 5"));

        when(editService.restoreBackup(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "recovery_backup.bak"));

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                1L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        CodeAgentService.CodeEditResult result = service.applyEdit(
                user,
                99L,
                "project/path",
                "src/App.java",
                "change a to 2"
        );

        assertNotNull(result);
        assertEquals("src/App.java", result.getFilePath());
        assertEquals("backup123.bak", result.getBackupId());
        assertTrue(result.getMessage().contains("Edit failed project build, so the original file was automatically restored."));
        assertTrue(result.getMessage().contains("Compilation error on line 5"));

        // Verify guarded restoreBackup was invoked with user, projectId, and expectedCurrentHash
        verify(editService, times(1)).restoreBackup(
                eq(user), eq(99L), eq("project/path"), eq("src/App.java"), eq("backup123.bak"), eq("hash_abc_123")
        );
        // Verify legacy restoreBackup was NOT invoked
        verify(editService, never()).restoreBackup(anyString(), anyString(), anyString());
    }

    @Test
    void testApplyEditBuildFailureRollbackFailureSurfacedInResult() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = spy(new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        ));

        CodeAgentService.CodeEditPlan plan = new CodeAgentService.CodeEditPlan(
                "src/App.java",
                "class App { int a = 1; }",
                "class App { int a = 2; }"
        );
        doReturn(plan).when(service).prepareEdit(anyString(), anyString(), anyString());

        when(editService.updateFile(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "backup123.bak", "hash_conflict_test"));

        when(buildService.buildProject(anyString()))
                .thenReturn(new ProjectBuildService.BuildResult(false, "Compilation error on line 10"));

        when(editService.restoreBackup(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT, "File is currently leased by autonomous task"
                ));

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                1L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        CodeAgentService.CodeEditResult result = service.applyEdit(
                user,
                99L,
                "project/path",
                "src/App.java",
                "change a to 2"
        );

        assertNotNull(result);
        assertEquals("src/App.java", result.getFilePath());
        assertEquals("backup123.bak", result.getBackupId());

        // Must surface both the build error and the rollback failure; must NOT claim restored
        assertTrue(result.getMessage().contains("automated rollback FAILED"));
        assertTrue(result.getMessage().contains("409 CONFLICT"));
        assertTrue(result.getMessage().contains("File is currently leased by autonomous task"));
        assertTrue(result.getMessage().contains("Compilation error on line 10"));
        org.junit.jupiter.api.Assertions.assertFalse(result.getMessage().contains("so the original file was automatically restored"));
    }

    @Test
    void testApplyEditFrontendSyntaxFailureInvokesGuardedRestoreBackup() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = spy(new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        ));

        CodeAgentService.CodeEditPlan plan = new CodeAgentService.CodeEditPlan(
                "frontend/src/App.jsx",
                "export default function App() { return 1; }",
                "export default function App() { return 2; }"
        );
        doReturn(plan).when(service).prepareEdit(anyString(), anyString(), anyString());

        when(editService.updateFile(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("frontend/src/App.jsx", "backup_jsx.bak", "hash_jsx_999"));

        when(validationService.validateFrontendFile(anyString(), anyString()))
                .thenReturn(new CodeValidationService.ValidationResult(false, "SyntaxError: Unexpected token"));

        when(editService.restoreBackup(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("frontend/src/App.jsx", "recovery_jsx.bak"));

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                1L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        CodeAgentService.CodeEditResult result = service.applyEdit(
                user,
                99L,
                "project/path",
                "frontend/src/App.jsx",
                "update jsx"
        );

        assertNotNull(result);
        assertEquals("frontend/src/App.jsx", result.getFilePath());
        assertEquals("backup_jsx.bak", result.getBackupId());
        assertTrue(result.getMessage().contains("Edited file failed syntax validation, so the original file was automatically restored."));
        assertTrue(result.getMessage().contains("SyntaxError: Unexpected token"));

        verify(editService, times(1)).restoreBackup(
                eq(user), eq(99L), eq("project/path"), eq("frontend/src/App.jsx"), eq("backup_jsx.bak"), eq("hash_jsx_999")
        );
        verify(editService, never()).restoreBackup(anyString(), anyString(), anyString());
    }

    @Test
    void testApplyEditLegacyWithoutUserInvokesLegacyRestoreBackup() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = spy(new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        ));

        CodeAgentService.CodeEditPlan plan = new CodeAgentService.CodeEditPlan(
                "src/App.java",
                "class App { int a = 1; }",
                "class App { int a = 2; }"
        );
        doReturn(plan).when(service).prepareEdit(anyString(), anyString(), anyString());

        when(editService.updateFile(anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "legacy_backup.bak"));

        when(buildService.buildProject(anyString()))
                .thenReturn(new ProjectBuildService.BuildResult(false, "Compilation error"));

        CodeAgentService.CodeEditResult result = service.applyEdit(
                "project/path",
                "src/App.java",
                "change a to 2"
        );

        assertNotNull(result);
        assertEquals("legacy_backup.bak", result.getBackupId());
        assertTrue(result.getMessage().contains("Edit failed project build, so the original file was automatically restored."));

        // Verify legacy restoreBackup was called
        verify(editService, times(1)).restoreBackup(
                eq("project/path"), eq("src/App.java"), eq("legacy_backup.bak")
        );
        // Verify guarded restoreBackup was never called
        verify(editService, never()).restoreBackup(
                any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString(), anyString()
        );
    }

    @Test
    void testFailedAutomaticRollbackDoesNotExposeMisleadingHash() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = spy(new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        ));

        CodeAgentService.CodeEditPlan plan = new CodeAgentService.CodeEditPlan(
                "src/App.java",
                "class App { int a = 1; }",
                "class App { int a = 2; }"
        );
        doReturn(plan).when(service).prepareEdit(anyString(), anyString(), anyString());

        String initialAppliedHash = "1111222233334444555566667777888899990000aaaabbbbccccddddeeeeffff";
        when(editService.updateFile(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "backup123.bak", initialAppliedHash));

        when(buildService.buildProject(anyString()))
                .thenReturn(new ProjectBuildService.BuildResult(false, "Compilation error on line 5"));

        when(editService.restoreBackup(any(com.aiforge.backend.entity.User.class), anyLong(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "recovery_backup.bak"));

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                1L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        CodeAgentService.CodeEditResult result = service.applyEdit(
                user,
                99L,
                "project/path",
                "src/App.java",
                "change a to 2"
        );

        assertNotNull(result);
        assertEquals("src/App.java", result.getFilePath());
        assertEquals("backup123.bak", result.getBackupId());
        assertNull(result.getAppliedContentHash(),
                "Failed edit with automatic rollback must NOT expose a misleading applied content hash");
    }

    @Test
    void testCodeEditResultJacksonSerialization() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        String hash = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        CodeAgentService.CodeEditResult resultWithHash = new CodeAgentService.CodeEditResult(
                "src/Main.java",
                "Edit applied successfully",
                "20261122-backup.bak",
                true,
                java.util.List.of("src/Main.java"),
                hash
        );

        String jsonWithHash = mapper.writeValueAsString(resultWithHash);
        assertTrue(jsonWithHash.contains("\"appliedContentHash\":\"" + hash + "\""),
                "Serialized JSON must include appliedContentHash: " + jsonWithHash);
        assertTrue(jsonWithHash.contains("\"filePath\":\"src/Main.java\""));
        assertTrue(jsonWithHash.contains("\"backupId\":\"20261122-backup.bak\""));
        assertTrue(jsonWithHash.contains("\"message\":\"Edit applied successfully\""));
        assertTrue(jsonWithHash.contains("\"success\":true"));
        assertTrue(jsonWithHash.contains("\"changedFiles\":[\"src/Main.java\"]"));

        CodeAgentService.CodeEditResult resultWithoutHash = new CodeAgentService.CodeEditResult(
                "src/Main.java",
                "Legacy edit",
                "legacy.bak"
        );
        String jsonWithoutHash = mapper.writeValueAsString(resultWithoutHash);
        assertTrue(jsonWithoutHash.contains("\"appliedContentHash\":null"),
                "Serialized JSON must serialize null appliedContentHash: " + jsonWithoutHash);
        assertTrue(jsonWithoutHash.contains("\"filePath\":\"src/Main.java\""));
        assertTrue(jsonWithoutHash.contains("\"backupId\":\"legacy.bak\""));
        assertTrue(jsonWithoutHash.contains("\"message\":\"Legacy edit\""));
        assertTrue(jsonWithoutHash.contains("\"success\":false"));
        assertTrue(jsonWithoutHash.contains("\"changedFiles\":[]"));
    }

    // =========================================================
    // MANUAL ROLLBACK ENDPOINT TESTS (STAGE 5B.3A)
    // =========================================================

    @Test
    void testRollbackUnauthenticatedRejectsWith401() {
        com.aiforge.backend.controller.CodeAgentController controller =
                new com.aiforge.backend.controller.CodeAgentController(
                        mock(CodeAgentService.class),
                        mock(ProjectService.class),
                        mock(ProjectDiagnosticService.class),
                        mock(MultiErrorFixService.class),
                        mock(ImportDependencyService.class),
                        mock(DependencyGraphService.class),
                        mock(BatchFixPlannerService.class),
                        mock(BatchFixContextService.class),
                        mock(BatchFixExecutorService.class),
                        mock(BatchFixApplyService.class),
                        mock(CodeAgentProgressService.class),
                        mock(CodeAgentSessionService.class),
                        mock(ChatService.class),
                        mock(UniversalAgentService.class),
                        mock(DesktopCommandService.class),
                        mock(com.aiforge.backend.repository.UserRepository.class)
                );

        org.springframework.security.core.context.SecurityContextHolder.clearContext();

        com.aiforge.backend.controller.CodeAgentController.RollbackRequest req =
                new com.aiforge.backend.controller.CodeAgentController.RollbackRequest(
                        10L, "src/App.java", "backup.bak", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                );

        org.springframework.web.server.ResponseStatusException ex =
                assertThrows(org.springframework.web.server.ResponseStatusException.class, () ->
                        controller.rollback(req)
                );
        assertEquals(org.springframework.http.HttpStatus.UNAUTHORIZED, ex.getStatusCode());
    }

    @Test
    void testRollbackMissingOrMalformedExpectedHashRejectsWith400() {
        com.aiforge.backend.controller.CodeAgentController controller =
                new com.aiforge.backend.controller.CodeAgentController(
                        mock(CodeAgentService.class),
                        mock(ProjectService.class),
                        mock(ProjectDiagnosticService.class),
                        mock(MultiErrorFixService.class),
                        mock(ImportDependencyService.class),
                        mock(DependencyGraphService.class),
                        mock(BatchFixPlannerService.class),
                        mock(BatchFixContextService.class),
                        mock(BatchFixExecutorService.class),
                        mock(BatchFixApplyService.class),
                        mock(CodeAgentProgressService.class),
                        mock(CodeAgentSessionService.class),
                        mock(ChatService.class),
                        mock(UniversalAgentService.class),
                        mock(DesktopCommandService.class),
                        mock(com.aiforge.backend.repository.UserRepository.class)
                );

        // Missing hash
        com.aiforge.backend.controller.CodeAgentController.RollbackRequest reqMissing =
                new com.aiforge.backend.controller.CodeAgentController.RollbackRequest(
                        10L, "src/App.java", "backup.bak", null
                );
        org.springframework.web.server.ResponseStatusException ex1 =
                assertThrows(org.springframework.web.server.ResponseStatusException.class, () ->
                        controller.rollback(reqMissing)
                );
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, ex1.getStatusCode());
        assertTrue(ex1.getReason().contains("expectedCurrentHash is required"));

        // Malformed hash (uppercase)
        com.aiforge.backend.controller.CodeAgentController.RollbackRequest reqUpper =
                new com.aiforge.backend.controller.CodeAgentController.RollbackRequest(
                        10L, "src/App.java", "backup.bak", "0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef"
                );
        org.springframework.web.server.ResponseStatusException ex2 =
                assertThrows(org.springframework.web.server.ResponseStatusException.class, () ->
                        controller.rollback(reqUpper)
                );
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, ex2.getStatusCode());
        assertTrue(ex2.getReason().contains("Invalid expectedCurrentHash format"));

        // Malformed hash (short)
        com.aiforge.backend.controller.CodeAgentController.RollbackRequest reqShort =
                new com.aiforge.backend.controller.CodeAgentController.RollbackRequest(
                        10L, "src/App.java", "backup.bak", "abcd"
                );
        org.springframework.web.server.ResponseStatusException ex3 =
                assertThrows(org.springframework.web.server.ResponseStatusException.class, () ->
                        controller.rollback(reqShort)
                );
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, ex3.getStatusCode());
    }

    @Test
    void testRollbackAuthenticatedSuccessInvokesContextualRollbackEdit() {
        CodeAgentService codeAgentService = mock(CodeAgentService.class);
        ProjectService projectService = mock(ProjectService.class);
        com.aiforge.backend.repository.UserRepository userRepository = mock(com.aiforge.backend.repository.UserRepository.class);

        com.aiforge.backend.controller.CodeAgentController controller =
                new com.aiforge.backend.controller.CodeAgentController(
                        codeAgentService,
                        projectService,
                        mock(ProjectDiagnosticService.class),
                        mock(MultiErrorFixService.class),
                        mock(ImportDependencyService.class),
                        mock(DependencyGraphService.class),
                        mock(BatchFixPlannerService.class),
                        mock(BatchFixContextService.class),
                        mock(BatchFixExecutorService.class),
                        mock(BatchFixApplyService.class),
                        mock(CodeAgentProgressService.class),
                        mock(CodeAgentSessionService.class),
                        mock(ChatService.class),
                        mock(UniversalAgentService.class),
                        mock(DesktopCommandService.class),
                        userRepository
                );

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                42L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        org.springframework.security.core.Authentication auth = mock(org.springframework.security.core.Authentication.class);
        when(auth.isAuthenticated()).thenReturn(true);
        when(auth.getName()).thenReturn("alice@example.com");
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);

        String validHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        when(userRepository.findByEmail("alice@example.com")).thenReturn(java.util.Optional.of(user));
        when(projectService.resolveProjectPath(123L)).thenReturn("/path/to/project");
        when(codeAgentService.rollbackEdit(eq(user), eq(123L), eq("/path/to/project"), eq("src/App.java"), eq("backup.bak"), eq(validHash)))
                .thenReturn("Rollback successful");

        try {
            com.aiforge.backend.controller.CodeAgentController.RollbackRequest req =
                    new com.aiforge.backend.controller.CodeAgentController.RollbackRequest(
                            123L, "src/App.java", "backup.bak", validHash
                    );

            String result = controller.rollback(req);

            assertEquals("Rollback successful", result);

            // Verify guarded contextual rollback was invoked
            verify(codeAgentService, times(1)).rollbackEdit(
                    eq(user), eq(123L), eq("/path/to/project"), eq("src/App.java"), eq("backup.bak"), eq(validHash)
            );
            // Verify legacy unguarded rollback was NEVER invoked
            verify(codeAgentService, never()).rollbackEdit(anyString(), anyString(), anyString());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void testCodeAgentServiceRollbackEditDelegatesToGuardedRestoreBackup() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileEditService editService = mock(ProjectFileEditService.class);
        com.aiforge.backend.ai.provider.AIProviderManager aiManager = mock(com.aiforge.backend.ai.provider.AIProviderManager.class);
        CodeValidationService validationService = mock(CodeValidationService.class);
        ProjectBuildService buildService = mock(ProjectBuildService.class);

        CodeAgentService service = new CodeAgentService(
                fileService, editService, aiManager, validationService, buildService
        );

        com.aiforge.backend.entity.User user = new com.aiforge.backend.entity.User(
                1L, "Alice", "alice@example.com", "pass", com.aiforge.backend.entity.Role.USER
        );

        String hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        when(editService.restoreBackup(eq(user), eq(99L), eq("project/path"), eq("src/App.java"), eq("backup.bak"), eq(hash)))
                .thenReturn(new ProjectFileEditService.EditResult("src/App.java", "recovery.bak", "hash2"));

        String result = service.rollbackEdit(user, 99L, "project/path", "src/App.java", "backup.bak", hash);

        assertEquals("Rollback successful", result);

        verify(editService, times(1)).restoreBackup(
                eq(user), eq(99L), eq("project/path"), eq("src/App.java"), eq("backup.bak"), eq(hash)
        );
        verify(editService, never()).restoreBackup(anyString(), anyString(), anyString());
    }
}

