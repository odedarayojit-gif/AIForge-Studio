package com.aiforge.backend.controller;

import com.aiforge.backend.dto.DocumentPageResponse;
import com.aiforge.backend.dto.DocumentPreviewResponse;
import com.aiforge.backend.dto.DocumentResponse;
import com.aiforge.backend.dto.DocumentUploadResponse;

import com.aiforge.backend.entity.Document;

import com.aiforge.backend.repository.DocumentRepository;

import com.aiforge.backend.service.DocumentProcessingService;
import com.aiforge.backend.service.DocumentService;
import com.aiforge.backend.service.PdfExtractorService;
import com.aiforge.backend.service.StorageService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;

import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.web.multipart.MultipartFile;

import java.io.File;

import java.nio.file.Path;
import java.nio.file.Paths;

import java.time.LocalDateTime;

import java.util.List;
import java.nio.file.Files;


@RestController
@RequestMapping("/api/v1/documents")
public class DocumentController {


    private final StorageService storageService;

    private final DocumentRepository documentRepository;

    private final PdfExtractorService pdfExtractorService;

    private final DocumentProcessingService documentProcessingService;

    private final DocumentService documentService;


    public DocumentController(
            StorageService storageService,
            DocumentRepository documentRepository,
            PdfExtractorService pdfExtractorService,
            DocumentProcessingService documentProcessingService,
            DocumentService documentService
    ) {

        this.storageService = storageService;

        this.documentRepository =
                documentRepository;

        this.pdfExtractorService =
                pdfExtractorService;

        this.documentProcessingService =
                documentProcessingService;

        this.documentService =
                documentService;

    }


    // =========================================================
    // GET ALL USER DOCUMENTS
    // =========================================================

    @GetMapping
    public List<DocumentResponse> getMyDocuments() {

        return documentService.getMyDocuments();

    }


    // =========================================================
    // DOCUMENT PREVIEW
    // =========================================================

    @GetMapping("/{id}/preview")
    public DocumentPreviewResponse previewDocument(
            @PathVariable Long id
    ) {

        return documentService
                .getDocumentPreview(id);

    }


    // =========================================================
    // GET DOCUMENT
    @GetMapping("/{id}")
    public DocumentResponse getDocument(
            @PathVariable Long id,
            Authentication authentication
    ) {

        String email =
                authentication.getName();


        Document document =
                documentRepository
                        .findByIdAndUserEmail(
                                id,
                                email
                        )
                        .orElseThrow(
                                () ->
                                        new RuntimeException(
                                                "Document not found"
                                        )
                        );


        return new DocumentResponse(
                document.getId(),
                document.getFileName()
        );
    }

    // =========================================================
    // OPEN PDF FILE
    // =========================================================
    @GetMapping("/{id}/file")
    public ResponseEntity<Resource> viewDocument(
            @PathVariable Long id,
            Authentication authentication
    ) throws Exception {

        String email =
                authentication.getName();


        Document document =
                documentRepository
                        .findByIdAndUserEmail(
                                id,
                                email
                        )
                        .orElseThrow(
                                () ->
                                        new RuntimeException(
                                                "Document not found"
                                        )
                        );


        String storedFilePath =
                document.getFilePath();


        // =========================================
        // VALIDATE STORED FILE PATH
        // =========================================

        if (
                storedFilePath == null
                        || storedFilePath.isBlank()
        ) {

            throw new SecurityException(
                    "Invalid document file path."
            );
        }


        if (
                storedFilePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid document file path."
            );
        }


        // =========================================
        // LOCK ACCESS TO uploads DIRECTORY
        // =========================================

        Path uploadRoot =
                Paths.get("uploads")
                        .toAbsolutePath()
                        .normalize()
                        .toRealPath();


        Path requestedPath =
                Paths.get(storedFilePath)
                        .toAbsolutePath()
                        .normalize();


        /*
         * Lexical traversal protection.
         */
        if (!requestedPath.startsWith(uploadRoot)) {

            throw new SecurityException(
                    "Document access outside upload directory is blocked."
            );
        }


        if (!Files.exists(requestedPath)) {

            throw new RuntimeException(
                    "PDF file not found on server"
            );
        }


        if (!Files.isRegularFile(requestedPath)) {

            throw new SecurityException(
                    "Document target is not a regular file."
            );
        }


        // =========================================
        // SYMLINK ESCAPE PROTECTION
        // =========================================

        Path realPath =
                requestedPath.toRealPath();


        if (!realPath.startsWith(uploadRoot)) {

            throw new SecurityException(
                    "Document symlink outside upload directory is blocked."
            );
        }


        Resource resource =
                new UrlResource(
                        realPath.toUri()
                );


        if (!resource.exists()
                || !resource.isReadable()) {

            throw new RuntimeException(
                    "PDF file not found on server"
            );
        }


        return ResponseEntity
                .ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"document.pdf\""
                )
                .contentType(
                        MediaType.APPLICATION_PDF
                )
                .body(
                        resource
                );
    }

    // =========================================================
    // GET SINGLE PAGE
    // =========================================================

    @GetMapping("/{id}/pages/{pageNumber}")
    public DocumentPageResponse getDocumentPage(
            @PathVariable Long id,
            @PathVariable Integer pageNumber
    ) {

        return documentService
                .getDocumentPage(
                        id,
                        pageNumber
                );

    }

    // =========================================================
    // DELETE DOCUMENT
    // =========================================================

    @DeleteMapping("/{id}")
    public String deleteDocument(
            @PathVariable Long id
    ) {


        documentService
                .deleteDocument(id);


        return "Document deleted successfully";

    }


    // =========================================================
    // SMART DOCUMENT UPLOAD
    // SELECTABLE TEXT + EMBEDDED IMAGE OCR
    // =========================================================

    @Operation(
            summary = "Upload Document",
            description = "Upload PDF or document file"
    )

    @PostMapping(
            value = "/upload",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE
    )
    public DocumentUploadResponse uploadDocument(

            @Parameter(
                    description = "File to upload",
                    content = @Content(
                            mediaType =
                                    MediaType.MULTIPART_FORM_DATA_VALUE,
                            schema = @Schema(
                                    type = "string",
                                    format = "binary"
                            )
                    )
            )

            @RequestParam("file")
            MultipartFile file,

            Authentication authentication

    ) throws Exception {


        // =====================================================
        // 1. AUTHENTICATED USER
        // =====================================================

        String email =
                authentication.getName();


        // =====================================================
        // 2. SAVE ORIGINAL PDF FILE
        // =====================================================

        String filePath =
                storageService.saveFile(file);


        System.out.println(
                "================================="
        );

        System.out.println(
                "SMART DOCUMENT UPLOAD STARTED"
        );

        System.out.println(
                "FILE = "
                        + file.getOriginalFilename()
        );

        System.out.println(
                "================================="
        );


        // =====================================================
        // 3. SMART PDF EXTRACTION
        //
        //    SELECTABLE TEXT
        //           +
        //    EMBEDDED IMAGE OCR
        //
        // =====================================================

        StringBuilder extractedTextBuilder =
                new StringBuilder();


        try (
                PDDocument pdf =
                        Loader.loadPDF(
                                new File(filePath)
                        )
        ) {


            int totalPages =
                    pdf.getNumberOfPages();


            System.out.println(
                    "TOTAL PDF PAGES = "
                            + totalPages
            );


            for (
                    int page = 1;
                    page <= totalPages;
                    page++
            ) {


                String pageText =
                        pdfExtractorService
                                .extractSmartPage(
                                        filePath,
                                        page
                                );


                System.out.println(
                        "SMART PAGE EXTRACTED = "
                                + page
                );


                extractedTextBuilder
                        .append("\n\n")
                        .append(
                                "===== PDF PAGE "
                                        + page
                                        + " ====="
                        )
                        .append("\n\n")
                        .append(pageText)
                        .append("\n");

            }

        }


        // =====================================================
        // 4. FINAL EXTRACTED TEXT
        // =====================================================

        String extractedText =
                extractedTextBuilder
                        .toString();


        System.out.println(
                "================================="
        );

        System.out.println(
                "SMART EXTRACTION COMPLETE"
        );

        System.out.println(
                "TOTAL EXTRACTED CHARACTERS = "
                        + extractedText.length()
        );

        System.out.println(
                "================================="
        );


        // =====================================================
        // 5. CREATE DOCUMENT ENTITY
        // =====================================================

        Document document =
                new Document();


        document.setFileName(
                file.getOriginalFilename()
        );


        document.setFilePath(
                filePath
        );


        document.setFileType(
                file.getContentType()
        );


        document.setFileSize(
                file.getSize()
        );


        document.setUserEmail(
                email
        );


        document.setUploadedAt(
                LocalDateTime.now()
        );


        document.setContent(
                extractedText
        );


        // =====================================================
        // 6. SAVE DOCUMENT
        // =====================================================

        Document savedDocument =
                documentRepository
                        .save(document);


        System.out.println(
                "DOCUMENT SAVED WITH ID = "
                        + savedDocument.getId()
        );


        // =====================================================
        // 7. CREATE CHUNKS + EMBEDDINGS
        // =====================================================

        documentProcessingService
                .processDocument(
                        savedDocument
                );


        System.out.println(
                "DOCUMENT PROCESSING COMPLETE"
        );


        // =====================================================
        // 8. RETURN RESPONSE
        // =====================================================
        return new DocumentUploadResponse(
                savedDocument.getId(),
                savedDocument.getFileName(),
                savedDocument.getFileType(),
                savedDocument.getFileSize(),
                savedDocument.getUploadedAt()
        );

    }

}