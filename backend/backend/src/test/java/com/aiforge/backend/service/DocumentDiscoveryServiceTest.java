package com.aiforge.backend.service;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentDiscoveryServiceTest {

    @Test
    void discoversPptxByExactFilenameAlternateFilenameAndContentWithoutModifyingFiles(@TempDir Path authorizedDir, @TempDir Path unauthorizedDir) throws Exception {
        Path exactPptx = authorizedDir.resolve("DAA_Unit_4.pptx");
        Path altPptx = authorizedDir.resolve("Algorithms_Unit_IV.pptx");
        Path unrelatedPptx = authorizedDir.resolve("Operating_Systems_Unit_1.pptx");
        Path outsidePptx = unauthorizedDir.resolve("Secret_DAA_Unit_4.pptx");

        writeRealPptx(exactPptx, List.of(
                "DAA Unit 4 - Dynamic Programming",
                "0/1 Knapsack and Matrix Chain Multiplication"
        ));
        writeRealPptx(altPptx, List.of(
                "Design and Analysis of Algorithms Unit IV",
                "Bellman-Ford and All-Pairs Shortest Paths"
        ));
        writeRealPptx(unrelatedPptx, List.of(
                "Operating Systems Unit 1",
                "Process Scheduling and Deadlocks"
        ));
        writeRealPptx(outsidePptx, List.of("Unauthorized external deck"));

        String hashBeforeExact = sha256(exactPptx);
        String hashBeforeAlt = sha256(altPptx);

        User user = new User();
        user.setId(7L);
        user.setEmail("student@aiforge.local");

        Project authorizedFolder = new Project();
        authorizedFolder.setId(101L);
        authorizedFolder.setName("Study Folder");
        authorizedFolder.setProjectPath(authorizedDir.toString());

        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.findByUserEmailOrderByCreatedAtDesc("student@aiforge.local"))
                .thenReturn(List.of(authorizedFolder));
        when(projectRepo.findByIdAndUserEmail(101L, "student@aiforge.local"))
                .thenReturn(Optional.of(authorizedFolder));
        when(projectRepo.findByIdAndUserEmail(999L, "student@aiforge.local"))
                .thenReturn(Optional.empty());

        DocumentDiscoveryService discovery = new DocumentDiscoveryService(projectRepo, new ProjectFileSearchService());

        // 1. Exact + alternate filename search ("Find my DAA Unit 4 PPT")
        Map<String, Object> res = discovery.discoverDocuments(user, "Find my DAA Unit 4 PPT", null, 10);
        assertEquals(true, res.get("ok"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> matches = (List<Map<String, Object>>) res.get("matches");
        assertTrue(matches.size() >= 2);
        assertEquals("DAA_Unit_4.pptx", matches.get(0).get("document_name"));
        assertTrue(matches.stream().anyMatch(m -> "Algorithms_Unit_IV.pptx".equals(m.get("document_name"))));
        assertFalse(matches.stream().anyMatch(m -> "Operating_Systems_Unit_1.pptx".equals(m.get("document_name"))));
        assertFalse(matches.stream().anyMatch(m -> "Secret_DAA_Unit_4.pptx".equals(m.get("document_name"))));

        // 2. Content-based slide search ("Bellman-Ford")
        Map<String, Object> contentRes = discovery.discoverDocuments(user, "Bellman-Ford", null, 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> contentMatches = (List<Map<String, Object>>) contentRes.get("matches");
        assertEquals(1, contentMatches.size());
        assertEquals("Algorithms_Unit_IV.pptx", contentMatches.get(0).get("document_name"));

        // 3. Native presentation slide reading
        Map<String, Object> docRes = discovery.readDocument(user, 101L, "DAA_Unit_4.pptx");
        assertEquals(true, docRes.get("ok"));
        assertEquals(2, docRes.get("slide_count"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> slides = (List<Map<String, Object>>) docRes.get("slides");
        assertTrue(String.valueOf(slides.get(0).get("text")).contains("Dynamic Programming"));
        assertTrue(String.valueOf(slides.get(1).get("text")).contains("Knapsack"));

        // 4. Unauthorized folder rejection
        assertThrows(ResponseStatusException.class, () ->
                discovery.discoverDocuments(user, "DAA", 999L, 10));
        assertThrows(ResponseStatusException.class, () ->
                discovery.readDocument(user, 999L, "DAA_Unit_4.pptx"));

        // 5. Original documents untouched
        assertEquals(hashBeforeExact, sha256(exactPptx));
        assertEquals(hashBeforeAlt, sha256(altPptx));
    }

    private static void writeRealPptx(Path target, List<String> slideTexts) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zos.write("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            for (int i = 0; i < slideTexts.size(); i++) {
                String xml = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                               xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                          <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>%s</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
                        </p:sld>
                        """.formatted(slideTexts.get(i));
                zos.putNextEntry(new ZipEntry("ppt/slides/slide" + (i + 1) + ".xml"));
                zos.write(xml.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        Files.write(target, baos.toByteArray());
    }

    private static String sha256(Path p) throws Exception {
        byte[] bytes = Files.readAllBytes(p);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
