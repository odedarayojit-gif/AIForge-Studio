package com.aiforge.backend.mission;

import com.aiforge.backend.service.ProjectFileSearchService;
import com.aiforge.backend.service.ProjectRootResolverService;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AuthenticatedBrowserFreelanceProviderTest {

    @Test
    void extractsOpportunitiesFromAuthenticatedTabAndRejectsUnauthenticatedOrChatGptTabs() {
        // 1. Unauthenticated / ChatGPT-only tab -> not treated as freelance or authenticated
        AuthenticatedBrowserFreelanceProvider chatGptOnly = new AuthenticatedBrowserFreelanceProvider(payload -> {
            String op = String.valueOf(payload.get("operation"));
            if ("LIST_TABS".equals(op)) {
                return Map.of("ok", true, "tabs", List.of(
                        Map.of("tabId", 11, "url", "https://chatgpt.com/c/12345", "title", "ChatGPT")
                ));
            }
            return Map.of("ok", false);
        });
        Map<String, Object> noFreelance = chatGptOnly.inspectActiveSession(Map.of("mission_id", "m-1"));
        assertFalse((Boolean) noFreelance.get("authenticated"));
        assertEquals("no_freelance_tab", noFreelance.get("status"));

        // 2. Open Upwork tab showing Sign In -> login_required with official login URL
        AuthenticatedBrowserFreelanceProvider loginNeeded = new AuthenticatedBrowserFreelanceProvider(payload -> {
            String op = String.valueOf(payload.get("operation"));
            if ("LIST_TABS".equals(op)) {
                return Map.of("ok", true, "tabs", List.of(
                        Map.of("tabId", 22, "url", "https://www.upwork.com/nx/find-work/")
                ));
            }
            if ("DISCOVER_UI".equals(op)) {
                return Map.of("ok", true, "url", "https://www.upwork.com/ab/account-security/login",
                        "elements", List.of(Map.of("label", "Log in", "role", "button")));
            }
            return Map.of("ok", false);
        });
        Map<String, Object> loginCheck = loginNeeded.inspectActiveSession(Map.of("mission_id", "m-2"));
        assertFalse((Boolean) loginCheck.get("authenticated"));
        assertEquals("login_required", loginCheck.get("status"));
        assertEquals("https://www.upwork.com/ab/account-security/login", loginCheck.get("login_url"));

        // 3. Authenticated Upwork tab -> verifies taskId ownership & extracts visible job cards
        AuthenticatedBrowserFreelanceProvider authed = new AuthenticatedBrowserFreelanceProvider(payload -> {
            assertEquals("m-3", payload.get("taskId"));
            String op = String.valueOf(payload.get("operation"));
            if ("LIST_TABS".equals(op)) {
                return Map.of("ok", true, "tabs", List.of(
                        Map.of("tabId", 33, "url", "https://www.upwork.com/nx/find-work/best-matches")
                ));
            }
            if ("DISCOVER_UI".equals(op)) {
                return Map.of("ok", true, "url", "https://www.upwork.com/nx/find-work/best-matches",
                        "elements", List.of(Map.of("label", "Search for jobs", "role", "textbox", "category", "composer", "disabled", false)));
            }
            if ("READ_PAGE_CONTENT".equals(op)) {
                return Map.of("ok", true, "url", "https://www.upwork.com/nx/find-work/best-matches",
                        "content", "Senior Java Spring Boot Developer\nBuild REST API with PostgreSQL and Docker. Budget $55/hr\n\n"
                                + "React Frontend Audit\nReview TypeScript components. $40/hr");
            }
            return Map.of("ok", false);
        });
        List<Map<String, Object>> jobs = authed.searchOpportunities("Spring Boot", Map.of(), Map.of("mission_id", "m-3"));
        assertEquals(2, jobs.size());
        assertEquals("Senior Java Spring Boot Developer", jobs.get(0).get("job_title"));
        assertEquals("https://www.upwork.com/nx/find-work/best-matches", jobs.get(0).get("source_url"));
        assertEquals("authenticated_chrome_dom", jobs.get(0).get("extraction_source"));
    }

    @Test
    void realRepoReadOnlyProjectFileIntelligenceLocatesVoiceBridgeProcessService() throws Exception {
        Path repoRoot = Paths.get("").toAbsolutePath().normalize();
        // Walk up to AIForge Studio root if running inside backend/backend
        if (!Files.exists(repoRoot.resolve("voice-bridge")) && repoRoot.getParent() != null && repoRoot.getParent().getParent() != null) {
            repoRoot = repoRoot.getParent().getParent();
        }
        ProjectFileSearchService searchService = new ProjectFileSearchService();
        ProjectRootResolverService.ResolvedProjectRoot root = new ProjectRootResolverService.ResolvedProjectRoot(
                0L, "AIForge Studio", repoRoot.toRealPath(), "explicit_authorized_directory"
        );

        Map<String, Object> fnRes = searchService.search(1L, root, "VoiceBridgeProcessService.java", "filename", null, null, 10, null);
        assertTrue((Boolean) fnRes.get("ok"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fnMatches = (List<Map<String, Object>>) fnRes.get("matches");
        assertFalse(fnMatches.isEmpty(), "VoiceBridgeProcessService.java must be found in real repo");

        Map<String, Object> symRes = searchService.search(1L, root, "VoiceBridgeProcessService", "symbol", "java", null, 10, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> symMatches = (List<Map<String, Object>>) symRes.get("matches");
        assertFalse(symMatches.isEmpty());
        assertEquals("declaration", symMatches.get(0).get("classification"));

        String relPath = String.valueOf(symMatches.get(0).get("relative_path"));
        int declLine = ((Number) symMatches.get(0).get("line_number")).intValue();
        Map<String, Object> readRes = searchService.readFile(root, relPath, Math.max(1, declLine - 2), declLine + 10);
        assertTrue((Boolean) readRes.get("ok"));

        System.out.println("[REAL-FILE-VERIFY] canonical_path=" + readRes.get("canonical_path")
                + " declaration_line=" + declLine
                + " content_hash=" + readRes.get("content_hash"));
    }
}
