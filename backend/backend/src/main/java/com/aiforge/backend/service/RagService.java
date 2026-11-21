package com.aiforge.backend.service;

import com.aiforge.backend.dto.RagResult;
import com.aiforge.backend.dto.SourceInfo;
import com.aiforge.backend.entity.DocumentChunk;
import com.aiforge.backend.repository.DocumentChunkRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.HashMap;
import java.util.Map;

@Service
public class RagService {

    private final DocumentChunkRepository chunkRepository;
    private final OcrCleanupService ocrCleanupService;

    public RagService(
            DocumentChunkRepository chunkRepository,
            OcrCleanupService ocrCleanupService
    ) {

        this.chunkRepository = chunkRepository;
        this.ocrCleanupService = ocrCleanupService;


    }


    public RagResult searchRelevantContext(
            String vector,
            String email,
            List<Long> documentIds,
            String question
    ) {


        // Vector search results
        List<DocumentChunk> chunks =
                new ArrayList<>();


        // Exact / keyword search results
        List<DocumentChunk> keywordChunks =
                new ArrayList<>();

        String lowerQuestion =
                question == null
                        ? ""
                        : question.toLowerCase();

        boolean wantsAllSelectedDocuments =
                documentIds != null
                        && documentIds.size() > 1
                        && (
                        lowerQuestion.contains("dono")
                                || lowerQuestion.contains("both")
                                || lowerQuestion.contains("difference")
                                || lowerQuestion.contains("differences")
                                || lowerQuestion.contains("compare")
                                || lowerQuestion.contains("comparison")
                                || lowerQuestion.contains("selected pdf")
                                || lowerQuestion.contains("selected document")
                );

        boolean wantsDocumentOverview =
                lowerQuestion.contains("main topic")
                        || lowerQuestion.contains("summary")
                        || lowerQuestion.contains("summarize")
                        || lowerQuestion.contains("important points")
                        || lowerQuestion.contains("important point")
                        || lowerQuestion.contains("key points")
                        || lowerQuestion.contains("key point")
                        || lowerQuestion.contains("main points")
                        || lowerQuestion.contains("main point")
                        || lowerQuestion.contains("overview")
                        || lowerQuestion.contains("outline")
                        || lowerQuestion.contains("poori pdf")
                        || lowerQuestion.contains("pure pdf")
                        || lowerQuestion.contains("entire pdf")
                        || lowerQuestion.contains("whole pdf")
                        || lowerQuestion.contains("pdf mein kya hai")
                        || lowerQuestion.contains("pdf ka topic");

        boolean isOrdinalFollowUp =
                lowerQuestion.matches(
                        ".*\\b(pehla|first|1st|dusra|second|2nd|teesra|third|3rd|chautha|fourth|4th|paanchva|panchva|fifth|5th)\\b.*"
                );

        System.out.println(
                "WANTS ALL SELECTED DOCUMENTS = "
                        + wantsAllSelectedDocuments
        );


        /*
         * Practical number detect
         *
         * Examples:
         * practical 5
         * Practical-5
         * PRACTICAL – 5
         */
        if (question != null) {
            Pattern pattern =
                    Pattern.compile(
                            "(?i)(practical|practicle|practice)\\s*[-–:]?\\s*(\\d+)"
                    );

            Matcher matcher =
                    pattern.matcher(question);


            if (matcher.find()
                    && documentIds != null
                    && !documentIds.isEmpty()) {


                String practicalNumber =
                        matcher.group(2);


                System.out.println(
                        "PRACTICAL NUMBER FOUND = "
                                + practicalNumber
                );


                List<DocumentChunk> practicalMatches =
                        chunkRepository
                                .findPracticalChunksFromDocuments(
                                        practicalNumber,
                                        email,
                                        documentIds,
                                        5
                                );


                System.out.println(
                        "PRACTICAL MATCHES FOUND = "
                                + practicalMatches.size()
                );


                for (DocumentChunk match : practicalMatches) {

                    int startIndex =
                            match.getChunkIndex();


                    // Same document ke saare chunks order me lao
                    List<DocumentChunk> allDocumentChunks =
                            chunkRepository
                                    .findByDocumentIdOrderByChunkIndex(
                                            match.getDocument().getId()
                                    );


                    int endIndex =
                            startIndex;


                    // Current Practical ke baad next Practical heading find karo
                    for (DocumentChunk candidate : allDocumentChunks) {

                        if (candidate.getChunkIndex() <= startIndex) {
                            continue;
                        }


                        String content =
                                candidate.getContent();


                        if (content == null) {
                            continue;
                        }


                        Pattern nextPracticalPattern =
                                Pattern.compile(
                                        "(?i)PRACTICAL\\s*[-–—:]?\\s*(\\d+)"
                                );


                        Matcher nextMatcher =
                                nextPracticalPattern.matcher(content);


                        if (nextMatcher.find()) {

                            String nextPracticalNumber =
                                    nextMatcher.group(1);


                            // Agar next Practical heading mil gayi,
                            // current practical uske ek chunk pehle end hoga
                            if (!nextPracticalNumber.equals(
                                    practicalNumber
                            )) {

                                endIndex =
                                        candidate.getChunkIndex() - 1;

                                break;
                            }
                        }


                        // Jab tak next practical nahi milti,
                        // current chunk ko include karte jao
                        endIndex =
                                candidate.getChunkIndex();
                    }


                    System.out.println(
                            "PRACTICAL "
                                    + practicalNumber
                                    + " RANGE = "
                                    + startIndex
                                    + " TO "
                                    + endIndex
                    );


                    List<DocumentChunk> nearbyChunks =
                            chunkRepository.findChunkRange(
                                    match.getDocument().getId(),
                                    email,
                                    startIndex,
                                    endIndex
                            );


                    for (DocumentChunk nearby : nearbyChunks) {

                        if (!keywordChunks.contains(nearby)) {

                            keywordChunks.add(nearby);

                        }
                    }
                }


                System.out.println(
                        "PRACTICAL + NEIGHBOR CHUNKS = "
                                + keywordChunks.size()
                );


                System.out.println(
                        "KEYWORD CHUNKS FOUND = "
                                + keywordChunks.size()
                );

            }
        }


        /*
         * Page number detect
         *
         * Examples:
         * page 15
         * page no 15
         * page number 15
         */
        if (question != null
                && documentIds != null
                && !documentIds.isEmpty()) {

            Pattern pagePattern =
                    Pattern.compile(
                            "(?i)page\\s*(?:no\\.?|number)?\\s*[:\\-]?\\s*(\\d+)"
                    );

            Matcher pageMatcher =
                    pagePattern.matcher(question);

            if (pageMatcher.find()) {

                int pageNumber =
                        Integer.parseInt(
                                pageMatcher.group(1)
                        );

                System.out.println(
                        "PAGE NUMBER FOUND = "
                                + pageNumber
                );

                List<DocumentChunk> pageChunks =
                        chunkRepository
                                .findChunksByPageNumber(
                                        pageNumber,
                                        email,
                                        documentIds
                                );


                boolean needsContinuation =
                        lowerQuestion.contains("code")
                                || lowerQuestion.contains("explain")
                                || lowerQuestion.contains("output")
                                || lowerQuestion.contains("continue");


                if (needsContinuation) {

                    List<DocumentChunk> nextPageChunks =
                            chunkRepository
                                    .findChunksByPageNumber(
                                            pageNumber + 1,
                                            email,
                                            documentIds
                                    );

                    System.out.println(
                            "NEXT PAGE CHUNKS FOUND = "
                                    + nextPageChunks.size()
                    );

                    for (DocumentChunk nextChunk : nextPageChunks) {

                        if (!pageChunks.contains(nextChunk)) {

                            pageChunks.add(nextChunk);
                        }
                    }
                }

                System.out.println(
                        "PAGE CHUNKS FOUND = "
                                + pageChunks.size()
                );

                for (DocumentChunk pageChunk : pageChunks) {

                    if (!keywordChunks.contains(pageChunk)) {

                        keywordChunks.add(pageChunk);

                    }
                }
            }
        }

        /*
         * Normal Vector Search
         */
        if (documentIds == null ||
                documentIds.isEmpty()) {


            chunks =
                    chunkRepository.findTopSimilarChunks(
                            vector,
                            email,
                            15
                    );

        } else {


            chunks =
                    chunkRepository
                            .findTopSimilarChunksFromDocuments(
                                    vector,
                                    email,
                                    documentIds,
                                    15
                            );

        }


        /*
         * MULTI DOCUMENT QUERY
         *
         * Examples:
         * dono selected pdf me kya hai
         * both documents explain
         * dono me difference batao
         * compare selected documents
         */
        if (wantsAllSelectedDocuments) {

            System.out.println(
                    "MULTI DOCUMENT MODE ACTIVATED"
            );

            keywordChunks.clear();

            for (Long documentId : documentIds) {

                List<DocumentChunk> allDocumentChunks =
                        chunkRepository
                                .findByDocumentIdOrderByChunkIndex(
                                        documentId
                                );

                System.out.println(
                        "MULTI DOC ID = "
                                + documentId
                                + " | CHUNKS = "
                                + allDocumentChunks.size()
                );

                /*
                 * Har document se limited chunks lo,
                 * taaki ek bada PDF pura context occupy na kare.
                 */
                int maxChunksPerDocument =
                        Math.min(
                                allDocumentChunks.size(),
                                8
                        );

                for (int i = 0;
                     i < maxChunksPerDocument;
                     i++) {

                    DocumentChunk chunk =
                            allDocumentChunks.get(i);

                    if (!keywordChunks.contains(chunk)) {
                        keywordChunks.add(chunk);
                    }
                }
            }

            System.out.println(
                    "MULTI DOCUMENT CHUNKS = "
                            + keywordChunks.size()
            );
        }

        /*
         * ==========================================
         * BROAD DOCUMENT OVERVIEW MODE
         *
         * Used for:
         * main topic
         * summary
         * important points
         * key points
         * overview
         * outline
         * whole PDF questions
         * ==========================================
         */
        if (
                wantsDocumentOverview
                        && !wantsAllSelectedDocuments
                        && documentIds != null
                        && !documentIds.isEmpty()
        ) {

            System.out.println(
                    "DOCUMENT OVERVIEW MODE ACTIVATED"
            );

            keywordChunks.clear();

            for (Long documentId : documentIds) {

                List<DocumentChunk> overviewChunks =
                        selectDocumentOverviewChunks(
                                documentId,
                                email,
                                14
                        );

                System.out.println(
                        "OVERVIEW DOC ID = "
                                + documentId
                                + " | CHUNKS = "
                                + overviewChunks.size()
                );

                for (DocumentChunk overviewChunk : overviewChunks) {

                    if (!keywordChunks.contains(overviewChunk)) {

                        keywordChunks.add(
                                overviewChunk
                        );
                    }
                }
            }

            System.out.println(
                    "DOCUMENT OVERVIEW CHUNKS = "
                            + keywordChunks.size()
            );
        }

        /*
         * Generic Topic / Keyword Search
         *
         * Examples:
         * DFS cycle detection ka code
         * candy distribution explain kro
         * minimum distance cows
         * critical connection code
         * rotten oranges explain kro
         */
        if (!wantsAllSelectedDocuments
                && !wantsDocumentOverview
                && !isOrdinalFollowUp
                && question != null
                && documentIds != null
                && !documentIds.isEmpty()) {

            String normalizedQuestion =
                    question.toLowerCase()
                            .replaceAll("[^a-z0-9 ]", " ")
                            .replaceAll("\\s+", " ")
                            .trim();


            String[] words =
                    normalizedQuestion.split(" ");


            Set<String> ignoredWords =
                    Set.of(
                            "ka",
                            "ki",
                            "ke",
                            "ko",
                            "me",
                            "mein",
                            "hai",
                            "he",
                            "kro",
                            "karo",
                            "kr",
                            "do",
                            "batao",
                            "btao",
                            "explain",
                            "code",
                            "output",
                            "input",
                            "program",
                            "please",
                            "the",
                            "a",
                            "an",
                            "is",
                            "of",
                            "and",
                            "with",
                            "using",
                            "wala",
                            "wali"
                    );


            List<String> searchKeywords =
                    new ArrayList<>();


            for (String word : words) {

                if (word.length() < 3) {
                    continue;
                }

                if (ignoredWords.contains(word)) {
                    continue;
                }


                // Small normalization
                if (word.equals("candy")) {
                    word = "candies";
                }

                if (word.equals("cow")) {
                    word = "cows";
                }


                if (!searchKeywords.contains(word)) {

                    searchKeywords.add(word);

                }


                // Maximum useful keywords
                if (searchKeywords.size() >= 5) {
                    break;
                }
            }


            System.out.println(
                    "TOPIC SEARCH KEYWORDS = "
                            + searchKeywords
            );


            List<DocumentChunk> topicChunks =
                    new ArrayList<>();


            for (String keyword : searchKeywords) {

                List<DocumentChunk> matches =
                        chunkRepository
                                .findKeywordChunksFromDocuments(
                                        keyword,
                                        email,
                                        documentIds,
                                        5
                                );


                System.out.println(
                        "KEYWORD '"
                                + keyword
                                + "' MATCHES = "
                                + matches.size()
                );


                for (DocumentChunk match : matches) {

                    if (!topicChunks.contains(match)) {

                        topicChunks.add(match);

                    }
                }
            }


            System.out.println(
                    "TOTAL TOPIC CHUNKS FOUND = "
                            + topicChunks.size()
            );


            if (!topicChunks.isEmpty()) {

                DocumentChunk bestTopicMatch = null;
                int bestScore = -1;



                /*
                 * ==========================================
                 * STEP 1: Score every individual chunk
                 * ==========================================
                 */
                Map<Long, Integer> documentScores =
                        new HashMap<>();

                Map<Long, DocumentChunk> bestChunkPerDocument =
                        new HashMap<>();

                Map<Long, Integer> bestChunkScorePerDocument =
                        new HashMap<>();


                for (DocumentChunk candidate : topicChunks) {

                    String content =
                            candidate.getContent() == null
                                    ? ""
                                    : candidate.getContent().toLowerCase();

                    int chunkScore = 0;


                    // Keyword relevance
                    for (String keyword : searchKeywords) {

                        if (content.contains(
                                keyword.toLowerCase()
                        )) {

                            chunkScore += 3;
                        }
                    }


                    // Practical heading boost
                    if (content.matches(
                            "(?s).*practical\\s*[-–—:]?\\s*\\d+.*"
                    )) {

                        chunkScore += 5;
                    }


                    // Query intent boosts
                    if (lowerQuestion.contains("code")
                            && content.contains("code")) {

                        chunkScore += 4;
                    }


                    if (lowerQuestion.contains("output")
                            && content.contains("output")) {

                        chunkScore += 4;
                    }


                    if (lowerQuestion.contains("explain")
                            && content.length() > 150) {

                        chunkScore += 2;
                    }


                    Long documentId =
                            candidate
                                    .getDocument()
                                    .getId();


                    /*
                     * Add this chunk's relevance to
                     * the total score of its document.
                     */
                    documentScores.merge(
                            documentId,
                            chunkScore,
                            Integer::sum
                    );


                    /*
                     * Keep strongest individual chunk
                     * for every document.
                     */
                    int previousBest =
                            bestChunkScorePerDocument
                                    .getOrDefault(
                                            documentId,
                                            -1
                                    );


                    if (chunkScore > previousBest) {

                        bestChunkScorePerDocument.put(
                                documentId,
                                chunkScore
                        );

                        bestChunkPerDocument.put(
                                documentId,
                                candidate
                        );
                    }


                    System.out.println(
                            "TOPIC CHUNK "
                                    + candidate.getChunkIndex()
                                    + " | DOC ID = "
                                    + documentId
                                    + " | FILE = "
                                    + candidate
                                    .getDocument()
                                    .getFileName()
                                    + " | CHUNK SCORE = "
                                    + chunkScore
                    );
                }


                /*
                 * ==========================================
                 * STEP 2: Give document match-count boost
                 * ==========================================
                 */
                for (Long documentId : documentScores.keySet()) {

                    int matchCount = 0;

                    for (DocumentChunk candidate : topicChunks) {

                        if (candidate
                                .getDocument()
                                .getId()
                                .equals(documentId)) {

                            matchCount++;
                        }
                    }


                    int matchBoost =
                            matchCount * 2;


                    documentScores.merge(
                            documentId,
                            matchBoost,
                            Integer::sum
                    );
                }


                /*
                 * ==========================================
                 * STEP 3: Find winning document
                 * ==========================================
                 */
                Long bestDocumentId = null;
                int bestDocumentScore = -1;


                for (Map.Entry<Long, Integer> entry
                        : documentScores.entrySet()) {

                    Long documentId =
                            entry.getKey();

                    int documentScore =
                            entry.getValue();


                    DocumentChunk representative =
                            bestChunkPerDocument.get(
                                    documentId
                            );


                    System.out.println(
                            "DOCUMENT SCORE"
                                    + " | DOC ID = "
                                    + documentId
                                    + " | FILE = "
                                    + representative
                                    .getDocument()
                                    .getFileName()
                                    + " | SCORE = "
                                    + documentScore
                    );


                    if (documentScore > bestDocumentScore) {

                        bestDocumentScore =
                                documentScore;

                        bestDocumentId =
                                documentId;
                    }
                }


                /*
                 * ==========================================
                 * STEP 4: Best chunk from winning document
                 * ==========================================
                 */
                if (bestDocumentId != null) {

                    bestTopicMatch =
                            bestChunkPerDocument.get(
                                    bestDocumentId
                            );

                    bestScore =
                            bestChunkScorePerDocument
                                    .getOrDefault(
                                            bestDocumentId,
                                            0
                                    );


                    System.out.println(
                            "WINNING DOCUMENT ID = "
                                    + bestDocumentId
                    );

                    System.out.println(
                            "WINNING DOCUMENT SCORE = "
                                    + bestDocumentScore
                    );
                }

                if (bestTopicMatch == null) {

                    System.out.println(
                            "NO BEST TOPIC MATCH FOUND"
                    );

                } else {

                    System.out.println(
                            "BEST TOPIC DOCUMENT = "
                                    + bestTopicMatch
                                    .getDocument()
                                    .getFileName()
                    );

                    System.out.println(
                            "BEST TOPIC DOCUMENT ID = "
                                    + bestTopicMatch
                                    .getDocument()
                                    .getId()
                    );

                    System.out.println(
                            "BEST TOPIC CHUNK = "
                                    + bestTopicMatch
                                    .getChunkIndex()
                                    + " | SCORE = "
                                    + bestScore
                    );

                    List<DocumentChunk> nearbyTopicChunks =
                            chunkRepository.findChunkRange(
                                    bestTopicMatch.getDocument().getId(),
                                    email,
                                    bestTopicMatch.getChunkIndex(),
                                    bestTopicMatch.getChunkIndex() + 3
                            );

                    System.out.println(
                            "EXPANDED TOPIC CHUNKS = "
                                    + nearbyTopicChunks.size()
                    );

                    for (DocumentChunk nearbyTopicChunk : nearbyTopicChunks) {

                        if (!keywordChunks.contains(nearbyTopicChunk)) {

                            keywordChunks.add(
                                    nearbyTopicChunk
                            );
                        }
                    }
                }
            }
        }

        /*
         * If exact Practical chunks are found,
         * use them with highest priority.
         *
         * Otherwise use normal vector search.
         */
        if (!keywordChunks.isEmpty()) {

            System.out.println(
                    "USING EXACT / EXPANDED TOPIC CHUNKS"
            );

            chunks = new ArrayList<>(
                    keywordChunks
            );

        }
        else {

            System.out.println(
                    "USING VECTOR SEARCH CHUNKS"
            );

        }


        if (chunks.isEmpty()) {

            return new RagResult(
                    "",
                    new ArrayList<>()
            );

        }


        System.out.println("==============================");
        System.out.println("Top Matching Document Chunks");
        System.out.println("==============================");


        StringBuilder context =
                new StringBuilder();


        List<SourceInfo> sources =
                new ArrayList<>();


        Set<String> uniqueSources =
                new HashSet<>();


        for (DocumentChunk chunk : chunks) {


            System.out.println("------------------------------");


            System.out.println(
                    "Chunk Index : "
                            + chunk.getChunkIndex()
            );


            System.out.println(
                    "Page Number : "
                            + chunk.getPageNumber()
            );


            System.out.println(
                    "File Name : "
                            + chunk.getDocument().getFileName()
            );


            System.out.println(
                    chunk.getContent()
            );


            // Gemini ko bahut bada context nahi bhejna
            if (context.length() < 12000) {

                String cleanedContent =
                        ocrCleanupService.clean(
                                chunk.getContent()
                        );

                context
                        .append("\n")
                        .append("====================================\n")
                        .append("PDF PAGE NUMBER: ")
                        .append(chunk.getPageNumber())
                        .append("\n")
                        .append("IMPORTANT: This is the actual PDF page number. ")
                        .append("Any 'Page no.' written inside the document content ")
                        .append("is the document's printed/internal page number and may be different.\n")
                        .append("====================================\n\n")
                        .append(cleanedContent)
                        .append("\n\n");
            }

            String key =
                    chunk.getDocument().getFileName()
                            + ":"
                            + chunk.getPageNumber();


            // Frontend me maximum 3 source cards
            if (uniqueSources.add(key)
                    && sources.size() < 3) {


                sources.add(
                        new SourceInfo(
                                chunk.getDocument().getId(),
                                chunk.getDocument().getFileName(),
                                chunk.getPageNumber()
                        )
                );

            }

        }


        System.out.println("==============================");
        System.out.println("Sources:");


        for (SourceInfo source : sources) {

            System.out.println(
                    source.getFileName()
                            + " - Page "
                            + source.getPageNumber()
            );

        }


        System.out.println("==============================");


        return new RagResult(
                context.toString(),
                sources
        );

    }

    private List<DocumentChunk> selectDocumentOverviewChunks(
            Long documentId,
            String email,
            int maxChunks
    ) {

        List<DocumentChunk> allDocumentChunks =
                chunkRepository.findByDocumentIdOrderByChunkIndex(
                        documentId
                );

        List<DocumentChunk> selectedChunks =
                new ArrayList<>();

        if (allDocumentChunks.isEmpty()) {
            return selectedChunks;
        }

        /*
         * ==========================================
         * STEP 1:
         * Keep document title
         * ==========================================
         */
        selectedChunks.add(
                allDocumentChunks.get(0)
        );

        /*
         * ==========================================
         * STEP 2:
         * Find outline / contents
         * ==========================================
         */
        DocumentChunk outlineChunk = null;
        int outlineIndex = -1;

        for (
                int i = 0;
                i < Math.min(allDocumentChunks.size(), 6);
                i++
        ) {

            DocumentChunk candidate =
                    allDocumentChunks.get(i);

            String content =
                    candidate.getContent();

            if (content == null) {
                continue;
            }

            String lowerContent =
                    content.toLowerCase();

            if (
                    lowerContent.contains("outline")
                            || lowerContent.contains("table of contents")
                            || lowerContent.contains("contents")
                            || lowerContent.contains("index")
            ) {

                outlineChunk =
                        candidate;

                outlineIndex =
                        candidate.getChunkIndex();

                break;
            }
        }

        if (
                outlineChunk != null
                        && !selectedChunks.contains(outlineChunk)
        ) {

            selectedChunks.add(
                    outlineChunk
            );
        }

        /*
         * ==========================================
         * STEP 3:
         * Extract actual topics from outline
         * ==========================================
         */
        List<String> outlineTopics =
                extractOutlineTopics(
                        outlineChunk
                );

        System.out.println(
                "OUTLINE TOPICS = "
                        + outlineTopics
        );

        /*
         * ==========================================
         * STEP 4:
         * Find the first real content chunk
         * for every outline topic.
         *
         * Important:
         * Outline chunk itself is NOT accepted
         * as the section content.
         * ==========================================
         */
        List<DocumentChunk> topicMatches =
                new ArrayList<>();

        List<String> matchedTopics =
                new ArrayList<>();

        for (String topic : outlineTopics) {

            if (topicMatches.size()
                    >= maxChunks - 2) {

                break;
            }

            List<DocumentChunk> matches =
                    chunkRepository.findChunksContainingPhrase(
                            topic,
                            email,
                            documentId,
                            5
                    );

            DocumentChunk bestMatch =
                    null;

            /*
             * Prefer a match AFTER the outline.
             */
            for (DocumentChunk match : matches) {

                if (
                        match.getChunkIndex()
                                > outlineIndex
                ) {

                    bestMatch =
                            match;

                    break;
                }
            }

            /*
             * Support reversed "Vs" wording.
             *
             * Example:
             * Data analysis Vs. Data analytics
             *
             * actual PDF:
             * Data analytics Vs. Data Analysis
             */
            if (bestMatch == null) {

                String lowerTopic =
                        topic.toLowerCase();

                if (
                        lowerTopic.contains(" vs ")
                                || lowerTopic.contains(" vs. ")
                                || lowerTopic.contains(" versus ")
                ) {

                    String[] parts =
                            lowerTopic.split(
                                    "(?i)\\s+(?:vs\\.?|versus)\\s+"
                            );

                    if (parts.length == 2) {

                        String reversedTopic =
                                parts[1].trim()
                                        + " Vs. "
                                        + parts[0].trim();

                        List<DocumentChunk> reversedMatches =
                                chunkRepository
                                        .findChunksContainingPhrase(
                                                reversedTopic,
                                                email,
                                                documentId,
                                                5
                                        );

                        for (
                                DocumentChunk match :
                                reversedMatches
                        ) {

                            if (
                                    match.getChunkIndex()
                                            > outlineIndex
                            ) {

                                bestMatch =
                                        match;

                                break;
                            }
                        }
                    }
                }
            }

            if (
                    bestMatch != null
                            && !topicMatches.contains(bestMatch)
            ) {

                topicMatches.add(
                        bestMatch
                );

                matchedTopics.add(
                        topic
                );

                System.out.println(
                        "OVERVIEW TOPIC MATCH = "
                                + topic
                                + " | CHUNK = "
                                + bestMatch.getChunkIndex()
                                + " | PAGE = "
                                + bestMatch.getPageNumber()
                );
            }
        }

        /*
         * ==========================================
         * STEP 5:
         * Add topic match + one following
         * detail chunk.
         *
         * Do not cross into the next detected
         * section.
         * ==========================================
         */
        for (
                int i = 0;
                i < topicMatches.size();
                i++
        ) {

            if (selectedChunks.size()
                    >= maxChunks) {

                break;
            }

            DocumentChunk topicChunk =
                    topicMatches.get(i);

            selectedChunks.add(
                    topicChunk
            );

            /*
             * Find current chunk position
             * inside the complete document.
             */
            int currentPosition = -1;

            for (
                    int p = 0;
                    p < allDocumentChunks.size();
                    p++
            ) {

                if (
                        allDocumentChunks
                                .get(p)
                                .getChunkIndex()
                                .equals(
                                        topicChunk.getChunkIndex()
                                )
                ) {

                    currentPosition =
                            p;

                    break;
                }
            }

            if (currentPosition == -1) {
                continue;
            }

            /*
             * Determine the next known topic.
             */
            int nextTopicChunkIndex =
                    Integer.MAX_VALUE;

            if (
                    i + 1
                            < topicMatches.size()
            ) {

                nextTopicChunkIndex =
                        topicMatches
                                .get(i + 1)
                                .getChunkIndex();
            }

            /*
             * Add one detail chunk after the
             * topic heading/content chunk.
             */
            int detailPosition =
                    currentPosition + 1;

            if (
                    detailPosition
                            < allDocumentChunks.size()
            ) {

                DocumentChunk detailChunk =
                        allDocumentChunks.get(
                                detailPosition
                        );

                if (
                        detailChunk.getChunkIndex()
                                < nextTopicChunkIndex
                                && !selectedChunks.contains(
                                detailChunk
                        )
                ) {

                    selectedChunks.add(
                            detailChunk
                    );

                    System.out.println(
                            "OVERVIEW DETAIL CHUNK = "
                                    + detailChunk.getChunkIndex()
                                    + " | PAGE = "
                                    + detailChunk.getPageNumber()
                    );
                }
            }
        }

        /*
         * ==========================================
         * STEP 6:
         * If we still have room, add a few
         * document-wide chunks for coverage.
         * ==========================================
         */
        if (
                selectedChunks.size()
                        < Math.min(
                        maxChunks,
                        allDocumentChunks.size()
                )
        ) {

            int targetCount =
                    Math.min(
                            maxChunks,
                            allDocumentChunks.size()
                    );

            int remaining =
                    targetCount
                            - selectedChunks.size();

            if (remaining > 0) {

                int total =
                        allDocumentChunks.size();

                for (
                        int i = 0;
                        i < total
                                && remaining > 0;
                        i++
                ) {

                    DocumentChunk candidate =
                            allDocumentChunks.get(i);

                    if (
                            !selectedChunks.contains(
                                    candidate
                            )
                    ) {

                        /*
                         * Avoid blindly taking the final
                         * website/footer chunk.
                         */
                        if (
                                candidate.getContent() != null
                                        && !candidate
                                        .getContent()
                                        .toLowerCase()
                                        .contains(
                                                "www.paruluniversity.ac.in"
                                        )
                        ) {

                            selectedChunks.add(
                                    candidate
                            );

                            remaining--;
                        }
                    }
                }
            }
        }

        /*
         * ==========================================
         * STEP 7:
         * Final document order
         * ==========================================
         */
        selectedChunks.sort(
                java.util.Comparator.comparing(
                        DocumentChunk::getChunkIndex
                )
        );

        return selectedChunks;
    }

    private List<String> extractOutlineTopics(
            DocumentChunk outlineChunk
    ) {

        List<String> topics =
                new ArrayList<>();

        if (outlineChunk == null
                || outlineChunk.getContent() == null
                || outlineChunk.getContent().isBlank()) {

            return topics;
        }

        String content =
                outlineChunk.getContent();

        Pattern topicPattern =
                Pattern.compile(
                        "(?m)^\\s*(?:[•●▪◦*-]|\\d+[.)])\\s*(.+?)\\s*$"
                );

        Matcher matcher =
                topicPattern.matcher(
                        content
                );

        while (matcher.find()) {

            String topic =
                    matcher.group(1)
                            .trim();

            if (topic.length() < 3) {
                continue;
            }

            /*
             * OCR / formatting cleanup
             */
            topic =
                    topic
                            .replaceAll(
                                    "\\s+",
                                    " "
                            )
                            .trim();

            if (!topics.contains(topic)) {

                topics.add(topic);
            }
        }

        /*
         * Safety limit.
         *
         * Bahut bade outline ko pura retrieve
         * nahi karna.
         */
        if (topics.size() > 8) {

            return new ArrayList<>(
                    topics.subList(
                            0,
                            8
                    )
            );
        }

        return topics;
    }

    private List<DocumentChunk> expandToPracticalSection(
            DocumentChunk matchedChunk,
            String email
    ) {

        List<DocumentChunk> allChunks =
                chunkRepository.findByDocumentIdOrderByChunkIndex(
                        matchedChunk.getDocument().getId()
                );

        Pattern practicalPattern =
                Pattern.compile(
                        "(?i)PRACTICAL\\s*[-–—:]?\\s*(\\d+)"
                );

        Pattern genericHeadingPattern =
                Pattern.compile(
                        "(?i)(^|\\n)\\s*" +
                                "(\\d+\\.?\\s*)?" +
                                "(ABSTRACT|INTRODUCTION|METHOD|METHODS|" +
                                "METHODOLOGY|RESULT|RESULTS|" +
                                "DISCUSSION|CONCLUSION|CONCLUSIONS|" +
                                "ACKNOWLEDGMENT|ACKNOWLEDGMENTS|" +
                                "REFERENCES)\\s*($|\\n)"
                );

        int matchedIndex =
                matchedChunk.getChunkIndex();

        int startIndex =
                matchedIndex;

        int endIndex =
                matchedIndex;

        /*
         * ==========================================
         * STEP 1:
         * Check whether this belongs to a Practical
         * ==========================================
         */
        boolean practicalFound = false;

        for (int i = allChunks.size() - 1;
             i >= 0;
             i--) {

            DocumentChunk candidate =
                    allChunks.get(i);

            if (candidate.getChunkIndex()
                    > matchedIndex) {

                continue;
            }

            String content =
                    candidate.getContent();

            if (content == null) {
                continue;
            }

            Matcher matcher =
                    practicalPattern.matcher(
                            content
                    );

            if (matcher.find()) {

                startIndex =
                        candidate.getChunkIndex();

                practicalFound = true;

                System.out.println(
                        "TOPIC BELONGS TO PRACTICAL "
                                + matcher.group(1)
                );

                break;
            }
        }


        /*
         * ==========================================
         * STEP 2:
         * If Practical found,
         * preserve old Practical behavior
         * ==========================================
         */
        if (practicalFound) {

            for (DocumentChunk candidate
                    : allChunks) {

                if (candidate.getChunkIndex()
                        <= startIndex) {

                    continue;
                }

                String content =
                        candidate.getContent();

                if (content == null) {
                    continue;
                }

                Matcher matcher =
                        practicalPattern.matcher(
                                content
                        );

                if (matcher.find()) {

                    endIndex =
                            candidate.getChunkIndex()
                                    - 1;

                    break;
                }

                endIndex =
                        candidate.getChunkIndex();
            }

            System.out.println(
                    "TOPIC PRACTICAL RANGE = "
                            + startIndex
                            + " TO "
                            + endIndex
            );

            return chunkRepository.findChunkRange(
                    matchedChunk
                            .getDocument()
                            .getId(),
                    email,
                    startIndex,
                    endIndex
            );
        }


        /*
         * ==========================================
         * STEP 3:
         * No Practical found.
         *
         * Search backwards for a normal section
         * heading such as CONCLUSION.
         * ==========================================
         */
        String detectedHeading = null;

        for (int i = allChunks.size() - 1;
             i >= 0;
             i--) {

            DocumentChunk candidate =
                    allChunks.get(i);

            if (candidate.getChunkIndex()
                    > matchedIndex) {

                continue;
            }

            String content =
                    candidate.getContent();

            if (content == null) {
                continue;
            }

            Matcher matcher =
                    genericHeadingPattern.matcher(
                            content
                    );

            if (matcher.find()) {

                startIndex =
                        candidate.getChunkIndex();

                detectedHeading =
                        matcher.group(3)
                                .toUpperCase();

                System.out.println(
                        "TOPIC BELONGS TO SECTION = "
                                + detectedHeading
                );

                break;
            }
        }


        /*
         * ==========================================
         * STEP 4:
         * If normal heading found,
         * stop at next normal heading.
         * ==========================================
         */
        if (detectedHeading != null) {

            for (DocumentChunk candidate
                    : allChunks) {

                if (candidate.getChunkIndex()
                        <= startIndex) {

                    continue;
                }

                String content =
                        candidate.getContent();

                if (content == null) {
                    continue;
                }

                Matcher matcher =
                        genericHeadingPattern.matcher(
                                content
                        );

                if (matcher.find()) {

                    endIndex =
                            candidate.getChunkIndex()
                                    - 1;

                    break;
                }

                endIndex =
                        candidate.getChunkIndex();
            }

            /*
             * Safety limit:
             * koi heading detection fail kare to
             * bahut zyada chunks mat bhejo.
             */
            int maxGenericChunks = 5;

            if (endIndex - startIndex + 1
                    > maxGenericChunks) {

                endIndex =
                        startIndex
                                + maxGenericChunks
                                - 1;
            }

            System.out.println(
                    "TOPIC SECTION RANGE = "
                            + startIndex
                            + " TO "
                            + endIndex
            );

            return chunkRepository.findChunkRange(
                    matchedChunk
                            .getDocument()
                            .getId(),
                    email,
                    startIndex,
                    endIndex
            );
        }


        /*
         * ==========================================
         * STEP 5:
         * No heading at all.
         *
         * Just take a small local window.
         * ==========================================
         */
        startIndex =
                Math.max(
                        0,
                        matchedIndex - 1
                );

        endIndex =
                Math.min(
                        matchedIndex + 2,
                        allChunks.get(
                                allChunks.size() - 1
                        ).getChunkIndex()
                );

        System.out.println(
                "NO SECTION HEADING FOUND"
        );

        System.out.println(
                "USING LOCAL CHUNK RANGE = "
                        + startIndex
                        + " TO "
                        + endIndex
        );

        return chunkRepository.findChunkRange(
                matchedChunk
                        .getDocument()
                        .getId(),
                email,
                startIndex,
                endIndex
        );
    }

}