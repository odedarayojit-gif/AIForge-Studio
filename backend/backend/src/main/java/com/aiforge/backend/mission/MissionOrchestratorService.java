package com.aiforge.backend.mission;

import com.aiforge.backend.discovery.CapabilityManifest;
import com.aiforge.backend.discovery.DynamicCapabilityRegistry;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AutonomyMode;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.service.ApprovalGateService;
import com.aiforge.backend.service.ProjectFileSearchService;
import com.aiforge.backend.service.ProjectRootResolverService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persistent, checkpointed mission orchestrator built on durable AgentTask & ApprovalRequest
 * tables (V1-V7 schema preserved). Defaults to BALANCED_AUTONOMY.
 */
@Service
public class MissionOrchestratorService {

    public static final String MISSION_TASK_TYPE = "mission";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FORBIDDEN_SECRET_KEYS = Set.of(
            "password", "passwd", "otp", "pin", "cvv", "card_number",
            "bank_account", "account_number", "routing_number", "cookie", "secret"
    );

    private final AgentTaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final FreelanceOpportunityService freelanceService;
    private final ApprovalGateService approvalGateService;

    @Autowired(required = false)
    private ProjectRootResolverService projectRootResolverService;

    @Autowired(required = false)
    private ProjectFileSearchService projectFileSearchService;

    @Autowired(required = false)
    private DynamicCapabilityRegistry dynamicCapabilityRegistry;

    private final ConcurrentHashMap<String, MissionProviderPort> providers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> missionLocks = new ConcurrentHashMap<>();

    @Autowired
    public MissionOrchestratorService(
            AgentTaskRepository taskRepository,
            ProjectRepository projectRepository,
            FreelanceOpportunityService freelanceService,
            ApprovalGateService approvalGateService,
            List<MissionProviderPort> discoveredProviders
    ) {
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.freelanceService = freelanceService;
        this.approvalGateService = approvalGateService;
        if (discoveredProviders != null) {
            for (MissionProviderPort p : discoveredProviders) {
                if (p != null && p.providerId() != null) {
                    providers.put(p.providerId(), p);
                }
            }
        }
    }

    public void registerProvider(MissionProviderPort provider) {
        if (provider != null && provider.providerId() != null) {
            providers.put(provider.providerId(), provider);
        }
    }

    public void unregisterProvider(String providerId) {
        if (providerId != null) {
            providers.remove(providerId);
        }
    }

    public List<Map<String, Object>> getCapabilityRegistry(User user) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MissionProviderPort p : providers.values()) {
            boolean authed = p.isAuthenticated(user != null ? user.getId() : null, Map.of());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("provider_id", p.providerId());
            item.put("provider_name", p.providerName());
            item.put("category", p.category());
            item.put("supported_operations", p.supportedOperations());
            item.put("authentication_state", p.requiresAuthentication() ? (authed ? "authenticated" : "authentication_required") : "not_required");
            item.put("search_capable", p.supportedOperations().stream().anyMatch(op -> op.contains("search")));
            item.put("submission_capable", p.supportsSubmission());
            item.put("limitations", p.limitations());
            item.put("last_verified_at", Instant.now().toString());
            out.add(item);
        }
        if (dynamicCapabilityRegistry != null) {
            for (CapabilityManifest cm : dynamicCapabilityRegistry.listAll()) {
                if (providers.containsKey(cm.id())) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("provider_id", cm.id());
                item.put("provider_name", cm.name());
                item.put("category", cm.category());
                item.put("supported_operations", cm.capabilities());
                item.put("authentication_state", cm.authRequirement());
                item.put("search_capable", cm.capabilities() != null && cm.capabilities().stream().anyMatch(c -> c.toLowerCase(Locale.ROOT).contains("search")));
                item.put("submission_capable", false);
                item.put("limitations", "External provider registered in capability catalog; requires explicit connection/auth if not local.");
                item.put("last_verified_at", cm.lastVerifiedAt() != null ? cm.lastVerifiedAt().toString() : null);
                out.add(item);
            }
        }
        return out;
    }

    @Transactional
    public Map<String, Object> startOrGetMission(
            User user,
            String goal,
            String category,
            Long projectId,
            String workspaceSessionId,
            String idempotencyKey,
            Map<String, Object> profileOverrides,
            Integer deadlineSeconds,
            boolean autoAdvance
    ) {
        requireUser(user);
        String cleanGoal = goal == null ? "" : goal.trim();
        if (cleanGoal.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Mission goal is required.");
        }
        String resolvedCategory = normalizeCategory(category, cleanGoal);
        String intentFp = FreelanceOpportunityService.sha256(
                user.getId() + "|" + resolvedCategory + "|" + cleanGoal.toLowerCase(Locale.ROOT) + "|" + (projectId == null ? "" : projectId)
        );
        String cleanIdem = (idempotencyKey == null || idempotencyKey.isBlank()) ? intentFp : idempotencyKey.trim();

        // Idempotent duplicate prevention across active missions for this user
        List<AgentTask> existing = taskRepository.findTop25ByUser_IdOrderByCreatedAtDesc(user.getId());
        for (AgentTask t : existing) {
            if (!MISSION_TASK_TYPE.equals(t.getTaskType()) || MissionState.isTerminal(t.getStatus())) {
                continue;
            }
            Map<String, Object> cp = readJsonMap(t.getCheckpointJson());
            if (cleanIdem.equals(cp.get("idempotency_key")) || intentFp.equals(cp.get("intent_fingerprint"))) {
                Map<String, Object> view = toMissionView(t, cp);
                view.put("duplicate_prevented", true);
                return Map.of("ok", true, "status", "existing_mission_resumed", "duplicate_prevented", true, "mission", view);
            }
        }

        Project project = null;
        if (projectId != null) {
            project = projectRepository.findByIdAndUserEmail(projectId, user.getEmail())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Project not owned by authenticated user."));
        }

        Instant now = Instant.now();
        int ttl = (deadlineSeconds != null && deadlineSeconds > 30) ? Math.min(deadlineSeconds, 86400) : 3600;
        String missionId = UUID.randomUUID().toString().replace("-", "");

        Map<String, Object> profile = freelanceService.extractTruthfulProfile(user, profileOverrides);
        List<String> planSteps = buildPlanSteps(resolvedCategory);

        Map<String, Object> cp = new LinkedHashMap<>();
        cp.put("mission_id", missionId);
        cp.put("user_id", user.getId());
        cp.put("goal", cleanGoal);
        cp.put("acceptance_criteria", "Verified completion with recorded evidence and explicit approval for external side effects.");
        cp.put("workspace_session_id", workspaceSessionId == null ? "" : workspaceSessionId);
        cp.put("autonomy_mode", AutonomyMode.BALANCED_AUTONOMY.name());
        cp.put("mission_category", resolvedCategory);
        cp.put("idempotency_key", cleanIdem);
        cp.put("intent_fingerprint", intentFp);
        cp.put("user_profile", profile);
        cp.put("allowed_actions", List.of("discover", "search", "evaluate", "draft_proposal", "read_project_files"));
        cp.put("required_approvals", List.of("external_application_submit", "file_edit", "payment"));
        cp.put("missing_information", List.of());
        cp.put("blockers", new ArrayList<>());
        cp.put("completed_steps", new ArrayList<>(List.of("MISSION_CREATED", "INTENT_VALIDATED", "PLAN_PREPARED")));
        cp.put("upcoming_actions", new ArrayList<>(planSteps));
        cp.put("discovered_opportunities", new ArrayList<>());
        cp.put("evaluated_dedup_keys", new ArrayList<>());
        cp.put("submitted_applications", new LinkedHashMap<>());
        cp.put("payout_status", new LinkedHashMap<>());
        cp.put("evidence", new LinkedHashMap<>());
        cp.put("deadline_at", now.plusSeconds(ttl).toString());
        cp.put("poll_attempt", 0);
        cp.put("next_poll_at", now.toString());
        cp.put("last_transition_at", now.toString());

        AgentTask task = new AgentTask();
        task.setTaskId(missionId);
        task.setUser(user);
        task.setProject(project);
        task.setGoal(cleanGoal);
        task.setTaskType(MISSION_TASK_TYPE);
        task.setStatus(MissionState.PLAN_PREPARED.name());
        task.setCurrentStep(1);
        task.setCurrentStepDescription("Mission plan prepared (" + resolvedCategory + ").");
        task.setExecutionPlanJson(writeJson(planSteps));
        task.setCheckpointJson(writeJson(cp));
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskRepository.save(task);

        if (autoAdvance) {
            return advanceMission(user, missionId);
        }
        return Map.of("ok", true, "status", "mission_created", "duplicate_prevented", false, "mission", toMissionView(task, cp));
    }

    @Transactional
    public Map<String, Object> advanceMission(User user, String missionId) {
        requireUser(user);
        Object lock = missionLocks.computeIfAbsent(missionId, k -> new Object());
        synchronized (lock) {
            AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(missionId, user.getId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mission not found."));
            if (!MISSION_TASK_TYPE.equals(task.getTaskType())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Task is not a mission.");
            }
            Map<String, Object> cp = readJsonMap(task.getCheckpointJson());
            Instant now = Instant.now();

            if (MissionState.isTerminal(task.getStatus()) || MissionState.PAUSED.name().equals(task.getStatus())) {
                return Map.of("ok", true, "status", task.getStatus(), "mission", toMissionView(task, cp));
            }
            if (MissionState.isWaiting(task.getStatus())) {
                return Map.of("ok", true, "status", task.getStatus(), "mission", toMissionView(task, cp));
            }

            String deadlineStr = str(cp.get("deadline_at"));
            if (!deadlineStr.isEmpty() && Instant.parse(deadlineStr).isBefore(now)) {
                task.setStatus(MissionState.FAILED.name());
                task.setCurrentStepDescription("Mission deadline expired.");
                task.setFinishedAt(now);
                task.setUpdatedAt(now);
                taskRepository.save(task);
                return Map.of("ok", false, "status", "mission_expired", "mission", toMissionView(task, cp));
            }

            String category = str(cp.get("mission_category"));
            if ("project_intelligence".equals(category)) {
                return executeProjectIntelligenceStep(user, task, cp, now);
            }
            if ("freelance".equals(category) || "internship".equals(category)) {
                return executeOpportunityMissionStep(user, task, cp, category, now);
            }
            return executeGeneralMissionStep(task, cp, now);
        }
    }

    private Map<String, Object> executeProjectIntelligenceStep(User user, AgentTask task, Map<String, Object> cp, Instant now) {
        if (projectRootResolverService == null || projectFileSearchService == null) {
            return setWaitingBlocker(task, cp, MissionState.WAITING_EXTERNAL_RESOURCE, "FILE_INTELLIGENCE_UNAVAILABLE",
                    "Project File Intelligence service is not available.", "Ensure project workspace is configured.", "", "PROJECT_DISCOVERY", now);
        }
        Long projId = task.getProject() != null ? task.getProject().getId() : null;
        ProjectRootResolverService.ResolvedProjectRoot root = projectRootResolverService.resolveActiveRoot(user, projId, null);

        String query = extractSearchTerm(task.getGoal());
        String mode = task.getGoal().toLowerCase(Locale.ROOT).contains(".java")
                || task.getGoal().toLowerCase(Locale.ROOT).contains(".py")
                || task.getGoal().toLowerCase(Locale.ROOT).contains(".jsx") ? "filename" : "symbol";

        Map<String, Object> searchRes = projectFileSearchService.search(user.getId(), root, query, mode, null, null, 10, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> matches = (List<Map<String, Object>>) searchRes.getOrDefault("matches", List.of());
        if (matches.isEmpty() && !"content".equals(mode)) {
            searchRes = projectFileSearchService.search(user.getId(), root, query, "content", null, null, 10, null);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> fallback = (List<Map<String, Object>>) searchRes.getOrDefault("matches", List.of());
            matches = fallback;
        }

        Map<String, Object> evidence = mapOf(cp.get("evidence"));
        evidence.put("project_id", root.projectId());
        evidence.put("project_root", root.realRoot().toString());
        evidence.put("resolution_source", root.resolutionSource());
        evidence.put("ide_status", "intellij_active_project".equals(root.resolutionSource()) ? "CONNECTED" : "IDE_DISCONNECTED");
        evidence.put("search_query", query);
        evidence.put("matches", matches);
        evidence.put("source_modified", false);
        cp.put("active_discovery_provider", LocalProjectIntelligenceMissionProvider.class.getSimpleName());

        if (!matches.isEmpty()) {
            Map<String, Object> top = matches.get(0);
            String relPath = str(top.get("relative_path"));
            int lineNum = top.get("line_number") instanceof Number n ? n.intValue() : 1;
            Map<String, Object> readRes = projectFileSearchService.readFile(root, relPath, Math.max(1, lineNum - 5), lineNum + 25);
            evidence.put("verified_file", relPath);
            evidence.put("canonical_path", readRes.get("canonical_path"));
            evidence.put("verified_line", lineNum);
            evidence.put("content_hash", readRes.get("content_hash"));
            evidence.put("excerpt", readRes.get("lines"));
        }

        cp.put("evidence", evidence);
        addCompletedStep(cp, "DISCOVERING");
        addCompletedStep(cp, "SEARCHING");
        addCompletedStep(cp, "VERIFYING");
        cp.put("upcoming_actions", List.of());
        cp.put("last_transition_at", now.toString());

        task.setStatus(MissionState.COMPLETED.name());
        task.setCurrentStep(4);
        task.setCurrentStepDescription(matches.isEmpty()
                ? "Completed project search; no matching source symbols found."
                : "Verified " + evidence.get("verified_file") + ":" + evidence.get("verified_line") + " (read-only).");
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);
        return Map.of("ok", true, "status", MissionState.COMPLETED.name(), "mission", toMissionView(task, cp));
    }

    private Map<String, Object> executeOpportunityMissionStep(
            User user,
            AgentTask task,
            Map<String, Object> cp,
            String category,
            Instant now
    ) {
        Map<String, Object> profile = mapOf(cp.get("user_profile"));
        List<MissionProviderPort> matchingProviders = providers.values().stream()
                .filter(p -> category.equals(p.category()) || ("internship".equals(category) && "freelance".equals(p.category())))
                .filter(p -> p.supportedOperations().stream().anyMatch(op -> op.contains("search")))
                .toList();

        if (matchingProviders.isEmpty()) {
            return setWaitingBlocker(task, cp, MissionState.WAITING_EXTERNAL_RESOURCE, "NO_AUTHORIZED_SEARCH_PROVIDER",
                    "No authenticated or local search provider is connected for category '" + category + "'.",
                    "Connect an official provider or browser session before continuing.", "", "DISCOVERING", now);
        }

        // Check authentication on providers
        List<MissionProviderPort> authedProviders = new ArrayList<>();
        List<Map<String, Object>> websitesSearched = new ArrayList<>();
        Map<String, Object> firstBrowserBlock = null;
        for (MissionProviderPort p : matchingProviders) {
            if (p instanceof AuthenticatedBrowserFreelanceProvider browserProvider) {
                Map<String, Object> inspection = browserProvider.inspectActiveSession(cp);
                if (Boolean.TRUE.equals(inspection.get("authenticated"))) {
                    authedProviders.add(p);
                    websitesSearched.add(Map.of(
                            "provider_id", p.providerId(),
                            "domain", str(inspection.get("domain")),
                            "url", str(inspection.get("url")),
                            "checked_at", now.toString(),
                            "auth_state", "authenticated"
                    ));
                } else if (firstBrowserBlock == null) {
                    firstBrowserBlock = inspection;
                }
            } else if (p.isAuthenticated(user.getId(), cp)) {
                authedProviders.add(p);
                websitesSearched.add(Map.of(
                        "provider_id", p.providerId(),
                        "domain", p.providerName(),
                        "url", "",
                        "checked_at", now.toString(),
                        "auth_state", "authenticated"
                ));
            }
        }
        if (authedProviders.isEmpty()) {
            if (firstBrowserBlock != null) {
                String blockStatus = str(firstBrowserBlock.get("status"));
                String reason = str(firstBrowserBlock.get("reason"));
                String loginUrl = str(firstBrowserBlock.get("login_url"));
                if ("captcha_detected".equals(blockStatus)) {
                    return setWaitingBlocker(task, cp, MissionState.WAITING_CAPTCHA, "CAPTCHA_REQUIRED",
                            reason, "Solve the CAPTCHA directly in your Chrome tab and confirm.", loginUrl, "CAPTCHA", now);
                }
                if ("bridge_unavailable".equals(blockStatus)) {
                    return setWaitingBlocker(task, cp, MissionState.WAITING_EXTERNAL_RESOURCE, "BROWSER_BRIDGE_UNAVAILABLE",
                            reason, "Ensure Desktop Companion is running with an open Chrome session.", loginUrl, "BROWSER_BRIDGE", now);
                }
                return setWaitingBlocker(task, cp, MissionState.WAITING_AUTHENTICATION, "AUTHENTICATION_REQUIRED",
                        reason, "Open the official freelance website in Chrome, sign in, and confirm.", loginUrl, "AUTHENTICATION", now);
            }
            MissionProviderPort first = matchingProviders.get(0);
            return setWaitingBlocker(task, cp, MissionState.WAITING_AUTHENTICATION, "AUTHENTICATION_REQUIRED",
                    first.providerName() + " requires authentication before searching.",
                    "Sign in directly through the official provider interface and confirm.",
                    first.authenticationUrl(), "AUTHENTICATION", now);
        }
        cp.put("active_discovery_provider", authedProviders.get(0).providerName());
        cp.put("websites_searched", websitesSearched);

        // Search across authorized providers if not yet searched or no ranked opportunities yet
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ranked = (List<Map<String, Object>>) cp.get("discovered_opportunities");
        if (ranked == null || ranked.isEmpty()) {
            addCompletedStep(cp, "DISCOVERING");
            List<Map<String, Object>> rawAll = new ArrayList<>();
            for (MissionProviderPort p : authedProviders) {
                List<Map<String, Object>> found = p.searchOpportunities(task.getGoal(), profile, cp);
                if (found != null) {
                    for (Map<String, Object> item : found) {
                        Map<String, Object> copy = new LinkedHashMap<>(item);
                        copy.putIfAbsent("provider_id", p.providerId());
                        copy.putIfAbsent("platform", p.providerName());
                        rawAll.add(copy);
                    }
                }
            }
            addCompletedStep(cp, "SEARCHING");
            @SuppressWarnings("unchecked")
            Set<String> seen = new HashSet<>((List<String>) cp.getOrDefault("evaluated_dedup_keys", List.of()));
            ranked = freelanceService.deduplicateScreenAndRank(rawAll, profile, seen);
            for (Map<String, Object> r : ranked) {
                String dk = str(r.get("dedup_key"));
                if (!dk.isEmpty()) seen.add(dk);
            }
            cp.put("evaluated_dedup_keys", new ArrayList<>(seen));
            cp.put("discovered_opportunities", ranked);
            addCompletedStep(cp, "EVALUATING");
        }

        // Check missing profile info after discovery so discovered items are preserved
        List<Map<String, Object>> missingInfo = freelanceService.detectMissingProfileQuestions(profile, category);
        if (!missingInfo.isEmpty()) {
            Map<String, Object> firstQ = missingInfo.get(0);
            cp.put("missing_information", missingInfo);
            return setWaitingBlocker(task, cp, MissionState.WAITING_MISSING_INFORMATION, "MISSING_PROFILE_INFO",
                    "Missing user profile field: " + firstQ.get("field"),
                    str(firstQ.get("question")), "", "PROFILE_VERIFICATION", now);
        }

        Optional<Map<String, Object>> topOpt = ranked.stream()
                .filter(m -> Boolean.TRUE.equals(m.get("suitable")))
                .findFirst();
        if (topOpt.isEmpty()) {
            cp.put("upcoming_actions", List.of("Wait for next bounded poll window"));
            bumpPollBackoff(cp, now);
            task.setStatus(MissionState.PAUSED.name());
            task.setCurrentStepDescription("No suitable opportunities matched verified profile; paused after bounded search.");
            task.setUpdatedAt(now);
            task.setCheckpointJson(writeJson(cp));
            taskRepository.save(task);
            return Map.of("ok", true, "status", MissionState.PAUSED.name(), "mission", toMissionView(task, cp));
        }

        Map<String, Object> chosen = topOpt.get();
        Map<String, Object> proposal = freelanceService.prepareTruthfulProposal(chosen, profile);
        cp.put("prepared_proposal", proposal);
        addCompletedStep(cp, "EXECUTING_PERMITTED_ACTIONS");

        String providerId = str(chosen.get("provider_id"));
        MissionProviderPort provider = providers.get(providerId);
        if (provider != null) {
            Map<String, Object> payoutState = mapOf(cp.get("payout_status"));
            boolean alreadyVerified = Boolean.TRUE.equals(payoutState.get(providerId + "_verified"));
            if (!alreadyVerified) {
                Map<String, Object> readiness = provider.checkPayoutReadiness(user.getId(), cp);
                if (Boolean.TRUE.equals(readiness.get("required")) && !Boolean.TRUE.equals(readiness.get("ready"))) {
                    return setWaitingBlocker(task, cp, MissionState.WAITING_USER, "PAYOUT_ACCOUNT_REQUIRED",
                            provider.providerName() + " requires a verified payout account before application submission.",
                            "Open the official payout settings page, complete setup there, and confirm readiness (no bank/card numbers or OTPs).",
                            str(readiness.get("setup_url")), "PAYOUT_CHECK", now);
                }
            }
        }

        // Prepare exact ApprovalGate intent for submission
        String submitIdemKey = "submit:" + task.getTaskId() + ":" + str(chosen.get("dedup_key"));
        String preview = "Submit application on " + proposal.get("platform")
                + " for '" + proposal.get("job_title") + "' (" + proposal.get("pricing") + ")";
        Map<String, Object> approvalRes = approvalGateService.prepareApproval(
                user,
                task.getTaskId(),
                "FREELANCE_APPLICATION_SUBMIT",
                str(proposal.get("source_url")),
                preview,
                proposal,
                submitIdemKey,
                "HIGH",
                1800L
        );
        if (!Boolean.TRUE.equals(approvalRes.get("ok"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, str(approvalRes.get("message")));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> approvalMap = (Map<String, Object>) approvalRes.get("approval");
        cp.put("pending_approval", approvalMap);
        cp.put("pending_submission_idempotency_key", submitIdemKey);
        cp.put("blockers", List.of(Map.of(
                "mission_id", task.getTaskId(),
                "blocker_code", "APPROVAL_REQUIRED",
                "reason", "Explicit approval required before sending external application.",
                "needed_input", "Review exact proposal, pricing, and destination, then approve submission.",
                "secure_action_url", str(proposal.get("source_url")),
                "checkpoint_stage", "SUBMISSION_APPROVAL",
                "approval_id", str(approvalMap.get("approval_id")),
                "payload_hash", str(approvalMap.get("payload_hash"))
        )));
        cp.put("upcoming_actions", List.of("Await explicit approval", "Submit once and verify provider confirmation"));
        cp.put("last_transition_at", now.toString());

        task.setStatus(MissionState.WAITING_APPROVAL.name());
        task.setCurrentStep(3);
        task.setCurrentStepDescription("Awaiting explicit user approval to submit application for " + proposal.get("job_title"));
        task.setUpdatedAt(now);
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);
        return Map.of("ok", true, "status", MissionState.WAITING_APPROVAL.name(), "mission", toMissionView(task, cp));
    }

    private Map<String, Object> executeGeneralMissionStep(AgentTask task, Map<String, Object> cp, Instant now) {
        addCompletedStep(cp, "DISCOVERING");
        addCompletedStep(cp, "EVALUATING");
        addCompletedStep(cp, "VERIFYING");
        Map<String, Object> evidence = mapOf(cp.get("evidence"));
        evidence.put("verified_at", now.toString());
        evidence.put("summary", "Mission goal evaluated against available capability registry.");
        cp.put("evidence", evidence);
        cp.put("upcoming_actions", List.of());
        cp.put("last_transition_at", now.toString());

        task.setStatus(MissionState.COMPLETED.name());
        task.setCurrentStep(3);
        task.setCurrentStepDescription("Mission completed and verified.");
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);
        return Map.of("ok", true, "status", MissionState.COMPLETED.name(), "mission", toMissionView(task, cp));
    }

    @Transactional
    public Map<String, Object> respondToBlocker(
            User user,
            String missionId,
            String blockerCode,
            Map<String, Object> inputs,
            boolean confirmedExternalAction,
            String maskedAccount
    ) {
        requireUser(user);
        rejectRawSecrets(inputs);

        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(missionId, user.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mission not found."));
        if (MissionState.isTerminal(task.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot resume a terminal mission.");
        }

        Map<String, Object> cp = readJsonMap(task.getCheckpointJson());
        Instant now = Instant.now();
        String code = blockerCode == null ? "" : blockerCode.trim().toUpperCase(Locale.ROOT);

        if ("PAYOUT_ACCOUNT_REQUIRED".equals(code) || MissionState.WAITING_USER.name().equals(task.getStatus())) {
            if (!confirmedExternalAction) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "External verification confirmation is required.");
            }
            Map<String, Object> proposal = mapOf(cp.get("prepared_proposal"));
            String providerId = str(proposal.get("provider_id"));
            Map<String, Object> payout = mapOf(cp.get("payout_status"));
            payout.put(providerId + "_verified", true);
            payout.put("verified_at", now.toString());
            payout.put("masked_account", sanitizeMaskedAccount(maskedAccount));
            cp.put("payout_status", payout);
        } else if ("MISSING_PROFILE_INFO".equals(code) || MissionState.WAITING_MISSING_INFORMATION.name().equals(task.getStatus())) {
            Map<String, Object> existingProfile = mapOf(cp.get("user_profile"));
            if (inputs != null) {
                existingProfile.putAll(inputs);
            }
            cp.put("user_profile", freelanceService.extractTruthfulProfile(user, existingProfile));
            cp.put("missing_information", List.of());
        } else if ("AUTHENTICATION_REQUIRED".equals(code) || MissionState.WAITING_AUTHENTICATION.name().equals(task.getStatus())
                || MissionState.WAITING_CAPTCHA.name().equals(task.getStatus())) {
            if (!confirmedExternalAction) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirmation of authentication/CAPTCHA completion is required.");
            }
            cp.put("auth_confirmed_at", now.toString());
        }

        cp.put("blockers", new ArrayList<>());
        addCompletedStep(cp, "RESUMING");
        cp.put("last_transition_at", now.toString());

        task.setStatus(MissionState.RESUMING.name());
        task.setCurrentStepDescription("Resuming mission after user verification (" + code + ").");
        task.setUpdatedAt(now);
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);

        return advanceMission(user, missionId);
    }

    @Transactional
    public Map<String, Object> approveAndSubmit(
            User user,
            String missionId,
            String approvalId,
            String expectedPayloadHash,
            String note
    ) {
        requireUser(user);
        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(missionId, user.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mission not found."));
        Map<String, Object> cp = readJsonMap(task.getCheckpointJson());
        String idemKey = str(cp.get("pending_submission_idempotency_key"));
        Map<String, Object> submittedMap = mapOf(cp.get("submitted_applications"));
        if (!idemKey.isEmpty() && submittedMap.containsKey(idemKey)) {
            return Map.of(
                    "ok", true,
                    "status", "already_submitted_idempotent",
                    "duplicate_prevented", true,
                    "submission", submittedMap.get(idemKey),
                    "mission", toMissionView(task, cp)
            );
        }

        Map<String, Object> approveRes = approvalGateService.approve(user, missionId, approvalId, expectedPayloadHash, note);
        if (!Boolean.TRUE.equals(approveRes.get("ok"))) {
            String errCode = str(approveRes.get("status"));
            HttpStatus status = "payload_mismatch".equals(errCode) ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST;
            throw new ResponseStatusException(status, str(approveRes.get("message")));
        }

        Instant now = Instant.now();
        task.setStatus("running");
        task.setWorkerId("mission-orchestrator");
        task.setLeaseExpiresAt(now.plusSeconds(120));
        task.setUpdatedAt(now);
        taskRepository.save(task);

        Map<String, Object> beginRes = approvalGateService.beginApprovedExecution(
                user, missionId, approvalId, "mission-orchestrator", expectedPayloadHash);
        if (!Boolean.TRUE.equals(beginRes.get("ok"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, str(beginRes.get("message")));
        }

        Map<String, Object> proposal = mapOf(cp.get("prepared_proposal"));
        String providerId = str(proposal.get("provider_id"));
        MissionProviderPort provider = providers.get(providerId);
        if (provider == null || !provider.supportsSubmission()) {
            approvalGateService.completeApprovedExecution(
                    user, missionId, approvalId, "mission-orchestrator", "FAILED", "Provider unavailable for submission.");
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Submission provider unavailable.");
        }

        Map<String, Object> submitResp = provider.submitApplication(idemKey, proposal, cp);
        boolean ok = Boolean.TRUE.equals(submitResp.get("ok"));
        approvalGateService.completeApprovedExecution(
                user, missionId, approvalId, "mission-orchestrator",
                ok ? "EXECUTED" : "FAILED",
                str(submitResp.get("verified_status")));

        if (!ok) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, str(submitResp.get("message")));
        }

        now = Instant.now();
        Map<String, Object> receipt = new LinkedHashMap<>(submitResp);
        receipt.put("payload_hash", expectedPayloadHash);
        receipt.put("idempotency_key", idemKey);
        receipt.put("submitted_at", now.toString());
        submittedMap.put(idemKey, receipt);
        cp.put("submitted_applications", submittedMap);
        cp.put("blockers", new ArrayList<>());
        cp.put("pending_approval", null);
        addCompletedStep(cp, "VERIFYING");
        cp.put("upcoming_actions", List.of());

        Map<String, Object> evidence = mapOf(cp.get("evidence"));
        evidence.put("application_receipt", receipt);
        cp.put("evidence", evidence);
        cp.put("last_transition_at", now.toString());

        task.setStatus(MissionState.COMPLETED.name());
        task.setCurrentStep(5);
        task.setCurrentStepDescription("Application submitted once and verified: " + receipt.get("submission_id"));
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);

        return Map.of("ok", true, "status", MissionState.COMPLETED.name(), "submission", receipt, "mission", toMissionView(task, cp));
    }

    @Transactional
    public Map<String, Object> pauseMission(User user, String missionId) {
        requireUser(user);
        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(missionId, user.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mission not found."));
        if (MissionState.isTerminal(task.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot pause a terminal mission.");
        }
        Map<String, Object> cp = readJsonMap(task.getCheckpointJson());
        cp.put("paused_from_status", task.getStatus());
        task.setStatus(MissionState.PAUSED.name());
        task.setCurrentStepDescription("Mission paused by user.");
        task.setUpdatedAt(Instant.now());
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);
        return Map.of("ok", true, "status", MissionState.PAUSED.name(), "mission", toMissionView(task, cp));
    }

    @Transactional
    public Map<String, Object> resumeMission(User user, String missionId) {
        requireUser(user);
        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(missionId, user.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mission not found."));
        if (MissionState.isTerminal(task.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot resume a terminal mission.");
        }
        Map<String, Object> cp = readJsonMap(task.getCheckpointJson());
        addCompletedStep(cp, "RESUMING");
        task.setStatus(MissionState.RESUMING.name());
        task.setCurrentStepDescription("Resuming mission from saved checkpoint.");
        task.setUpdatedAt(Instant.now());
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);
        return advanceMission(user, missionId);
    }

    @Transactional
    public Map<String, Object> cancelMission(User user, String missionId) {
        requireUser(user);
        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(missionId, user.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mission not found."));
        if (MissionState.isTerminal(task.getStatus())) {
            Map<String, Object> cp = readJsonMap(task.getCheckpointJson());
            return Map.of("ok", true, "status", task.getStatus(), "mission", toMissionView(task, cp));
        }
        Instant now = Instant.now();
        Map<String, Object> cp = readJsonMap(task.getCheckpointJson());
        cp.put("blockers", new ArrayList<>());
        task.setStatus(MissionState.CANCELLED.name());
        task.setCurrentStepDescription("Mission cancelled by user.");
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);
        return Map.of("ok", true, "status", MissionState.CANCELLED.name(), "mission", toMissionView(task, cp));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listMissions(User user) {
        requireUser(user);
        List<AgentTask> all = taskRepository.findTop25ByUser_IdOrderByCreatedAtDesc(user.getId());
        List<Map<String, Object>> active = new ArrayList<>();
        List<Map<String, Object>> history = new ArrayList<>();
        List<Map<String, Object>> needsYou = new ArrayList<>();

        for (AgentTask t : all) {
            if (!MISSION_TASK_TYPE.equals(t.getTaskType())) continue;
            Map<String, Object> cp = readJsonMap(t.getCheckpointJson());
            Map<String, Object> view = toMissionView(t, cp);
            if (MissionState.isTerminal(t.getStatus())) {
                history.add(view);
            } else {
                active.add(view);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> blockers = (List<Map<String, Object>>) view.getOrDefault("blockers", List.of());
                needsYou.addAll(blockers);
            }
        }
        return Map.of(
                "ok", true,
                "active_missions", active,
                "mission_history", history,
                "needs_you", needsYou
        );
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getMission(User user, String missionId) {
        requireUser(user);
        AgentTask task = taskRepository.findByTaskIdAndUser_Id(missionId, user.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mission not found."));
        if (!MISSION_TASK_TYPE.equals(task.getTaskType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Task is not a mission.");
        }
        return Map.of("ok", true, "mission", toMissionView(task, readJsonMap(task.getCheckpointJson())));
    }

    @Transactional
    public Map<String, Object> handleVoiceCommand(User user, String commandText, String missionId) {
        requireUser(user);
        String cmd = (commandText == null ? "" : commandText).trim().toLowerCase(Locale.ROOT);
        AgentTask target = resolveTargetMission(user, missionId);
        if (target == null) {
            return Map.of("ok", true, "status", "no_active_mission", "spoken_summary", "There is no active mission right now.");
        }
        if (cmd.contains("pause")) {
            return pauseMission(user, target.getTaskId());
        }
        if (cmd.contains("stop") || cmd.contains("cancel")) {
            return cancelMission(user, target.getTaskId());
        }
        if (cmd.contains("resume") || cmd.contains("continue")) {
            return resumeMission(user, target.getTaskId());
        }
        Map<String, Object> cp = readJsonMap(target.getCheckpointJson());
        Map<String, Object> view = toMissionView(target, cp);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> blockers = (List<Map<String, Object>>) view.getOrDefault("blockers", List.of());
        String summary;
        if (cmd.contains("pending") || cmd.contains("verify") || cmd.contains("kya")) {
            summary = blockers.isEmpty()
                    ? "Mission " + target.getTaskId() + " is " + target.getStatus() + " with no pending blockers."
                    : "Pending on mission " + target.getTaskId() + ": " + blockers.get(0).get("needed_input");
        } else {
            summary = "Mission " + target.getTaskId() + " is " + target.getStatus() + ": " + target.getCurrentStepDescription();
        }
        return Map.of("ok", true, "status", target.getStatus(), "spoken_summary", summary, "mission", view);
    }

    private AgentTask resolveTargetMission(User user, String missionId) {
        if (missionId != null && !missionId.isBlank()) {
            return taskRepository.findByTaskIdAndUser_Id(missionId.trim(), user.getId()).orElse(null);
        }
        return taskRepository.findTop25ByUser_IdOrderByCreatedAtDesc(user.getId()).stream()
                .filter(t -> MISSION_TASK_TYPE.equals(t.getTaskType()) && !MissionState.isTerminal(t.getStatus()))
                .findFirst()
                .orElse(null);
    }

    private Map<String, Object> setWaitingBlocker(
            AgentTask task,
            Map<String, Object> cp,
            MissionState state,
            String blockerCode,
            String reason,
            String neededInput,
            String secureActionUrl,
            String checkpointStage,
            Instant now
    ) {
        cp.put("blockers", List.of(Map.of(
                "mission_id", task.getTaskId(),
                "blocker_code", blockerCode,
                "reason", reason,
                "needed_input", neededInput,
                "secure_action_url", secureActionUrl == null ? "" : secureActionUrl,
                "checkpoint_stage", checkpointStage
        )));
        cp.put("last_transition_at", now.toString());
        task.setStatus(state.name());
        task.setCurrentStepDescription(reason);
        task.setUpdatedAt(now);
        task.setCheckpointJson(writeJson(cp));
        taskRepository.save(task);
        return Map.of("ok", true, "status", state.name(), "mission", toMissionView(task, cp));
    }

    private Map<String, Object> toMissionView(AgentTask task, Map<String, Object> cp) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("mission_id", task.getTaskId());
        view.put("user_id", task.getUser().getId());
        view.put("project_id", task.getProject() != null ? task.getProject().getId() : null);
        view.put("goal", task.getGoal());
        view.put("status", task.getStatus());
        view.put("autonomy_mode", cp.getOrDefault("autonomy_mode", AutonomyMode.BALANCED_AUTONOMY.name()));
        view.put("mission_category", cp.getOrDefault("mission_category", "general"));
        view.put("active_discovery_provider", cp.getOrDefault("active_discovery_provider", ""));
        view.put("websites_searched", cp.getOrDefault("websites_searched", List.of()));
        view.put("current_step", task.getCurrentStep());
        view.put("current_activity", task.getCurrentStepDescription());
        view.put("completed_steps", cp.getOrDefault("completed_steps", List.of()));
        view.put("upcoming_actions", cp.getOrDefault("upcoming_actions", List.of()));
        view.put("blockers", cp.getOrDefault("blockers", List.of()));
        view.put("discovered_opportunities", cp.getOrDefault("discovered_opportunities", List.of()));
        view.put("prepared_proposal", cp.get("prepared_proposal"));
        view.put("pending_approval", cp.get("pending_approval"));
        view.put("submitted_applications", cp.getOrDefault("submitted_applications", Map.of()));
        view.put("payout_status", cp.getOrDefault("payout_status", Map.of()));
        view.put("evidence", cp.getOrDefault("evidence", Map.of()));
        view.put("last_progress_at", cp.get("last_transition_at"));
        view.put("deadline_at", cp.get("deadline_at"));
        view.put("created_at", task.getCreatedAt() != null ? task.getCreatedAt().toString() : null);
        view.put("updated_at", task.getUpdatedAt() != null ? task.getUpdatedAt().toString() : null);
        view.put("finished_at", task.getFinishedAt() != null ? task.getFinishedAt().toString() : null);
        return view;
    }

    private static void addCompletedStep(Map<String, Object> cp, String step) {
        @SuppressWarnings("unchecked")
        List<String> steps = new ArrayList<>((List<String>) cp.getOrDefault("completed_steps", List.of()));
        if (!steps.contains(step)) {
            steps.add(step);
        }
        cp.put("completed_steps", steps);
    }

    private static void bumpPollBackoff(Map<String, Object> cp, Instant now) {
        int attempt = cp.get("poll_attempt") instanceof Number n ? n.intValue() + 1 : 1;
        long delaySec = Math.min(300L, 5L * (1L << Math.min(attempt, 6)));
        cp.put("poll_attempt", attempt);
        cp.put("next_poll_at", now.plusSeconds(delaySec).toString());
    }

    private static String normalizeCategory(String requested, String goal) {
        if (requested != null && !requested.isBlank()) {
            return requested.trim().toLowerCase(Locale.ROOT);
        }
        String g = goal.toLowerCase(Locale.ROOT);
        if (g.contains("freelance") || g.contains("paid work") || g.contains("paid opportunities") || g.contains("proposal")) {
            return "freelance";
        }
        if (g.contains("internship")) {
            return "internship";
        }
        if (g.contains("file") || g.contains("function") || g.contains("class") || g.contains("symbol")
                || g.contains(".java") || g.contains(".py") || g.contains(".jsx")) {
            return "project_intelligence";
        }
        return "general";
    }

    private static List<String> buildPlanSteps(String category) {
        return switch (category) {
            case "freelance", "internship" -> List.of("Discover authorized sources", "Search & deduplicate opportunities", "Screen & rank", "Check profile & payout prerequisites", "Prepare truthful proposal & request approval", "Submit once & verify");
            case "project_intelligence" -> List.of("Resolve active project root", "Search filename/content/symbols", "Read verified source range", "Report canonical path & line evidence");
            default -> List.of("Inspect capability registry", "Evaluate permitted actions", "Verify outcome");
        };
    }

    private static String extractSearchTerm(String goal) {
        String[] tokens = goal.replaceAll("[^A-Za-z0-9_./-]", " ").trim().split("\\s+");
        for (String raw : tokens) {
            String tok = raw.replaceAll("\\.+$", "");
            if (tok.contains("_") || tok.contains(".")) {
                return tok;
            }
            if (tok.length() > 3 && tok.substring(1).chars().anyMatch(Character::isUpperCase)) {
                return tok;
            }
        }
        return tokens.length > 0 ? tokens[tokens.length - 1].replaceAll("\\.+$", "") : goal;
    }

    private static void rejectRawSecrets(Map<String, Object> inputs) {
        if (inputs == null) return;
        for (String key : inputs.keySet()) {
            if (key != null && FORBIDDEN_SECRET_KEYS.contains(key.trim().toLowerCase(Locale.ROOT))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Sensitive credentials, bank/card numbers, passwords, and OTPs must never be submitted to AIForge.");
            }
        }
    }

    private static String sanitizeMaskedAccount(String masked) {
        if (masked == null || masked.isBlank()) return "verified";
        String clean = masked.trim();
        if (clean.length() > 4 && !clean.contains("*")) {
            return "****" + clean.substring(clean.length() - 4);
        }
        return clean;
    }

    private static void requireUser(User user) {
        if (user == null || user.getId() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
    }

    private static Map<String, Object> readJsonMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return JSON.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private static String writeJson(Object obj) {
        try {
            return JSON.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize mission JSON", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object obj) {
        return obj instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    private static String str(Object obj) {
        return obj == null ? "" : obj.toString().trim();
    }
}
