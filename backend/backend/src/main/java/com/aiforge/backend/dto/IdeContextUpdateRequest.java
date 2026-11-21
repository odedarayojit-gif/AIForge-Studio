package com.aiforge.backend.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record IdeContextUpdateRequest(

        @NotBlank
        @Size(max = 1000)
        String projectRoot,

        @NotBlank
        @Pattern(regexp = "INTELLIJ|VS_CODE")
        String ideType,

        @NotBlank
        @Size(max = 2000)
        String filePath,

        @Size(max = 255)
        String fileName,

        @Size(max = 100)
        String fileType,

        boolean modified,

        @NotNull
        @Size(max = 300000)
        String content,

        @Size(max = 100000)
        String selectedText,

        @Min(0)
        Integer caretOffset,

        @Min(0)
        Integer selectionStart,

        @Min(0)
        Integer selectionEnd,

        @Size(max = 50000)
        String diagnostics,

        boolean windowFocused

) {
}