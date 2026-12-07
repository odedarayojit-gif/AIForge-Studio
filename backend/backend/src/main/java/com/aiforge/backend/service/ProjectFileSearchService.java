package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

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
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Project-aware, read-only file discovery, content search, symbol search,
 * directory listing, and bounded source reading within an authorized project root.
 */
@Service
public class ProjectFileSearchService {

    public static final int MAX_FILES_SCANNED = 15000;
    public static final int DEFAULT_RESULT_LIMIT = 20;
    public static final int MAX_RESULT_LIMIT = 50;
    public static final long MAX_FILE_BYTES_FOR_CONTENT = 1024L * 1024L; // 1 MB
    public static final long MAX_SCAN_MILLIS = 12000L;
    public static final int MAX_READ_LINES = 250;
    private static final long CACHE_TTL_MS = 15_000L;

    private static final Set<String> EXCLUDED_DIRS = Set.of(
            ".git", "node_modules", ".venv", "venv", "target", "dist", "build",
            "__pycache__", ".aiforge-backups", ".idea", ".gradle", "out", ".mvn"
    );

    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "gif", "webp", "ico", "bmp", "svg",
            "pdf", "zip", "tar", "gz", "7z", "rar", "jar", "war", "class",
            "exe", "dll", "so", "dylib", "bin", "dat", "db", "sqlite",
            "woff", "woff2", "ttf", "eot", "mp3", "mp4", "wav", "avi", "mov",
            "pyc", "pyo", "whl"
    );

    private static final Pattern SENSITIVE_FILE_PATTERN = Pattern.compile(
            "(^|/)(\\.env(\\..*)?|.*\\.(pem|key|p12|pfx|jks|keystore)|.*credentials.*|.*secret.*|context-token\\.txt|id_rsa.*|id_ed25519.*)$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern SECRET_VALUE_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+[A-Za-z0-9._\\-]+|eyJ[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+|AIza[0-9A-Za-z\\-_]{20,}|sk-[A-Za-z0-9\\-_]{16,}|(password|passwd|secret|api_key|apikey|token|private_key|client_secret|access_key)\\s*[:=]\\s*(['\"][^'\"]{6,}['\"]|[^\\s'\"]{6,}))"
    );

    private static final Pattern URL_CREDENTIAL_PATTERN = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://[^/\\s:@]+:)([^/\\s@]+)(@)"
    );

    private static final Pattern PEM_BEGIN_PATTERN = Pattern.compile(
            "(?i)-----BEGIN\\s+(?:[A-Z0-9 ]*\\s+)?(?:PRIVATE KEY|RSA PRIVATE KEY|EC PRIVATE KEY|OPENSSH PRIVATE KEY|PGP PRIVATE KEY BLOCK)-----"
    );

    private static final Pattern PEM_END_PATTERN = Pattern.compile(
            "(?i)-----END\\s+(?:[A-Z0-9 ]*\\s+)?(?:PRIVATE KEY|RSA PRIVATE KEY|EC PRIVATE KEY|OPENSSH PRIVATE KEY|PGP PRIVATE KEY BLOCK)-----"
    );

    private static final Pattern MULTILINE_SECRET_KEY_PATTERN = Pattern.compile(
            "(?i)^(\\s*)['\"]?(password|passwd|secret|api_key|apikey|token|private_key|client_secret|access_key)['\"]?\\s*[:=]\\s*(?:[|>][-+]?\\s*)?$"
    );

    private record CacheEntry(Long userId, Path realRoot, Instant expiresAt, Map<String, Object> response) {}

    private final ConcurrentHashMap<String, CacheEntry> searchCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicBoolean> activeSearches = new ConcurrentHashMap<>();

    public void invalidateCacheForRoot(Path realRoot) {
        if (realRoot == null) return;
        searchCache.entrySet().removeIf(e -> realRoot.equals(e.getValue().realRoot()));
    }

    public void invalidateCacheForRoot(Long userId, Path realRoot) {
        if (realRoot == null) return;
        if (userId == null) {
            invalidateCacheForRoot(realRoot);
            return;
        }
        searchCache.entrySet().removeIf(e ->
                userId.equals(e.getValue().userId()) && realRoot.equals(e.getValue().realRoot())
        );
    }

    public boolean cancelSearch(Long userId, String searchId) {
        if (userId == null || searchId == null || searchId.isBlank()) return false;
        AtomicBoolean flag = activeSearches.get(userId + ":" + searchId.trim());
        if (flag != null) {
            flag.set(true);
            return true;
        }
        return false;
    }

    public Map<String, Object> search(
            ProjectRootResolverService.ResolvedProjectRoot root,
            String query,
            String searchMode,
            String extensionFilter,
            String relativeDirectory,
            Integer limit,
            String searchId
    ) {
        return search(null, root, query, searchMode, extensionFilter, relativeDirectory, limit, searchId);
    }

    public Map<String, Object> search(
            Long userId,
            ProjectRootResolverService.ResolvedProjectRoot root,
            String query,
            String searchMode,
            String extensionFilter,
            String relativeDirectory,
            Integer limit,
            String searchId
    ) {
        String cleanQuery = query == null ? "" : query.trim();
        if (cleanQuery.isEmpty()) {
            return Map.of("ok", false, "status", "invalid_query", "message", "Search query must not be empty.");
        }
        String mode = normalizeMode(searchMode);
        String ext = normalizeExtension(extensionFilter);
        int boundedLimit = limit == null ? DEFAULT_RESULT_LIMIT : Math.max(1, Math.min(limit, MAX_RESULT_LIMIT));

        Path scanStart = root.realRoot();
        String relDir = "";
        if (relativeDirectory != null && !relativeDirectory.isBlank()) {
            scanStart = resolveSafePath(root.realRoot(), relativeDirectory.trim(), true);
            relDir = toUnixRelative(root.realRoot(), scanStart);
        }

        Long scopedUserId = userId == null ? 0L : userId;
        Long scopedProjectId = root.projectId() == null ? 0L : root.projectId();
        String cacheKey = scopedUserId + "|" + scopedProjectId + "|" + root.realRoot() + "|" + mode + "|"
                + cleanQuery.toLowerCase(Locale.ROOT) + "|" + ext + "|" + relDir + "|" + boundedLimit;
        CacheEntry cached = searchCache.get(cacheKey);
        if (cached != null && cached.expiresAt().isAfter(Instant.now())) {
            return cached.response();
        }

        String activeId = (searchId == null || searchId.isBlank())
                ? "srch-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : searchId.trim();
        String activeKey = scopedUserId + ":" + activeId;
        AtomicBoolean cancelled = new AtomicBoolean(false);
        activeSearches.put(activeKey, cancelled);

        long deadline = System.currentTimeMillis() + MAX_SCAN_MILLIS;
        AtomicInteger filesScanned = new AtomicInteger(0);
        AtomicBoolean truncated = new AtomicBoolean(false);
        List<Map<String, Object>> matches = new ArrayList<>();

        String queryLower = cleanQuery.toLowerCase(Locale.ROOT);
        Pattern symbolDeclPattern = buildSymbolDeclarationPattern(cleanQuery);

        try {
            Path finalScanStart = scanStart;
            Files.walkFileTree(finalScanStart, EnumSet.noneOf(FileVisitOption.class), 32, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (cancelled.get() || System.currentTimeMillis() > deadline) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root.realRoot())) {
                        String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                        if (EXCLUDED_DIRS.contains(name) || (attrs.isSymbolicLink() && isSymlinkEscape(root.realRoot(), dir))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (cancelled.get() || System.currentTimeMillis() > deadline) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isSymbolicLink() && isSymlinkEscape(root.realRoot(), file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relPath = toUnixRelative(root.realRoot(), file);
                    if (isSensitivePath(relPath)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String fileName = file.getFileName() != null ? file.getFileName().toString() : "";
                    if (!ext.isEmpty() && !fileName.toLowerCase(Locale.ROOT).endsWith("." + ext)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (filesScanned.incrementAndGet() > MAX_FILES_SCANNED) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }

                    if ("filename".equals(mode)) {
                        String fnLower = fileName.toLowerCase(Locale.ROOT);
                        String relLower = relPath.toLowerCase(Locale.ROOT);
                        if (fnLower.equals(queryLower) || fnLower.contains(queryLower) || relLower.contains(queryLower)) {
                            double conf = fnLower.equals(queryLower) ? 1.0 : (fnLower.startsWith(queryLower) ? 0.9 : 0.75);
                            matches.add(buildMatch(root, file, relPath, fileName, "filename", "filename", 1, "", conf));
                            if (matches.size() >= boundedLimit * 2) {
                                truncated.set(true);
                                return FileVisitResult.TERMINATE;
                            }
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    if (attrs.size() > MAX_FILE_BYTES_FOR_CONTENT || isBinaryFile(file, fileName)) {
                        return FileVisitResult.CONTINUE;
                    }

                    scanFileContents(root, file, relPath, fileName, mode, queryLower, symbolDeclPattern, matches, boundedLimit);
                    if (matches.size() >= boundedLimit * 3) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            activeSearches.remove(activeKey);
            return Map.of("ok", false, "status", "search_failed", "message", "File search failed: " + ex.getMessage());
        } finally {
            activeSearches.remove(activeKey);
        }

        matches.sort(Comparator
                .comparing((Map<String, Object> m) -> "declaration".equals(m.get("classification")) ? 0 : 1)
                .thenComparing(m -> -((Number) m.get("confidence")).doubleValue())
                .thenComparing(m -> String.valueOf(m.get("relative_path"))));

        boolean hasMore = matches.size() > boundedLimit || truncated.get();
        List<Map<String, Object>> finalMatches = matches.size() > boundedLimit
                ? new ArrayList<>(matches.subList(0, boundedLimit))
                : matches;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", !cancelled.get());
        result.put("status", cancelled.get() ? "cancelled" : "ok");
        result.put("search_id", activeId);
        result.put("query", cleanQuery);
        result.put("search_mode", mode);
        result.put("project_id", root.projectId());
        result.put("project_name", root.projectName());
        result.put("project_root", root.realRoot().toString());
        result.put("resolution_source", root.resolutionSource());
        result.put("searched_directory", relDir.isEmpty() ? "." : relDir);
        result.put("files_scanned", filesScanned.get());
        result.put("truncated", hasMore);
        result.put("match_count", finalMatches.size());
        result.put("matches", finalMatches);

        if (!cancelled.get()) {
            searchCache.put(cacheKey, new CacheEntry(scopedUserId, root.realRoot(), Instant.now().plusMillis(CACHE_TTL_MS), result));
        }
        return result;
    }

    public Map<String, Object> listDirectory(
            ProjectRootResolverService.ResolvedProjectRoot root,
            String relativeDirectory,
            String extensionFilter,
            Integer limit
    ) {
        String rel = relativeDirectory == null ? "" : relativeDirectory.trim();
        Path targetDir = rel.isEmpty() || ".".equals(rel)
                ? root.realRoot()
                : resolveSafePath(root.realRoot(), rel, true);
        String ext = normalizeExtension(extensionFilter);
        int boundedLimit = limit == null ? 100 : Math.max(1, Math.min(limit, 250));

        List<String> folders = new ArrayList<>();
        List<String> files = new ArrayList<>();
        boolean truncated = false;

        try (var stream = Files.list(targetDir)) {
            List<Path> children = stream.sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT))).toList();
            for (Path child : children) {
                if (isSymlinkEscape(root.realRoot(), child)) continue;
                String name = child.getFileName().toString();
                if (Files.isDirectory(child)) {
                    if (!EXCLUDED_DIRS.contains(name)) {
                        folders.add(name);
                    }
                } else {
                    String childRel = toUnixRelative(root.realRoot(), child);
                    if (isSensitivePath(childRel)) continue;
                    if (!ext.isEmpty() && !name.toLowerCase(Locale.ROOT).endsWith("." + ext)) continue;
                    files.add(name);
                }
                if (folders.size() + files.size() >= boundedLimit) {
                    truncated = true;
                    break;
                }
            }
        } catch (IOException ex) {
            return Map.of("ok", false, "status", "list_failed", "message", "Directory listing failed: " + ex.getMessage());
        }

        String relDirOut = toUnixRelative(root.realRoot(), targetDir);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("status", "ok");
        out.put("project_id", root.projectId());
        out.put("project_name", root.projectName());
        out.put("project_root", root.realRoot().toString());
        out.put("resolution_source", root.resolutionSource());
        out.put("relative_directory", relDirOut.isEmpty() ? "." : relDirOut);
        out.put("folders", folders);
        out.put("files", files);
        out.put("truncated", truncated);
        return out;
    }

    public Map<String, Object> readFile(
            ProjectRootResolverService.ResolvedProjectRoot root,
            String relativePath,
            Integer startLine,
            Integer endLine
    ) {
        if (relativePath == null || relativePath.isBlank()) {
            return Map.of("ok", false, "status", "invalid_path", "message", "relativePath is required.");
        }
        Path target = resolveSafePath(root.realRoot(), relativePath.trim(), false);
        String rel = toUnixRelative(root.realRoot(), target);
        if (isSensitivePath(rel)) {
            return Map.of("ok", false, "status", "sensitive_file_blocked", "message", "Access to sensitive credential/env files is blocked.");
        }
        String fn = target.getFileName() != null ? target.getFileName().toString() : "";
        try {
            long size = Files.size(target);
            if (size > MAX_FILE_BYTES_FOR_CONTENT || isBinaryFile(target, fn)) {
                return Map.of("ok", false, "status", "unsupported_file", "message", "Cannot read binary or oversized (>1MB) file.");
            }
            byte[] rawBytes = Files.readAllBytes(target);
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawBytes));
            List<String> allLines = new String(rawBytes, StandardCharsets.UTF_8).lines().toList();
            List<String> redactedAll = redactLines(allLines);
            int total = allLines.size();
            int start = startLine == null ? 1 : Math.max(1, startLine);
            int maxEnd = Math.min(total, start + MAX_READ_LINES - 1);
            int end = endLine == null ? maxEnd : Math.min(maxEnd, Math.max(start, endLine));

            List<Map<String, Object>> numberedLines = new ArrayList<>();
            for (int i = start; i <= end; i++) {
                numberedLines.add(Map.of(
                        "line", i,
                        "text", redactedAll.get(i - 1)
                ));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("status", "ok");
            out.put("project_id", root.projectId());
            out.put("relative_path", rel);
            out.put("canonical_path", target.toString());
            out.put("filename", fn);
            out.put("size_bytes", size);
            out.put("total_lines", total);
            out.put("start_line", total == 0 ? 0 : start);
            out.put("end_line", total == 0 ? 0 : end);
            out.put("content_hash", sha256);
            out.put("lines", numberedLines);
            return out;
        } catch (Exception ex) {
            return Map.of("ok", false, "status", "read_failed", "message", "Failed to read file: " + ex.getMessage());
        }
    }

    public Path resolveSafePath(Path realRoot, String userRelativePath, boolean expectDirectory) {
        String cleaned = userRelativePath.replace('\\', '/').trim();
        if (cleaned.startsWith("/") || cleaned.matches("^[A-Za-z]:.*")) {
            Path absCandidate = Paths.get(userRelativePath).toAbsolutePath().normalize();
            if (!absCandidate.startsWith(realRoot)) {
                throw new IllegalArgumentException("path_outside_root: Absolute path outside authorized project root.");
            }
            return validateResolvedTarget(realRoot, absCandidate, expectDirectory);
        }
        if (cleaned.contains("..")) {
            Path norm = realRoot.resolve(cleaned).normalize();
            if (!norm.startsWith(realRoot)) {
                throw new IllegalArgumentException("path_traversal_rejected: Path traversal outside project root is forbidden.");
            }
            return validateResolvedTarget(realRoot, norm, expectDirectory);
        }
        Path candidate = realRoot.resolve(cleaned).normalize();
        if (!candidate.startsWith(realRoot)) {
            throw new IllegalArgumentException("path_outside_root: Path escapes authorized project root.");
        }
        return validateResolvedTarget(realRoot, candidate, expectDirectory);
    }

    private Path validateResolvedTarget(Path realRoot, Path candidate, boolean expectDirectory) {
        if (!Files.exists(candidate)) {
            throw new IllegalArgumentException("path_not_found: File or directory does not exist.");
        }
        try {
            Path realTarget = candidate.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new IllegalArgumentException("symlink_escape_rejected: Target resolves outside authorized project root.");
            }
            if (expectDirectory && !Files.isDirectory(realTarget)) {
                throw new IllegalArgumentException("not_a_directory: Target is not a directory.");
            }
            if (!expectDirectory && Files.isDirectory(realTarget)) {
                throw new IllegalArgumentException("is_a_directory: Expected a file, got directory.");
            }
            return realTarget;
        } catch (IOException ex) {
            throw new IllegalArgumentException("path_resolution_failed: " + ex.getMessage());
        }
    }

    private void scanFileContents(
            ProjectRootResolverService.ResolvedProjectRoot root,
            Path file,
            String relPath,
            String fileName,
            String mode,
            String queryLower,
            Pattern symbolDeclPattern,
            List<Map<String, Object>> matches,
            int boundedLimit
    ) {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<String> redactedLines = redactLines(lines);
            int perFileCount = 0;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                String lineLower = line.toLowerCase(Locale.ROOT);
                if (!lineLower.contains(queryLower)) {
                    continue;
                }
                String classification = "content";
                double confidence = 0.78;
                if ("symbol".equals(mode)) {
                    if (symbolDeclPattern != null && symbolDeclPattern.matcher(line).find()) {
                        classification = "declaration";
                        confidence = 0.98;
                    } else {
                        classification = "usage";
                        confidence = 0.72;
                    }
                }
                String snippet = redactedLines.get(i).trim();
                if (snippet.length() > 220) {
                    snippet = snippet.substring(0, 220) + "...";
                }
                matches.add(buildMatch(root, file, relPath, fileName, mode, classification, i + 1, snippet, confidence));
                perFileCount++;
                if (perFileCount >= 5 || matches.size() >= boundedLimit * 3) {
                    break;
                }
            }
        } catch (IOException ignored) {
            // Skip unreadable or non-UTF8 files cleanly
        }
    }

    private static Map<String, Object> buildMatch(
            ProjectRootResolverService.ResolvedProjectRoot root,
            Path file,
            String relPath,
            String fileName,
            String matchType,
            String classification,
            int lineNumber,
            String snippet,
            double confidence
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("relative_path", relPath);
        m.put("canonical_path", file.toString());
        m.put("filename", fileName);
        m.put("match_type", matchType);
        m.put("classification", classification);
        m.put("line_number", lineNumber);
        m.put("snippet", snippet);
        m.put("confidence", confidence);
        m.put("project_id", root.projectId());
        m.put("project_name", root.projectName());
        return m;
    }

    private static Pattern buildSymbolDeclarationPattern(String symbol) {
        String q = Pattern.quote(symbol);
        return Pattern.compile(
                "(?i)(^|\\s)(public|private|protected|static|final|abstract|async|export|default)?\\s*(class|interface|enum|record|def|function|const|let|var)\\s+" + q + "\\b"
                        + "|^\\s*(public|private|protected|static|final|synchronized|override|@\\w+).*\\b" + q + "\\s*\\("
                        + "|^\\s*" + q + "\\s*[:=]"
        );
    }

    private static boolean isSymlinkEscape(Path realRoot, Path candidate) {
        try {
            return !candidate.toRealPath().startsWith(realRoot);
        } catch (IOException ex) {
            return true;
        }
    }

    private static boolean isSensitivePath(String relUnixPath) {
        return SENSITIVE_FILE_PATTERN.matcher(relUnixPath).find();
    }

    private static boolean isBinaryFile(Path file, String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (BINARY_EXTENSIONS.contains(ext)) {
                return true;
            }
        }
        try (InputStream is = Files.newInputStream(file)) {
            byte[] buf = new byte[1024];
            int n = is.read(buf);
            for (int i = 0; i < n; i++) {
                if (buf[i] == 0) {
                    return true;
                }
            }
        } catch (IOException ignored) {
            return true;
        }
        return false;
    }

    public static List<String> redactLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(lines.size());
        boolean inPemBlock = false;
        int multilineSecretIndent = -1;
        for (String line : lines) {
            if (line == null) {
                out.add("");
                continue;
            }
            if (inPemBlock) {
                out.add("[REDACTED_SECRET]");
                if (PEM_END_PATTERN.matcher(line).find()) {
                    inPemBlock = false;
                }
                continue;
            }
            if (PEM_BEGIN_PATTERN.matcher(line).find()) {
                out.add("[REDACTED_SECRET]");
                if (!PEM_END_PATTERN.matcher(line).find()) {
                    inPemBlock = true;
                }
                multilineSecretIndent = -1;
                continue;
            }
            if (multilineSecretIndent >= 0) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    int indent = leadingWhitespaceCount(line);
                    if (indent > multilineSecretIndent) {
                        out.add(line.substring(0, indent) + "[REDACTED_SECRET]");
                        continue;
                    }
                }
                multilineSecretIndent = -1;
            }
            Matcher keyOnly = MULTILINE_SECRET_KEY_PATTERN.matcher(line);
            if (keyOnly.matches()) {
                multilineSecretIndent = keyOnly.group(1).length();
                out.add(redactSecrets(line));
                continue;
            }
            out.add(redactSecrets(line));
        }
        return out;
    }

    private static int leadingWhitespaceCount(String line) {
        int i = 0;
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) {
            i++;
        }
        return i;
    }

    public static String redactSecrets(String input) {
        if (input == null || input.isEmpty()) return "";
        String urlRedacted = URL_CREDENTIAL_PATTERN.matcher(input).replaceAll("$1[REDACTED_SECRET]$3");
        Matcher m = SECRET_VALUE_PATTERN.matcher(urlRedacted);
        return m.replaceAll("[REDACTED_SECRET]");
    }

    private static String normalizeMode(String mode) {
        if (mode == null) return "content";
        String m = mode.trim().toLowerCase(Locale.ROOT);
        return switch (m) {
            case "filename", "content", "symbol" -> m;
            default -> "content";
        };
    }

    private static String normalizeExtension(String ext) {
        if (ext == null || ext.isBlank()) return "";
        String cleaned = ext.trim().toLowerCase(Locale.ROOT);
        return cleaned.startsWith(".") ? cleaned.substring(1) : cleaned;
    }

    private static String toUnixRelative(Path realRoot, Path target) {
        return realRoot.relativize(target).toString().replace('\\', '/');
    }
}
