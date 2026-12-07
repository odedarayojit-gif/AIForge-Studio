package com.aiforge.backend.service;

import com.aiforge.backend.entity.Embedding;
import com.aiforge.backend.repository.EmbeddingRepository;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class MemoryService {

    private static final Set<String> STOP_WORDS = Set.of(
            "what",
            "whats",
            "what's",
            "is",
            "my",
            "your",
            "name",
            "kya",
            "hai",
            "mera",
            "meri",
            "me",
            "ko",
            "ka",
            "ki",
            "ke",
            "the",
            "a",
            "an",
            "do",
            "you",
            "know",
            "about"
    );

    private final EmbeddingRepository embeddingRepository;

    public MemoryService(
            EmbeddingRepository embeddingRepository
    ) {
        this.embeddingRepository = embeddingRepository;
    }


    private boolean hasMeaningfulMatch(
            Set<String> questionWords,
            String memoryContent
    ) {

        if (memoryContent == null
                || memoryContent.isBlank()) {
            return false;
        }

        Set<String> memoryWords =
                tokenize(memoryContent);

        if (memoryWords.isEmpty()) {
            return false;
        }

        long commonWords =
                questionWords.stream()
                        .filter(memoryWords::contains)
                        .count();

        return commonWords >= 1;
    }

    private Set<String> tokenize(String text) {

        return Arrays.stream(
                        text.toLowerCase(Locale.ROOT)
                                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                                .trim()
                                .split("\\s+")
                )
                .filter(word -> !word.isBlank())
                .filter(word -> !STOP_WORDS.contains(word))
                .collect(Collectors.toSet());
    }

    // =====================================================
// CHECK SEARCHABLE MEMORY AVAILABILITY
// =====================================================

    public static final double SIMILARITY_THRESHOLD = 0.35;
    public static final int MAX_RETRIEVED_MEMORIES = 8;
    public static final int EMBEDDING_DIMENSION = 1536;
    public static final int MAX_MEMORY_CONTEXT_CHARS = 4000;

    public boolean hasSearchableMemories1536(String userEmail) {
        if (userEmail == null || userEmail.isBlank()) {
            return false;
        }
        try {
            boolean available =
                    embeddingRepository.existsSearchableUserMemory1536(
                            userEmail
                    );

            System.out.println(
                    "SEARCHABLE MEMORY AVAILABLE = " + available
            );

            return available;
        } catch (Exception ex) {
            System.out.println(
                    "MEMORY AVAILABILITY CHECK FAILED (safe fallback): "
                            + ex.getClass().getSimpleName()
            );
            return false;
        }
    }

    public String searchTopMemory1536(String vector, String userEmail) {
        if (vector == null || vector.isBlank() || userEmail == null || userEmail.isBlank()) {
            return "";
        }
        try {
            List<Embedding> memories =
                    embeddingRepository.findRelevantUserMemories1536(
                            vector,
                            userEmail,
                            SIMILARITY_THRESHOLD,
                            MAX_RETRIEVED_MEMORIES
                    );

            if (memories == null || memories.isEmpty()) {
                return "";
            }

            java.util.Set<String> seenNormalized = new java.util.LinkedHashSet<>();
            StringBuilder sb = new StringBuilder();
            int count = 0;
            for (Embedding memory : memories) {
                if (memory == null || memory.getContent() == null || memory.getContent().isBlank()) {
                    continue;
                }
                String norm = memory.getContent().trim().toLowerCase(Locale.ROOT);
                if (!seenNormalized.add(norm)) {
                    continue;
                }
                String entry = "[TYPE=" + memory.getMemoryType() + "] " + memory.getContent().trim();
                if (sb.length() > 0 && sb.length() + entry.length() + 2 > MAX_MEMORY_CONTEXT_CHARS) {
                    break;
                }
                if (sb.length() > 0) {
                    sb.append("\n\n");
                }
                sb.append(entry);
                count++;
                if (count >= MAX_RETRIEVED_MEMORIES) {
                    break;
                }
            }
            return sb.toString();
        } catch (Exception ex) {
            System.out.println(
                    "MEMORY SEARCH FAILED (safe fallback): "
                            + ex.getClass().getSimpleName()
            );
            return "";
        }
    }
}
