package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SecretProtectionService {

    /*
     * Files that the Code Agent must NEVER read.
     */
    private static final List<Pattern> BLOCKED_FILE_PATTERNS =
            List.of(

                    Pattern.compile(
                            "(^|/|\\\\)\\.env($|\\.)",
                            Pattern.CASE_INSENSITIVE
                    ),

                    Pattern.compile(
                            ".*\\.(pem|key|p12|pfx|jks)$",
                            Pattern.CASE_INSENSITIVE
                    ),

                    Pattern.compile(
                            ".*credentials.*\\.json$",
                            Pattern.CASE_INSENSITIVE
                    ),

                    Pattern.compile(
                            ".*service[-_]?account.*\\.json$",
                            Pattern.CASE_INSENSITIVE
                    ),

                    Pattern.compile(
                            ".*application[-_]?secret.*\\.(properties|yml|yaml)$",
                            Pattern.CASE_INSENSITIVE
                    )
            );

    private static final Pattern DATABASE_URL_PASSWORD_PATTERN =
            Pattern.compile(
                    "(?i)"
                            + "((?:jdbc:)?(?:postgresql|postgres|mysql)://"
                            + "[^:/\\s]+:"
                            + ")([^@/\\s]+)"
                            + "(@[^\\s\"']+)"
            );


    /*
     * Sensitive values inside otherwise safe source files.
     */
    private static final Pattern KEY_VALUE_SECRET_PATTERN =
            Pattern.compile(
                    "(?i)"
                            + "(password"
                            + "|passwd"
                            + "|pwd"
                            + "|secret"
                            + "|api[_-]?key"
                            + "|apikey"
                            + "|access[_-]?token"
                            + "|accesstoken"
                            + "|refresh[_-]?token"
                            + "|refreshtoken"
                            + "|client[_-]?secret"
                            + "|clientsecret"
                            + "|auth[_-]?token"
                            + "|authtoken"
                            + ")"
                            + "\\s*[:=]\\s*"
                            + "[\"']?([^\"'\\s;,}]+)[\"']?"
            );

    private static final Pattern BEARER_TOKEN_PATTERN =
            Pattern.compile(
                    "(?i)(authorization\\s*[:=]\\s*[\"']?bearer\\s+)"
                            + "([^\\s\"']+)"
            );


    private static final Pattern JWT_PATTERN =
            Pattern.compile(
                    "\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b"
            );

    private static final Pattern OPENAI_STYLE_TOKEN_PATTERN =
            Pattern.compile(
                    "\\bsk-[A-Za-z0-9_-]{20,}\\b"
            );


    private static final Pattern GITHUB_TOKEN_PATTERN =
            Pattern.compile(
                    "\\b(?:ghp|github_pat)_[A-Za-z0-9_]{20,}\\b"
            );


    private static final Pattern AWS_ACCESS_KEY_PATTERN =
            Pattern.compile(
                    "\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b"
            );


    private static final String PLACEHOLDER_PREFIX =
            "[AIFORGE_SECRET_";

    private static final Pattern PRIVATE_KEY_PATTERN =
            Pattern.compile(
                    "-----BEGIN (?:RSA |EC |DSA |OPENSSH )?PRIVATE KEY-----"
                            + "[\\s\\S]*?"
                            + "-----END (?:RSA |EC |DSA |OPENSSH )?PRIVATE KEY-----"
            );


    // =========================================================
    // CHECK WHETHER FILE CAN BE READ
    // =========================================================

    public boolean isFileAllowed(Path path) {

        if (path == null) {
            return false;
        }

        String normalizedPath =
                path.toString()
                        .replace("\\", "/");


        for (Pattern pattern : BLOCKED_FILE_PATTERNS) {

            if (
                    pattern.matcher(normalizedPath).matches()
                            || pattern.matcher(normalizedPath).find()
            ) {

                System.out.println(
                        "SECURITY: BLOCKED FILE = "
                                + normalizedPath
                );

                return false;
            }
        }

        return true;
    }


    // =========================================================
    // REDACT SECRETS BEFORE SENDING CODE TO AI
    // =========================================================

    public String redactSecrets(String content) {

        return createRedactionResult(
                content
        ).getRedactedContent();
    }



    // =========================================================
    // RESTORE ORIGINAL SECRETS AFTER AI EDIT
    // =========================================================

    public String restoreSecrets(
            String originalContent,
            String proposedContent
    ) {

        if (proposedContent == null) {

            throw new IllegalArgumentException(
                    "Proposed content cannot be null."
            );
        }


        RedactionResult redactionResult =
                createRedactionResult(
                        originalContent
                );

        Map<String, String> secrets =
                redactionResult.getSecrets();

        if (secrets.isEmpty()) {

            return proposedContent;
        }


        String restoredContent =
                proposedContent;


        /*
         * Every original secret placeholder
         * exactly once present hona chahiye.
         *
         * Isse AI:
         * - secret delete
         * - duplicate
         * - replace
         * nahi kar sakta.
         */
        for (
                Map.Entry<String, String> entry
                : secrets.entrySet()
        ) {

            String placeholder =
                    entry.getKey();

            String secretValue =
                    entry.getValue();


            int occurrenceCount =
                    countOccurrences(
                            restoredContent,
                            placeholder
                    );


            if (occurrenceCount != 1) {

                throw new SecurityException(
                        "AI secret placeholder integrity check failed: "
                                + placeholder
                );
            }


            restoredContent =
                    restoredContent.replace(
                            placeholder,
                            secretValue
                    );
        }


        /*
         * Unknown/generated secret placeholders
         * remaining nahi hone chahiye.
         */
        if (
                restoredContent.contains(
                        PLACEHOLDER_PREFIX
                )
        ) {

            throw new SecurityException(
                    "Unknown AIForge secret placeholder detected."
            );
        }


        /*
         * Old placeholder format bhi disk par
         * accidentally save nahi hone dena.
         */
        if (
                restoredContent.contains(
                        "[REDACTED]"
                )
                        || restoredContent.contains(
                        "[REDACTED_JWT]"
                )
        ) {

            throw new SecurityException(
                    "Unsafe redacted secret placeholder detected."
            );
        }


        return restoredContent;
    }



    // =========================================================
    // CREATE UNIQUE SECRET PLACEHOLDERS
    // =========================================================

    private RedactionResult createRedactionResult(
            String content
    ) {

        if (
                content == null
                        || content.isBlank()
        ) {

            return new RedactionResult(
                    content,
                    new LinkedHashMap<>()
            );
        }


        Map<String, String> secrets =
                new LinkedHashMap<>();


        PlaceholderCounter counter =
                new PlaceholderCounter();


        String safeContent =
                content;


        /*
         * Example:
         *
         * api_key=REAL_VALUE
         *
         * becomes:
         *
         * api_key=[AIFORGE_SECRET_1]
         */
        safeContent =
                redactPatternGroup(
                        safeContent,
                        KEY_VALUE_SECRET_PATTERN,
                        2,
                        secrets,
                        counter
                );

        safeContent =
                redactPatternGroup(
                        safeContent,
                        DATABASE_URL_PASSWORD_PATTERN,
                        2,
                        secrets,
                        counter
                );

        /*
         * Authorization: Bearer TOKEN
         */
        safeContent =
                redactPatternGroup(
                        safeContent,
                        BEARER_TOKEN_PATTERN,
                        2,
                        secrets,
                        counter
                );


        /*
         * Raw JWT token
         */
        safeContent =
                redactWholeMatch(
                        safeContent,
                        JWT_PATTERN,
                        secrets,
                        counter
                );


        /*
         * OpenAI-style token
         */
        safeContent =
                redactWholeMatch(
                        safeContent,
                        OPENAI_STYLE_TOKEN_PATTERN,
                        secrets,
                        counter
                );


        /*
         * GitHub token
         */
        safeContent =
                redactWholeMatch(
                        safeContent,
                        GITHUB_TOKEN_PATTERN,
                        secrets,
                        counter
                );


        /*
         * AWS Access Key
         */
        safeContent =
                redactWholeMatch(
                        safeContent,
                        AWS_ACCESS_KEY_PATTERN,
                        secrets,
                        counter
                );

        safeContent =
                redactWholeMatch(
                        safeContent,
                        PRIVATE_KEY_PATTERN,
                        secrets,
                        counter
                );


        return new RedactionResult(
                safeContent,
                secrets
        );
    }

    // =========================================================
    // REDACT ONE CAPTURE GROUP
    // =========================================================

    private String redactPatternGroup(
            String content,
            Pattern pattern,
            int secretGroup,
            Map<String, String> secrets,
            PlaceholderCounter counter
    ) {

        Matcher matcher =
                pattern.matcher(
                        content
                );


        StringBuffer output =
                new StringBuffer();


        while (matcher.find()) {

            String secretValue =
                    matcher.group(
                            secretGroup
                    );


            String placeholder =
                    createPlaceholder(
                            counter.next()
                    );


            secrets.put(
                    placeholder,
                    secretValue
            );


            String fullMatch =
                    matcher.group();


            int relativeStart =
                    matcher.start(secretGroup)
                            - matcher.start();


            int relativeEnd =
                    matcher.end(secretGroup)
                            - matcher.start();


            String replacement =
                    fullMatch.substring(
                            0,
                            relativeStart
                    )
                            + placeholder
                            + fullMatch.substring(
                            relativeEnd
                    );


            matcher.appendReplacement(
                    output,
                    Matcher.quoteReplacement(
                            replacement
                    )
            );
        }


        matcher.appendTail(
                output
        );


        return output.toString();
    }


    // =========================================================
    // REDACT COMPLETE MATCH
    // =========================================================

    private String redactWholeMatch(
            String content,
            Pattern pattern,
            Map<String, String> secrets,
            PlaceholderCounter counter
    ) {

        Matcher matcher =
                pattern.matcher(
                        content
                );


        StringBuffer output =
                new StringBuffer();


        while (matcher.find()) {

            String secretValue =
                    matcher.group();


            String placeholder =
                    createPlaceholder(
                            counter.next()
                    );


            secrets.put(
                    placeholder,
                    secretValue
            );


            matcher.appendReplacement(
                    output,
                    Matcher.quoteReplacement(
                            placeholder
                    )
            );
        }


        matcher.appendTail(
                output
        );


        return output.toString();
    }


    // =========================================================
    // PLACEHOLDER
    // =========================================================

    private String createPlaceholder(
            int number
    ) {

        return PLACEHOLDER_PREFIX
                + number
                + "]";
    }


    // =========================================================
    // COUNT OCCURRENCES
    // =========================================================

    private int countOccurrences(
            String content,
            String target
    ) {

        if (
                content == null
                        || content.isEmpty()
                        || target == null
                        || target.isEmpty()
        ) {

            return 0;
        }


        int count = 0;
        int index = 0;


        while (
                (
                        index =
                                content.indexOf(
                                        target,
                                        index
                                )
                ) >= 0
        ) {

            count++;

            index +=
                    target.length();
        }


        return count;
    }


    // =========================================================
    // INTERNAL COUNTER
    // =========================================================

    private static class PlaceholderCounter {

        private int value = 0;


        public int next() {

            value++;

            return value;
        }
    }


    // =========================================================
    // INTERNAL RESULT
    // =========================================================

    private static class RedactionResult {

        private final String redactedContent;

        private final Map<String, String> secrets;


        public RedactionResult(
                String redactedContent,
                Map<String, String> secrets
        ) {

            this.redactedContent =
                    redactedContent;

            this.secrets =
                    secrets;
        }


        public String getRedactedContent() {
            return redactedContent;
        }


        public Map<String, String> getSecrets() {
            return secrets;
        }
    }
}