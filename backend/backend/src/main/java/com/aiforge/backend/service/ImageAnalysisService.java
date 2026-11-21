package com.aiforge.backend.service;

import net.sourceforge.tess4j.ITesseract;
import net.sourceforge.tess4j.Tesseract;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

@Service
public class ImageAnalysisService {

    private final GeminiService geminiService;

    public ImageAnalysisService(
            GeminiService geminiService
    ) {
        this.geminiService = geminiService;
    }

    // =========================================
    // MAIN IMAGE ANALYSIS
    // =========================================

    public String analyzeImage(
            String imagePath,
            String userPrompt
    ) {

        try {

            File file =
                    new File(imagePath);

            String safeUserPrompt =
                    userPrompt == null
                            ? ""
                            : userPrompt.trim();

            // =========================================
// VISUAL REQUEST DETECTION
// =========================================

            boolean wantsVisualHighlight =
                    safeUserPrompt.matches(
                            "(?i).*(\\b(highlight|circle|box|mark|point|locate)\\b"
                                    + "|show me|show this|dikhao|dikha do|dikha"
                                    + "|circle karo|box karo|mark karo|point karo"
                                    + "|highlight karo|yahan dikhao|isko dikhao"
                                    + "|is part ko dikhao|is jagah ko dikhao|find this).*"
                    );

            String requestedTarget =
                    extractRequestedTarget(
                            safeUserPrompt
                    );

            System.out.println(
                    "VISUAL HIGHLIGHT REQUEST = "
                            + wantsVisualHighlight
            );

            System.out.println(
                    "REQUESTED VISUAL TARGET = "
                            + requestedTarget
            );

            BufferedImage image =
                    ImageIO.read(file);

            if (image == null) {

                return "Unable to read image.";
            }

            int width =
                    image.getWidth();

            int height =
                    image.getHeight();


            // =========================================
            // DOMINANT COLOR
            // =========================================

            String dominantColor =
                    findDominantColor(
                            image
                    );


            // =========================================
            // OCR
            // =========================================

            /*
             * OCR currently skipped because
             * Gemini Vision handles screen text.
             */
            String extractedText =
                    "OCR skipped. Visual analysis is handled by Gemini Vision.";


            // =========================================
            // GEMINI VISION DESCRIPTION
            // =========================================

            String visionDescription = "";

            if (wantsVisualHighlight) {

                visionDescription =
                        "Visual highlight requested. Target: "
                                + requestedTarget;

                System.out.println(
                        "GEMINI VISION DESCRIPTION SKIPPED -> VISUAL COMMAND"
                );

            } else {

                try {

                    visionDescription =
                            geminiService.generateVisionResponse(
                                    Files.readAllBytes(
                                            file.toPath()
                                    ),
                                    "image/jpeg",
                                    """
                                    User request:
                                    %s
            
                                    Carefully inspect this image.
            
                                    Answer the user's request using only
                                    what is visibly present.
            
                                    Identify relevant applications,
                                    documents, text, diagrams, formulas,
                                    and visible controls.
            
                                    Do not guess or invent anything.
                                    Answer in concise Roman Hindi.
                                    """.formatted(
                                            safeUserPrompt
                                    )
                            );

                } catch (Exception visionError) {

                    System.out.println(
                            "GEMINI VISION DESCRIPTION FAILED = "
                                    + visionError.getMessage()
                    );

                    visionDescription = "";
                }
            }


            // =========================================
            // GEMINI VISION ANNOTATIONS
            // =========================================

            String visionAnnotations =
                    "{\"annotations\":[]}";




            System.out.println(
                    "VISUAL HIGHLIGHT REQUEST = "
                            + wantsVisualHighlight
            );

            if (wantsVisualHighlight) {

                try {

                    visionAnnotations =
                            geminiService.generateVisionAnnotations(
                                    Files.readAllBytes(
                                            file.toPath()
                                    ),
                                    "image/jpeg",
                                    """
                                    User request:
                                    %s
            
                                    Inspect this image and locate
                                    the specific visible target requested
                                    by the user.
            
                                    Return ONLY valid JSON.
            
                                    Use this exact format:
            
                                    {
                                      "annotations": [
                                        {
                                          "type": "box",
                                          "x": 0,
                                          "y": 0,
                                          "width": 0,
                                          "height": 0,
                                          "text": ""
                                        }
                                      ]
                                    }
                                    
                                            Requested target:
                                            %s
                                            
                                            Critical rules:
                                            - Find the requested target in the actual external application or document.
                                            - Ignore the AIForge chat history, current prompt text,
                                              buttons, and Live Screen Preview thumbnails.
                                            - Do not highlight a copy of the command displayed inside AIForge.
                                            - Use coordinates from the original full screenshot pixels.
                                            - Return an empty annotations array if the actual target
                                              cannot be located confidently.
            
                                    Rules:
                                    - Prioritize the exact target requested.
                                    - Coordinates must refer to original image pixels.
                                    - Do not guess coordinates.
                                    - Do not invent objects.
                                    - Include only clearly visible targets.
                                    - Maximum 5 annotations.
            
                                    If the requested target cannot be
                                    clearly located, return:
            
                                    {
                                      "annotations": []
                                    }
                                   """.formatted(
                                            safeUserPrompt,
                                            requestedTarget
                                    )
                            );


                } catch (Exception annotationError) {

                    System.out.println(
                            "GEMINI VISION ANNOTATION FAILED = "
                                    + annotationError.getMessage()
                    );

                    visionAnnotations =
                            "{\"annotations\":[]}";
                }

            } else {

                System.out.println(
                        "VISION ANNOTATION SKIPPED -> NORMAL SCREEN QUESTION"
                );
            }

            System.out.println(
                    "VISUAL HIGHLIGHT REQUEST = "
                            + wantsVisualHighlight
            );

            System.out.println(
                    "REQUESTED VISUAL TARGET = "
                            + requestedTarget
            );

            // =========================================
            // FINAL COMPACT DESCRIPTION
            // =========================================

            return buildCompactDescription(
                    width,
                    height,
                    dominantColor,
                    extractedText,
                    visionDescription,
                    visionAnnotations
            );

        } catch (Exception e) {

            System.out.println(
                    "IMAGE ANALYSIS ERROR = "
                            + e.getMessage()
            );

            e.printStackTrace();

            return "Image analysis failed.";
        }
    }


    // =========================================
    // BACKWARD COMPATIBILITY
    // =========================================

    /*
     * Agar project me koi purana code
     * analyzeImage(imagePath) call karta hai,
     * to wo bhi break nahi hoga.
     */
    public String analyzeImage(
            String imagePath
    ) {

        return analyzeImage(
                imagePath,
                ""
        );
    }


    // =========================================
    // OCR
    // =========================================

    private String extractText(
            File imageFile
    ) {

        try {

            ITesseract tesseract =
                    new Tesseract();


            /*
             * IMPORTANT
             *
             * Is folder me tessdata hona chahiye.
             *
             * Example:
             *
             * backend/tessdata/eng.traineddata
             */
            tesseract.setDatapath(
                    "tessdata"
            );


            /*
             * English OCR
             */
            tesseract.setLanguage(
                    "eng"
            );


            String text =
                    tesseract.doOCR(
                            imageFile
                    );


            if (
                    text == null
                            || text.isBlank()
            ) {

                return "No readable text detected.";
            }


            String cleanedText =
                    cleanOcrText(
                            text
                    );

            return cleanedText;


        } catch (Exception e) {

            System.out.println(
                    "OCR ERROR = "
                            + e.getMessage()
            );

            return "OCR text extraction failed.";
        }
    }


    // =========================================
    // DOMINANT COLOR
    // =========================================

    private String findDominantColor(
            BufferedImage image
    ) {

        Map<String, Integer> colors =
                new HashMap<>();


        for (
                int y = 0;
                y < image.getHeight();
                y += 10
        ) {

            for (
                    int x = 0;
                    x < image.getWidth();
                    x += 10
            ) {

                Color color =
                        new Color(
                                image.getRGB(
                                        x,
                                        y
                                )
                        );


                String colorName =
                        getColorName(
                                color
                        );


                colors.put(
                        colorName,
                        colors.getOrDefault(
                                colorName,
                                0
                        ) + 1
                );
            }
        }


        return colors
                .entrySet()
                .stream()
                .max(
                        Map.Entry.comparingByValue()
                )
                .map(
                        Map.Entry::getKey
                )
                .orElse(
                        "Unknown"
                );
    }


    // =========================================
    // OCR CLEANUP
    // =========================================

    private String cleanOcrText(
            String text
    ) {

        if (
                text == null
                        || text.isBlank()
        ) {

            return "No readable text detected.";
        }


        String cleaned =
                text
                        // Tabs / extra spaces
                        .replaceAll(
                                "[ \\t]+",
                                " "
                        )

                        // 3+ blank lines -> 1 blank line
                        .replaceAll(
                                "\\n{3,}",
                                "\n\n"
                        )

                        // Common broken URL OCR
                        .replace(
                                "https:/i",
                                "https://"
                        )

                        .replace(
                                "http:/i",
                                "http://"
                        )

                        // Remove lines with only symbols/noise
                        .replaceAll(
                                "(?m)^[^A-Za-z0-9]{1,5}$",
                                ""
                        )

                        // Trim each line
                        .replaceAll(
                                "(?m)^\\s+|\\s+$",
                                ""
                        )

                        .trim();


        return cleaned;
    }


    // =========================================
    // BUILD FINAL DESCRIPTION
    // =========================================

    private String buildCompactDescription(
            int width,
            int height,
            String dominantColor,
            String extractedText,
            String visionDescription,
            String visionAnnotations
    ) {

        String safeText =
                extractedText == null
                        ? ""
                        : extractedText.trim();


        if (
                safeText.length() > 3000
        ) {

            safeText =
                    safeText.substring(
                            0,
                            3000
                    )
                            + "\n[Text truncated]";
        }


        return """
                SCREEN ANALYSIS

                Resolution: %d x %d
                Dominant Color: %s

                VISION UNDERSTANDING:
                %s

                VISION ANNOTATIONS:
                %s

                VISIBLE TEXT:
                %s
                """.formatted(
                width,
                height,
                dominantColor,
                visionDescription == null
                        ? "No visual description available."
                        : visionDescription.trim(),
                visionAnnotations == null
                        ? "{\"annotations\":[]}"
                        : visionAnnotations.trim(),
                safeText
        );
    }


    private String extractRequestedTarget(
            String prompt
    ) {

        if (
                prompt == null ||
                        prompt.isBlank()
        ) {
            return "";
        }

        String target =
                prompt.trim();

        target = target.replaceFirst(
                "(?i)\\s+ko\\s+(?:circle|box|highlight|mark|point)\\s+(?:karo|kar\\s+do|kardo|do)\\s*$",
                ""
        );

        target = target.replaceFirst(
                "(?i)\\s+(?:circle|box|highlight|mark|point)\\s+(?:karo|kar\\s+do|kardo|do)\\s*$",
                ""
        );

        target = target.trim();

        return target.isBlank()
                ? prompt.trim()
                : target;
    }


    // =========================================
    // COLOR CLASSIFICATION
    // =========================================

    private String getColorName(
            Color color
    ) {

        int r =
                color.getRed();

        int g =
                color.getGreen();

        int b =
                color.getBlue();


        if (
                r > 220
                        && g > 220
                        && b > 220
        ) {

            return "White";
        }


        if (
                r < 40
                        && g < 40
                        && b < 40
        ) {

            return "Black";
        }


        if (
                r > g * 1.4
                        && r > b * 1.4
        ) {

            return "Red";
        }


        if (
                g > r * 1.3
                        && g > b * 1.2
        ) {

            return "Green";
        }


        if (
                b > r * 1.3
                        && b > g * 1.2
        ) {

            return "Blue";
        }


        if (
                r > 180
                        && g > 150
                        && b < 100
        ) {

            return "Yellow";
        }


        if (
                Math.abs(r - g) < 25
                        &&
                        Math.abs(g - b) < 25
        ) {

            return "Gray";
        }


        return "Mixed/Other";
    }
}