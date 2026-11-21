package com.aiforge.backend.controller;

import com.aiforge.backend.service.ImageAnalysisService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;

@RestController
@RequestMapping("/api/v1/image")
public class ImageAnalysisController {

    private final ImageAnalysisService imageAnalysisService;

    public ImageAnalysisController(
            ImageAnalysisService imageAnalysisService
    ) {
        this.imageAnalysisService =
                imageAnalysisService;
    }


    @PostMapping("/analyze")
    public ResponseEntity<String> analyzeImage(
            @RequestParam("file")
            MultipartFile file,

            @RequestParam(
                    value = "prompt",
                    required = false,
                    defaultValue = ""
            )
            String prompt
    ){

        if (file == null || file.isEmpty()) {

            return ResponseEntity
                    .badRequest()
                    .body(
                            "Image file is required."
                    );
        }


        File tempFile = null;

        try {

            String originalName =
                    file.getOriginalFilename();

            String extension =
                    ".png";

            if (
                    originalName != null
                            && originalName.contains(".")
            ) {

                extension =
                        originalName.substring(
                                originalName.lastIndexOf(".")
                        );
            }


            tempFile =
                    File.createTempFile(
                            "aiforge-image-",
                            extension
                    );


            file.transferTo(
                    tempFile
            );


            System.out.println(
                    "IMAGE RECEIVED = "
                            + tempFile.getAbsolutePath()
            );


            String result =
                    imageAnalysisService
                            .analyzeImage(
                                    tempFile.getAbsolutePath(),
                                    prompt
                            );


            return ResponseEntity.ok(
                    result
            );


        } catch (IOException e) {

            System.out.println(
                    "IMAGE UPLOAD ERROR = "
                            + e.getMessage()
            );


            return ResponseEntity
                    .internalServerError()
                    .body(
                            "Unable to process image."
                    );

        } finally {

            if (
                    tempFile != null
                            && tempFile.exists()
            ) {

                boolean deleted =
                        tempFile.delete();

                System.out.println(
                        "TEMP IMAGE DELETED = "
                                + deleted
                );
            }
        }
    }
}