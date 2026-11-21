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

    public boolean hasSearchableMemories1536(String userEmail) {

        boolean available =
                embeddingRepository.existsSearchableUserMemory1536(
                        userEmail
                );

        System.out.println(
                "SEARCHABLE MEMORY AVAILABLE = " + available
        );

        return available;
    }

    public String searchTopMemory1536(String vector, String userEmail) {
        List<Embedding> memories =
                embeddingRepository.findRelevantUserMemories1536(
                        vector,
                        userEmail,
                        0.35,
                        4
                );

        if (memories == null || memories.isEmpty()) {
            return "";
        }

        return memories.stream()
                .map(memory ->
                        "[TYPE="
                                + memory.getMemoryType()
                                + "] "
                                + memory.getContent()
                )
                .filter(result ->
                        result != null && !result.isBlank()
                )
                .collect(
                        java.util.stream.Collectors.joining(
                                "\n\n"
                        )
                );
    }
}
