package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.EmbeddingRequest;
import com.aiforge.backend.ai.EmbeddingResponse;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.dto.GeneratedEmbedding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class EmbeddingService {

    private final WebClient webClient;

    @Value("${gemini.api.key}")
    private String apiKey;

    @Value("${gemini.embedding.url}")
    private String embeddingUrl;

    @Value("${gemini.embedding.output-dimensions:3072}")
    private int outputDimensions;

    private final Map<String, List<Double>> embeddingCache =
            new ConcurrentHashMap<>();

    private final Map<String, float[]> normalized1536EmbeddingCache =
            new ConcurrentHashMap<>();

    public EmbeddingService(WebClient webClient) {
        this.webClient = webClient;
    }

    public GeneratedEmbedding generateCompleteEmbedding(
            String text
    ) {

        List<Double> values =
                generateEmbedding(text);

        String vectorString =
                values.stream()
                        .map(String::valueOf)
                        .collect(
                                Collectors.joining(
                                        ",",
                                        "[",
                                        "]"
                                )
                        );

        float[] floatArray =
                new float[values.size()];

        for (int i = 0; i < values.size(); i++) {

            floatArray[i] =
                    values.get(i).floatValue();
        }

        return new GeneratedEmbedding(
                values,
                vectorString,
                floatArray
        );
    }

    public List<GeneratedEmbedding> generateCompleteEmbeddings(
            List<String> texts
    ) {

        if (texts == null || texts.isEmpty()) {
            return new ArrayList<>();
        }

        final int batchSize = 50;
        final int maxRetries = 6;
        final long initialBackoffMs = 1000L;
        final long maxBackoffMs = 30000L;

        List<GeneratedEmbedding> allEmbeddings =
                new ArrayList<>();

        String batchEmbeddingUrl =
                embeddingUrl.replace(
                        ":embedContent",
                        ":batchEmbedContents"
                );

        for (
                int start = 0;
                start < texts.size();
                start += batchSize
        ) {

            int end =
                    Math.min(
                            start + batchSize,
                            texts.size()
                    );

            List<String> batch =
                    texts.subList(
                            start,
                            end
                    );

            List<HashMap<String, Object>> requests =
                    new ArrayList<>();

            for (String text : batch) {

                String normalizedText =
                        text == null
                                ? ""
                                : text.trim()
                                .replaceAll(
                                        "\\s+",
                                        " "
                                );

                HashMap<String, Object> content =
                        new HashMap<>();

                content.put(
                        "parts",
                        List.of(
                                Map.of(
                                        "text",
                                        normalizedText
                                )
                        )
                );

                HashMap<String, Object> request =
                        new HashMap<>();

                request.put(
                        "model",
                        "models/gemini-embedding-001"
                );

                request.put(
                        "content",
                        content
                );

                requests.add(request);
            }

            HashMap<String, Object> body =
                    new HashMap<>();

            body.put(
                    "requests",
                    requests
            );

            Map<?, ?> response = null;

            // =====================================================
            // BATCH REQUEST + EXPONENTIAL BACKOFF
            // =====================================================

            for (
                    int attempt = 0;
                    attempt <= maxRetries;
                    attempt++
            ) {

                try {

                    response =
                            webClient.post()
                                    .uri(batchEmbeddingUrl)
                                    .header(
                                            "X-goog-api-key",
                                            apiKey
                                    )
                                    .contentType(
                                            MediaType.APPLICATION_JSON
                                    )
                                    .bodyValue(body)
                                    .retrieve()
                                    .bodyToMono(Map.class)
                                    .block();

                    break;

                } catch (
                        WebClientResponseException.TooManyRequests e
                ) {

                    String responseBody =
                            e.getResponseBodyAsString();

                    System.out.println(
                            "===================================="
                    );

                    System.out.println(
                            "GEMINI EMBEDDING 429"
                    );

                    System.out.println(
                            "BATCH RANGE = "
                                    + start
                                    + "-"
                                    + (end - 1)
                    );

                    System.out.println(
                            "RETRY ATTEMPT = "
                                    + (attempt + 1)
                                    + "/"
                                    + maxRetries
                    );

                    System.out.println(
                            "BODY = "
                                    + responseBody
                    );

                    System.out.println(
                            "===================================="
                    );

                    String lowerBody =
                            responseBody == null
                                    ? ""
                                    : responseBody.toLowerCase();

                    // Daily quota exhausted.
                    // Waiting/retrying will not solve this.
                    if (
                            lowerBody.contains(
                                    "quota_exceeded"
                            )
                                    || lowerBody.contains(
                                    "daily quota"
                            )
                    ) {

                        throw new RuntimeException(
                                "Gemini embedding daily quota exceeded.",
                                e
                        );
                    }

                    if (attempt >= maxRetries) {

                        throw e;
                    }

                    long exponentialDelay =
                            Math.min(
                                    maxBackoffMs,
                                    initialBackoffMs
                                            * (1L << attempt)
                            );

                    long jitter =
                            ThreadLocalRandom.current()
                                    .nextLong(
                                            0,
                                            500
                                    );

                    long waitTime =
                            Math.min(
                                    maxBackoffMs,
                                    exponentialDelay
                                            + jitter
                            );

                    System.out.println(
                            "WAITING BEFORE RETRY = "
                                    + waitTime
                                    + " ms"
                    );

                    try {

                        Thread.sleep(
                                waitTime
                        );

                    } catch (
                            InterruptedException interruptedException
                    ) {

                        Thread.currentThread()
                                .interrupt();

                        throw new RuntimeException(
                                "Embedding retry interrupted.",
                                interruptedException
                        );
                    }

                } catch (
                        WebClientResponseException e
                ) {

                    throw e;
                }
            }

            if (response == null) {

                throw new RuntimeException(
                        "Batch embedding response was null."
                );
            }

            Object embeddingsObject =
                    response.get(
                            "embeddings"
                    );

            if (
                    !(embeddingsObject instanceof List<?> embeddingsList)
            ) {

                throw new RuntimeException(
                        "Batch embedding response did not contain embeddings."
                );
            }

            if (
                    embeddingsList.size()
                            != batch.size()
            ) {

                throw new RuntimeException(
                        "Batch embedding count mismatch. Expected "
                                + batch.size()
                                + " but received "
                                + embeddingsList.size()
                );
            }

            for (Object item : embeddingsList) {

                if (
                        !(item instanceof Map<?, ?> embeddingMap)
                ) {

                    throw new RuntimeException(
                            "Invalid batch embedding item."
                    );
                }

                Object valuesObject =
                        embeddingMap.get(
                                "values"
                        );

                if (
                        !(valuesObject instanceof List<?> valuesList)
                ) {

                    throw new RuntimeException(
                            "Batch embedding values missing."
                    );
                }

                List<Double> values =
                        new ArrayList<>();

                for (Object value : valuesList) {

                    values.add(
                            ((Number) value).doubleValue()
                    );
                }

                String vectorString =
                        values.stream()
                                .map(String::valueOf)
                                .collect(
                                        Collectors.joining(
                                                ",",
                                                "[",
                                                "]"
                                        )
                                );

                float[] floatArray =
                        new float[values.size()];

                for (
                        int i = 0;
                        i < values.size();
                        i++
                ) {

                    floatArray[i] =
                            values.get(i)
                                    .floatValue();
                }

                allEmbeddings.add(
                        new GeneratedEmbedding(
                                values,
                                vectorString,
                                floatArray
                        )
                );
            }

            System.out.println(
                    "BATCH EMBEDDINGS GENERATED = "
                            + batch.size()
                            + " | RANGE = "
                            + start
                            + "-"
                            + (end - 1)
            );
        }

        return allEmbeddings;
    }

    private List<Double> generateEmbedding(
            String text
    ) {

        String normalizedText =
                text == null
                        ? ""
                        : text.trim()
                        .replaceAll(
                                "\\s+",
                                " "
                        );

        String cacheKey =
                outputDimensions
                        + ":"
                        + normalizedText;

        List<Double> cachedEmbedding =
                embeddingCache.get(cacheKey);

        if (cachedEmbedding != null) {

            System.out.println(
                    "EMBEDDING CACHE HIT"
            );

            return cachedEmbedding;
        }

        EmbeddingRequest request =
                new EmbeddingRequest(
                        new Content(
                                "user",
                                List.of(
                                        new Part(
                                                normalizedText
                                        )
                                )
                        ),
                        outputDimensions
                );

        try {

            long embeddingHttpStart =
                    System.nanoTime();

            EmbeddingResponse response =
                    webClient.post()
                            .uri(embeddingUrl)
                            .header(
                                    "X-goog-api-key",
                                    apiKey
                            )
                            .contentType(
                                    MediaType.APPLICATION_JSON
                            )
                            .bodyValue(request)
                            .retrieve()
                            .bodyToMono(
                                    EmbeddingResponse.class
                            )
                            .block();

            long embeddingHttpTimeMs =
                    (
                            System.nanoTime()
                                    - embeddingHttpStart
                    )
                            / 1_000_000;

            System.out.println(
                    "EMBEDDING HTTP TIME = "
                            + embeddingHttpTimeMs
                            + " ms"
            );

            if (
                    response != null
                            && response.getEmbedding() != null
                            && response.getEmbedding().getValues() != null
            ) {

                List<Double> values =
                        response.getEmbedding()
                                .getValues();

                System.out.println(
                        "Embedding size = "
                                + values.size()
                );

                embeddingCache.put(
                        cacheKey,
                        values
                );

                return values;
            }

            throw new RuntimeException(
                    "Embedding generation failed."
            );

        } catch (
                WebClientResponseException e
        ) {

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "STATUS = "
                            + e.getStatusCode()
            );

            System.out.println(
                    "BODY = "
            );

            System.out.println(
                    e.getResponseBodyAsString()
            );

            System.out.println(
                    "===================================="
            );

            throw e;
        }
    }

    private List<Double> generateEmbeddingWithDimensions(
            String text,
            int dimensions
    ) {

        String normalizedText =
                text == null
                        ? ""
                        : text.trim()
                        .replaceAll(
                                "\\s+",
                                " "
                        );

        EmbeddingRequest request =
                new EmbeddingRequest(
                        new Content(
                                "user",
                                List.of(
                                        new Part(
                                                normalizedText
                                        )
                                )
                        ),
                        dimensions
                );

        try {

            long start =
                    System.nanoTime();

            EmbeddingResponse response =
                    webClient.post()
                            .uri(embeddingUrl)
                            .header(
                                    "X-goog-api-key",
                                    apiKey
                            )
                            .contentType(
                                    MediaType.APPLICATION_JSON
                            )
                            .bodyValue(request)
                            .retrieve()
                            .bodyToMono(
                                    EmbeddingResponse.class
                            )
                            .block();

            long timeMs =
                    (
                            System.nanoTime()
                                    - start
                    )
                            / 1_000_000;

            if (
                    response != null
                            && response.getEmbedding() != null
                            && response.getEmbedding().getValues() != null
            ) {

                List<Double> values =
                        response.getEmbedding()
                                .getValues();
                System.out.println(
                        "EMBEDDING DIMENSIONS = "
                                + values.size()
                );

                System.out.println(
                        "EMBEDDING HTTP TIME = "
                                + timeMs
                                + " ms"
                );

                return values;
            }

            throw new RuntimeException(
                    "Embedding generation failed."
            );

        } catch (
                WebClientResponseException e
        ) {

            System.out.println(
                    "EMBEDDING STATUS = "
                            + e.getStatusCode()
            );

            System.out.println(
                    "EMBEDDING BODY = "
                            + e.getResponseBodyAsString()
            );

            throw e;
        }
    }

    public float[] generateNormalizedEmbedding1536(
            String text
    ) {

        String normalizedText =
                text == null
                        ? ""
                        : text.trim()
                        .replaceAll(
                                "\\s+",
                                " "
                        );

        String cacheKey =
                "1536:"
                        + normalizedText;

        float[] cachedVector =
                normalized1536EmbeddingCache
                        .get(cacheKey);

        if (cachedVector != null) {

            System.out.println(
                    "1536 EMBEDDING CACHE HIT"
            );

            return cachedVector;
        }

        List<Double> values =
                generateEmbeddingWithDimensions(
                        normalizedText,
                        1536
                );

        double sum =
                values.stream()
                        .mapToDouble(
                                value ->
                                        value * value
                        )
                        .sum();

        double norm =
                Math.sqrt(sum);

        if (norm == 0.0) {

            throw new RuntimeException(
                    "1536 embedding normalization failed: zero vector."
            );
        }

        float[] normalized =
                new float[values.size()];

        for (
                int i = 0;
                i < values.size();
                i++
        ) {

            normalized[i] =
                    (float) (
                            values.get(i)
                                    / norm
                    );
        }

        normalized1536EmbeddingCache.put(
                cacheKey,
                normalized
        );

        return normalized;
    }

    public String generateNormalizedEmbeddingVector1536(
            String text
    ) {

        float[] vector =
                generateNormalizedEmbedding1536(
                        text
                );

        StringBuilder vectorString =
                new StringBuilder(
                        "["
                );

        for (
                int i = 0;
                i < vector.length;
                i++
        ) {

            if (i > 0) {

                vectorString.append(
                        ","
                );
            }

            vectorString.append(
                    vector[i]
            );
        }

        vectorString.append(
                "]"
        );

        return vectorString.toString();
    }
}