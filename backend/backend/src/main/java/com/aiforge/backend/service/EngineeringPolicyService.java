package com.aiforge.backend.service;

import com.aiforge.backend.dto.EngineeringPolicyRequest;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.EngineeringTaskPolicy;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.EngineeringTaskPolicyRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Step 49G-R3: Server-authoritative immutable engineering policy service.
 * Policies are created only by authenticated user task creation/explicit pre-execution authorization,
 * never modifiable by Worker checkpoint updates, and enforced on every autonomous guarded batch.
 */
@Service
public class EngineeringPolicyService {

    public static final Set<String> ENGINEERING_TASK_TYPES = Set.of(
            "engineering",
            "guarded_engineering",
            "software_engineering",
            "code_fix"
    );

    public static final int MAX_ALLOWED_PATHS = 25;
    public static final int MAX_PROTECTED_PATHS = 50;
    public static final int MAX_TARGET_FILES = 25;
    public static final int MAX_FIX_ITERATIONS = 5;
    public static final int MAX_COMMAND_LENGTH = 300;
    public static final int MAX_POLICY_JSON_BYTES = 16384;

    private static final Set<String> ALLOWED_PROFILES = Set.of(
            "PYTHON_UNITTEST",
            "PYTHON_PYTEST",
            "MAVEN_TEST",
            "NPM_TEST",
            "NODE_TEST"
    );

    private static final Pattern SHELL_META_PATTERN = Pattern.compile("[&|;><`$()\\r\\n]");
    private static final Pattern DESTRUCTIVE_OR_NETWORK_PATTERN = Pattern.compile(
            "(?i)\\b(rm|rmdir|del|erase|format|mkfs|shutdown|reboot|git\\s+(reset|clean|push|checkout|restore|rebase)|pip\\s+install|npm\\s+install|yarn\\s+add|curl|wget|invoke-webrequest|iwr)\\b"
    );

    private static final Set<String> BLOCKED_SEGMENTS = Set.of(
            ".git", ".env", "secrets", "credentials", "node_modules", "__pycache__", ".ssh"
    );

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final EngineeringTaskPolicyRepository policyRepository;
    private final AgentTaskRepository taskRepository;

    public EngineeringPolicyService(
            EngineeringTaskPolicyRepository policyRepository,
            AgentTaskRepository taskRepository
    ) {
        this.policyRepository = policyRepository;
        this.taskRepository = taskRepository;
    }

    public static boolean isEngineeringTaskType(String taskType) {
        if (taskType == null || taskType.isBlank()) {
            return false;
        }
        return ENGINEERING_TASK_TYPES.contains(taskType.trim().toLowerCase(Locale.ROOT));
    }

    @Transactional
    public EngineeringTaskPolicy createAndAuthorizePolicy(
            User user,
            AgentTask task,
            Project project,
            EngineeringPolicyRequest req
    ) {
        if (user == null || task == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "User and task are required for engineering policy");
        }
        if (project == null || project.getProjectPath() == null || project.getProjectPath().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Engineering tasks require a bound project workspace");
        }
        if (project.getUserEmail() == null || !project.getUserEmail().equalsIgnoreCase(user.getEmail())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Project ownership check failed for engineering policy");
        }
        if (req == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "engineeringPolicy is required for engineering tasks");
        }

        Path workspaceRealRoot = resolveWorkspaceRealRoot(project);
        List<String> allowed = canonicalizeAndValidatePaths(req.allowedPaths(), workspaceRealRoot, true, MAX_ALLOWED_PATHS, "allowedPaths");
        if (allowed.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "engineeringPolicy.allowedPaths must contain at least one valid editable file");
        }
        List<String> prot = canonicalizeAndValidatePaths(req.protectedPaths(), workspaceRealRoot, false, MAX_PROTECTED_PATHS, "protectedPaths");
        List<String> targets = canonicalizeAndValidatePaths(
                req.targetFiles() != null && !req.targetFiles().isEmpty() ? req.targetFiles() : allowed,
                workspaceRealRoot,
                false,
                MAX_TARGET_FILES,
                "targetFiles"
        );

        // Protected paths cannot overlap allowedPaths (case-insensitive for Windows safety)
        Set<String> protLower = new HashSet<>();
        for (String p : prot) {
            protLower.add(p.toLowerCase(Locale.ROOT));
        }
        for (String a : allowed) {
            if (protLower.contains(a.toLowerCase(Locale.ROOT))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "protectedPaths cannot overlap allowedPaths: " + a);
            }
        }

        int maxIters = req.maxFixIterations() == null ? 2 : req.maxFixIterations();
        if (maxIters < 0 || maxIters > MAX_FIX_ITERATIONS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "maxFixIterations must be between 0 and " + MAX_FIX_ITERATIONS);
        }

        boolean allowNetwork = Boolean.TRUE.equals(req.allowNetwork());
        boolean allowPkg = Boolean.TRUE.equals(req.allowPackageInstall());
        boolean requiresApproval = Boolean.TRUE.equals(req.requiresApproval()) || allowNetwork || allowPkg;

        String profile = normalizeValidationProfile(req.validationProfile());
        String command = validateValidationCommand(profile, req.validationCommand(), allowNetwork, allowPkg, requiresApproval);

        String allowedJson = writeJsonBounded(allowed, "allowedPaths");
        String protectedJson = writeJsonBounded(prot, "protectedPaths");
        String targetJson = writeJsonBounded(targets, "targetFiles");

        Instant now = Instant.now();
        String policyHash = computePolicyHash(
                task.getTaskId(),
                project.getId(),
                user.getId(),
                1,
                allowedJson,
                protectedJson,
                targetJson,
                profile,
                command,
                maxIters,
                requiresApproval,
                allowNetwork,
                allowPkg
        );

        EngineeringTaskPolicy policy = new EngineeringTaskPolicy();
        policy.setPolicyId(UUID.randomUUID().toString());
        policy.setTask(task);
        policy.setProject(project);
        policy.setCreatedByUserId(user.getId());
        policy.setAuthorizedByUserId(user.getId());
        policy.setPolicyVersion(1);
        policy.setPolicyHash(policyHash);
        policy.setAllowedPathsJson(allowedJson);
        policy.setProtectedPathsJson(protectedJson);
        policy.setTargetFilesJson(targetJson);
        policy.setValidationProfile(profile);
        policy.setValidationCommand(command);
        policy.setMaxFixIterations(maxIters);
        policy.setRequiresApproval(requiresApproval);
        policy.setAllowNetwork(allowNetwork);
        policy.setAllowPackageInstall(allowPkg);
        policy.setCreatedAt(now);
        policy.setAuthorizedAt(now);
        policy.setAuditHistoryJson(writeAuditEntry("[]", "AUTHORIZED", user.getId(), 1, policyHash));

        return policyRepository.save(policy);
    }

    /**
     * Explicit user-authorized policy update allowed ONLY before execution (queued/paused, no active worker lease).
     */
    @Transactional
    public EngineeringTaskPolicy updatePolicyByUserBeforeExecution(
            User user,
            String taskId,
            EngineeringPolicyRequest req
    ) {
        AgentTask task = taskRepository.findByTaskIdAndUser_Id(taskId, user.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Task not found: " + taskId));
        if (!"queued".equals(task.getStatus()) && !"paused".equals(task.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Engineering policy is immutable once task is " + task.getStatus());
        }
        if (task.getWorkerId() != null && !task.getWorkerId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Engineering policy is immutable while claimed by a worker");
        }
        EngineeringTaskPolicy existing = policyRepository.findByTask_TaskId(taskId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Engineering policy not found for task: " + taskId));
        if (!Objects.equals(existing.getAuthorizedByUserId(), user.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the authorizing user may update policy");
        }

        Project project = task.getProject();
        Path workspaceRealRoot = resolveWorkspaceRealRoot(project);
        List<String> allowed = canonicalizeAndValidatePaths(req.allowedPaths(), workspaceRealRoot, true, MAX_ALLOWED_PATHS, "allowedPaths");
        if (allowed.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "allowedPaths cannot be empty");
        }
        List<String> prot = canonicalizeAndValidatePaths(req.protectedPaths(), workspaceRealRoot, false, MAX_PROTECTED_PATHS, "protectedPaths");
        List<String> targets = canonicalizeAndValidatePaths(
                req.targetFiles() != null && !req.targetFiles().isEmpty() ? req.targetFiles() : allowed,
                workspaceRealRoot,
                false,
                MAX_TARGET_FILES,
                "targetFiles"
        );
        Set<String> protLower = new HashSet<>();
        for (String p : prot) {
            protLower.add(p.toLowerCase(Locale.ROOT));
        }
        for (String a : allowed) {
            if (protLower.contains(a.toLowerCase(Locale.ROOT))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "protectedPaths cannot overlap allowedPaths: " + a);
            }
        }

        int maxIters = req.maxFixIterations() == null ? existing.getMaxFixIterations() : req.maxFixIterations();
        if (maxIters < 0 || maxIters > MAX_FIX_ITERATIONS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "maxFixIterations must be between 0 and " + MAX_FIX_ITERATIONS);
        }
        boolean allowNetwork = Boolean.TRUE.equals(req.allowNetwork());
        boolean allowPkg = Boolean.TRUE.equals(req.allowPackageInstall());
        boolean requiresApproval = Boolean.TRUE.equals(req.requiresApproval()) || allowNetwork || allowPkg;
        String profile = normalizeValidationProfile(req.validationProfile());
        String command = validateValidationCommand(profile, req.validationCommand(), allowNetwork, allowPkg, requiresApproval);

        int nextVer = existing.getPolicyVersion() + 1;
        String allowedJson = writeJsonBounded(allowed, "allowedPaths");
        String protectedJson = writeJsonBounded(prot, "protectedPaths");
        String targetJson = writeJsonBounded(targets, "targetFiles");
        String nextHash = computePolicyHash(
                task.getTaskId(), project.getId(), user.getId(), nextVer,
                allowedJson, protectedJson, targetJson, profile, command,
                maxIters, requiresApproval, allowNetwork, allowPkg
        );

        existing.setPolicyVersion(nextVer);
        existing.setPolicyHash(nextHash);
        existing.setAllowedPathsJson(allowedJson);
        existing.setProtectedPathsJson(protectedJson);
        existing.setTargetFilesJson(targetJson);
        existing.setValidationProfile(profile);
        existing.setValidationCommand(command);
        existing.setMaxFixIterations(maxIters);
        existing.setRequiresApproval(requiresApproval);
        existing.setAllowNetwork(allowNetwork);
        existing.setAllowPackageInstall(allowPkg);
        existing.setAuthorizedAt(Instant.now());
        existing.setAuditHistoryJson(writeAuditEntry(existing.getAuditHistoryJson(), "USER_UPDATED", user.getId(), nextVer, nextHash));
        return policyRepository.save(existing);
    }

    /**
     * Authoritative Backend enforcement for every autonomous guarded batch edit.
     * Fails closed if policy is missing, tampered, mismatched, or any path violates allowed/protected/symlink rules.
     */
    @Transactional(readOnly = true)
    public EngineeringTaskPolicy validateGuardedBatchAgainstPolicy(
            User user,
            Project project,
            AgentTask task,
            String workerId,
            List<String> requestedCanonicalPaths
    ) {
        if (user == null || project == null || task == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "policy_context_invalid");
        }
        EngineeringTaskPolicy policy = policyRepository.findByTask_TaskId(task.getTaskId())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "engineering_policy_missing: autonomous guarded batch requires an authoritative policy"
                ));

        if (!Objects.equals(policy.getProject().getId(), project.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "policy_project_mismatch");
        }
        if (!Objects.equals(policy.getAuthorizedByUserId(), user.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "policy_user_mismatch");
        }
        if (workerId == null || !workerId.equals(task.getWorkerId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "lease_not_owned: worker does not own task");
        }
        if (!isEngineeringTaskType(task.getTaskType())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "policy_task_type_mismatch");
        }

        String expectedHash = computePolicyHash(
                task.getTaskId(),
                policy.getProject().getId(),
                policy.getAuthorizedByUserId(),
                policy.getPolicyVersion(),
                policy.getAllowedPathsJson(),
                policy.getProtectedPathsJson(),
                policy.getTargetFilesJson(),
                policy.getValidationProfile(),
                policy.getValidationCommand(),
                policy.getMaxFixIterations(),
                policy.isRequiresApproval(),
                policy.isAllowNetwork(),
                policy.isAllowPackageInstall()
        );
        if (!expectedHash.equals(policy.getPolicyHash())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "engineering_policy_tampered");
        }

        List<String> allowedList = readStringList(policy.getAllowedPathsJson());
        List<String> protectedList = readStringList(policy.getProtectedPathsJson());
        Set<String> allowedLower = new HashSet<>();
        for (String a : allowedList) {
            allowedLower.add(a.toLowerCase(Locale.ROOT));
        }
        Set<String> protectedLower = new HashSet<>();
        for (String p : protectedList) {
            protectedLower.add(p.toLowerCase(Locale.ROOT));
        }

        Path workspaceRealRoot = resolveWorkspaceRealRoot(project);

        for (String rawPath : requestedCanonicalPaths) {
            String canonical = ProjectFileSidecarLock.canonicalizePath(rawPath, false);
            String normLower = canonical.toLowerCase(Locale.ROOT);
            rejectBlockedSegments(canonical);
            rejectSymlinkOrEscape(workspaceRealRoot, canonical);

            if (protectedLower.contains(normLower)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "policy_violation: protected path cannot be modified: " + canonical);
            }
            if (!allowedLower.contains(normLower)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "policy_violation: path is outside allowedPaths: " + canonical);
            }
        }

        return policy;
    }

    public Optional<EngineeringTaskPolicy> findPolicyByTaskId(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        return policyRepository.findByTask_TaskId(taskId.trim());
    }

    public Map<String, Object> getPolicyMapForTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        return policyRepository.findByTask_TaskId(taskId).map(this::toPolicyMap).orElse(null);
    }

    public Map<String, Object> toPolicyMap(EngineeringTaskPolicy policy) {
        if (policy == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("policy_id", policy.getPolicyId());
        map.put("task_id", policy.getTask().getTaskId());
        map.put("project_id", policy.getProject().getId());
        map.put("authorized_by_user_id", policy.getAuthorizedByUserId());
        map.put("policy_version", policy.getPolicyVersion());
        map.put("policy_hash", policy.getPolicyHash());
        map.put("allowed_paths", readStringList(policy.getAllowedPathsJson()));
        map.put("protected_paths", readStringList(policy.getProtectedPathsJson()));
        map.put("target_files", readStringList(policy.getTargetFilesJson()));
        map.put("validation_profile", policy.getValidationProfile());
        map.put("validation_command", policy.getValidationCommand());
        map.put("max_fix_iterations", policy.getMaxFixIterations());
        map.put("requires_approval", policy.isRequiresApproval());
        map.put("allow_network", policy.isAllowNetwork());
        map.put("allow_package_install", policy.isAllowPackageInstall());
        map.put("authorized_at", policy.getAuthorizedAt() != null ? policy.getAuthorizedAt().toString() : null);
        return map;
    }

    private Path resolveWorkspaceRealRoot(Project project) {
        try {
            Path root = Path.of(project.getProjectPath()).toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project workspace directory does not exist");
            }
            return root.toRealPath();
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (Exception exc) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Could not resolve workspace root: " + exc.getMessage());
        }
    }

    private List<String> canonicalizeAndValidatePaths(
            List<String> rawPaths,
            Path workspaceRealRoot,
            boolean requireEditableExtension,
            int maxCount,
            String fieldName
    ) {
        if (rawPaths == null || rawPaths.isEmpty()) {
            return List.of();
        }
        if (rawPaths.size() > maxCount) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, fieldName + " exceeds max count of " + maxCount);
        }
        List<String> result = new ArrayList<>();
        Set<String> seenLower = new HashSet<>();
        for (String raw : rawPaths) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String canonical;
            try {
                canonical = ProjectFileSidecarLock.canonicalizePath(raw.trim(), false);
            } catch (IllegalArgumentException exc) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid path in " + fieldName + ": " + exc.getMessage());
            }
            rejectBlockedSegments(canonical);
            rejectSymlinkOrEscape(workspaceRealRoot, canonical);
            if (requireEditableExtension && !isEditableExtension(canonical)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported extension in " + fieldName + ": " + canonical);
            }
            String lower = canonical.toLowerCase(Locale.ROOT);
            if (seenLower.add(lower)) {
                result.add(canonical);
            }
        }
        return result;
    }

    private void rejectBlockedSegments(String canonicalPath) {
        for (String seg : canonicalPath.split("/")) {
            String low = seg.toLowerCase(Locale.ROOT);
            if (BLOCKED_SEGMENTS.contains(low) || low.startsWith(".env")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Blocked or secret path segment forbidden: " + canonicalPath);
            }
        }
    }

    private void rejectSymlinkOrEscape(Path workspaceRealRoot, String canonicalPath) {
        try {
            Path resolved = workspaceRealRoot.resolve(canonicalPath).normalize();
            if (!resolved.startsWith(workspaceRealRoot)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Path escapes workspace root: " + canonicalPath);
            }
            if (Files.isSymbolicLink(resolved)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Symlink/reparse-point target forbidden: " + canonicalPath);
            }
            if (Files.exists(resolved)) {
                Path realTarget = resolved.toRealPath();
                if (!realTarget.startsWith(workspaceRealRoot)) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Symlink/reparse-point escape detected: " + canonicalPath);
                }
            } else {
                Path parent = resolved.getParent();
                while (parent != null && !Files.exists(parent)) {
                    parent = parent.getParent();
                }
                if (parent != null) {
                    Path realParent = parent.toRealPath();
                    if (!realParent.startsWith(workspaceRealRoot)) {
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Parent directory escapes workspace root: " + canonicalPath);
                    }
                }
            }
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (Exception exc) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Path validation failed for " + canonicalPath);
        }
    }

    private boolean isEditableExtension(String canonicalPath) {
        int dot = canonicalPath.lastIndexOf('.');
        if (dot < 0 || dot == canonicalPath.length() - 1) {
            return false;
        }
        String ext = canonicalPath.substring(dot + 1).toLowerCase(Locale.ROOT);
        return PhysicalFileWriteTransactionExecutor.EDITABLE_EXTENSIONS.contains(ext);
    }

    private String normalizeValidationProfile(String rawProfile) {
        String p = rawProfile == null || rawProfile.isBlank()
                ? "PYTHON_UNITTEST"
                : rawProfile.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_PROFILES.contains(p)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported validationProfile: " + p);
        }
        return p;
    }

    private String validateValidationCommand(
            String profile,
            String rawCommand,
            boolean allowNetwork,
            boolean allowPkg,
            boolean requiresApproval
    ) {
        String defaultCmd = switch (profile) {
            case "PYTHON_UNITTEST" -> "python -m unittest discover -s tests -v";
            case "PYTHON_PYTEST" -> "pytest";
            case "MAVEN_TEST" -> "./mvnw test";
            case "NPM_TEST" -> "npm test";
            case "NODE_TEST" -> "node --test";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported profile");
        };
        String cmd = rawCommand == null || rawCommand.isBlank() ? defaultCmd : rawCommand.trim();
        if (cmd.length() > MAX_COMMAND_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "validationCommand exceeds max length of " + MAX_COMMAND_LENGTH);
        }
        if (SHELL_META_PATTERN.matcher(cmd).find()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Shell chaining or redirection is forbidden in validationCommand");
        }
        if (DESTRUCTIVE_OR_NETWORK_PATTERN.matcher(cmd).find()) {
            if (!((allowNetwork || allowPkg) && requiresApproval)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Destructive, package-install, or network command rejected without explicit approval");
            }
        }
        String lower = cmd.toLowerCase(Locale.ROOT);
        boolean validPrefix = switch (profile) {
            case "PYTHON_UNITTEST" -> lower.startsWith("python -m unittest");
            case "PYTHON_PYTEST" -> lower.equals("pytest") || lower.startsWith("pytest ") || lower.startsWith("python -m pytest");
            case "MAVEN_TEST" -> lower.startsWith("./mvnw test") || lower.startsWith("./mvnw.cmd test") || lower.startsWith("mvn test");
            case "NPM_TEST" -> lower.equals("npm test") || lower.startsWith("npm test ");
            case "NODE_TEST" -> lower.startsWith("node --test");
            default -> false;
        };
        if (!validPrefix) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "validationCommand does not match validationProfile " + profile);
        }
        return cmd;
    }

    private String writeJsonBounded(List<String> items, String fieldName) {
        try {
            String json = JSON_MAPPER.writeValueAsString(items);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_POLICY_JSON_BYTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, fieldName + " exceeds max serialized size");
            }
            return json;
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (Exception exc) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to serialize " + fieldName);
        }
    }

    private List<String> readStringList(String json) {
        try {
            if (json == null || json.isBlank()) {
                return List.of();
            }
            return JSON_MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception exc) {
            return List.of();
        }
    }

    private String writeAuditEntry(String existingJson, String action, Long userId, int version, String hash) {
        try {
            List<Map<String, Object>> history = existingJson == null || existingJson.isBlank()
                    ? new ArrayList<>()
                    : JSON_MAPPER.readValue(existingJson, new TypeReference<>() {});
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("action", action);
            entry.put("user_id", userId);
            entry.put("version", version);
            entry.put("policy_hash", hash);
            entry.put("at", Instant.now().toString());
            history.add(entry);
            return JSON_MAPPER.writeValueAsString(history);
        } catch (Exception exc) {
            return "[]";
        }
    }

    private static String computePolicyHash(
            String taskId,
            Long projectId,
            Long authorizedByUserId,
            int policyVersion,
            String allowedPathsJson,
            String protectedPathsJson,
            String targetFilesJson,
            String validationProfile,
            String validationCommand,
            int maxFixIterations,
            boolean requiresApproval,
            boolean allowNetwork,
            boolean allowPackageInstall
    ) {
        try {
            String canonical = String.join("|",
                    String.valueOf(taskId),
                    String.valueOf(projectId),
                    String.valueOf(authorizedByUserId),
                    String.valueOf(policyVersion),
                    String.valueOf(allowedPathsJson),
                    String.valueOf(protectedPathsJson),
                    String.valueOf(targetFilesJson),
                    String.valueOf(validationProfile),
                    String.valueOf(validationCommand),
                    String.valueOf(maxFixIterations),
                    String.valueOf(requiresApproval),
                    String.valueOf(allowNetwork),
                    String.valueOf(allowPackageInstall)
            );
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception exc) {
            throw new IllegalStateException("SHA-256 unavailable", exc);
        }
    }
}
