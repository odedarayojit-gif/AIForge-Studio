package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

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
}

