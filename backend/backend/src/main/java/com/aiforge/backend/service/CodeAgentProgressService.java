package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class CodeAgentProgressService {

    private static final int MAX_HISTORY_PER_PROJECT = 100;

    private final Map<Long, AgentProgress> progressMap =
            new ConcurrentHashMap<>();

    private final Map<Long, CopyOnWriteArrayList<AgentProgress>> historyMap =
            new ConcurrentHashMap<>();


    // =========================================================
    // EXISTING PROGRESS UPDATE
    // =========================================================

    public void update(
            Long projectId,
            String status,
            String message,
            int round
    ) {

        if (
                "DIAGNOSING".equalsIgnoreCase(status)
                        && round == 0
        ) {

            historyMap.remove(
                    projectId
            );
        }


        AgentProgress progress =
                new AgentProgress(
                        projectId,
                        status,
                        message,
                        round,
                        System.currentTimeMillis()
                );


        progressMap.put(
                projectId,
                progress
        );


        CopyOnWriteArrayList<AgentProgress> history =
                historyMap.computeIfAbsent(
                        projectId,
                        key -> new CopyOnWriteArrayList<>()
                );


        history.add(
                progress
        );


        while (
                history.size()
                        > MAX_HISTORY_PER_PROJECT
        ) {

            history.remove(
                    0
            );
        }


        System.out.println(
                "CODE AGENT PROGRESS"
                        + " | project=" + projectId
                        + " | status=" + status
                        + " | round=" + round
                        + " | message=" + message
        );
    }


    // =========================================================
    // RICH PROGRESS UPDATE
    // =========================================================

    public void update(
            Long projectId,
            String status,
            String message,
            int round,
            String checkpointId,
            String checkpointCommitHash,
            List<String> changedFiles,
            String rollbackStatus
    ) {

        if (
                "DIAGNOSING".equalsIgnoreCase(status)
                        && round == 0
        ) {

            historyMap.remove(
                    projectId
            );
        }


        AgentProgress progress =
                new AgentProgress(
                        projectId,
                        status,
                        message,
                        round,
                        System.currentTimeMillis(),
                        checkpointId,
                        checkpointCommitHash,
                        changedFiles,
                        rollbackStatus
                );


        progressMap.put(
                projectId,
                progress
        );


        CopyOnWriteArrayList<AgentProgress> history =
                historyMap.computeIfAbsent(
                        projectId,
                        key -> new CopyOnWriteArrayList<>()
                );


        history.add(
                progress
        );


        while (
                history.size()
                        > MAX_HISTORY_PER_PROJECT
        ) {

            history.remove(
                    0
            );
        }


        System.out.println(
                "CODE AGENT PROGRESS"
                        + " | project=" + projectId
                        + " | status=" + status
                        + " | round=" + round
                        + " | checkpoint=" + checkpointId
                        + " | rollback=" + rollbackStatus
                        + " | message=" + message
        );
    }


    // =========================================================
    // LATEST PROGRESS
    // =========================================================

    public AgentProgress getProgress(
            Long projectId
    ) {

        return progressMap.getOrDefault(
                projectId,
                new AgentProgress(
                        projectId,
                        "IDLE",
                        "No repair operation is currently running.",
                        0,
                        System.currentTimeMillis()
                )
        );
    }


    // =========================================================
    // PROGRESS HISTORY
    // =========================================================

    public List<AgentProgress> getHistory(
            Long projectId
    ) {

        CopyOnWriteArrayList<AgentProgress> history =
                historyMap.get(
                        projectId
                );


        if (
                history == null
                        || history.isEmpty()
        ) {

            return List.of();
        }


        return new ArrayList<>(
                history
        );
    }


    // =========================================================
    // CLEAR
    // =========================================================

    public void clear(
            Long projectId
    ) {

        progressMap.remove(
                projectId
        );

        historyMap.remove(
                projectId
        );
    }


    // =========================================================
    // AGENT PROGRESS DTO
    // =========================================================

    public static class AgentProgress {

        private final Long projectId;
        private final String status;
        private final String message;
        private final int round;
        private final long timestamp;

        private final String checkpointId;
        private final String checkpointCommitHash;
        private final List<String> changedFiles;
        private final String rollbackStatus;


        // =====================================================
        // OLD CONSTRUCTOR
        // =====================================================

        public AgentProgress(
                Long projectId,
                String status,
                String message,
                int round,
                long timestamp
        ) {

            this(
                    projectId,
                    status,
                    message,
                    round,
                    timestamp,
                    null,
                    null,
                    List.of(),
                    null
            );
        }


        // =====================================================
        // FULL CONSTRUCTOR
        // =====================================================

        public AgentProgress(
                Long projectId,
                String status,
                String message,
                int round,
                long timestamp,
                String checkpointId,
                String checkpointCommitHash,
                List<String> changedFiles,
                String rollbackStatus
        ) {

            this.projectId =
                    projectId;

            this.status =
                    status;

            this.message =
                    message;

            this.round =
                    round;

            this.timestamp =
                    timestamp;

            this.checkpointId =
                    checkpointId;

            this.checkpointCommitHash =
                    checkpointCommitHash;

            this.changedFiles =
                    changedFiles == null
                            ? new ArrayList<>()
                            : new ArrayList<>(
                            changedFiles
                    );

            this.rollbackStatus =
                    rollbackStatus;
        }


        // =====================================================
        // GETTERS
        // =====================================================

        public Long getProjectId() {
            return projectId;
        }


        public String getStatus() {
            return status;
        }


        public String getMessage() {
            return message;
        }


        public int getRound() {
            return round;
        }


        public long getTimestamp() {
            return timestamp;
        }


        public String getCheckpointId() {
            return checkpointId;
        }


        public String getCheckpointCommitHash() {
            return checkpointCommitHash;
        }


        public List<String> getChangedFiles() {
            return changedFiles;
        }


        public String getRollbackStatus() {
            return rollbackStatus;
        }
    }
}