package com.aiforge.backend.service;

import com.aiforge.backend.entity.UserLanguageProfile;
import com.aiforge.backend.repository.UserLanguageProfileRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

@Service
public class UserLanguageProfileService {

    private final UserLanguageProfileRepository profileRepository;

    public UserLanguageProfileService(
            UserLanguageProfileRepository profileRepository
    ) {
        this.profileRepository = profileRepository;
    }

    public void recordLanguage(
            String userEmail,
            LanguageDetectionService.LanguageDetectionResult result
    ) {

        if (userEmail == null
                || userEmail.isBlank()
                || result == null) {
            return;
        }

        UserLanguageProfile profile =
                profileRepository
                        .findByUserEmail(userEmail)
                        .orElseGet(
                                () -> new UserLanguageProfile(
                                        userEmail
                                )
                        );

        Map<String, Integer> statistics =
                parseStatistics(
                        profile.getLanguageStatistics()
                );

        String language =
                result.getLanguage();

        if (language == null
                || language.isBlank()
                || "unknown".equalsIgnoreCase(language)
                || result.getConfidence() < 0.80) {
            return;
        }

        statistics.merge(
                language.toLowerCase(),
                1,
                Integer::sum
        );

        profile.setLanguageStatistics(
                serializeStatistics(statistics)
        );

        profile.setTotalMessages(
                profile.getTotalMessages() + 1
        );

        profile.setLastDetectedLanguage(
                language
        );

        profile.setLastDetectedScript(
                result.getScript()
        );

        profile.setLastDetectedStyle(
                result.getStyle()
        );

        String preferredLanguage =
                determinePreferredLanguage(
                        statistics
                );

        profile.setPreferredLanguage(
                preferredLanguage
        );

        profile.setPreferredScript(
                result.getScript()
        );

        profile.setPreferredStyle(
                result.getStyle()
        );

        profile.setUpdatedAt(
                LocalDateTime.now()
        );

        profileRepository.save(profile);
    }

    public UserLanguageProfile getProfile(
            String userEmail
    ) {

        if (userEmail == null
                || userEmail.isBlank()) {
            return null;
        }

        return profileRepository
                .findByUserEmail(userEmail)
                .orElse(null);
    }

    private Map<String, Integer> parseStatistics(
            String statistics
    ) {

        Map<String, Integer> result =
                new HashMap<>();

        if (statistics == null
                || statistics.isBlank()
                || "{}".equals(statistics.trim())) {
            return result;
        }

        String value =
                statistics
                        .trim()
                        .replace("{", "")
                        .replace("}", "");

        if (value.isBlank()) {
            return result;
        }

        String[] entries =
                value.split(",");

        for (String entry : entries) {

            String[] pair =
                    entry.split(":", 2);

            if (pair.length != 2) {
                continue;
            }

            String language =
                    pair[0]
                            .trim()
                            .replace("\"", "");

            try {

                int count =
                        Integer.parseInt(
                                pair[1].trim()
                        );

                result.put(
                        language,
                        count
                );

            } catch (NumberFormatException ignored) {
            }
        }

        return result;
    }

    private String serializeStatistics(
            Map<String, Integer> statistics
    ) {

        StringBuilder result =
                new StringBuilder();

        result.append("{");

        boolean first = true;

        for (
                Map.Entry<String, Integer> entry :
                statistics.entrySet()
        ) {

            if (!first) {
                result.append(",");
            }

            result.append("\"")
                    .append(entry.getKey())
                    .append("\":")
                    .append(entry.getValue());

            first = false;
        }

        result.append("}");

        return result.toString();
    }

    private String determinePreferredLanguage(
            Map<String, Integer> statistics
    ) {

        String preferred =
                "unknown";

        int highestCount =
                0;

        for (
                Map.Entry<String, Integer> entry :
                statistics.entrySet()
        ) {

            if (entry.getValue() > highestCount) {

                highestCount =
                        entry.getValue();

                preferred =
                        entry.getKey();
            }
        }

        return preferred;
    }
}