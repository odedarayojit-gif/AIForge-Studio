package com.aiforge.backend.ai.provider;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.router.AITaskRouter;
import com.aiforge.backend.ai.router.AITaskType;
import com.aiforge.backend.service.CohereService;
import com.aiforge.backend.service.GroqService;
import com.aiforge.backend.service.NvidiaService;
import com.aiforge.backend.service.OllamaService;
import com.aiforge.backend.service.XKiroService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class AIProviderManagerTest {

    @Test
    void shouldPutProviderOnCooldownAfterRateLimit() throws Exception {

        GeminiProvider geminiProvider =
                mock(GeminiProvider.class);

        OpenRouterProvider openRouterProvider =
                mock(OpenRouterProvider.class);

        GroqService groqService =
                mock(GroqService.class);

        NvidiaService nvidiaService =
                mock(NvidiaService.class);

        OllamaService ollamaService =
                mock(OllamaService.class);

        XKiroService xKiroService =
                mock(XKiroService.class);

        CohereService cohereService =
                mock(CohereService.class);

        AITaskRouter aiTaskRouter =
                mock(AITaskRouter.class);

        when(
                openRouterProvider.generateResponse(
                        anyList()
                )
        ).thenThrow(
                new RuntimeException(
                        "429 TOO_MANY_REQUESTS rate limit exceeded"
                )
        );

        when(
                groqService.generateFinalResponse(
                        anyString()
                )
        ).thenReturn(
                "Groq response"
        );

        AIProviderManager manager =
                new AIProviderManager(
                        geminiProvider,
                        openRouterProvider,
                        groqService,
                        nvidiaService,
                        ollamaService,
                        xKiroService,
                        cohereService,
                        aiTaskRouter
                );

        List<Content> contents =
                List.of(
                        new Content(
                                "user",
                                List.of(
                                        new Part(
                                                "test request"
                                        )
                                )
                        )
                );

        String firstResponse =
                manager.generateResponse(
                        contents,
                        AITaskType.SIMPLE
                );

        assertEquals(
                "Groq response",
                firstResponse
        );

        verify(
                openRouterProvider,
                times(1)
        ).generateResponse(
                anyList()
        );

        String secondResponse =
                manager.generateResponse(
                        contents,
                        AITaskType.SIMPLE
                );

        assertEquals(
                "Groq response",
                secondResponse
        );

        verify(
                openRouterProvider,
                times(1)
        ).generateResponse(
                anyList()
        );
    }


    @Test
    void shouldUseOneHourProviderCooldown() throws Exception {

        Field field =
                AIProviderManager.class.getDeclaredField(
                        "PROVIDER_COOLDOWN_MILLIS"
                );

        field.setAccessible(true);

        long cooldownMillis =
                field.getLong(null);

        assertEquals(
                60L * 60L * 1000L,
                cooldownMillis
        );
    }


    @Test
    void shouldNotPutProviderOnCooldownForNormalFailure()
            throws Exception {

        GeminiProvider geminiProvider =
                mock(GeminiProvider.class);

        OpenRouterProvider openRouterProvider =
                mock(OpenRouterProvider.class);

        GroqService groqService =
                mock(GroqService.class);

        NvidiaService nvidiaService =
                mock(NvidiaService.class);

        OllamaService ollamaService =
                mock(OllamaService.class);

        XKiroService xKiroService =
                mock(XKiroService.class);

        CohereService cohereService =
                mock(CohereService.class);

        AITaskRouter aiTaskRouter =
                mock(AITaskRouter.class);

        when(
                openRouterProvider.generateResponse(
                        anyList()
                )
        ).thenThrow(
                new RuntimeException(
                        "Temporary connection failure"
                )
        );

        when(
                groqService.generateFinalResponse(
                        anyString()
                )
        ).thenReturn(
                "Groq response"
        );

        AIProviderManager manager =
                new AIProviderManager(
                        geminiProvider,
                        openRouterProvider,
                        groqService,
                        nvidiaService,
                        ollamaService,
                        xKiroService,
                        cohereService,
                        aiTaskRouter
                );

        List<Content> contents =
                List.of(
                        new Content(
                                "user",
                                List.of(
                                        new Part(
                                                "test request"
                                        )
                                )
                        )
                );

        manager.generateResponse(
                contents,
                AITaskType.SIMPLE
        );

        Field cooldownField =
                AIProviderManager.class.getDeclaredField(
                        "providerCooldownUntil"
                );

        cooldownField.setAccessible(true);

        @SuppressWarnings("unchecked")
        Map<String, Long> cooldownMap =
                (Map<String, Long>)
                        cooldownField.get(
                                manager
                        );

        assertTrue(
                !cooldownMap.containsKey(
                        "OPENROUTER"
                )
        );
    }
    @Test
    void shouldFallbackToCohereWhenAllPreviousProvidersFail() {

        GeminiProvider geminiProvider =
                mock(GeminiProvider.class);

        OpenRouterProvider openRouterProvider =
                mock(OpenRouterProvider.class);

        GroqService groqService =
                mock(GroqService.class);

        NvidiaService nvidiaService =
                mock(NvidiaService.class);

        OllamaService ollamaService =
                mock(OllamaService.class);

        XKiroService xKiroService =
                mock(XKiroService.class);

        CohereService cohereService =
                mock(CohereService.class);

        AITaskRouter aiTaskRouter =
                mock(AITaskRouter.class);

        when(
                openRouterProvider.generateResponse(
                        anyList()
                )
        ).thenThrow(
                new RuntimeException(
                        "OpenRouter unavailable"
                )
        );

        when(
                groqService.generateFinalResponse(
                        anyString()
                )
        ).thenThrow(
                new RuntimeException(
                        "Groq unavailable"
                )
        );

        when(
                nvidiaService.generateResponse(
                        anyString()
                )
        ).thenThrow(
                new RuntimeException(
                        "NVIDIA unavailable"
                )
        );

        when(
                geminiProvider.generateResponse(
                        anyList()
                )
        ).thenThrow(
                new RuntimeException(
                        "Gemini unavailable"
                )
        );

        when(
                xKiroService.generateResponse(
                        anyString()
                )
        ).thenThrow(
                new RuntimeException(
                        "xKiro unavailable"
                )
        );

        when(
                cohereService.generateResponse(
                        anyString()
                )
        ).thenReturn(
                "Cohere fallback response"
        );

        AIProviderManager manager =
                new AIProviderManager(
                        geminiProvider,
                        openRouterProvider,
                        groqService,
                        nvidiaService,
                        ollamaService,
                        xKiroService,
                        cohereService,
                        aiTaskRouter
                );

        List<Content> contents =
                List.of(
                        new Content(
                                "user",
                                List.of(
                                        new Part(
                                                "test fallback"
                                        )
                                )
                        )
                );

        String response =
                manager.generateResponse(
                        contents,
                        AITaskType.SIMPLE
                );

        assertEquals(
                "Cohere fallback response",
                response
        );

        verify(
                openRouterProvider,
                times(1)
        ).generateResponse(
                anyList()
        );

        verify(
                groqService,
                times(1)
        ).generateFinalResponse(
                anyString()
        );

        verify(
                nvidiaService,
                times(1)
        ).generateResponse(
                anyString()
        );

        verify(
                geminiProvider,
                times(1)
        ).generateResponse(
                anyList()
        );

        verify(
                xKiroService,
                times(1)
        ).generateResponse(
                anyString()
        );

        verify(
                cohereService,
                times(1)
        ).generateResponse(
                anyString()
        );
    }
}