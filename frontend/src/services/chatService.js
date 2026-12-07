import api from "./api";

export const sendMessage = async (
    prompt,
    documentIds,
    conversationId,
    imageContext,
    projectId,
    originalPrompt,
    taskType,
    useMemory = true
) => {
    let url = "/api/v1/chat";

    if (conversationId) {
        url = `/api/v1/chat/conversations/${conversationId}/continue`;
    }

    const payload = {
        prompt,
        useMemory: useMemory !== false,
        documentIds: documentIds || [],
        imageContext:
            imageContext !== undefined &&
            imageContext !== null &&
            String(imageContext).trim() !== ""
                ? String(imageContext)
                : null,
        projectId: projectId || null,
        originalPrompt: originalPrompt || null,
        taskType: taskType || null
    };

    console.log("========== SEND MESSAGE DEBUG ==========");
    console.log("SEND MESSAGE URL =", url);
    console.log("IMAGE CONTEXT ARGUMENT =", imageContext);
    console.log(
        "IMAGE CONTEXT LENGTH =",
        imageContext ? String(imageContext).length : 0
    );
    console.log("SEND MESSAGE PAYLOAD =", payload);
    console.log("========================================");

    // Ek hi HTTP request bhejni hai.
    const response = await api.post(url, payload);

    console.log("SEND MESSAGE RESPONSE =", response.data);

    return response.data;
};

// ========================================
// AI TASK INTENT
// ========================================

export const classifyIntent = async (
    prompt
) => {

    const response =
        await api.post(
            "/api/v1/chat/intent",
            {
                prompt: prompt,
                useMemory: false,
                documentIds: [],
                imageContext: null,
                projectId: null,
                originalPrompt: prompt
            }
        );

    return response.data;
};

// ========================================
// CONVERSATION HISTORY
// ========================================

export const getConversations = async () => {

    const response =
        await api.get(
            "/api/v1/chat/conversations"
        );

    return response.data;
};


// ========================================
// IMAGE OCR ANALYSIS
// ========================================

export const analyzeImage = async (
    file,
    prompt = ""
) => {

    const formData =
        new FormData();

    formData.append(
        "file",
        file
    );

    formData.append(
        "prompt",
        prompt || ""
    );

    try {

        console.log(
            "UPLOADING IMAGE =",
            file.name
        );


        const response =
            await api.post(
                "/api/v1/image/analyze",
                formData
            );


        console.log(
            "IMAGE API RESPONSE =",
            response.data
        );


        return response.data;


    } catch (error) {

        console.log(
            "IMAGE API ERROR =",
            error
        );


        console.log(
            "IMAGE API STATUS =",
            error.response?.status
        );


        console.log(
            "IMAGE API DATA =",
            error.response?.data
        );


        throw error;
    }
};

export const getCodeAgentProgress = async (
    projectId
) => {

    const response =
        await api.get(
            `/api/v1/code-agent/progress/${projectId}`
        );


    return response.data;
};


// ========================================
// CODE AGENT PROGRESS HISTORY
// ========================================

export const getCodeAgentProgressHistory = async (
    projectId
) => {

    const response =
        await api.get(
            `/api/v1/code-agent/progress/${projectId}/history`
        );

    return response.data;
};


// ========================================
// CANCEL CODE AGENT
// ========================================

export const cancelCodeAgent = async (
    projectId
) => {

    try {

        console.log(
            "CANCEL CODE AGENT REQUEST =",
            projectId
        );

        const response =
            await api.post(
                `/api/v1/code-agent/cancel/${projectId}`
            );

        console.log(
            "CODE AGENT CANCEL RESPONSE =",
            response.data
        );

        return response.data;

    } catch (error) {

        console.log(
            "CODE AGENT CANCEL ERROR =",
            error
        );

        console.log(
            "CODE AGENT CANCEL STATUS =",
            error.response?.status
        );

        console.log(
            "CODE AGENT CANCEL DATA =",
            error.response?.data
        );

        throw error;
    }
};


// ========================================
// CODE AGENT AUTO FIX
// ========================================

export const autoFixCode = async (
    projectId,
    request,
    conversationId
) => {

    try {

        console.log(
            "CODE AGENT AUTO FIX REQUEST =",
            request
        );

        const response =
            await api.post(
                "/api/v1/code-agent/fix-all-errors",
              {
    projectId: projectId,
    conversationId: conversationId || null,
    request: request
}
            );

        console.log(
            "CODE AGENT AUTO FIX RESPONSE =",
            response.data
        );

        return response.data;

    } catch (error) {

        console.log(
            "CODE AGENT AUTO FIX ERROR =",
            error
        );

        console.log(
            "CODE AGENT STATUS =",
            error.response?.status
        );

        console.log(
            "CODE AGENT DATA =",
            error.response?.data
        );

        throw error;
    }

    
};

// ========================================
// CODE AGENT FILE DETECTION
// ========================================

export const detectRelevantFiles = async (
    projectId,
    request
) => {

    try {

        const response =
            await api.post(
                "/api/v1/code-agent/detect-files",
                {
                    projectId: projectId,
                    request: request
                }
            );

        console.log(
            "DETECT RELEVANT FILES RESPONSE =",
            response.data
        );

        return response.data;

    } catch (error) {

        console.log(
            "DETECT RELEVANT FILES ERROR =",
            error
        );

        console.log(
            "DETECT FILES STATUS =",
            error.response?.status
        );

        console.log(
            "DETECT FILES DATA =",
            error.response?.data
        );

        throw error;
    }
};


// ========================================
// CODE AGENT PREPARE EDIT
// ========================================

const COMPANION_BASE_URL = "http://127.0.0.1:38476";

export const fetchIntelliJContext = async () => {
    try {
        const controller = new AbortController();
        const timeoutId = setTimeout(() => controller.abort(), 2000);
        const response = await fetch(`${COMPANION_BASE_URL}/intellij/context`, {
            method: "GET",
            signal: controller.signal
        });
        clearTimeout(timeoutId);
        if (!response.ok) {
            return null;
        }
        const data = await response.json();
        return data && data.ok ? data : null;
    } catch {
        return null;
    }
};

export const syncIntelliJContext = async ({
    relativeFilePath,
    expectedBaseHash,
    expectedModificationStamp,
    appliedContentHash
}) => {
    const response = await fetch(`${COMPANION_BASE_URL}/intellij/sync`, {
        method: "POST",
        headers: {
            "Content-Type": "application/json"
        },
        body: JSON.stringify({
            relativeFilePath,
            expectedBaseHash,
            expectedModificationStamp,
            appliedContentHash
        })
    });
    const data = await response.json();
    if (!response.ok) {
        const error = new Error(data?.error || "IntelliJ synchronization rejected");
        error.status = response.status;
        error.data = data;
        throw error;
    }
    return data;
};

export const fetchStagedPreparedEdit = async (editId = null, sessionId = null) => {
    try {
        let url = `${COMPANION_BASE_URL}/prepared-edit`;
        const params = new URLSearchParams();
        if (editId) params.append("editId", editId);
        if (sessionId) params.append("sessionId", sessionId);
        if (params.toString()) {
            url += `?${params.toString()}`;
        }
        const response = await fetch(url, {
            method: "GET",
            headers: {
                "Accept": "application/json"
            }
        });
        if (!response.ok) {
            return null;
        }
        return await response.json();
    } catch {
        return null;
    }
};

export const clearStagedPreparedEdit = async (preparedEditId = null, sessionId = null) => {
    try {
        const payload = {};
        if (preparedEditId) payload.preparedEditId = preparedEditId;
        if (sessionId) payload.sessionId = sessionId;
        await fetch(`${COMPANION_BASE_URL}/prepared-edit/clear`, {
            method: "POST",
            headers: {
                "Content-Type": "application/json"
            },
            body: JSON.stringify(payload)
        });
    } catch {
        // ignore
    }
};

export const prepareCodeEdit = async (
    projectId,
    relativeFilePath,
    request,
    expectedCurrentHash = null
) => {

    try {

        console.log(
            "PREPARE CODE EDIT REQUEST =",
            relativeFilePath,
            request,
            expectedCurrentHash
        );

        const payload = {
            projectId: projectId,
            relativeFilePath: relativeFilePath,
            request: request
        };
        if (expectedCurrentHash) {
            payload.expectedCurrentHash = expectedCurrentHash;
        }

        const response =
            await api.post(
                "/api/v1/code-agent/prepare-edit",
                payload
            );

        console.log(
            "PREPARE CODE EDIT RESPONSE =",
            response.data
        );

        return response.data;

    } catch (error) {

        console.log(
            "PREPARE CODE EDIT ERROR =",
            error
        );

        console.log(
            "PREPARE EDIT STATUS =",
            error.response?.status
        );

        console.log(
            "PREPARE EDIT DATA =",
            error.response?.data
        );

        throw error;
    }
};

// ========================================
// CODE AGENT APPLY PREPARED EDIT
// ========================================

export const applyPreparedCodeEdit = async (
    projectId,
    plan,
    request,
    expectedCurrentHash = null
) => {

    try {

        console.log(
            "APPLY PREPARED CODE EDIT =",
            plan?.preparedEditId,
            expectedCurrentHash
        );

        const payload = {
            projectId: projectId,
            preparedEditId: plan.preparedEditId,
            request: request
        };

        const effectiveHash =
            expectedCurrentHash ||
            plan?.expectedCurrentHash ||
            plan?.contentHash;

        if (effectiveHash) {
            payload.expectedCurrentHash = effectiveHash;
        }

        const response =
            await api.post(
                "/api/v1/code-agent/apply-prepared-edit",
                payload
            );

        console.log(
            "APPLY PREPARED CODE EDIT RESPONSE =",
            response.data
        );

        return response.data;

    } catch (error) {

        console.log(
            "APPLY PREPARED CODE EDIT ERROR =",
            error
        );

        console.log(
            "APPLY PREPARED EDIT STATUS =",
            error.response?.status
        );

        console.log(
            "APPLY PREPARED EDIT DATA =",
            error.response?.data
        );

        throw error;
    }
};

// ========================================
// CODE AGENT DIRECT USER EDIT
// ========================================

export const directCodeEdit = async (
    projectId,
    request,
    conversationId
) => {

    try {

        console.log(
            "CODE AGENT DIRECT REQUEST =",
            request
        );

        const response =
            await api.post(
                "/api/v1/code-agent/auto-fix",
                {
                    projectId: projectId,
                    conversationId: conversationId || null,
                    request: request
                }
            );

        console.log(
            "CODE AGENT DIRECT RESPONSE =",
            response.data
        );

        return response.data;

    } catch (error) {

        console.log(
            "CODE AGENT DIRECT ERROR =",
            error
        );

        console.log(
            "CODE AGENT DIRECT STATUS =",
            error.response?.status
        );

        console.log(
            "CODE AGENT DIRECT DATA =",
            error.response?.data
        );

        throw error;
    }
};

export const getConversationMessages = async (conversationId) => {

    const response = await api.get(
        `/api/v1/chat/conversations/${conversationId}/messages`
    );

    return response.data;
};
export const renameConversation = async (conversationId, title) => {
    const response = await api.put(
        `/api/v1/chat/conversations/${conversationId}/rename`,
        { title }
    );

    return response.data;
};
export const deleteConversation = async (conversationId) => {
    const response = await api.delete(
        `/api/v1/chat/conversations/${conversationId}`
    );

    return response.data;
};

export const pinConversation = async (conversationId) => {
    const response = await api.put(
        `/api/v1/chat/conversations/${conversationId}/pin`
    );

    return response.data;
};

export const unpinConversation = async (conversationId) => {
    const response = await api.put(
        `/api/v1/chat/conversations/${conversationId}/unpin`
    );

    return response.data;
};

// ========================================
// AUTONOMOUS TASK: CHAT REPLY
// ========================================

export const getAgentTaskState = async () => {
    const response = await api.get(
        "/api/v1/agent-tasks/state",
        { params: { historyLimit: 10 } }
    );

    return response.data;
};

export const startAgentTask = async (
    goal,
    projectId = null,
    conversationId = null,
    linkConversation = false
) => {
    const payload = projectId ? { goal, projectId } : { goal };
    if (conversationId != null) {
        payload.conversationId = conversationId;
    }
    if (linkConversation) {
        payload.linkConversation = true;
    }
    const response = await api.post(
        "/api/v1/agent-tasks",
        payload
    );

    return response.data;
};

export const getAgentTaskById = async (taskId) => {
    const response = await api.get(
        `/api/v1/agent-tasks/${encodeURIComponent(taskId)}`
    );

    return response.data;
};

export const submitAgentTaskUserResponse = async (
    taskId,
    responseText
) => {
    const response = await api.post(
        `/api/v1/agent-tasks/${encodeURIComponent(taskId)}/user-response`,
        { response: responseText }
    );

    return response.data;
};

export const getTaskApprovals = async (taskId) => {
    const response = await api.get(
        `/api/v1/agent-tasks/${encodeURIComponent(taskId)}/approvals`
    );

    return response.data;
};

export const approveTaskAction = async (taskId, approvalId, expectedPayloadHash = null, note = "") => {
    const response = await api.post(
        `/api/v1/agent-tasks/${encodeURIComponent(taskId)}/approvals/${encodeURIComponent(approvalId)}/approve`,
        {
            expectedPayloadHash: expectedPayloadHash || undefined,
            note: note || undefined
        }
    );

    return response.data;
};

export const rejectTaskAction = async (taskId, approvalId, note = "") => {
    const response = await api.post(
        `/api/v1/agent-tasks/${encodeURIComponent(taskId)}/approvals/${encodeURIComponent(approvalId)}/reject`,
        {
            note: note || undefined
        }
    );

    return response.data;
};

// ========================================
// DESKTOP APPLICATION LAUNCH
// ========================================

export const launchDesktopApplication = async (
    command
) => {

    try {

        console.log(
            "DESKTOP APP LAUNCH REQUEST =",
            command
        );

        const response =
            await api.post(
                "/api/v1/code-agent/desktop/launch",
                {
                    command: command
                }
            );

        console.log(
            "DESKTOP APP LAUNCH RESPONSE =",
            response.data
        );

        return response.data;

    } catch (error) {

        console.log(
            "DESKTOP APP LAUNCH ERROR =",
            error
        );

        throw error;
    }
};