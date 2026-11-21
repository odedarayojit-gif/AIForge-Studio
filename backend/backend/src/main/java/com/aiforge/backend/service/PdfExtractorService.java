package com.aiforge.backend.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;

import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;
import java.awt.image.BufferedImage;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

@Service
public class PdfExtractorService {


    public String extractSmartPage(
            String filePath,
            int pageNumber
    ) throws IOException {

        File file = new File(filePath);

        try (PDDocument document =
                     Loader.loadPDF(file)) {

            // -----------------------------
            // 1. Normal selectable text
            // -----------------------------

            PDFTextStripper stripper =
                    new PDFTextStripper();

            stripper.setStartPage(pageNumber);
            stripper.setEndPage(pageNumber);

            String normalText =
                    stripper.getText(document);


            // -----------------------------
            // 2. Embedded image OCR
            // -----------------------------

            PDPage page =
                    document.getPage(
                            pageNumber - 1
                    );

            PDResources resources =
                    page.getResources();


            Tesseract tesseract =
                    new Tesseract();

            tesseract.setDatapath(
                    "C:\\Program Files\\Tesseract-OCR\\tessdata"
            );

            tesseract.setLanguage("eng");

            tesseract.setPageSegMode(6);

            tesseract.setVariable(
                    "preserve_interword_spaces",
                    "1"
            );


            StringBuilder imageText =
                    new StringBuilder();


            for (COSName name :
                    resources.getXObjectNames()) {

                PDXObject object =
                        resources.getXObject(name);


                if (object instanceof PDImageXObject image) {

                    BufferedImage bufferedImage =
                            image.getImage();


                    // Logo/icons ignore
                    if (bufferedImage.getWidth() < 120 ||
                            bufferedImage.getHeight() < 50) {

                        continue;
                    }


                    try {

                        String ocr =
                                tesseract.doOCR(
                                        bufferedImage
                                );

                        if (ocr != null &&
                                !ocr.isBlank()) {

                            String cleanedOcr =
                                    ocr
                                            .replace("\f", "")
                                            .trim();

                            // Very short/noisy logo OCR ignore
                            if (cleanedOcr.length() < 20) {
                                continue;
                            }

                            imageText
                                    .append("\n")
                                    .append("[IMAGE OCR]\n")
                                    .append(cleanedOcr)
                                    .append("\n");
                        }
                    } catch (TesseractException e) {

                        System.out.println(
                                "OCR failed on page "
                                        + pageNumber
                        );

                    }
                }
            }


            // -----------------------------
            // 3. Merge
            // -----------------------------

            return """
                     [SELECTABLE PDF TEXT]
                    
                    %s
                    
                    [TEXT EXTRACTED FROM IMAGES]
                    
                    %s
                    """.formatted(
                    normalText,
                    imageText.toString()
            );
        }
    }
}