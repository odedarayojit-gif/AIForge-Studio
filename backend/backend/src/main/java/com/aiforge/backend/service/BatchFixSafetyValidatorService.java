package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class BatchFixSafetyValidatorService {

    private static final Pattern JAVA_TYPE =
            Pattern.compile(
                    "(?m)\\b(?:public\\s+|protected\\s+|private\\s+)?" +
                            "(?:abstract\\s+|final\\s+)?" +
                            "(class|interface|@interface|enum|record)\\s+" +
                            "([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVA_PUBLIC_TYPE =
            Pattern.compile(
                    "(?m)^\\s*" +
                            "(?:@[A-Za-z_$][\\w$]*(?:\\([^\\n]*\\))?\\s*)*" +
                            "public\\s+" +
                            "(?:(?:abstract|final|static|sealed|non-sealed)\\s+)*" +
                            "(class|interface|@interface|enum|record)\\s+" +
                            "([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVA_PUBLIC_METHOD_SIGNATURE =
            Pattern.compile(
                    "(?m)^\\s*" +
                            "(?:@[A-Za-z_$][\\w$]*(?:\\([^\\n]*\\))?\\s*)*" +
                            "public\\s+" +
                            "(?:static\\s+|final\\s+|synchronized\\s+|abstract\\s+|default\\s+|native\\s+|strictfp\\s+)*" +
                            "(?:<[^>{};]+>\\s+)?" +
                            "([\\w$<>\\[\\], ?.@]+)\\s+" +
                            "([A-Za-z_$][\\w$]*)\\s*" +
                            "\\(([^)]*)\\)"
            );

    private static final Pattern JAVA_METHOD =
            Pattern.compile(
                    "(?m)^\\s*" +
                            "(?:@[A-Za-z_$][\\w$]*(?:\\([^\\n]*\\))?\\s*)*" +
                            "(?:(?:public|protected|private|static|final|synchronized|abstract|default|native|strictfp)\\s+)*" +
                            "(?:<[^>{};]+>\\s+)?" +
                            "[\\w$<>\\[\\], ?.@]+\\s+" +
                            "([A-Za-z_$][\\w$]*)\\s*" +
                            "\\(([^)]*)\\)" +
                            "\\s*(?:throws\\s+[^\\{;]+)?\\s*\\{"
            );

    private static final Pattern JAVA_INTERFACE_METHOD_SIGNATURE =
            Pattern.compile(
                    "(?m)^\\s*" +
                            "(?:@[A-Za-z_$][\\w$]*(?:\\([^\\n]*\\))?\\s*)*" +
                            "(?:(?:public|private|protected|default|static|abstract|strictfp)\\s+)*" +
                            "(?:<[^>{};()]+>\\s+)?" +
                            "((?:(?:[A-Za-z_$][\\w$]*\\.)*)[A-Za-z_$][\\w$]*" +
                            "(?:\\s*<[^>{};()]+>)?" +
                            "(?:\\s*\\[\\])?)\\s+" +
                            "([A-Za-z_$][\\w$]*)\\s*" +
                            "\\(([^)]*)\\)" +
                            "\\s*(?:throws\\s+[^;{]+)?\\s*;"
            );

    private static final Pattern JAVA_PUBLIC_CONSTRUCTOR =
            Pattern.compile(
                    "(?m)^\\s*" +
                            "(?:@[A-Za-z_$][\\w$]*(?:\\([^\\n]*\\))?\\s*)*" +
                            "public\\s+" +
                            "([A-Za-z_$][\\w$]*)\\s*" +
                            "\\(([^)]*)\\)"
            );

    private static final Pattern JAVA_PUBLIC_FIELD =
            Pattern.compile(
                    "(?m)^\\s*" +
                            "(?:@[A-Za-z_$][\\w$]*(?:\\([^\\n]*\\))?\\s*)*" +
                            "public\\s+" +
                            "(?:static\\s+|final\\s+|transient\\s+|volatile\\s+)*" +
                            "([\\w$<>\\[\\], ?.@]+)\\s+" +
                            "([A-Za-z_$][\\w$]*)\\s*(?:=|;)"
            );

    private static final Pattern SPRING_MAPPING =
            Pattern.compile(
                    "@(GetMapping|PostMapping|PutMapping|PatchMapping|DeleteMapping|RequestMapping)"
            );

    private static final Pattern JAVASCRIPT_EXPORTED_FUNCTION =
            Pattern.compile(
                    "(?m)\\bexport\\s+(?:async\\s+)?" +
                            "function\\s+([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVASCRIPT_EXPORTED_CLASS =
            Pattern.compile(
                    "(?m)\\bexport\\s+" +
                            "class\\s+([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVASCRIPT_EXPORTED_INTERFACE =
            Pattern.compile(
                    "(?m)\\bexport\\s+" +
                            "interface\\s+([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVASCRIPT_EXPORTED_ENUM =
            Pattern.compile(
                    "(?m)\\bexport\\s+" +
                            "enum\\s+([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVASCRIPT_EXPORTED_NAMESPACE =
            Pattern.compile(
                    "(?m)\\bexport\\s+" +
                            "namespace\\s+([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVASCRIPT_EXPORTED_DECLARATION =
            Pattern.compile(
                    "(?m)\\bexport\\s+" +
                            "(const|let|var)\\s+" +
                            "([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVASCRIPT_EXPORTED_TYPE =
            Pattern.compile(
                    "(?m)\\bexport\\s+type\\s+" +
                            "([A-Za-z_$][\\w$]*)"
            );

    private static final Pattern JAVASCRIPT_DEFAULT_FUNCTION =
            Pattern.compile(
                    "(?m)\\bexport\\s+default\\s+" +
                            "(?:async\\s+)?" +
                            "function\\s*([A-Za-z_$][\\w$]*)?"
            );

    private static final Pattern JAVASCRIPT_DEFAULT_CLASS =
            Pattern.compile(
                    "(?m)\\bexport\\s+default\\s+" +
                            "class\\s*([A-Za-z_$][\\w$]*)?"
            );

    private static final Pattern JAVASCRIPT_DEFAULT_REFERENCE =
            Pattern.compile(
                    "(?m)\\bexport\\s+default\\s+" +
                            "([A-Za-z_$][\\w$]*)\\s*;?"
            );

    private static final Pattern JAVASCRIPT_NAMED_RE_EXPORT =
            Pattern.compile(
                    "(?m)\\bexport\\s*\\{([^}]*)}" +
                            "\\s*from\\s*([\"'][^\"']+[\"'])"
            );

    private static final Pattern JAVASCRIPT_NAMESPACE_RE_EXPORT =
            Pattern.compile(
                    "(?m)\\bexport\\s*\\*" +
                            "\\s+as\\s+" +
                            "([A-Za-z_$][\\w$]*)" +
                            "\\s+from\\s+" +
                            "([\"'][^\"']+[\"'])"
            );

    private static final Pattern JAVASCRIPT_TYPE_RE_EXPORT =
            Pattern.compile(
                    "(?m)\\bexport\\s+type\\s*\\{([^}]*)}" +
                            "\\s*from\\s*([\"'][^\"']+[\"'])"
            );

    private static final Pattern JAVASCRIPT_NAMED_EXPORT =
            Pattern.compile(
                    "(?m)\\bexport\\s*\\{([^}]*)}" +
                            "(?!\\s*from\\s*)"
            );

    private static final Pattern JAVASCRIPT_STAR_EXPORT =
            Pattern.compile(
                    "(?m)\\bexport\\s*\\*\\s*from\\s*([\"'][^\"']+[\"'])"
            );

    public ValidationResult validateProposal(
            String projectPath,
            BatchFixExecutorService.BatchFixProposal proposal
    ) {

        if (proposal == null) {

            return ValidationResult.rejected(
                    "Batch fix proposal is null."
            );
        }

        if (
                proposal.getEdits() == null
                        || proposal.getEdits().isEmpty()
        ) {

            return ValidationResult.accepted(
                    "No edits require safety validation."
            );
        }

        for (
                BatchFixExecutorService.FileEditProposal edit
                : proposal.getEdits()
        ) {

            if (edit == null) {

                return ValidationResult.rejected(
                        "Proposal contains a null file edit."
                );
            }

            String filePath =
                    edit.getFilePath();

            if (
                    filePath == null
                            || filePath.isBlank()
            ) {

                return ValidationResult.rejected(
                        "Proposal contains an empty file path."
                );
            }

            String newContent =
                    edit.getCorrectedContent();

            if (
                    newContent == null
                            || newContent.isBlank()
            ) {

                return ValidationResult.rejected(
                        "Proposal contains empty content for "
                                + filePath
                );
            }

            Path actualFile =
                    resolveProjectFile(
                            projectPath,
                            filePath
                    );

            if (!Files.exists(actualFile)) {

                return ValidationResult.rejected(
                        "Safety validation cannot compare missing existing file: "
                                + filePath
                );
            }

            try {

                String oldContent =
                        Files.readString(
                                actualFile
                        );

                ValidationResult result =
                        validateFileChange(
                                filePath,
                                oldContent,
                                newContent
                        );

                if (!result.isAccepted()) {

                    return result;
                }

            } catch (Exception e) {

                return ValidationResult.rejected(
                        "Safety validation failed for "
                                + filePath
                                + ": "
                                + e.getMessage()
                );
            }
        }

        return ValidationResult.accepted(
                "All proposed file changes passed structural safety validation."
        );
    }

    private ValidationResult validateFileChange(
            String filePath,
            String oldContent,
            String newContent
    ) {

        List<String> errors =
                new ArrayList<>();

        String normalizedPath =
                filePath
                        .replace("\\", "/")
                        .toLowerCase(
                                Locale.ROOT
                        );

        // =====================================================
        // JAVA SAFETY
        // =====================================================

        if (normalizedPath.endsWith(".java")) {

            String structuralOldContent =
                    maskJavaStructuralContent(
                            oldContent
                    );

            String structuralNewContent =
                    maskJavaStructuralContent(
                            newContent
                    );

            List<String> oldTypes =
                    extractJavaTypes(
                            structuralOldContent
                    );

            List<String> newTypes =
                    extractJavaTypes(
                            structuralNewContent
                    );

            List<String> oldPublicTypes =
                    extractJavaPublicTypes(
                            structuralOldContent
                    );

            List<String> newPublicTypes =
                    extractJavaPublicTypes(
                            structuralNewContent
                    );

            for (String oldPublicType : oldPublicTypes) {

                if (
                        newTypes.contains(
                                oldPublicType
                        )
                                && !newPublicTypes.contains(
                                oldPublicType
                        )
                ) {

                    errors.add(
                            "Existing public Java type visibility was changed: "
                                    + oldPublicType
                    );
                }
            }

            for (String type : oldTypes) {

                if (!newTypes.contains(type)) {

                    errors.add(
                            "Existing Java type was removed or changed: "
                                    + type
                    );
                }
            }

            List<String> oldMethods =
                    extractJavaMethods(
                            structuralOldContent
                    );

            List<String> newMethods =
                    extractJavaMethods(
                            structuralNewContent
                    );

            for (String method : oldMethods) {

                if (!newMethods.contains(method)) {

                    errors.add(
                            "Existing Java method was removed or its parameter signature was changed: "
                                    + method
                    );
                }
            }

            List<String> oldPublicMethods =
                    extractJavaPublicMethodSignatures(
                            structuralOldContent
                    );

            List<String> newPublicMethods =
                    extractJavaPublicMethodSignatures(
                            structuralNewContent
                    );

            for (String oldMethod : oldPublicMethods) {

                String oldMethodNameAndParameters =
                        extractMethodNameAndParameters(
                                oldMethod
                        );

                boolean sameMethodStillExists =
                        newMethods.contains(
                                oldMethodNameAndParameters
                        );

                if (!sameMethodStillExists) {

                    continue;
                }

                boolean stillPublic =
                        newPublicMethods.stream()
                                .anyMatch(
                                        newMethod ->
                                                sameMethodNameAndParameters(
                                                        oldMethod,
                                                        newMethod
                                                )
                                );

                if (!stillPublic) {

                    errors.add(
                            "Existing public Java method visibility was changed: "
                                    + oldMethod
                    );

                    continue;
                }

                if (
                        !newPublicMethods.contains(
                                oldMethod
                        )
                ) {

                    errors.add(
                            "Existing public Java method return type was changed: "
                                    + oldMethod
                    );
                }
            }

            List<String> oldConstructors =
                    extractJavaPublicConstructors(
                            structuralOldContent
                    );

            List<String> newConstructors =
                    extractJavaPublicConstructors(
                            structuralNewContent
                    );

            for (String constructor : oldConstructors) {

                if (!newConstructors.contains(constructor)) {

                    errors.add(
                            "Existing public Java constructor was removed or its parameters were changed: "
                                    + constructor
                    );
                }
            }

            List<String> oldFields =
                    extractJavaPublicFields(
                            structuralOldContent
                    );

            List<String> newFields =
                    extractJavaPublicFields(
                            structuralNewContent
                    );

            for (String oldField : oldFields) {

                boolean sameFieldName =
                        newFields.stream()
                                .anyMatch(
                                        newField ->
                                                sameFieldName(
                                                        oldField,
                                                        newField
                                                )
                                );

                if (
                        sameFieldName
                                && !newFields.contains(
                                oldField
                        )
                ) {

                    errors.add(
                            "Existing public Java field type was changed: "
                                    + oldField
                    );

                } else if (
                        !newFields.contains(
                                oldField
                        )
                                && !sameFieldName
                ) {

                    errors.add(
                            "Existing public Java field was removed: "
                                    + oldField
                    );
                }
            }

            List<String> oldInterfaceMethods =
                    extractJavaInterfaceMethodSignatures(
                            structuralOldContent
                    );

            List<String> newInterfaceMethods =
                    extractJavaInterfaceMethodSignatures(
                            structuralNewContent
                    );

            for (String oldMethod : oldInterfaceMethods) {

                boolean sameNameAndParameters =
                        newInterfaceMethods.stream()
                                .anyMatch(
                                        newMethod ->
                                                sameMethodNameAndParameters(
                                                        oldMethod,
                                                        newMethod
                                                )
                                );

                if (!sameNameAndParameters) {

                    errors.add(
                            "Existing Java interface method was removed or its parameters were changed: "
                                    + oldMethod
                    );

                    continue;
                }

                if (
                        !newInterfaceMethods.contains(
                                oldMethod
                        )
                ) {

                    errors.add(
                            "Existing Java interface method return type was changed: "
                                    + oldMethod
                    );
                }
            }

            List<String> oldMappings =
                    extractSpringMappings(
                            oldContent
                    );

            List<String> newMappings =
                    extractSpringMappings(
                            newContent
                    );

            if (
                    !containsSameMappings(
                            oldMappings,
                            newMappings
                    )
            ) {

                errors.add(
                        "Existing Spring endpoint mapping was removed or changed."
                );
            }
        }

        // =====================================================
        // JAVASCRIPT / TYPESCRIPT SAFETY
        // =====================================================

        if (
                normalizedPath.endsWith(".js")
                        || normalizedPath.endsWith(".jsx")
                        || normalizedPath.endsWith(".ts")
                        || normalizedPath.endsWith(".tsx")
        ) {

            String javascriptOldContent =
                    removeJavaScriptComments(
                            oldContent
                    );

            String javascriptNewContent =
                    removeJavaScriptComments(
                            newContent
                    );

            List<String> oldExports =
                    extractJavaScriptExports(
                            javascriptOldContent
                    );

            List<String> newExports =
                    extractJavaScriptExports(
                            javascriptNewContent
                    );

            for (String oldExport : oldExports) {

                if (!newExports.contains(oldExport)) {

                    errors.add(
                            "Existing exported API was removed or changed: "
                                    + oldExport
                    );
                }
            }
        }

        if (!errors.isEmpty()) {

            return ValidationResult.rejected(
                    String.join(
                            "\n",
                            errors
                    )
            );
        }

        return ValidationResult.accepted(
                "Structural safety checks passed for "
                        + filePath
        );
    }

    private List<String> extractJavaTypes(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                JAVA_TYPE.matcher(
                        content
                );

        while (matcher.find()) {

            String typeKind =
                    matcher.group(1);

            String typeName =
                    matcher.group(2);

            result.add(
                    typeKind
                            + ":"
                            + typeName
            );
        }

        return result;
    }

    private List<String> extractJavaPublicTypes(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                JAVA_PUBLIC_TYPE.matcher(
                        content
                );

        while (matcher.find()) {

            String typeKind =
                    matcher.group(1);

            String typeName =
                    matcher.group(2);

            result.add(
                    typeKind
                            + ":"
                            + typeName
            );
        }

        return result;
    }

    private List<String> extractJavaMethods(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                JAVA_METHOD.matcher(
                        content
                );

        while (matcher.find()) {

            String methodName =
                    matcher.group(1);

            String parameters =
                    normalizeJavaParameters(
                            matcher.group(2)
                    );

            result.add(
                    methodName
                            + "("
                            + parameters
                            + ")"
            );
        }

        return result;
    }

    private List<String> extractJavaPublicMethodSignatures(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                JAVA_PUBLIC_METHOD_SIGNATURE.matcher(
                        content
                );

        while (matcher.find()) {

            String returnType =
                    matcher.group(1)
                            .replaceAll(
                                    "\\s+",
                                    " "
                            )
                            .trim();

            String methodName =
                    matcher.group(2);

            String parameters =
                    normalizeJavaParameters(
                            matcher.group(3)
                    );

            result.add(
                    returnType
                            + " "
                            + methodName
                            + "("
                            + parameters
                            + ")"
            );
        }

        return result;
    }

    private List<String> extractJavaInterfaceMethodSignatures(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                JAVA_INTERFACE_METHOD_SIGNATURE.matcher(
                        content
                );

        while (matcher.find()) {

            String returnType =
                    matcher.group(1)
                            .replaceAll(
                                    "\\s+",
                                    " "
                            )
                            .trim();

            String methodName =
                    matcher.group(2);

            String parameters =
                    normalizeJavaParameters(
                            matcher.group(3)
                    );

            result.add(
                    returnType
                            + " "
                            + methodName
                            + "("
                            + parameters
                            + ")"
            );
        }

        return result;
    }

    private List<String> extractJavaPublicConstructors(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                JAVA_PUBLIC_CONSTRUCTOR.matcher(
                        content
                );

        while (matcher.find()) {

            String constructorName =
                    matcher.group(1);

            String parameters =
                    normalizeJavaParameters(
                            matcher.group(2)
                    );

            result.add(
                    constructorName
                            + "("
                            + parameters
                            + ")"
            );
        }

        return result;
    }

    private List<String> extractJavaPublicFields(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                JAVA_PUBLIC_FIELD.matcher(
                        content
                );

        while (matcher.find()) {

            String fieldType =
                    matcher.group(1)
                            .replaceAll(
                                    "\\s+",
                                    " "
                            )
                            .trim();

            String fieldName =
                    matcher.group(2);

            result.add(
                    fieldType
                            + " "
                            + fieldName
            );
        }

        return result;
    }

    private List<String> extractSpringMappings(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher matcher =
                SPRING_MAPPING.matcher(
                        content
                );

        while (matcher.find()) {

            String mappingType =
                    matcher.group(1);

            int cursor =
                    matcher.end();

            while (
                    cursor < content.length()
                            && Character.isWhitespace(
                            content.charAt(
                                    cursor
                            )
                    )
            ) {

                cursor++;
            }

            if (
                    cursor >= content.length()
                            || content.charAt(
                            cursor
                    ) != '('
            ) {

                result.add(
                        mappingType
                                + "()"
                );

                continue;
            }

            int closingIndex =
                    findClosingParenthesis(
                            content,
                            cursor
                    );

            if (closingIndex < 0) {

                result.add(
                        mappingType
                                + "(UNPARSEABLE)"
                );

                continue;
            }

            String arguments =
                    content.substring(
                                    cursor + 1,
                                    closingIndex
                            )
                            .replaceAll(
                                    "\\s+",
                                    ""
                            );

            result.add(
                    mappingType
                            + "("
                            + arguments
                            + ")"
            );
        }

        return result;
    }

    private int findClosingParenthesis(
            String content,
            int openingIndex
    ) {

        int depth = 0;

        boolean insideString =
                false;

        boolean insideChar =
                false;

        boolean escaped =
                false;

        for (
                int i = openingIndex;
                i < content.length();
                i++
        ) {

            char current =
                    content.charAt(
                            i
                    );

            if (escaped) {

                escaped = false;

                continue;
            }

            if (
                    current == '\\'
                            && (
                            insideString
                                    || insideChar
                    )
            ) {

                escaped = true;

                continue;
            }

            if (
                    current == '"'
                            && !insideChar
            ) {

                insideString =
                        !insideString;

                continue;
            }

            if (
                    current == '\''
                            && !insideString
            ) {

                insideChar =
                        !insideChar;

                continue;
            }

            if (
                    insideString
                            || insideChar
            ) {

                continue;
            }

            if (current == '(') {

                depth++;

            } else if (current == ')') {

                depth--;

                if (depth == 0) {

                    return i;
                }
            }
        }

        return -1;
    }

    private boolean containsSameMappings(
            List<String> oldMappings,
            List<String> newMappings
    ) {

        if (
                oldMappings == null
                        || oldMappings.isEmpty()
        ) {

            return true;
        }

        if (
                newMappings == null
                        || newMappings.isEmpty()
        ) {

            return false;
        }

        Map<String, Integer> oldCounts =
                new HashMap<>();

        for (String mapping : oldMappings) {

            oldCounts.merge(
                    mapping,
                    1,
                    Integer::sum
            );
        }

        Map<String, Integer> newCounts =
                new HashMap<>();

        for (String mapping : newMappings) {

            newCounts.merge(
                    mapping,
                    1,
                    Integer::sum
            );
        }

        for (
                Map.Entry<String, Integer> entry
                : oldCounts.entrySet()
        ) {

            int newCount =
                    newCounts.getOrDefault(
                            entry.getKey(),
                            0
                    );

            if (
                    newCount < entry.getValue()
            ) {

                return false;
            }
        }

        return true;
    }

    private List<String> extractJavaScriptExports(
            String content
    ) {

        List<String> result =
                new ArrayList<>();

        Matcher functionMatcher =
                JAVASCRIPT_EXPORTED_FUNCTION.matcher(
                        content
                );

        while (functionMatcher.find()) {

            result.add(
                    "named:function:"
                            + functionMatcher.group(1)
            );
        }

        Matcher classMatcher =
                JAVASCRIPT_EXPORTED_CLASS.matcher(
                        content
                );

        while (classMatcher.find()) {

            result.add(
                    "named:class:"
                            + classMatcher.group(1)
            );
        }

        Matcher interfaceMatcher =
                JAVASCRIPT_EXPORTED_INTERFACE.matcher(
                        content
                );

        while (interfaceMatcher.find()) {

            result.add(
                    "named:interface:"
                            + interfaceMatcher.group(1)
            );
        }

        Matcher enumMatcher =
                JAVASCRIPT_EXPORTED_ENUM.matcher(
                        content
                );

        while (enumMatcher.find()) {

            result.add(
                    "named:enum:"
                            + enumMatcher.group(1)
            );
        }

        Matcher namespaceMatcher =
                JAVASCRIPT_EXPORTED_NAMESPACE.matcher(
                        content
                );

        while (namespaceMatcher.find()) {

            result.add(
                    "named:namespace:"
                            + namespaceMatcher.group(1)
            );
        }

        Matcher declarationMatcher =
                JAVASCRIPT_EXPORTED_DECLARATION.matcher(
                        content
                );

        while (declarationMatcher.find()) {

            result.add(
                    "named:"
                            + declarationMatcher.group(1)
                            + ":"
                            + declarationMatcher.group(2)
            );
        }

        Matcher typeMatcher =
                JAVASCRIPT_EXPORTED_TYPE.matcher(
                        content
                );

        while (typeMatcher.find()) {

            result.add(
                    "named:type:"
                            + typeMatcher.group(1)
            );
        }

        Matcher defaultFunctionMatcher =
                JAVASCRIPT_DEFAULT_FUNCTION.matcher(
                        content
                );

        while (defaultFunctionMatcher.find()) {

            String name =
                    defaultFunctionMatcher.group(1);

            result.add(
                    "default:function:"
                            + (
                            name == null
                                    || name.isBlank()
                                    ? "<anonymous>"
                                    : name
                    )
            );
        }

        Matcher defaultClassMatcher =
                JAVASCRIPT_DEFAULT_CLASS.matcher(
                        content
                );

        while (defaultClassMatcher.find()) {

            String name =
                    defaultClassMatcher.group(1);

            result.add(
                    "default:class:"
                            + (
                            name == null
                                    || name.isBlank()
                                    ? "<anonymous>"
                                    : name
                    )
            );
        }

        Matcher defaultReferenceMatcher =
                JAVASCRIPT_DEFAULT_REFERENCE.matcher(
                        content
                );

        while (defaultReferenceMatcher.find()) {

            String name =
                    defaultReferenceMatcher.group(1);

            if (
                    !containsDefaultFunctionOrClass(
                            result,
                            name
                    )
            ) {

                result.add(
                        "default:reference:"
                                + name
                );
            }
        }

        // =====================================================
        // NAMED RE-EXPORTS
        // =====================================================

        Matcher namedReExportMatcher =
                JAVASCRIPT_NAMED_RE_EXPORT.matcher(
                        content
                );

        while (namedReExportMatcher.find()) {

            String exports =
                    namedReExportMatcher.group(1);

            String source =
                    namedReExportMatcher.group(2);

            String[] parts =
                    splitExportList(
                            exports
                    );

            for (String part : parts) {

                String normalized =
                        part.trim();

                if (
                        normalized.isBlank()
                ) {

                    continue;
                }

                result.add(
                        "reexport:named:"
                                + normalized
                                + ":from:"
                                + source
                );
            }
        }

        // =====================================================
        // NAMESPACE RE-EXPORT
        // =====================================================

        Matcher namespaceReExportMatcher =
                JAVASCRIPT_NAMESPACE_RE_EXPORT.matcher(
                        content
                );

        while (namespaceReExportMatcher.find()) {

            String namespace =
                    namespaceReExportMatcher.group(1);

            String source =
                    namespaceReExportMatcher.group(2);

            result.add(
                    "reexport:namespace:"
                            + namespace
                            + ":from:"
                            + source
            );
        }

        // =====================================================
        // TYPE RE-EXPORT
        // =====================================================

        Matcher typeReExportMatcher =
                JAVASCRIPT_TYPE_RE_EXPORT.matcher(
                        content
                );

        while (typeReExportMatcher.find()) {

            String exports =
                    typeReExportMatcher.group(1);

            String source =
                    typeReExportMatcher.group(2);

            String[] parts =
                    splitExportList(
                            exports
                    );

            for (String part : parts) {

                String normalized =
                        part.trim();

                if (
                        normalized.isBlank()
                ) {

                    continue;
                }

                result.add(
                        "reexport:type:"
                                + normalized
                                + ":from:"
                                + source
                );
            }
        }

        // =====================================================
        // LOCAL NAMED EXPORTS
        // =====================================================

        Matcher namedExportMatcher =
                JAVASCRIPT_NAMED_EXPORT.matcher(
                        content
                );

        while (namedExportMatcher.find()) {

            String exports =
                    namedExportMatcher.group(1);

            String[] parts =
                    splitExportList(
                            exports
                    );

            for (String part : parts) {

                String normalized =
                        part.trim();

                if (
                        normalized.isBlank()
                ) {

                    continue;
                }

                String[] aliasParts =
                        normalized.split(
                                "\\s+as\\s+",
                                2
                        );

                if (aliasParts.length == 2) {

                    String original =
                            aliasParts[0].trim();

                    String exportedName =
                            aliasParts[1].trim();

                    if (
                            "default".equals(
                                    exportedName
                            )
                    ) {

                        result.add(
                                "default:reference:"
                                        + original
                        );

                    } else {

                        result.add(
                                "named:reference:"
                                        + original
                                        + ":as:"
                                        + exportedName
                        );
                    }

                } else {

                    result.add(
                            "named:reference:"
                                    + normalized
                    );
                }
            }
        }

        // =====================================================
        // STAR RE-EXPORT
        // =====================================================

        Matcher starExportMatcher =
                JAVASCRIPT_STAR_EXPORT.matcher(
                        content
                );

        while (starExportMatcher.find()) {

            result.add(
                    "star:"
                            + starExportMatcher.group(1)
            );
        }

        return result;
    }

    private boolean containsDefaultFunctionOrClass(
            List<String> exports,
            String name
    ) {

        if (
                exports == null
                        || name == null
                        || name.isBlank()
        ) {

            return false;
        }

        return exports.contains(
                "default:function:" + name
        )
                || exports.contains(
                "default:class:" + name
        );
    }

    private String[] splitExportList(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return new String[0];
        }

        List<String> parts =
                new ArrayList<>();

        StringBuilder current =
                new StringBuilder();

        int depth =
                0;

        boolean insideString =
                false;

        char stringDelimiter =
                '\0';

        boolean escaped =
                false;

        for (int i = 0; i < value.length(); i++) {

            char ch =
                    value.charAt(i);

            if (escaped) {

                current.append(ch);

                escaped = false;

                continue;
            }

            if (
                    insideString
                            && ch == '\\'
            ) {

                current.append(ch);

                escaped = true;

                continue;
            }

            if (insideString) {

                current.append(ch);

                if (
                        ch == stringDelimiter
                ) {

                    insideString =
                            false;
                }

                continue;
            }

            if (
                    ch == '"'
                            || ch == '\''
                            || ch == '`'
            ) {

                insideString = true;

                stringDelimiter = ch;

                current.append(ch);

                continue;
            }

            if (
                    ch == '<'
                            || ch == '('
                            || ch == '['
            ) {

                depth++;

                current.append(ch);

                continue;
            }

            if (
                    ch == '>'
                            || ch == ')'
                            || ch == ']'
            ) {

                depth = Math.max(
                        0,
                        depth - 1
                );

                current.append(ch);

                continue;
            }

            if (
                    ch == ','
                            && depth == 0
            ) {

                parts.add(
                        current.toString()
                );

                current.setLength(
                        0
                );

                continue;
            }

            current.append(ch);
        }

        if (
                current.length() > 0
        ) {

            parts.add(
                    current.toString()
            );
        }

        return parts.toArray(
                new String[0]
        );
    }

    private String extractMethodNameAndParameters(
            String publicMethodSignature
    ) {

        if (
                publicMethodSignature == null
                        || publicMethodSignature.isBlank()
        ) {

            return "";
        }

        int firstSpace =
                publicMethodSignature.indexOf(' ');

        if (firstSpace < 0) {

            return publicMethodSignature.trim();
        }

        return publicMethodSignature
                .substring(
                        firstSpace + 1
                )
                .trim();
    }

    private boolean sameMethodNameAndParameters(
            String first,
            String second
    ) {

        if (
                first == null
                        || second == null
        ) {

            return false;
        }

        int firstSpace =
                first.indexOf(' ');

        int secondSpace =
                second.indexOf(' ');

        if (
                firstSpace < 0
                        || secondSpace < 0
        ) {

            return false;
        }

        String firstMethod =
                first.substring(
                                firstSpace + 1
                        )
                        .trim();

        String secondMethod =
                second.substring(
                                secondSpace + 1
                        )
                        .trim();

        return firstMethod.equals(
                secondMethod
        );
    }

    private boolean sameFieldName(
            String first,
            String second
    ) {

        if (
                first == null
                        || second == null
        ) {

            return false;
        }

        int firstSpace =
                first.lastIndexOf(' ');

        int secondSpace =
                second.lastIndexOf(' ');

        if (
                firstSpace < 0
                        || secondSpace < 0
        ) {

            return false;
        }

        return first.substring(
                        firstSpace + 1
                )
                .trim()
                .equals(
                        second.substring(
                                        secondSpace + 1
                                )
                                .trim()
                );
    }

    private String normalizeJavaParameters(
            String parameters
    ) {

        if (
                parameters == null
                        || parameters.isBlank()
        ) {

            return "";
        }

        String normalized =
                parameters
                        .replaceAll(
                                "@[A-Za-z_$][\\w$]*(?:\\([^)]*\\))?\\s*",
                                ""
                        )
                        .replaceAll(
                                "\\bfinal\\s+",
                                ""
                        )
                        .replaceAll(
                                "\\s+",
                                " "
                        )
                        .trim();

        String[] roughParameters =
                splitJavaParameters(
                        normalized
                );

        List<String> cleaned =
                new ArrayList<>();

        for (String parameter : roughParameters) {

            String value =
                    parameter.trim();

            if (
                    value.isBlank()
            ) {

                continue;
            }

            value =
                    value.replaceFirst(
                                    "\\s+[A-Za-z_$][\\w$]*$",
                                    ""
                            )
                            .trim();

            cleaned.add(
                    value
            );
        }

        return String.join(
                ",",
                cleaned
        );
    }

    private String[] splitJavaParameters(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return new String[0];
        }

        List<String> parts =
                new ArrayList<>();

        StringBuilder current =
                new StringBuilder();

        int angleDepth =
                0;

        int bracketDepth =
                0;

        int parenDepth =
                0;

        for (int i = 0; i < value.length(); i++) {

            char ch =
                    value.charAt(i);

            if (ch == '<') {

                angleDepth++;

            } else if (
                    ch == '>'
                            && angleDepth > 0
            ) {

                angleDepth--;

            } else if (ch == '[') {

                bracketDepth++;

            } else if (
                    ch == ']'
                            && bracketDepth > 0
            ) {

                bracketDepth--;

            } else if (ch == '(') {

                parenDepth++;

            } else if (
                    ch == ')'
                            && parenDepth > 0
            ) {

                parenDepth--;

            }

            if (
                    ch == ','
                            && angleDepth == 0
                            && bracketDepth == 0
                            && parenDepth == 0
            ) {

                parts.add(
                        current.toString()
                );

                current.setLength(
                        0
                );

                continue;
            }

            current.append(ch);
        }

        if (
                current.length() > 0
        ) {

            parts.add(
                    current.toString()
            );
        }

        return parts.toArray(
                new String[0]
        );
    }

    private String maskJavaStructuralContent(
            String content
    ) {

        if (
                content == null
                        || content.isEmpty()
        ) {

            return content;
        }

        StringBuilder result =
                new StringBuilder(
                        content.length()
                );

        boolean lineComment = false;
        boolean blockComment = false;
        boolean stringLiteral = false;
        boolean charLiteral = false;
        boolean textBlock = false;
        boolean escaped = false;

        for (
                int i = 0;
                i < content.length();
                i++
        ) {

            char current =
                    content.charAt(i);

            char next =
                    i + 1 < content.length()
                            ? content.charAt(i + 1)
                            : '\0';

            char next2 =
                    i + 2 < content.length()
                            ? content.charAt(i + 2)
                            : '\0';

            if (lineComment) {

                if (
                        current == '\n'
                                || current == '\r'
                ) {

                    lineComment = false;

                    result.append(
                            current
                    );

                } else {

                    result.append(' ');
                }

                continue;
            }

            if (blockComment) {

                if (
                        current == '*'
                                && next == '/'
                ) {

                    result.append(' ');
                    result.append(' ');

                    i++;

                    blockComment = false;

                } else if (
                        current == '\n'
                                || current == '\r'
                ) {

                    result.append(
                            current
                    );

                } else {

                    result.append(' ');
                }

                continue;
            }

            if (textBlock) {

                if (
                        current == '"'
                                && next == '"'
                                && next2 == '"'
                ) {

                    result.append(' ');
                    result.append(' ');
                    result.append(' ');

                    i += 2;

                    textBlock = false;

                } else if (
                        current == '\n'
                                || current == '\r'
                ) {

                    result.append(
                            current
                    );

                } else {

                    result.append(' ');
                }

                continue;
            }

            if (stringLiteral) {

                if (escaped) {

                    if (
                            current == '\n'
                                    || current == '\r'
                    ) {

                        result.append(
                                current
                        );

                    } else {

                        result.append(' ');
                    }

                    escaped = false;

                    continue;
                }

                if (current == '\\') {

                    result.append(' ');

                    escaped = true;

                    continue;
                }

                if (current == '"') {

                    result.append(' ');

                    stringLiteral = false;

                } else if (
                        current == '\n'
                                || current == '\r'
                ) {

                    result.append(
                            current
                    );

                } else {

                    result.append(' ');
                }

                continue;
            }

            if (charLiteral) {

                if (escaped) {

                    if (
                            current == '\n'
                                    || current == '\r'
                    ) {

                        result.append(
                                current
                        );

                    } else {

                        result.append(' ');
                    }

                    escaped = false;

                    continue;
                }

                if (current == '\\') {

                    result.append(' ');

                    escaped = true;

                    continue;
                }

                if (current == '\'') {

                    result.append(' ');

                    charLiteral = false;

                } else if (
                        current == '\n'
                                || current == '\r'
                ) {

                    result.append(
                            current
                    );

                } else {

                    result.append(' ');
                }

                continue;
            }

            if (
                    current == '/'
                            && next == '/'
            ) {

                result.append(' ');
                result.append(' ');

                i++;

                lineComment = true;

                continue;
            }

            if (
                    current == '/'
                            && next == '*'
            ) {

                result.append(' ');
                result.append(' ');

                i++;

                blockComment = true;

                continue;
            }

            if (
                    current == '"'
                            && next == '"'
                            && next2 == '"'
            ) {

                result.append(' ');
                result.append(' ');
                result.append(' ');

                i += 2;

                textBlock = true;

                continue;
            }

            if (current == '"') {

                result.append(' ');

                stringLiteral = true;

                continue;
            }

            if (current == '\'') {

                result.append(' ');

                charLiteral = true;

                continue;
            }

            result.append(current);
        }

        return result.toString();
    }

    private String removeJavaScriptComments(
            String content
    ) {

        if (
                content == null
                        || content.isEmpty()
        ) {

            return content;
        }

        StringBuilder result =
                new StringBuilder(
                        content.length()
                );

        boolean lineComment = false;
        boolean blockComment = false;
        boolean singleQuote = false;
        boolean doubleQuote = false;
        boolean templateLiteral = false;
        boolean escaped = false;

        for (
                int i = 0;
                i < content.length();
                i++
        ) {

            char current =
                    content.charAt(i);

            char next =
                    i + 1 < content.length()
                            ? content.charAt(i + 1)
                            : '\0';

            if (lineComment) {

                if (
                        current == '\n'
                                || current == '\r'
                ) {

                    lineComment = false;

                    result.append(
                            current
                    );

                } else {

                    result.append(' ');
                }

                continue;
            }

            if (blockComment) {

                if (
                        current == '*'
                                && next == '/'
                ) {

                    result.append(' ');
                    result.append(' ');

                    i++;

                    blockComment = false;

                } else if (
                        current == '\n'
                                || current == '\r'
                ) {

                    result.append(
                            current
                    );

                } else {

                    result.append(' ');
                }

                continue;
            }

            if (
                    singleQuote
                            || doubleQuote
                            || templateLiteral
            ) {

                result.append(
                        current
                );

                if (escaped) {

                    escaped = false;

                    continue;
                }

                if (current == '\\') {

                    escaped = true;

                    continue;
                }

                if (
                        singleQuote
                                && current == '\''
                ) {

                    singleQuote = false;

                } else if (
                        doubleQuote
                                && current == '"'
                ) {

                    doubleQuote = false;

                } else if (
                        templateLiteral
                                && current == '`'
                ) {

                    templateLiteral = false;
                }

                continue;
            }

            if (
                    current == '/'
                            && next == '/'
            ) {

                result.append(' ');
                result.append(' ');

                i++;

                lineComment = true;

                continue;
            }

            if (
                    current == '/'
                            && next == '*'
            ) {

                result.append(' ');
                result.append(' ');

                i++;

                blockComment = true;

                continue;
            }

            if (current == '\'') {

                result.append(
                        current
                );

                singleQuote = true;

                continue;
            }

            if (current == '"') {

                result.append(
                        current
                );

                doubleQuote = true;

                continue;
            }

            if (current == '`') {

                result.append(
                        current
                );

                templateLiteral = true;

                continue;
            }

            result.append(
                    current
            );
        }

        return result.toString();
    }

    private Path resolveProjectFile(
            String projectPath,
            String filePath
    ) {

        Path project;

        try {

            project =
                    Paths.get(
                                    projectPath
                            )
                            .toAbsolutePath()
                            .normalize()
                            .toRealPath();

        } catch (Exception e) {

            throw new SecurityException(
                    "Safety validation could not resolve project root."
            );
        }

        Path requested =
                Paths.get(
                        filePath
                );

        if (requested.isAbsolute()) {

            throw new SecurityException(
                    "Safety validation blocked absolute file path: "
                            + filePath
            );
        }

        Path resolved =
                project
                        .resolve(filePath)
                        .normalize();

        if (!resolved.startsWith(project)) {

            throw new SecurityException(
                    "Safety validation blocked file outside project root: "
                            + filePath
            );
        }

        try {

            Path realFile =
                    resolved.toRealPath();

            if (!realFile.startsWith(project)) {

                throw new SecurityException(
                        "Safety validation blocked symlink escape outside project root: "
                                + filePath
                );
            }

            return realFile;

        } catch (SecurityException e) {

            throw e;

        } catch (Exception e) {

            throw new SecurityException(
                    "Safety validation could not resolve target file safely: "
                            + filePath
            );
        }
    }

    public static class ValidationResult {

        private final boolean accepted;

        private final String message;

        private ValidationResult(
                boolean accepted,
                String message
        ) {

            this.accepted =
                    accepted;

            this.message =
                    message;
        }

        public static ValidationResult accepted(
                String message
        ) {

            return new ValidationResult(
                    true,
                    message
            );
        }

        public static ValidationResult rejected(
                String message
        ) {

            return new ValidationResult(
                    false,
                    message
            );
        }

        public boolean isAccepted() {

            return accepted;
        }

        public boolean isRejected() {

            return !accepted;
        }

        public String getMessage() {

            return message;
        }
    }
}