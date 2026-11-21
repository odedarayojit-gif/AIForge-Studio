package com.aiforge.backend.service;

import com.aiforge.backend.entity.Document;
import com.aiforge.backend.entity.DocumentChunk;
import com.aiforge.backend.repository.DocumentChunkRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class DocumentProcessingService {

    private final TextChunkingService textChunkingService;
    private final EmbeddingService embeddingService;
    private final DocumentChunkRepository documentChunkRepository;

    public DocumentProcessingService(
            TextChunkingService textChunkingService,
            EmbeddingService embeddingService,
            DocumentChunkRepository documentChunkRepository
    ) {
        this.textChunkingService = textChunkingService;
        this.embeddingService = embeddingService;
        this.documentChunkRepository = documentChunkRepository;
    }

    public void processDocument(Document document) {

        List<Integer> pageNumbers = new ArrayList<>();
        List<String> pages = new ArrayList<>();

        System.out.println("REUSING STORED EXTRACTED TEXT");

        String storedContent = document.getContent();

        if (storedContent == null || storedContent.isBlank()) {
            throw new RuntimeException(
                    "Document extracted content is empty"
            );
        }

        Pattern pagePattern = Pattern.compile(
                "===== PDF PAGE (\\d+) =====\\s*(.*?)(?====== PDF PAGE \\d+ =====|\\z)",
                Pattern.DOTALL
        );

        Matcher matcher = pagePattern.matcher(storedContent);

        while (matcher.find()) {

            int pageNumber = Integer.parseInt(
                    matcher.group(1)
            );

            String pageText = matcher.group(2).trim();

            pageNumbers.add(pageNumber);
            pages.add(pageText);
        }

        if (pages.isEmpty()) {
            throw new RuntimeException(
                    "No PDF pages found in stored document content"
            );
        }

        System.out.println(
                "STORED PAGE COUNT = "
                        + pages.size()
        );

        int chunkIndex = 0;

        List<DocumentChunk> pendingChunks =
                new ArrayList<>();

        List<String> chunkTexts =
                new ArrayList<>();

        for (int page = 0;
             page < pages.size();
             page++) {

            List<String> chunks =
                    textChunkingService.splitIntoChunks(
                            pages.get(page)
                    );

            for (String chunk : chunks) {

                DocumentChunk documentChunk =
                        new DocumentChunk();

                documentChunk.setDocument(
                        document
                );

                documentChunk.setContent(
                        chunk
                );

                documentChunk.setChunkIndex(
                        chunkIndex++
                );

                documentChunk.setPageNumber(
                        pageNumbers.get(page)
                );

                pendingChunks.add(
                        documentChunk
                );

                chunkTexts.add(
                        chunk
                );
            }
        }

        // =====================================================
        // BATCH EMBEDDINGS
        // =====================================================

        System.out.println(
                "GENERATING BATCH EMBEDDINGS = "
                        + chunkTexts.size()
        );

        var generatedEmbeddings =
                embeddingService.generateCompleteEmbeddings(
                        chunkTexts
                );

        if (
                generatedEmbeddings.size()
                        != pendingChunks.size()
        ) {

            throw new RuntimeException(
                    "Embedding count mismatch. Chunks = "
                            + pendingChunks.size()
                            + ", Embeddings = "
                            + generatedEmbeddings.size()
            );
        }

        // =====================================================
        // ASSIGN EMBEDDINGS + SAVE CHUNKS
        // =====================================================

        for (
                int i = 0;
                i < pendingChunks.size();
                i++
        ) {

            DocumentChunk documentChunk =
                    pendingChunks.get(i);

            float[] vector =
                    generatedEmbeddings
                            .get(i)
                            .getFloatArray();

            documentChunk.setEmbedding(
                    vector
            );

            documentChunkRepository.save(
                    documentChunk
            );
        }

        System.out.println(
                "SMART DOCUMENT CHUNKING COMPLETE"
        );

        System.out.println(
                "TOTAL CHUNKS = "
                        + chunkIndex
        );
    }
}