package com.aiforge.backend.service;

import com.aiforge.backend.dto.DocumentSummaryResponse;
import com.aiforge.backend.dto.SourceInfo;
import com.aiforge.backend.entity.DocumentChunk;
import com.aiforge.backend.repository.DocumentChunkRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class DocumentSummaryService {

    private final DocumentChunkRepository documentChunkRepository;
    private final GeminiService geminiService;

    public DocumentSummaryService(
            DocumentChunkRepository documentChunkRepository,
            GeminiService geminiService
    ) {
        this.documentChunkRepository = documentChunkRepository;
        this.geminiService = geminiService;
    }


    // ================================
    // SINGLE DOCUMENT SUMMARY
    // ================================

    public DocumentSummaryResponse summarizeDocument(
            Long documentId
    ) {

        List<DocumentChunk> chunks =
                documentChunkRepository
                        .findByDocumentIdOrderByChunkIndex(
                                documentId
                        );

        if (chunks.isEmpty()) {

            return new DocumentSummaryResponse(
                    "No content found in document.",
                    new ArrayList<>()
            );
        }

        StringBuilder documentText =
                new StringBuilder();

        List<SourceInfo> sources =
                new ArrayList<>();

        Set<String> uniqueSources =
                new HashSet<>();


        for (DocumentChunk chunk : chunks) {

            documentText
                    .append(chunk.getContent())
                    .append("\n\n");

            String fileName =
                    chunk.getDocument()
                            .getFileName();

            Integer pageNumber =
                    chunk.getPageNumber();


            String key =
                    fileName + ":" + pageNumber;

            if (uniqueSources.add(key)) {

                sources.add(
                        new SourceInfo(
                                chunk.getDocument().getId(),
                                fileName,
                                pageNumber
                        )
                );
            }
        }


        String prompt = """
                You are AIForge Studio.

                Summarize the following document.

                Give:
                - Main topic
                - Important points
                - Key details

                Document:

                %s
                """.formatted(
                documentText.toString()
        );


        String summary =
                geminiService.generateResponse(
                        prompt
                );


        return new DocumentSummaryResponse(
                summary,
                sources
        );
    }


    // ================================
    // MULTIPLE DOCUMENT SUMMARY
    // ================================

    public DocumentSummaryResponse summarizeDocuments(
            List<Long> documentIds
    ) {

        if (documentIds == null || documentIds.isEmpty()) {

            return new DocumentSummaryResponse(
                    "No documents selected.",
                    new ArrayList<>()
            );
        }


        StringBuilder combinedDocumentText =
                new StringBuilder();

        List<SourceInfo> sources =
                new ArrayList<>();

        Set<String> uniqueSources =
                new HashSet<>();


        for (Long documentId : documentIds) {

            System.out.println(
                    "PROCESSING DOCUMENT ID : " + documentId
            );

            List<DocumentChunk> chunks =
                    documentChunkRepository
                            .findByDocumentIdOrderByChunkIndex(
                                    documentId
                            );
            System.out.println(
                    "CHUNKS FOUND : " + chunks.size() );

            if (chunks.isEmpty()) {
                continue;
            }


            String fileName =
                    chunks.get(0)
                            .getDocument()
                            .getFileName();


            combinedDocumentText
                    .append("\n\n============================\n")
                    .append("DOCUMENT: ")
                    .append(fileName)
                    .append("\n============================\n\n");


            for (DocumentChunk chunk : chunks) {

                combinedDocumentText
                        .append(chunk.getContent())
                        .append("\n\n");


                Integer pageNumber =
                        chunk.getPageNumber();

                if (pageNumber == null || pageNumber <= 0) {
                    pageNumber = 1;
                }

                String sourceKey =
                        fileName + ":" + pageNumber;


                if (uniqueSources.add(sourceKey)) {

                    sources.add(
                            new SourceInfo(
                                    chunk.getDocument().getId(),
                                    fileName,
                                    pageNumber
                            )
                    );
                }
            }
        }


        if (combinedDocumentText.isEmpty()) {

            return new DocumentSummaryResponse(
                    "No content found in selected documents.",
                    new ArrayList<>()
            );
        }


        String prompt = """
                You are AIForge Studio.

                Multiple documents are provided below.

                Create a structured summary of ALL selected documents.

                For each document:
                - Identify the main topic
                - Explain the important points
                - Mention key details

                Then provide:
                - Important similarities between the documents
                - Important differences between the documents

                Do not mix information from different documents.
                Clearly mention the document name when discussing its content.

                Documents:

                %s
                """.formatted(
                combinedDocumentText.toString()
        );


        String summary =
                geminiService.generateResponse(
                        prompt
                );


        return new DocumentSummaryResponse(
                summary,
                sources
        );
    }
}