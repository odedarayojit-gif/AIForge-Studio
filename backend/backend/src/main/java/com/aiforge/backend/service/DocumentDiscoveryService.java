package com.aiforge.backend.service;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Intelligent, read-only document and presentation discovery across user-authorized folders.
 * Supports .ppt, .pptx, .pdf, .docx, and .txt with canonical path validation, symlink checks,
 * bounded scanning, and secret redaction. Never grants silent full-disk access.
 */
@Service
public class DocumentDiscoveryService {

    public static final Set<String> SUPPORTED_EXTENSIONS = Set.of("ppt", "pptx", "pdf", "docx", "txt");
    public static final long MAX_DOCUMENT_BYTES = 25L * 1024L * 1024L;
    public static final int MAX_FILES_SCANNED = 15_000;
    public static final int MAX_RESULTS = 25;

    private static final Set<String> EXCLUDED_DIRS = Set.of(
            ".git", "node_modules", ".venv", "venv", "target", "dist", "build",
            "__pycache__", ".aiforge-backups", ".aiforge-locks", ".idea", ".gradle", "out", ".mvn"
    );

    private static final Set<String> STOP_WORDS = Set.of(
            "find", "my", "the", "a", "an", "for", "of", "in", "on", "to", "show", "me",
            "open", "search", "locate", "get", "document", "documents", "file", "files", "please"
    );

    private static final Map<String, Set<String>> QUERY_SYNONYMS = Map.ofEntries(
            Map.entry("daa", Set.of("design", "analysis", "algorithms", "algorithm")),
            Map.entry("os", Set.of("operating", "system", "systems")),
            Map.entry("dbms", Set.of("database", "management", "sql")),
            Map.entry("cn", Set.of("computer", "networks", "networking")),
            Map.entry("se", Set.of("software", "engineering")),
            Map.entry("ai", Set.of("artificial", "intelligence")),
            Map.entry("ml", Set.of("machine", "learning")),
            Map.entry("ppt", Set.of("pptx", "ppt", "presentation", "slides")),
            Map.entry("pptx", Set.of("pptx", "ppt", "presentation", "slides")),
            Map.entry("presentation", Set.of("pptx", "ppt", "slides")),
            Map.entry("slides", Set.of("pptx", "ppt", "presentation")),
            Map.entry("pdf", Set.of("pdf")),
            Map.entry("doc", Set.of("docx", "pdf", "txt")),
            Map.entry("docx", Set.of("docx")),
            Map.entry("notes", Set.of("pdf", "docx", "txt", "notes"))
    );

    private static final Map<String, String> ARABIC_TO_ROMAN = Map.ofEntries(
            Map.entry("1", "i"), Map.entry("2", "ii"), Map.entry("3", "iii"), Map.entry("4", "iv"),
            Map.entry("5", "v"), Map.entry("6", "vi"), Map.entry("7", "vii"), Map.entry("8", "viii"),
            Map.entry("9", "ix"), Map.entry("10", "x"), Map.entry("11", "xi"), Map.entry("12", "xii")
    );

    private static final Map<String, String> ROMAN_TO_ARABIC = Map.ofEntries(
            Map.entry("i", "1"), Map.entry("ii", "2"), Map.entry("iii", "3"), Map.entry("iv", "4"),
            Map.entry("v", "5"), Map.entry("vi", "6"), Map.entry("vii", "7"), Map.entry("viii", "8"),
            Map.entry("ix", "9"), Map.entry("x", "10"), Map.entry("xi", "11"), Map.entry("xii", "12")
    );

    private static final Pattern SLIDE_ENTRY_PATTERN = Pattern.compile("^ppt/slides/slide(\\d+)\\.xml$");

    private final ProjectRepository projectRepository;
    private final ProjectFileSearchService fileSearchService;

    public DocumentDiscoveryService(
            ProjectRepository projectRepository,
            ProjectFileSearchService fileSearchService
    ) {
        this.projectRepository = projectRepository;
        this.fileSearchService = fileSearchService;
    }

    public Map<String, Object> listAuthorizedFolders(User user) {
        if (user == null || user.getEmail() == null || user.getEmail().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        List<Project> owned = projectRepository.findByUserEmailOrderByCreatedAtDesc(user.getEmail());
        List<Map<String, Object>> authorized = new ArrayList<>();
        Set<Path> authorizedRoots = new LinkedHashSet<>();

        for (Project p : owned) {
            Path real = toRealDir(p.getProjectPath());
            if (real != null) {
                authorizedRoots.add(real);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.getId());
            item.put("name", p.getName());
            item.put("path", real != null ? real.toString() : p.getProjectPath());
            item.put("available", real != null);
            authorized.add(item);
        }

        List<Map<String, Object>> optionalPresets = new ArrayList<>();
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank()) {
            for (String label : List.of("Desktop", "Documents", "Downloads")) {
                Path candidate = Paths.get(userHome, label);
                Path real = toRealDir(candidate.toString());
                Map<String, Object> preset = new LinkedHashMap<>();
                preset.put("preset", label.toLowerCase(Locale.ROOT));
                preset.put("name", label);
                preset.put("path", real != null ? real.toString() : candidate.toString());
                preset.put("exists", real != null);
                preset.put("already_authorized", real != null && authorizedRoots.contains(real));
                optionalPresets.add(preset);
            }
        }

        return Map.of(
                "ok", true,
                "authorized_folders", authorized,
                "optional_presets", optionalPresets
        );
    }

    public Map<String, Object> authorizeFolder(
            User user,
            ProjectService projectService,
            String preset,
            String folderPath,
            String customName
    ) {
        if (user == null || user.getEmail() == null || user.getEmail().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        if (projectService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ProjectService is unavailable.");
        }

        String resolvedInput = folderPath == null ? "" : folderPath.trim();
        String derivedName = customName == null ? "" : customName.trim();
        if (preset != null && !preset.isBlank()) {
            String pNorm = preset.trim().toLowerCase(Locale.ROOT);
            String userHome = System.getProperty("user.home", "");
            if (userHome.isBlank()) {
                return Map.of("ok", false, "status", "invalid_folder", "message", "User home directory is unavailable.");
            }
            switch (pNorm) {
                case "desktop" -> {
                    resolvedInput = Paths.get(userHome, "Desktop").toString();
                    if (derivedName.isEmpty()) derivedName = "Desktop";
                }
                case "documents" -> {
                    resolvedInput = Paths.get(userHome, "Documents").toString();
                    if (derivedName.isEmpty()) derivedName = "Documents";
                }
                case "downloads" -> {
                    resolvedInput = Paths.get(userHome, "Downloads").toString();
                    if (derivedName.isEmpty()) derivedName = "Downloads";
                }
                default -> {
                    return Map.of("ok", false, "status", "invalid_preset", "message", "Supported presets: desktop, documents, downloads.");
                }
            }
        }

        if (resolvedInput.isBlank()) {
            return Map.of("ok", false, "status", "invalid_folder", "message", "folderPath or preset is required.");
        }

        Path real = toRealDir(resolvedInput);
        if (real == null || isUnsafeRoot(real)) {
            return Map.of(
                    "ok", false,
                    "status", "unsafe_or_missing_folder",
                    "message", "Folder must be an existing user directory (full drives, system folders, and browser profiles are blocked)."
            );
        }

        List<Project> existing = projectRepository.findByUserEmailOrderByCreatedAtDesc(user.getEmail());
        for (Project p : existing) {
            Path pReal = toRealDir(p.getProjectPath());
            if (pReal != null && pReal.equals(real)) {
                return Map.of(
                        "ok", true,
                        "status", "already_authorized",
                        "folder", Map.of("id", p.getId(), "name", p.getName(), "path", real.toString())
                );
            }
        }

        if (derivedName.isEmpty()) {
            derivedName = real.getFileName() != null ? real.getFileName().toString() : "Authorized Folder";
        }
        Project saved = projectService.addProject(derivedName, real.toString());
        return Map.of(
                "ok", true,
                "status", "authorized",
                "folder", Map.of("id", saved.getId(), "name", saved.getName(), "path", real.toString())
        );
    }

    public Map<String, Object> discoverDocuments(User user, String query, Long projectId, Integer limit) {
        if (user == null || user.getEmail() == null || user.getEmail().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        String rawQuery = query == null ? "" : query.trim();
        if (rawQuery.isEmpty()) {
            return Map.of("ok", false, "status", "invalid_query", "message", "Document search query must not be empty.");
        }

        List<Project> targetFolders = resolveAuthorizedFolders(user, projectId);
        int maxResults = limit == null ? MAX_RESULTS : Math.max(1, Math.min(MAX_RESULTS, limit));

        ParsedQuery pq = parseQuery(rawQuery);
        List<Map<String, Object>> searchedFolders = new ArrayList<>();
        List<ScoredMatch> matches = new ArrayList<>();
        AtomicInteger scanned = new AtomicInteger(0);

        for (Project folder : targetFolders) {
            Path root = toRealDir(folder.getProjectPath());
            if (root == null) {
                continue;
            }
            searchedFolders.add(Map.of(
                    "id", folder.getId(),
                    "name", folder.getName(),
                    "path", root.toString()
            ));
            scanFolderForDocuments(folder, root, pq, scanned, matches);
        }

        matches.sort(Comparator.comparingDouble(ScoredMatch::confidence).reversed()
                .thenComparing(ScoredMatch::documentName, String.CASE_INSENSITIVE_ORDER));

        List<Map<String, Object>> outMatches = new ArrayList<>();
        for (int i = 0; i < Math.min(maxResults, matches.size()); i++) {
            outMatches.add(matches.get(i).toMap());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("status", outMatches.isEmpty() ? "no_matches" : "ok");
        out.put("query", rawQuery);
        out.put("supported_formats", SUPPORTED_EXTENSIONS.stream().sorted().toList());
        out.put("searched_folders", searchedFolders);
        out.put("files_scanned", scanned.get());
        out.put("matches", outMatches);
        if (outMatches.isEmpty()) {
            out.put("message", searchedFolders.isEmpty()
                    ? "No authorized folders are registered. Authorize Desktop, Documents, Downloads, or a study folder to discover documents."
                    : "No matching documents found across " + searchedFolders.size() + " authorized folder(s).");
        }
        return out;
    }

    public Map<String, Object> readDocument(User user, Long projectId, String relativePath) {
        if (user == null || user.getEmail() == null || user.getEmail().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        if (projectId == null) {
            return Map.of("ok", false, "status", "project_id_required", "message", "projectId of the authorized folder is required.");
        }
        Project folder = projectRepository.findByIdAndUserEmail(projectId, user.getEmail())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "folder_not_owned: Authorized folder is not owned by the user."
                ));
        Path realRoot = toRealDir(folder.getProjectPath());
        if (realRoot == null) {
            return Map.of("ok", false, "status", "folder_unavailable", "message", "Authorized folder no longer exists on disk.");
        }

        Path target = fileSearchService.resolveSafePath(realRoot, relativePath, false);
        String rel = realRoot.relativize(target).toString().replace('\\', '/');
        String fn = target.getFileName() != null ? target.getFileName().toString() : "";
        String ext = extensionOf(fn);
        if (!SUPPORTED_EXTENSIONS.contains(ext)) {
            return Map.of("ok", false, "status", "unsupported_document_format", "message", "Unsupported document format: ." + ext);
        }

        try {
            long size = Files.size(target);
            if (size > MAX_DOCUMENT_BYTES) {
                return Map.of("ok", false, "status", "file_too_large", "message", "Document exceeds 25 MB safety limit.");
            }
            Instant lastModified = Files.getLastModifiedTime(target).toInstant();
            ExtractedDocument extracted = extractDocument(target, ext);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("status", "ok");
            out.put("project_id", folder.getId());
            out.put("authorized_folder_name", folder.getName());
            out.put("authorized_folder_root", realRoot.toString());
            out.put("document_name", fn);
            out.put("file_type", ext);
            out.put("relative_path", rel);
            out.put("canonical_path", target.toString());
            out.put("size_bytes", size);
            out.put("last_modified", lastModified.toString());
            out.put("slides", extracted.slides());
            out.put("pages", extracted.pages());
            out.put("slide_count", extracted.slides().size());
            out.put("page_count", extracted.pages().size());
            out.put("content_text", extracted.redactedSummaryText());
            out.put("extraction_note", extracted.note());
            return out;
        } catch (Exception ex) {
            return Map.of("ok", false, "status", "document_read_failed", "message", "Failed to read document: " + ex.getMessage());
        }
    }

    private List<Project> resolveAuthorizedFolders(User user, Long projectId) {
        if (projectId != null) {
            Project single = projectRepository.findByIdAndUserEmail(projectId, user.getEmail())
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.FORBIDDEN,
                            "folder_not_owned: Requested folder is not authorized for the user."
                    ));
            return List.of(single);
        }
        return projectRepository.findByUserEmailOrderByCreatedAtDesc(user.getEmail());
    }

    private void scanFolderForDocuments(
            Project folder,
            Path root,
            ParsedQuery pq,
            AtomicInteger scanned,
            List<ScoredMatch> matches
    ) {
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), 12, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (scanned.get() >= MAX_FILES_SCANNED) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root)) {
                        if (attrs.isSymbolicLink()) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                        if (EXCLUDED_DIRS.contains(name) || isUnsafeDirName(name)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (scanned.get() >= MAX_FILES_SCANNED) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String fn = file.getFileName() != null ? file.getFileName().toString() : "";
                    String ext = extensionOf(fn);
                    if (!SUPPORTED_EXTENSIONS.contains(ext)) {
                        return FileVisitResult.CONTINUE;
                    }
                    scanned.incrementAndGet();
                    try {
                        Path realFile = file.toRealPath();
                        if (!realFile.startsWith(root) || attrs.size() > MAX_DOCUMENT_BYTES) {
                            return FileVisitResult.CONTINUE;
                        }
                        ScoredMatch scored = scoreCandidate(folder, root, realFile, fn, ext, attrs.lastModifiedTime().toInstant(), pq);
                        if (scored != null) {
                            matches.add(scored);
                        }
                    } catch (IOException ignored) {
                        // Skip unreadable files safely
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best-effort folder traversal inside authorized boundary
        }
    }

    private ScoredMatch scoreCandidate(
            Project folder,
            Path root,
            Path realFile,
            String filename,
            String ext,
            Instant lastModified,
            ParsedQuery pq
    ) {
        String relPath = root.relativize(realFile).toString().replace('\\', '/');
        String baseName = filename.contains(".") ? filename.substring(0, filename.lastIndexOf('.')) : filename;
        Set<String> nameTokens = tokenizeNormalized(baseName);

        boolean extMatches = pq.requestedExtensions().isEmpty() || pq.requestedExtensions().contains(ext);
        int exactTermHits = 0;
        int altTermHits = 0;
        for (QueryTerm qt : pq.terms()) {
            if (nameTokens.contains(qt.raw()) || baseName.toLowerCase(Locale.ROOT).contains(qt.raw())) {
                exactTermHits++;
            } else if (qt.alternates().stream().anyMatch(alt -> nameTokens.contains(alt) || baseName.toLowerCase(Locale.ROOT).contains(alt))) {
                altTermHits++;
            }
        }

        int totalTerms = Math.max(1, pq.terms().size());
        double filenameCoverage = (exactTermHits + 0.85 * altTermHits) / totalTerms;

        String contentSnippet = "";
        int contentHits = 0;
        int slideCount = 0;
        ExtractedDocument extracted = null;

        // Extract text if filename didn't already hit every exact term, or to attach a helpful slide/doc snippet
        if (filenameCoverage >= 0.45 || extMatches) {
            extracted = extractDocumentSafe(realFile, ext);
            slideCount = extracted.slides().size();
            String lowerContent = extracted.redactedSummaryText().toLowerCase(Locale.ROOT);
            for (QueryTerm qt : pq.terms()) {
                boolean hit = lowerContent.contains(qt.raw())
                        || qt.alternates().stream().anyMatch(lowerContent::contains);
                if (hit) {
                    contentHits++;
                }
            }
            contentSnippet = buildSnippet(extracted.redactedSummaryText(), pq);
        }

        double contentCoverage = (double) contentHits / totalTerms;
        double confidence = 0.0;
        String matchReason = "";

        if (exactTermHits == totalTerms && extMatches) {
            confidence = 0.98;
            matchReason = "Exact filename and format match";
        } else if (filenameCoverage >= 0.65 && extMatches) {
            confidence = Math.min(0.94, 0.72 + filenameCoverage * 0.22);
            matchReason = altTermHits > 0 ? "Alternate filename / term match" : "Strong filename match";
        } else if (contentCoverage >= 0.65 && extMatches) {
            confidence = Math.min(0.84, 0.50 + contentCoverage * 0.30);
            matchReason = "Document content match";
        } else if (filenameCoverage >= 0.5 || contentCoverage >= 0.5) {
            confidence = Math.max(filenameCoverage * 0.65, contentCoverage * 0.55) + (extMatches ? 0.05 : -0.10);
            matchReason = filenameCoverage >= contentCoverage ? "Partial filename match" : "Partial content match";
        }

        if (confidence < 0.35) {
            return null;
        }

        return new ScoredMatch(
                filename,
                ext,
                folder.getId(),
                folder.getName(),
                root.toString(),
                relPath,
                realFile.toString(),
                matchReason,
                contentSnippet,
                lastModified.toString(),
                Math.round(confidence * 100.0) / 100.0,
                slideCount
        );
    }

    private ExtractedDocument extractDocumentSafe(Path file, String ext) {
        try {
            return extractDocument(file, ext);
        } catch (Exception ex) {
            return new ExtractedDocument(List.of(), List.of(), "", "Metadata-only (" + ex.getMessage() + ")");
        }
    }

    private ExtractedDocument extractDocument(Path file, String ext) throws Exception {
        return switch (ext) {
            case "pptx" -> extractPptx(file);
            case "docx" -> extractDocx(file);
            case "pdf" -> extractPdf(file);
            case "txt" -> extractTxt(file);
            case "ppt" -> extractLegacyPpt(file);
            default -> new ExtractedDocument(List.of(), List.of(), "", "Unsupported extension");
        };
    }

    private ExtractedDocument extractPptx(Path file) throws Exception {
        TreeMap<Integer, String> slideXmlMap = new TreeMap<>();
        try (InputStream fis = Files.newInputStream(file);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                Matcher m = SLIDE_ENTRY_PATTERN.matcher(entry.getName());
                if (m.matches()) {
                    int slideNo = Integer.parseInt(m.group(1));
                    byte[] xmlBytes = zis.readNBytes(2 * 1024 * 1024);
                    slideXmlMap.put(slideNo, extractTextFromXmlBytes(xmlBytes));
                }
            }
        }
        List<Map<String, Object>> slides = new ArrayList<>();
        StringBuilder combined = new StringBuilder();
        for (Map.Entry<Integer, String> entry : slideXmlMap.entrySet()) {
            List<String> redacted = ProjectFileSearchService.redactLines(entry.getValue().lines().toList());
            String slideText = String.join("\n", redacted).trim();
            String title = redacted.stream().map(String::trim).filter(s -> !s.isEmpty()).findFirst()
                    .orElse("Slide " + entry.getKey());
            slides.add(Map.of(
                    "slide_number", entry.getKey(),
                    "title", title,
                    "text", slideText
            ));
            if (!slideText.isEmpty() && combined.length() < 32_000) {
                combined.append("[Slide ").append(entry.getKey()).append("] ").append(slideText).append("\n");
            }
        }
        return new ExtractedDocument(slides, List.of(), combined.toString().trim(), "Parsed PPTX XML slides");
    }

    private ExtractedDocument extractDocx(Path file) throws Exception {
        String text = "";
        try (InputStream fis = Files.newInputStream(file);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if ("word/document.xml".equals(entry.getName())) {
                    byte[] xmlBytes = zis.readNBytes(4 * 1024 * 1024);
                    text = extractTextFromXmlBytes(xmlBytes);
                    break;
                }
            }
        }
        List<String> redacted = ProjectFileSearchService.redactLines(text.lines().toList());
        String joined = String.join("\n", redacted).trim();
        List<Map<String, Object>> pages = joined.isEmpty() ? List.of() : List.of(Map.of("page_number", 1, "text", joined));
        return new ExtractedDocument(List.of(), pages, joined, "Parsed DOCX XML");
    }

    private ExtractedDocument extractPdf(Path file) throws Exception {
        byte[] bytes = Files.readAllBytes(file);
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            int totalPages = Math.min(doc.getNumberOfPages(), 60);
            List<Map<String, Object>> pages = new ArrayList<>();
            StringBuilder combined = new StringBuilder();
            for (int p = 1; p <= totalPages; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String pageText = stripper.getText(doc);
                List<String> redacted = ProjectFileSearchService.redactLines(pageText.lines().toList());
                String cleaned = String.join("\n", redacted).trim();
                pages.add(Map.of("page_number", p, "text", cleaned));
                if (!cleaned.isEmpty() && combined.length() < 32_000) {
                    combined.append("[Page ").append(p).append("] ").append(cleaned).append("\n");
                }
            }
            return new ExtractedDocument(List.of(), pages, combined.toString().trim(), "Parsed PDF via PDFBox");
        }
    }

    private ExtractedDocument extractTxt(Path file) throws Exception {
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        List<String> redacted = ProjectFileSearchService.redactLines(raw.lines().limit(500).toList());
        String joined = String.join("\n", redacted).trim();
        List<Map<String, Object>> pages = joined.isEmpty() ? List.of() : List.of(Map.of("page_number", 1, "text", joined));
        return new ExtractedDocument(List.of(), pages, joined, "Read UTF-8 text");
    }

    private ExtractedDocument extractLegacyPpt(Path file) throws Exception {
        byte[] bytes = Files.readAllBytes(file);
        StringBuilder sb = new StringBuilder();
        StringBuilder current = new StringBuilder();
        for (byte b : bytes) {
            int ch = b & 0xFF;
            if ((ch >= 32 && ch <= 126) || ch == '\n' || ch == '\r') {
                current.append((char) ch);
            } else {
                if (current.length() >= 6) {
                    sb.append(current).append(' ');
                }
                current.setLength(0);
            }
            if (sb.length() >= 16_000) break;
        }
        String text = String.join("\n", ProjectFileSearchService.redactLines(sb.toString().lines().toList())).trim();
        List<Map<String, Object>> slides = text.isEmpty()
                ? List.of()
                : List.of(Map.of("slide_number", 1, "title", "Legacy .ppt text preview", "text", text));
        return new ExtractedDocument(slides, List.of(), text, "Legacy binary .ppt printable-text preview");
    }

    private static String extractTextFromXmlBytes(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setExpandEntityReferences(false);
        dbf.setNamespaceAware(true);
        Document doc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(xmlBytes));
        NodeList nodes = doc.getElementsByTagName("*");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < nodes.getLength(); i++) {
            String local = nodes.item(i).getLocalName();
            if ("t".equals(local)) {
                String val = nodes.item(i).getTextContent();
                if (val != null && !val.isBlank()) {
                    sb.append(val).append(' ');
                }
            } else if ("p".equals(local)) {
                sb.append('\n');
            }
        }
        return sb.toString().replaceAll("[ \\t]+\\n", "\n").trim();
    }

    private static ParsedQuery parseQuery(String rawQuery) {
        Set<String> requestedExts = new LinkedHashSet<>();
        List<QueryTerm> terms = new ArrayList<>();
        String[] parts = rawQuery.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        for (String p : parts) {
            if (p.isBlank() || STOP_WORDS.contains(p)) {
                continue;
            }
            if (p.equals("ppt") || p.equals("pptx") || p.equals("presentation") || p.equals("slides")) {
                requestedExts.add("ppt");
                requestedExts.add("pptx");
                continue;
            }
            if (p.equals("pdf")) {
                requestedExts.add("pdf");
                continue;
            }
            if (p.equals("docx") || p.equals("doc")) {
                requestedExts.add("docx");
                continue;
            }
            if (p.equals("txt")) {
                requestedExts.add("txt");
                continue;
            }
            Set<String> alts = new LinkedHashSet<>();
            if (QUERY_SYNONYMS.containsKey(p)) {
                alts.addAll(QUERY_SYNONYMS.get(p));
            }
            if (ARABIC_TO_ROMAN.containsKey(p)) {
                alts.add(ARABIC_TO_ROMAN.get(p));
            }
            if (ROMAN_TO_ARABIC.containsKey(p)) {
                alts.add(ROMAN_TO_ARABIC.get(p));
            }
            terms.add(new QueryTerm(p, alts));
        }
        if (terms.isEmpty()) {
            terms.add(new QueryTerm(rawQuery.toLowerCase(Locale.ROOT), Set.of()));
        }
        return new ParsedQuery(terms, requestedExts);
    }

    private static Set<String> tokenizeNormalized(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String part : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!part.isBlank()) {
                out.add(part);
            }
        }
        return out;
    }

    private static String buildSnippet(String text, ParsedQuery pq) {
        if (text == null || text.isBlank()) return "";
        String lower = text.toLowerCase(Locale.ROOT);
        int bestIdx = -1;
        for (QueryTerm qt : pq.terms()) {
            int idx = lower.indexOf(qt.raw());
            if (idx >= 0) {
                bestIdx = idx;
                break;
            }
            for (String alt : qt.alternates()) {
                int altIdx = lower.indexOf(alt);
                if (altIdx >= 0) {
                    bestIdx = altIdx;
                    break;
                }
            }
            if (bestIdx >= 0) break;
        }
        if (bestIdx < 0) {
            return text.length() <= 180 ? text : text.substring(0, 180) + "...";
        }
        int start = Math.max(0, bestIdx - 40);
        int end = Math.min(text.length(), bestIdx + 160);
        String slice = text.substring(start, end).replace('\n', ' ').trim();
        return (start > 0 ? "..." : "") + slice + (end < text.length() ? "..." : "");
    }

    private static String extensionOf(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot >= 0 && dot < filename.length() - 1
                ? filename.substring(dot + 1).toLowerCase(Locale.ROOT)
                : "";
    }

    private static Path toRealDir(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        try {
            Path p = Paths.get(rawPath.trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(p)) return null;
            return p.toRealPath();
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean isUnsafeRoot(Path real) {
        if (real.getParent() == null) {
            return true; // Drive root like C:\ or /
        }
        String norm = real.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return norm.contains("/windows")
                || norm.contains("/program files")
                || norm.contains("/appdata/local/google/chrome")
                || norm.contains("/.ssh")
                || norm.equals("/etc")
                || norm.equals("/usr");
    }

    private static boolean isUnsafeDirName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("appdata") || lower.equals(".ssh") || lower.equals("chrome");
    }

    private record QueryTerm(String raw, Set<String> alternates) {}

    private record ParsedQuery(List<QueryTerm> terms, Set<String> requestedExtensions) {}

    private record ExtractedDocument(
            List<Map<String, Object>> slides,
            List<Map<String, Object>> pages,
            String redactedSummaryText,
            String note
    ) {}

    private record ScoredMatch(
            String documentName,
            String fileType,
            Long authorizedFolderId,
            String authorizedFolderName,
            String authorizedFolderRoot,
            String relativePath,
            String canonicalPath,
            String matchReason,
            String snippet,
            String lastModified,
            double confidence,
            int slideCount
    ) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("document_name", documentName);
            m.put("file_type", fileType);
            m.put("authorized_folder_id", authorizedFolderId);
            m.put("authorized_folder_name", authorizedFolderName);
            m.put("authorized_folder_root", authorizedFolderRoot);
            m.put("relative_path", relativePath);
            m.put("canonical_path", canonicalPath);
            m.put("match_reason", matchReason);
            m.put("snippet", snippet);
            m.put("last_modified", lastModified);
            m.put("confidence", confidence);
            m.put("slide_count", slideCount);
            return m;
        }
    }
}
