package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.GeminiRequest;
import com.aiforge.backend.ai.GeminiResponse;
import com.aiforge.backend.ai.Part;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import com.aiforge.backend.ai.EmbeddingRequest;
import com.aiforge.backend.ai.EmbeddingResponse;
import java.util.List;
import reactor.core.publisher.Flux;
import com.aiforge.backend.exception.ApiQuotaExceededException;
import org.springframework.http.HttpStatus;
import java.time.Duration;

@Service
public class GeminiService {

    private final WebClient webClient;

    @Value("${gemini.api.key}")
    private String apiKey;

    @Value("${gemini.api.url}")
    private String apiUrl;

    @Value("${gemini.embedding.url}")
    private String embeddingUrl;

    @Value("${gemini.backup.api.url}")
    private String backupApiUrl;

    public String generateEmbedding(String text) {

        EmbeddingRequest request =
                new EmbeddingRequest(
                        new Content(
                                "user",
                                List.of(new Part(text))
                        )
                );

        try {

            EmbeddingResponse response = webClient.post()
                    .uri(embeddingUrl)
                    .header("X-goog-api-key", apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(EmbeddingResponse.class)
                    .block();

            if (response != null
                    && response.getEmbedding() != null
                    && response.getEmbedding().getValues() != null) {

                return response.getEmbedding()
                        .getValues()
                        .toString();
            }

            throw new RuntimeException("Embedding not generated.");

        } catch (WebClientResponseException e) {

            if (e.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS) {
                throw new ApiQuotaExceededException(
                        "Gemini embedding quota exceeded. Please try again later."
                );
            }

            if (e.getStatusCode() == HttpStatus.SERVICE_UNAVAILABLE) {
                throw new RuntimeException(
                        "Gemini model is temporarily overloaded. Please try again shortly."
                );
            }

            throw e;

        } catch (Exception e) {

            throw new RuntimeException(
                    "Embedding generation failed: " + e.getMessage(),
                    e
            );
        }
    }

    public GeminiService(WebClient webClient ) {

        this.webClient = webClient;
    }

    // New Method (Conversation Context)
    public String generateResponse(List<Content> contents) {

        System.out.println("============== GEMINI HISTORY ==============");
        for (Content content : contents) {
            System.out.println("ROLE : " + content.getRole());

            for (Part part : content.getParts()) {
                System.out.println("TEXT : " + part.getText());
            }

            System.out.println("--------------------------------");
        }
        System.out.println("============================================");

        GeminiRequest request = new GeminiRequest(contents);

        StringBuilder fallbackPrompt = new StringBuilder();

        for (Content content : contents) {

            for (Part part : content.getParts()) {

                fallbackPrompt
                        .append(part.getText())
                        .append("\n");
            }
        }

        try {

            GeminiResponse response =
                    callGemini(request);
            if (response != null
                    && response.getCandidates() != null
                    && !response.getCandidates().isEmpty()) {

                return response.getCandidates()
                        .get(0)
                        .getContent()
                        .getParts()
                        .get(0)
                        .getText();
            }

            return "No response from Gemini.";

        } catch (ApiQuotaExceededException e) {

            System.out.println(
                    "GEMINI FAILED -> THROWING TO PROVIDER MANAGER"
            );

            throw e;


        } catch (WebClientResponseException e) {


            System.out.println(
                    "Gemini API error: "
                            + e.getStatusCode()
            );

            System.out.println(
                    e.getResponseBodyAsString()
            );

            throw e;

        } catch (Exception e) {

            throw new RuntimeException(
                    "Gemini response generation failed: "
                            + e.getMessage(),
                    e
            );
        }
    }

    // =============================================================
// VISION IMAGE ANALYSIS
// =============================================================

    public String generateVisionResponse(
            byte[] imageBytes,
            String mimeType,
            String prompt
    ) {

        if (
                imageBytes == null
                        || imageBytes.length == 0
        ) {

            throw new IllegalArgumentException(
                    "Image bytes are empty."
            );
        }

        if (
                mimeType == null
                        || mimeType.isBlank()
        ) {

            mimeType = "image/jpeg";
        }

        if (
                prompt == null
                        || prompt.isBlank()
        ) {

            prompt =
                    "Describe exactly what is visible in this image.";
        }

        String base64Image =
                java.util.Base64
                        .getEncoder()
                        .encodeToString(
                                imageBytes
                        );

        java.util.Map<String, Object> textPart =
                java.util.Map.of(
                        "text",
                        prompt
                );

        java.util.Map<String, Object> imageData =
                java.util.Map.of(
                        "mime_type",
                        mimeType,
                        "data",
                        base64Image
                );

        java.util.Map<String, Object> imagePart =
                java.util.Map.of(
                        "inline_data",
                        imageData
                );

        java.util.Map<String, Object> content =
                java.util.Map.of(
                        "role",
                        "user",
                        "parts",
                        java.util.List.of(
                                textPart,
                                imagePart
                        )
                );

        java.util.Map<String, Object> request =
                java.util.Map.of(
                        "contents",
                        java.util.List.of(
                                content
                        )
                );

        try {

            System.out.println(
                    "GEMINI VISION REQUEST STARTED"
            );

            GeminiResponse response;

            try {

                response = executeVisionHttpRequest(
                        apiUrl,
                        request,
                        Duration.ofSeconds(25)
                );

            } catch (RuntimeException primaryError) {

                boolean backupAvailable =
                        backupApiUrl != null
                                && !backupApiUrl.isBlank()
                                && !backupApiUrl.equals(apiUrl);

                if (
                        backupAvailable &&
                                shouldRetryVisionOnBackup(primaryError)
                ) {

                    System.out.println(
                            "GEMINI VISION PRIMARY FAILED -> USING BACKUP API"
                    );

                    System.out.println(
                            "PRIMARY FAILURE = "
                                    + primaryError.getClass().getSimpleName()
                                    + " : "
                                    + primaryError.getMessage()
                    );

                    response = executeVisionHttpRequest(
                            backupApiUrl,
                            request,
                            Duration.ofSeconds(15)
                    );

                    System.out.println(
                            "GEMINI VISION BACKUP RESPONSE RECEIVED"
                    );

                } else {

                    throw primaryError;
                }
            }

            if (
                    response != null
                            && response.getCandidates() != null
                            && !response.getCandidates().isEmpty()
                            && response
                            .getCandidates()
                            .get(0)
                            .getContent() != null
                            && response
                            .getCandidates()
                            .get(0)
                            .getContent()
                            .getParts() != null
                            && !response
                            .getCandidates()
                            .get(0)
                            .getContent()
                            .getParts()
                            .isEmpty()
            ) {

                String result =
                        response
                                .getCandidates()
                                .get(0)
                                .getContent()
                                .getParts()
                                .get(0)
                                .getText();

                System.out.println(
                        "GEMINI VISION RESPONSE = "
                                + result
                );

                return result;
            }

            throw new RuntimeException(
                    "No valid vision response from Gemini."
            );

        } catch (WebClientResponseException e) {

            System.out.println(
                    "GEMINI VISION API ERROR = "
                            + e.getStatusCode()
            );

            System.out.println(
                    e.getResponseBodyAsString()
            );

            throw e;

        } catch (Exception e) {

            System.out.println(
                    "GEMINI VISION ERROR = "
                            + e.getMessage()
            );

            throw new RuntimeException(
                    "Gemini vision analysis failed: "
                            + e.getMessage(),
                    e
            );
        }
    }


    private GeminiResponse executeVisionHttpRequest(
            String endpoint,
            java.util.Map<String, Object> request,
            Duration timeout
    ) {

        return webClient.post()
                .uri(endpoint)
                .header(
                        "X-goog-api-key",
                        apiKey
                )
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .retrieve()
                .bodyToMono(GeminiResponse.class)
                .timeout(timeout)
                .block();
    }


    private boolean shouldRetryVisionOnBackup(
            Throwable error
    ) {

        Throwable current = error;

        while (current != null) {

            if (
                    current instanceof WebClientResponseException responseError
            ) {

                int status =
                        responseError.getStatusCode().value();

                if (
                        status == 408 ||
                                status == 429 ||
                                status >= 500
                ) {
                    return true;
                }
            }

            if (
                    current instanceof java.util.concurrent.TimeoutException ||
                            current instanceof org.springframework.web.reactive.function.client.WebClientRequestException ||
                            current instanceof java.net.ConnectException ||
                            current instanceof java.net.SocketTimeoutException
            ) {
                return true;
            }

            current = current.getCause();
        }

        return false;
    }

    // =============================================================
// VISION ANNOTATION ANALYSIS
// =============================================================

    public String generateVisionAnnotations(
            byte[] imageBytes,
            String mimeType,
            String prompt
    ) {

        if (
                imageBytes == null
                        || imageBytes.length == 0
        ) {

            throw new IllegalArgumentException(
                    "Image bytes are empty."
            );
        }

        if (
                mimeType == null
                        || mimeType.isBlank()
        ) {

            mimeType = "image/jpeg";
        }

        if (
                prompt == null
                        || prompt.isBlank()
        ) {

            prompt =
                    "Identify important visible objects and return their coordinates.";
        }

        String base64Image =
                java.util.Base64
                        .getEncoder()
                        .encodeToString(
                                imageBytes
                        );

        java.util.Map<String, Object> textPart =
                java.util.Map.of(
                        "text",
                        prompt
                );

        java.util.Map<String, Object> imageData =
                java.util.Map.of(
                        "mime_type",
                        mimeType,
                        "data",
                        base64Image
                );

        java.util.Map<String, Object> imagePart =
                java.util.Map.of(
                        "inline_data",
                        imageData
                );

        java.util.Map<String, Object> content =
                java.util.Map.of(
                        "role",
                        "user",
                        "parts",
                        java.util.List.of(
                                textPart,
                                imagePart
                        )
                );

        java.util.Map<String, Object> request =
                java.util.Map.of(
                        "contents",
                        java.util.List.of(
                                content
                        )
                );

        try {

            System.out.println(
                    "GEMINI VISION ANNOTATION REQUEST STARTED"
            );

            GeminiResponse response;

            try {

                response = executeVisionHttpRequest(
                        apiUrl,
                        request,
                        Duration.ofSeconds(25)
                );

            } catch (RuntimeException primaryError) {

                boolean backupAvailable =
                        backupApiUrl != null
                                && !backupApiUrl.isBlank()
                                && !backupApiUrl.equals(apiUrl);

                if (
                        backupAvailable &&
                                shouldRetryVisionOnBackup(primaryError)
                ) {

                    System.out.println(
                            "GEMINI VISION PRIMARY FAILED -> USING BACKUP API"
                    );

                    System.out.println(
                            "PRIMARY FAILURE = "
                                    + primaryError.getClass().getSimpleName()
                                    + " : "
                                    + primaryError.getMessage()
                    );

                    response = executeVisionHttpRequest(
                            backupApiUrl,
                            request,
                            Duration.ofSeconds(15)
                    );

                    System.out.println(
                            "GEMINI VISION BACKUP RESPONSE RECEIVED"
                    );

                } else {

                    throw primaryError;
                }
            }

            if (
                    response != null
                            && response.getCandidates() != null
                            && !response.getCandidates().isEmpty()
                            && response
                            .getCandidates()
                            .get(0)
                            .getContent() != null
                            && response
                            .getCandidates()
                            .get(0)
                            .getContent()
                            .getParts() != null
                            && !response
                            .getCandidates()
                            .get(0)
                            .getContent()
                            .getParts()
                            .isEmpty()
            ) {

                String result =
                        response
                                .getCandidates()
                                .get(0)
                                .getContent()
                                .getParts()
                                .get(0)
                                .getText();

                System.out.println(
                        "GEMINI VISION ANNOTATION RESPONSE = "
                                + result
                );

                return result;
            }

            throw new RuntimeException(
                    "No valid vision annotation response from Gemini."
            );

        } catch (WebClientResponseException e) {

            System.out.println(
                    "GEMINI VISION ANNOTATION API ERROR = "
                            + e.getStatusCode()
            );

            System.out.println(
                    e.getResponseBodyAsString()
            );

            throw e;

        } catch (Exception e) {

            System.out.println(
                    "GEMINI VISION ANNOTATION ERROR = "
                            + e.getMessage()
            );

            throw new RuntimeException(
                    "Gemini vision annotation analysis failed: "
                            + e.getMessage(),
                    e
            );
        }
    }

    public String generateTitle(String prompt) {

        if (prompt == null || prompt.isBlank()) {
            return "New Chat";
        }

        String cleaned =
                prompt
                        .replaceAll("\\s+", " ")
                        .trim();

        String[] words = cleaned.split(" ");

        StringBuilder title =
                new StringBuilder();

        int maxWords = Math.min(words.length, 5);

        for (int i = 0; i < maxWords; i++) {

            if (i > 0) {
                title.append(" ");
            }

            title.append(words[i]);
        }

        return title.toString();
    }
    public Flux<String> generateStreamingResponse(String prompt) {

        GeminiRequest request =
                new GeminiRequest(
                        List.of(
                                new Content(
                                        "user",
                                        List.of(
                                                new Part(prompt)
                                        )
                                )
                        )
                );

        return webClient.post()
                .uri(apiUrl + "?alt=sse")
                .header("X-goog-api-key", apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .retrieve()
                .onStatus(
                        status -> status == HttpStatus.TOO_MANY_REQUESTS,
                        response ->
                                response.bodyToMono(String.class)
                                        .map(body ->
                                                new ApiQuotaExceededException(
                                                        "Gemini streaming quota exceeded. Please try again later."
                                                )
                                        )
                )
                .bodyToFlux(String.class);


    }

    // Old Method (Single Prompt)
    public String generateResponse(String prompt) {



        return generateResponse(
                List.of(
                        new Content(
                                "user",
                                List.of(
                                        new Part(prompt)
                                )
                        )
                )
        );
    }

    private GeminiResponse callGemini(GeminiRequest request) {

        int maxAttempts = 1;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {

            try {

                System.out.println(
                        "GEMINI ATTEMPT = "
                                + attempt
                                + "/"
                                + maxAttempts
                );


                GeminiResponse response =
                        webClient.post()
                                .uri(apiUrl)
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
                                        GeminiResponse.class
                                )
                                .timeout(
                                        Duration.ofSeconds(5)
                                )
                                .block();


                if (
                        response != null
                                && response.getCandidates() != null
                                && !response.getCandidates().isEmpty()
                ) {

                    return response;
                }


                throw new RuntimeException(
                        "No response from Gemini."
                );

            }

            // =====================================================
            // HTTP ERRORS
            // =====================================================
            catch (WebClientResponseException e) {


                // =================================================
                // 429 - QUOTA / RATE LIMIT
                // =================================================

                if (
                        e.getStatusCode()
                                == HttpStatus.TOO_MANY_REQUESTS
                ) {

                    System.out.println(
                            "Gemini quota/rate limit reached (429)."
                    );

                    System.out.println(
                            "Skipping Gemini retries -> switching to fallback."
                    );


                    throw new ApiQuotaExceededException(
                            "Gemini quota is exhausted."
                    );
                }


                // =================================================
                // 503 - SERVICE UNAVAILABLE
                // =================================================

                if (
                        e.getStatusCode()
                                == HttpStatus.SERVICE_UNAVAILABLE
                ) {

                    System.out.println(
                            "Gemini temporary error: "
                                    + e.getStatusCode()
                    );


                    if (attempt < maxAttempts) {

                        long delay;


                        if (attempt == 1) {

                            delay = 3000;

                        } else {

                            delay = 6000;
                        }


                        System.out.println(
                                "Retrying Gemini after "
                                        + delay
                                        + " ms..."
                        );


                        try {

                            Thread.sleep(
                                    delay
                            );

                        } catch (
                                InterruptedException interruptedException
                        ) {

                            Thread.currentThread()
                                    .interrupt();


                            throw new RuntimeException(
                                    "Gemini retry interrupted.",
                                    interruptedException
                            );
                        }


                        continue;
                    }


                    throw new ApiQuotaExceededException(
                            "Gemini is temporarily unavailable."
                    );
                }


                // =================================================
                // OTHER HTTP ERRORS
                // =================================================

                System.out.println(
                        "Gemini API error: "
                                + e.getStatusCode()
                );


                System.out.println(
                        e.getResponseBodyAsString()
                );


                throw e;
            }


            // =====================================================
            // TIMEOUT / CONNECTION / OTHER ERRORS
            // =====================================================
            catch (Exception e) {

                System.out.println(
                        "GEMINI REQUEST FAILED OR TIMED OUT = "
                                + e.getClass().getSimpleName()
                                + " : "
                                + e.getMessage()
                );


                if (attempt < maxAttempts) {

                    System.out.println(
                            "Retrying Gemini after timeout/error..."
                    );


                    try {

                        Thread.sleep(
                                2000
                        );

                    } catch (
                            InterruptedException interruptedException
                    ) {

                        Thread.currentThread()
                                .interrupt();


                        throw new RuntimeException(
                                "Gemini retry interrupted.",
                                interruptedException
                        );
                    }


                    continue;
                }


                throw new ApiQuotaExceededException(
                        "Gemini is temporarily unavailable or timed out."
                );
            }
        }


        throw new ApiQuotaExceededException(
                "Gemini service failed after all retry attempts."
        );
    }


// =============================================================
// END OF GEMINI SERVICE
// =============================================================

}


