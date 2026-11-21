package com.aiforge.backend.service;

import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.Document;
import com.aiforge.backend.entity.DocumentChunk;
import com.aiforge.backend.exception.ResourceNotFoundException;
import com.aiforge.backend.repository.DocumentChunkRepository;
import com.aiforge.backend.repository.DocumentRepository;



import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import java.util.Map;
import java.util.LinkedHashMap;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class DocumentService {


    private final DocumentRepository documentRepository;
    private final GeminiService geminiService;
    private final EmbeddingService embeddingService;
    private final RagService ragService;
    private final DocumentChunkRepository documentChunkRepository;
    private final PdfExtractorService pdfExtractorService;
    private final StorageService storageService;

    public DocumentService(
            DocumentRepository documentRepository,
            GeminiService geminiService,
            EmbeddingService embeddingService,
            DocumentChunkRepository chunkRepository,
            RagService ragService,
            DocumentChunkRepository documentChunkRepository,
            PdfExtractorService pdfExtractorService,
            StorageService storageService
    ) {

        this.documentRepository = documentRepository;
        this.geminiService = geminiService;
        this.embeddingService = embeddingService;
        this.ragService = ragService;
        this.documentChunkRepository = documentChunkRepository;
        this.pdfExtractorService = pdfExtractorService;
        this.storageService = storageService;
    }


    public DocumentPreviewResponse getDocumentPreview(
            Long documentId
    ) {


        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();


        String email =
                authentication.getName();


        Document document =
                documentRepository.findByIdAndUserEmail(
                                documentId,
                                email
                        )
                        .orElseThrow(() ->
                                new ResourceNotFoundException(
                                        "Document not found"
                                )
                        );


        List<DocumentChunk> chunks =
                documentChunkRepository
                        .findByDocumentIdOrderByChunkIndex(
                                documentId
                        );


        Map<Integer, StringBuilder> pageMap =
                new LinkedHashMap<>();


        for (DocumentChunk chunk : chunks) {


            pageMap
                    .computeIfAbsent(
                            chunk.getPageNumber(),
                            k -> new StringBuilder()
                    )
                    .append(chunk.getContent())
                    .append("\n\n");

        }


        List<PagePreview> pages =
                new ArrayList<>();


        for (Map.Entry<Integer, StringBuilder> entry
                : pageMap.entrySet()) {


            pages.add(
                    new PagePreview(
                            entry.getKey(),
                            entry.getValue().toString()
                    )
            );

        }


        return new DocumentPreviewResponse(
                document.getFileName(),
                pages.size(),
                pages
        );

    }

    public DocumentPageResponse getDocumentPage(
            Long documentId,
            Integer pageNumber
    ) {

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();

        String email =
                authentication.getName();


        Document document =
                documentRepository
                        .findByIdAndUserEmail(
                                documentId,
                                email
                        )
                        .orElseThrow(() ->
                                new ResourceNotFoundException(
                                        "Document not found"
                                )
                        );


        List<DocumentChunk> chunks =
                documentChunkRepository
                        .findByDocumentIdOrderByChunkIndex(
                                documentId
                        );


        StringBuilder pageContent =
                new StringBuilder();


        for (DocumentChunk chunk : chunks) {

            if (pageNumber.equals(
                    chunk.getPageNumber()
            )) {

                pageContent
                        .append(chunk.getContent())
                        .append("\n\n");
            }
        }


        if (pageContent.isEmpty()) {

            throw new ResourceNotFoundException(
                    "Page not found"
            );
        }


        return new DocumentPageResponse(
                document.getId(),
                document.getFileName(),
                pageNumber,
                pageContent.toString()
        );
    }


    public List<DocumentResponse> getMyDocuments() {


        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();



        String email =
                authentication.getName();



        List<Document> documents =
                documentRepository
                        .findByUserEmailOrderByUploadedAtDesc(
                                email
                        );



        return documents.stream()
                .map(document ->
                        new DocumentResponse(
                                document.getId(),
                                document.getFileName()
                        )
                )
                .collect(Collectors.toList());

    }


    @Transactional
    public void deleteDocument(
            Long documentId
    ) {

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();


        String email =
                authentication.getName();


        Document document =
                documentRepository
                        .findByIdAndUserEmail(
                                documentId,
                                email
                        )
                        .orElseThrow(
                                () ->
                                        new ResourceNotFoundException(
                                                "Document not found"
                                        )
                        );


        String filePath =
                document.getFilePath();


        // =========================================
        // DELETE DATABASE DATA
        // =========================================

        documentChunkRepository
                .deleteByDocumentId(
                        document.getId()
                );


        documentRepository.delete(
                document
        );


        // =========================================
        // DELETE PHYSICAL FILE ONLY AFTER DB COMMIT
        // =========================================

        if (
                filePath != null
                        && !filePath.isBlank()
        ) {

            String storedFilePath =
                    filePath;


            TransactionSynchronizationManager
                    .registerSynchronization(
                            new TransactionSynchronization() {

                                @Override
                                public void afterCommit() {

                                    try {

                                        storageService.deleteFile(
                                                storedFilePath
                                        );

                                    } catch (IOException e) {

                                        System.out.println(
                                                "DOCUMENT FILE CLEANUP FAILED"
                                        );
                                    }
                                }
                            }
                    );
        }
    }
}