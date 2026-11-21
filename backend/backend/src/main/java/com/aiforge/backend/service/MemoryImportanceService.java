package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Set;

@Service
public class MemoryImportanceService {

    private static final Set<String> MEMORY_KEYWORDS = Set.of(
            "my name",
            "mera naam",
            "my favorite",
            "my favourite",
            "mera favorite",
            "meri favorite",
            "i like",
            "i love",
            "i prefer",
            "i dislike",
            "i hate",
            "i am working on",
            "i'm working on",
            "my project",
            "my goal",
            "my skill",
            "my college",
            "my job",
            "remember that",
            "i study",
            "i am studying",
            "i learn",
            "i am learning",
            "i use",
            "i work with",
            "i have experience",
            "i know",
            "my experience",
            "my background",
            "my university",
            "my university name",
            "meri university",
            "mera college",
            "mai seekh raha",
            "main seekh raha",
            "main bana raha",
            "mai bana raha"
    );

    public boolean shouldSave(String message) {

        if (message == null || message.isBlank()) {
            return false;
        }

        String normalizedMessage =
                message.trim().toLowerCase(Locale.ROOT);

        if (normalizedMessage.endsWith("?")
                || normalizedMessage.startsWith("do you know ")
                || normalizedMessage.startsWith("what is ")
                || normalizedMessage.startsWith("what's ")
                || normalizedMessage.startsWith("mera naam kya ")
                || normalizedMessage.startsWith("mera kya ")
                || normalizedMessage.startsWith("meri kya ")
                || normalizedMessage.startsWith("what do you know about ")
                || normalizedMessage.startsWith("have i ")
                || normalizedMessage.startsWith("did i ")) {
            return false;
        }

        // Bahut chhote aur common messages permanent memory nahi honge
        if (normalizedMessage.length() < 8) {
            return false;
        }

        if (normalizedMessage.equals("thank you")
                || normalizedMessage.equals("thanks")
                || normalizedMessage.equals("hello")
                || normalizedMessage.equals("hi")
                || normalizedMessage.equals("okay")
                || normalizedMessage.equals("ok")) {

            return false;
        }

        return MEMORY_KEYWORDS.stream()
                .anyMatch(normalizedMessage::contains);
    }

    public String detectMemoryType(String message) {

        if (message == null || message.isBlank()) {
            return "GENERAL";
        }

        String normalizedMessage =
                message.trim().toLowerCase(Locale.ROOT);

        if (normalizedMessage.contains(
                "first word of my name")) {
            return "NAME_FIRST_WORD";
        }

        if (normalizedMessage.contains("spelling")) {
            return "NAME_SPELLING";
        }

        if (normalizedMessage.contains("my name")
                || normalizedMessage.contains("mera naam")
                || normalizedMessage.contains("meri naam")) {
            return "USER_NAME";
        }

        if (normalizedMessage.contains("my favorite")
                || normalizedMessage.contains("my favourite")
                || normalizedMessage.contains("mera favorite")
                || normalizedMessage.contains("meri favorite")
                || normalizedMessage.contains("i like")
                || normalizedMessage.contains("i love")
                || normalizedMessage.contains("i prefer")
                || normalizedMessage.contains("i dislike")
                || normalizedMessage.contains("i hate")) {
            return "USER_PREFERENCE";
        }

        if (normalizedMessage.contains("my project")
                || normalizedMessage.contains("i am working on")
                || normalizedMessage.contains("i'm working on")
                || normalizedMessage.contains("main bana raha")
                || normalizedMessage.contains("mai bana raha")) {
            return "USER_PROJECT";
        }

        if (normalizedMessage.contains("my goal")) {
            return "USER_GOAL";
        }

        if (normalizedMessage.contains("my skill")
                || normalizedMessage.contains("i learn")
                || normalizedMessage.contains("i am learning")
                || normalizedMessage.contains("i have experience")
                || normalizedMessage.contains("my experience")) {
            return "USER_SKILL";
        }

        if (normalizedMessage.contains("my college")
                || normalizedMessage.contains("my university")
                || normalizedMessage.contains("i study")
                || normalizedMessage.contains("i am studying")) {
            return "USER_EDUCATION";
        }

        if (normalizedMessage.contains("my job")
                || normalizedMessage.contains("my work")
                || normalizedMessage.contains("i work with")) {
            return "USER_WORK";
        }

        return "GENERAL";
    }
    public String detectMemoryKey(String message) {

        if (message == null || message.isBlank()) {
            return "general";
        }

        String normalizedMessage =
                message.trim()
                        .toLowerCase(Locale.ROOT)
                        .replaceAll("\\s+", " ");

        if (normalizedMessage.contains(
                "first word of my name")) {
            return "user_name.first_word";
        }

        if (normalizedMessage.contains("spelling")) {
            return "user_name.spelling";
        }

        if (normalizedMessage.contains("my name")
                || normalizedMessage.contains("mera naam")
                || normalizedMessage.contains("meri naam")) {
            return "user_name";
        }

        if (normalizedMessage.contains(
                "favorite programming language")
                || normalizedMessage.contains(
                "favourite programming language")
                || normalizedMessage.contains(
                "favorite language")
                || normalizedMessage.contains(
                "favourite language")
                || normalizedMessage.contains(
                "mera favorite programming language")
                || normalizedMessage.contains(
                "meri favorite programming language")) {

            return "preference.favorite.programming_language";
        }

        if (normalizedMessage.contains(
                "favorite code editor")
                || normalizedMessage.contains(
                "favourite code editor")
                || normalizedMessage.contains(
                "mera favorite code editor")
                || normalizedMessage.contains(
                "meri favorite code editor")) {

            return "preference.favorite.code_editor";
        }

        if (normalizedMessage.contains(
                "favorite database")
                || normalizedMessage.contains(
                "favourite database")
                || normalizedMessage.contains(
                "mera favorite database")
                || normalizedMessage.contains(
                "meri favorite database")) {

            return "preference.favorite.database";
        }

        if (normalizedMessage.contains(
                "favorite terminal")
                || normalizedMessage.contains(
                "favourite terminal")
                || normalizedMessage.contains(
                "mera favorite terminal")
                || normalizedMessage.contains(
                "meri favorite terminal")) {

            return "preference.favorite.terminal";
        }

        if (normalizedMessage.contains("my project")
                || normalizedMessage.contains("i am working on")
                || normalizedMessage.contains("i'm working on")
                || normalizedMessage.contains("main bana raha")
                || normalizedMessage.contains("mai bana raha")) {

            return "user_project";
        }

        if (normalizedMessage.contains("my goal")) {
            return "user_goal";
        }

        if (normalizedMessage.contains("my skill")
                || normalizedMessage.contains("i learn")
                || normalizedMessage.contains("i am learning")
                || normalizedMessage.contains("my experience")) {

            return "user_skill";
        }

        if (normalizedMessage.contains("my college")
                || normalizedMessage.contains("my university")
                || normalizedMessage.contains("i study")
                || normalizedMessage.contains("i am studying")) {

            return "user_education";
        }

        if (normalizedMessage.contains("my job")
                || normalizedMessage.contains("my work")
                || normalizedMessage.contains("i work with")) {

            return "user_work";
        }

        return "general";
    }
}
