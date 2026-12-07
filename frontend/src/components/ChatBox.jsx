import { useEffect, useLayoutEffect, useRef, useState } from "react";
import api from "../services/api";
import { getProjects } from "../services/projectService";
import { parseNaturalWorkspaceCommand } from "../utils/workspaceCommandUtils";
import LiveScreenOverlay from "./LiveScreenOverlay";
import useLiveScreenContext from "./useLiveScreenContext";
import {
    uploadDocument
} from "../services/documentService";
import {
    sendMessage,
    analyzeImage,
    getCodeAgentProgress,
    getCodeAgentProgressHistory,
    autoFixCode,
    detectRelevantFiles,
    prepareCodeEdit,
    applyPreparedCodeEdit,
    fetchIntelliJContext,
    syncIntelliJContext,
    fetchStagedPreparedEdit,
    clearStagedPreparedEdit,
    getConversationMessages,
    classifyIntent,
    cancelCodeAgent,
    launchDesktopApplication,
    getAgentTaskState,
    startAgentTask,
    getAgentTaskById,
    submitAgentTaskUserResponse
} from "../services/chatService";

import {
    isFreelanceTaskIntent,
    isAutonomousTaskIntent,
    runAutonomousTaskSubmission
} from "../utils/freelanceIntent";

import ChatMessage from "./ChatMessage";
import AgentTasksPanel from "./AgentTasksPanel";

function ChatBox({
    selectedDocuments,
    setSelectedDocuments
}) {


    // =========================================
    // PROJECT STATE
    // =========================================

    const [projects, setProjects] = useState([]);
    const [selectedProjectId, setSelectedProjectId] = useState("");
    const [isLoadingProjects, setIsLoadingProjects] = useState(false);

    const [liveScreenVisible, setLiveScreenVisible] = useState(false);

const [liveAnnotations, setLiveAnnotations] = useState([]);

const [liveAnnotationSession, setLiveAnnotationSession] = useState({
    active: false,
    target: "",
    contextText: "",
    annotations: []
});

    const selectedProject =
        projects.find(
            project => String(project.id) === String(selectedProjectId)
        ) || null;

    useEffect(() => {
        console.log("SELECTED PROJECT =", selectedProject);
    }, [selectedProject]);

    // =========================================
    // CHAT STATE
    // =========================================

    const [message, setMessage] = useState("");
    const [messages, setMessages] = useState([]);
    const [isSending, setIsSending] = useState(false);
    const [isAgentTasksPanelOpen, setIsAgentTasksPanelOpen] = useState(false);
    const [thinkingDots, setThinkingDots] = useState("");
    const [currentConversationId, setCurrentConversationId] = useState(null);
    const [useMemory, setUseMemory] = useState(true);

    const messageRefs = useRef({});
    const [hoveredMessageIndex, setHoveredMessageIndex] = useState(null);

    const chatMessagesRef = useRef(null);
    const messageInputRef = useRef(null);

    const conversationLoadRequestRef = useRef(0);
    const skipNextAutoScrollRef = useRef(false);
    const previousMessageCountRef = useRef(0);
    const voiceSpeakingRef = useRef(false);
    const sendingRef = useRef(false);
    const isMountedRef = useRef(true);

    useEffect(() => {
        isMountedRef.current = true;
        return () => {
            isMountedRef.current = false;
        };
    }, []);

    // =========================================
    // CODE AGENT STATE
    // =========================================

    const [codeAgentProgress, setCodeAgentProgress] = useState(null);
    const [isCodeAgentRunning, setIsCodeAgentRunning] = useState(false);
    const [codeAgentHistory, setCodeAgentHistory] = useState([]);
    const [isCodeAgentPanelOpen, setIsCodeAgentPanelOpen] = useState(true);

    // =========================================
// PREPARED CODE EDIT / DIFF REVIEW
// =========================================

const [preparedCodeEdit, setPreparedCodeEdit] = useState(null);
const [preparedCodeEditRequest, setPreparedCodeEditRequest] = useState("");
const [isPreparingCodeEdit, setIsPreparingCodeEdit] = useState(false);
const [isApplyingPreparedCodeEdit, setIsApplyingPreparedCodeEdit] = useState(false);

    // 2 MINUTE IDLE TIME
    const CODE_AGENT_IDLE_TIME = 2 * 60 * 1000;

    const codeAgentIdleTimerRef = useRef(null);

    const codeAgentProjectIdRef = useRef(null);

    // Actual current running state ke liye ref
    const codeAgentRunningRef = useRef(false);

    // Har Code Agent run ka unique ID
    // Isse old async request new chat me result nahi daal payegi
    const codeAgentRunIdRef = useRef(0);

    // =========================================
    // CODE AGENT TIMER HELPERS
    // =========================================

    const clearCodeAgentIdleTimer = () => {
        if (codeAgentIdleTimerRef.current) {
            clearTimeout(codeAgentIdleTimerRef.current);
            codeAgentIdleTimerRef.current = null;
        }
    };

    const startCodeAgentIdleTimer = () => {
        clearCodeAgentIdleTimer();

        codeAgentIdleTimerRef.current = setTimeout(() => {

            console.log(
                "CODE AGENT AUTO STOPPED AFTER 2 MINUTES OF INACTIVITY"
            );

            codeAgentRunIdRef.current += 1;

            codeAgentRunningRef.current = false;

            setIsCodeAgentRunning(false);
            setCodeAgentProgress(null);
            setCodeAgentHistory([]);
            setIsCodeAgentPanelOpen(false);

            codeAgentIdleTimerRef.current = null;

        }, CODE_AGENT_IDLE_TIME);
    };

    const touchCodeAgentActivity = () => {
        if (!codeAgentRunningRef.current) {
            return;
        }

        console.log("CODE AGENT ACTIVITY DETECTED");

        startCodeAgentIdleTimer();
    };

   const stopCodeAgent = () => {

    clearCodeAgentIdleTimer();

    // Current async Code Agent run invalidate
    codeAgentRunIdRef.current += 1;

    codeAgentRunningRef.current = false;

    // Jis project par Agent actually chal raha tha
    const projectId =
        codeAgentProjectIdRef.current;

    codeAgentProjectIdRef.current = null;

    setIsCodeAgentRunning(false);
    setCodeAgentProgress(null);
    setCodeAgentHistory([]);
    setIsCodeAgentPanelOpen(false);

    // Backend ko cancellation signal
    if (projectId) {

        cancelCodeAgent(projectId)
            .then(result => {
                console.log(
                    "CODE AGENT BACKEND CANCELLED =",
                    result
                );
            })
            .catch(error => {
                console.log(
                    "CODE AGENT BACKEND CANCEL ERROR =",
                    error
                );
            });
    }
};

    // =========================================
    // NEW CHAT / INPUT RESET
    // =========================================

   const resetChatInput = () => {
    setMessage("");

    if (messageInputRef.current) {
        messageInputRef.current.style.height = "46px";
    }
};

    const handleNewChatEvent = () => {

        console.log("NEW CHAT -> RESETTING CODE AGENT");


        stopCodeAgent();

        setMessages([]);
        resetChatInput();

        setSelectedDocuments([]);

        setCurrentConversationId(null);
        setSelectedProjectId("");
        setHoveredMessageIndex(null);

        skipNextAutoScrollRef.current = true;
        previousMessageCountRef.current = 0;

        setTimeout(() => {
            messageInputRef.current?.focus();
        }, 0);
    };

    // =========================================
    // LOAD CONVERSATION
    // =========================================

const handleLoadConversation = async (
    conversationId,
    projectId
) => {

    console.log(
        "SWITCHING CHAT -> RESETTING CODE AGENT"
    );

    stopCodeAgent();

    const requestId =
        ++conversationLoadRequestRef.current;

    try {

        console.log(
            "LOADING CONVERSATION ID =",
            conversationId
        );

        setCurrentConversationId(
            conversationId
        );

        if (
            conversationId === null ||
            conversationId === undefined
        ) {

            setSelectedProjectId("");

        } else {

            setSelectedProjectId(
                projectId != null
                    ? String(projectId)
                    : ""
            );
        }

        skipNextAutoScrollRef.current =
            true;

        const data =
            await getConversationMessages(
                conversationId
            );

        if (
            requestId !==
            conversationLoadRequestRef.current
        ) {
            return;
        }

        setMessages(
            Array.isArray(data)
                ? data
                : []
        );

        setHoveredMessageIndex(null);

        previousMessageCountRef.current =
            Array.isArray(data)
                ? data.length
                : 0;

    } catch (error) {

        console.error(
            "LOAD CONVERSATION ERROR =",
            error
        );
    }
};

    // =========================================
    // CLEANUP CODE AGENT TIMER
    // =========================================

   useEffect(() => {

    return () => {

        clearCodeAgentIdleTimer();

        voiceModeRef.current =
            false;

        clearVoiceRestartTimer();

        const recognition =
            voiceRecognitionRef.current;

        voiceRecognitionRef.current =
            null;

        if (recognition) {

            recognition.onend = null;
            recognition.onerror = null;

            try {
                recognition.stop();
            } catch (error) {
                console.log(
                    "VOICE CLEANUP ERROR =",
                    error
                );
            }
        }
    };

}, []);

    // =========================================
    // THINKING DOTS
    // =========================================

    useEffect(() => {

        if (!isSending) {
            setThinkingDots("");
            return;
        }

        const intervalId = setInterval(() => {

            setThinkingDots(prev => {

                if (prev === "") {
                    return ".";
                }

                if (prev === ".") {
                    return "..";
                }

                if (prev === "..") {
                    return "...";
                }

                return "";
            });

        }, 400);

        return () => {
            clearInterval(intervalId);
        };

    }, [isSending]);

    // =========================================
    // CHAT AUTO SCROLL
    // =========================================

    useEffect(() => {

        const chatContainer =
            chatMessagesRef.current;

        if (!chatContainer) {
            return;
        }

        const previousCount =
            previousMessageCountRef.current;

        const currentCount =
            messages.length;

        previousMessageCountRef.current =
            currentCount;

        if (skipNextAutoScrollRef.current) {
            skipNextAutoScrollRef.current = false;
            return;
        }

        if (currentCount <= previousCount) {
            return;
        }

        chatContainer.scrollTo({
            top: chatContainer.scrollHeight,
            behavior: "smooth"
        });

    }, [messages]);

    // =========================================
    // CHAT EVENTS
    // =========================================

    const newChatHandlerRef = useRef(null);
    const loadConversationHandlerRef = useRef(null);

    useLayoutEffect(() => {
        newChatHandlerRef.current = handleNewChatEvent;
        loadConversationHandlerRef.current = handleLoadConversation;
    });

    useEffect(() => {

        const onNewChat =
            () => {
                newChatHandlerRef.current?.();
            };

        const handleLoadConversationEvent =
            event => {

                const conversationId =
                    event.detail.conversationId;

                const selectedProjectId =
                    event.detail.selectedProjectId;

                console.log(
                    "LOADING CONVERSATION ID =",
                    conversationId
                );

                loadConversationHandlerRef.current?.(
                    conversationId,
                    selectedProjectId
                );
            };

        window.addEventListener(
            "aiforge-new-chat",
            onNewChat
        );

        window.addEventListener(
            "aiforge-load-conversation",
            handleLoadConversationEvent
        );

        return () => {

            window.removeEventListener(
                "aiforge-new-chat",
                onNewChat
            );

            window.removeEventListener(
                "aiforge-load-conversation",
                handleLoadConversationEvent
            );
        };

    }, []);

   // =========================================
// VOICE COMMAND MODE
// =========================================

const [isListening, setIsListening] = useState(false);

const voiceRecognitionRef = useRef(null);
const voiceModeRef = useRef(false);
const voiceRestartTimerRef = useRef(null);

    // =========================================
    // IMAGE STATE
    // =========================================

    const [selectedImage, setSelectedImage] = useState(null);

const [selectedDocumentFiles, setSelectedDocumentFiles] =
    useState([]);
    const [isAnalyzingImage, setIsAnalyzingImage] = useState(false);
    const [liveScreenImageSrc, setLiveScreenImageSrc] = useState("");

    // =========================================
    // SCREEN SHARING STATE
    // =========================================

    const [isScreenSharing, setIsScreenSharing] = useState(false);
    const [screenError, setScreenError] = useState("");

    const screenVideoRef = useRef(null);
    const screenStreamRef = useRef(null);

    const {
  createScreenSnapshot,
  createPreviewUrl,
  getCachedScreenContext,
  shouldRefreshScreenContext,
  saveScreenContext,
  resetScreenContext,
} = useLiveScreenContext({
  isScreenSharing,
  screenVideoRef,
  screenStreamRef,
});


    // =========================================
    // CODE AGENT PROGRESS POLLING
    // =========================================

    useEffect(() => {

        if (
            !isCodeAgentRunning ||
            !selectedProjectId
        ) {
            return;
        }

        let cancelled = false;

        const fetchProgress = async () => {

            try {

                const progress =
                    await getCodeAgentProgress(
                        Number(selectedProjectId)
                    );

                console.log(
                    "CODE AGENT PROGRESS =",
                    progress
                );

                if (cancelled) {
                    return;
                }

                setCodeAgentProgress(progress);

                if (
                    progress.status === "COMPLETED" ||
                    progress.status === "FAILED"
                ) {

                    clearCodeAgentIdleTimer();

                    codeAgentRunningRef.current =
                        false;

                    setIsCodeAgentRunning(false);
                }

            } catch (error) {

                if (!cancelled) {
                    console.log(
                        "CODE AGENT PROGRESS ERROR =",
                        error
                    );
                }
            }
        };

        // Immediately fetch once
        fetchProgress();

        const intervalId =
            setInterval(
                fetchProgress,
                1000
            );

        return () => {

            cancelled = true;
            clearInterval(intervalId);
        };

    }, [
        isCodeAgentRunning,
        selectedProjectId
    ]);

    // =========================================
    // ATTACH SCREEN STREAM
    // =========================================

    useEffect(() => {

        if (
            isScreenSharing &&
            screenVideoRef.current &&
            screenStreamRef.current
        ) {

            console.log(
                "ATTACHING SCREEN STREAM TO VIDEO"
            );

            const video =
                screenVideoRef.current;

            video.srcObject =
                screenStreamRef.current;

            const playVideo = async () => {

                try {

                    await video.play();

                    console.log(
                        "SCREEN PREVIEW PLAYING"
                    );

                } catch (error) {

                    console.log(
                        "SCREEN PREVIEW PLAY ERROR =",
                        error
                    );
                }
            };

            playVideo();
        }

    }, [isScreenSharing]);

    // =========================================
    // LOAD PROJECTS
    // =========================================

    useEffect(() => {

        const loadProjects = async () => {

            setIsLoadingProjects(true);

            try {

                const data =
                    await getProjects();

                console.log(
                    "USER PROJECTS =",
                    data
                );

                setProjects(
                    Array.isArray(data)
                        ? data
                        : []
                );

            } catch (error) {

                console.log(
                    "PROJECT LOAD ERROR =",
                    error
                );

            } finally {

                setIsLoadingProjects(false);
            }
        };

        loadProjects();

    }, []);

    // =========================================
    // LOAD CODE AGENT HISTORY
    // =========================================

    useEffect(() => {

        if (
            !selectedProjectId ||
            !isCodeAgentRunning
        ) {
            return;
        }

        let cancelled = false;

        const loadHistory = async () => {

            try {

                const history =
                    await getCodeAgentProgressHistory(
                        Number(selectedProjectId)
                    );

                if (cancelled) {
                    return;
                }

                setCodeAgentHistory(
                    Array.isArray(history)
                        ? history
                        : []
                );

            } catch (error) {

                if (!cancelled) {

                    console.log(
                        "CODE AGENT HISTORY ERROR =",
                        error
                    );
                }
            }
        };

        loadHistory();

        const intervalId =
            setInterval(
                loadHistory,
                1000
            );

        return () => {

            cancelled = true;
            clearInterval(intervalId);
        };

    }, [
        selectedProjectId,
        isCodeAgentRunning
    ]);

    // =========================================
// VOICE INPUT / CONTINUOUS VOICE COMMAND MODE
// =========================================

const updateVoiceMessage = text => {

    setMessage(text);

    if (messageInputRef.current) {

        messageInputRef.current.style.height = "auto";

        messageInputRef.current.style.height =
            Math.min(
                messageInputRef.current.scrollHeight,
                150
            ) + "px";
    }
};


const clearVoiceRestartTimer = () => {

    if (voiceRestartTimerRef.current) {

        clearTimeout(
            voiceRestartTimerRef.current
        );

        voiceRestartTimerRef.current = null;
    }
};

const stopVoiceInput = () => {

    console.log(
        "VOICE COMMAND MODE STOPPED"
    );

    voiceModeRef.current = false;

    clearVoiceRestartTimer();

    // AI ki speaking bhi stop karo
    if (window.speechSynthesis) {

        window.speechSynthesis.cancel();
    }

    voiceSpeakingRef.current = false;

    const recognition =
        voiceRecognitionRef.current;

    voiceRecognitionRef.current = null;

    if (recognition) {

        recognition.onend = null;
        recognition.onerror = null;
        recognition.onresult = null;

        try {

            recognition.stop();

        } catch (error) {

            console.log(
                "VOICE STOP ERROR =",
                error
            );
        }
    }

    setIsListening(false);
};


const handleVoiceCommand = async text => {

    const command =
        (text || "")
            .trim();

    if (!command) {
        return;
    }

    const normalized =
        command
            .toLowerCase()
            .trim();

    console.log(
        "🎤 VOICE COMMAND =",
        command
    );

    // =====================================
    // STOP VOICE
    // =====================================

    const stopCommands = [
        "stop voice",
        "stop listening",
        "voice stop",
        "stop mic",
        "mic stop",
        "voice band",
        "voice bandh",
        "listening band",
        "listening bandh",
        "bas karo",
        "band karo"
    ];

    if (
        stopCommands.some(
            phrase =>
                normalized === phrase ||
                normalized.includes(phrase)
        )
    ) {

        speakText(
            "Voice mode band kar raha hoon."
        );

        setTimeout(() => {
            stopVoiceInput();
        }, 600);

        return;
    }

    // =====================================
    // OPEN COMMAND
    // =====================================

    const openCommand =
        normalized.includes("open") ||
        normalized.includes("launch") ||
        normalized.includes("go to") ||
        normalized.includes("khol") ||
        normalized.includes("kholo") ||
        normalized.includes("kholna");

    // =====================================
    // DESKTOP APPLICATIONS
    // =====================================

    const desktopApps = [
        {
            names: [
                "whatsapp",
                "whats app"
            ],
            command: "WhatsApp",
            spoken:
                "WhatsApp khol raha hoon."
        },
        {
            names: [
                "google chrome",
                "chrome"
            ],
            command: "Google Chrome",
            spoken:
                "Chrome khol raha hoon."
        },
        {
            names: [
                "vs code",
                "vscode",
                "visual studio code"
            ],
            command: "Visual Studio Code",
            spoken:
                "VS Code khol raha hoon."
        },
        {
            names: [
                "notepad"
            ],
            command: "Notepad",
            spoken:
                "Notepad khol raha hoon."
        },
        {
            names: [
                "calculator",
                "calc"
            ],
            command: "Calculator",
            spoken:
                "Calculator khol raha hoon."
        }
    ];

    if (openCommand) {

        for (
            const app of desktopApps
        ) {

            const matched =
                app.names.some(
                    name =>
                        normalized.includes(name)
                );

            if (!matched) {
                continue;
            }

            console.log(
                "VOICE -> DESKTOP APP =",
                app.command
            );

            speakText(
                app.spoken
            );

            try {

                const result =
                    await launchDesktopApplication(
                        app.command
                    );

                console.log(
                    "DESKTOP APP RESULT =",
                    result
                );

                if (!result?.success) {

                    speakText(
                        result?.message ||
                        `${app.command} open nahi ho saka.`
                    );
                }

            } catch (error) {

                console.log(
                    "DESKTOP APP ERROR =",
                    error
                );

                speakText(
                    "Desktop application open nahi ho payi."
                );
            }

            return;
        }
    }

    // =====================================
    // WEBSITE COMMANDS
    // =====================================

    if (openCommand) {

        const websites = [
            {
                names: [
                    "youtube",
                    "you tube"
                ],
                url:
                    "https://www.youtube.com/",
                spoken:
                    "YouTube khol raha hoon."
            },
            {
                names: [
                    "instagram",
                    "insta"
                ],
                url:
                    "https://www.instagram.com/",
                spoken:
                    "Instagram khol raha hoon."
            },
            {
                names: [
                    "gmail",
                    "google mail"
                ],
                url:
                    "https://mail.google.com/",
                spoken:
                    "Gmail khol raha hoon."
            }
        ];

        for (
            const website
            of websites
        ) {

            const matched =
                website.names.some(
                    name =>
                        normalized.includes(name)
                );

            if (!matched) {
                continue;
            }

            speakText(
                website.spoken
            );

            const opened =
                window.open(
                    website.url,
                    "_blank"
                );

            if (!opened) {

                speakText(
                    "Browser ne new tab block kar diya."
                );
            }

            return;
        }
    }

    // =====================================
    // MESSAGE BOX COMMAND
    // =====================================

    const messagePatterns = [
        "message box me",
        "message box mein",
        "message me likho",
        "box me likho",
        "box mein likho",
        "type karo",
        "type kar"
    ];

    const messagePattern =
        messagePatterns.find(
            pattern =>
                normalized.includes(pattern)
        );

    if (messagePattern) {

        const patternIndex =
            normalized.indexOf(
                messagePattern
            );

        const spokenContent =
            command
                .substring(
                    patternIndex +
                    messagePattern.length
                )
                .trim();

        if (spokenContent) {

            updateVoiceMessage(
                spokenContent
            );

            speakText(
                "Message box mein text daal diya."
            );

            return;
        }
    }

    // =====================================
    // NORMAL VOICE TEXT
    // =====================================

    updateVoiceMessage(
        command
    );

    speakText(
        "Maine aapki baat sun li hai."
    );
};

const startVoiceRecognition = () => {

    const SpeechRecognition =
        window.SpeechRecognition ||
        window.webkitSpeechRecognition;

    console.log(
        "SPEECH RECOGNITION =",
        SpeechRecognition
    );

    if (!SpeechRecognition) {

        alert(
            "Speech recognition is not supported in this browser."
        );

        voiceModeRef.current = false;
        setIsListening(false);

        return;
    }

    if (voiceRecognitionRef.current) {

        console.log(
            "VOICE RECOGNITION ALREADY ACTIVE"
        );

        return;
    }

    const recognition =
        new SpeechRecognition();

    recognition.lang = "en-IN";
    recognition.continuous = true;
    recognition.interimResults = true;
    recognition.maxAlternatives = 1;

    voiceRecognitionRef.current =
        recognition;

    recognition.onstart = () => {

        console.log(
            "🎤 VOICE LISTENING STARTED"
        );

        setIsListening(true);
    };

    recognition.onaudiostart = () => {

        console.log(
            "🎙 AUDIO INPUT STARTED"
        );
    };

    recognition.onspeechstart = () => {

        console.log(
            "🗣 SPEECH DETECTED"
        );
    };

    recognition.onresult = event => {

        console.log(
            "🎧 SPEECH RESULT EVENT",
            event
        );

        let finalText = "";
        let interimText = "";


        for (
            let i = event.resultIndex;
            i < event.results.length;
            i++
        ) {

            const text =
                event.results[i][0]
                    .transcript
                    .trim();

            if (
                event.results[i].isFinal
            ) {

                finalText +=
                    text + " ";

            } else {

                interimText +=
                    text + " ";
            }
        }

        if (interimText.trim()) {

            console.log(
                "INTERIM VOICE =",
                interimText.trim()
            );

            updateVoiceMessage(
                interimText.trim()
            );
        }

        if (finalText.trim()) {

            console.log(
                "FINAL VOICE =",
                finalText.trim()
            );


            handleVoiceCommand(
                finalText.trim()
            );
        }
    };

    recognition.onerror = event => {

        console.error(
            "🎤 VOICE ERROR =",
            event.error
        );

        if (
            event.error ===
                "not-allowed" ||
            event.error ===
                "service-not-allowed"
        ) {

            voiceModeRef.current =
                false;

            setIsListening(false);

            alert(
                "Microphone permission denied. Chrome address bar me microphone permission Allow karo."
            );

            return;
        }

        if (
            event.error ===
                "no-speech"
        ) {

            console.log(
                "NO SPEECH DETECTED - CONTINUING"
            );

            return;
        }

        if (
            event.error ===
                "audio-capture"
        ) {

            voiceModeRef.current =
                false;

            setIsListening(false);

            alert(
                "Microphone capture failed. Check whether another application is using the microphone."
            );
        }
    };

   recognition.onend = () => {

    console.log(
        "🎤 VOICE RECOGNITION ENDED"
    );

    voiceRecognitionRef.current =
        null;

    setIsListening(false);

    // AI currently bol raha hai.
    // Speech finish hone ke baad speakText()
    // listener restart karega.
    if (
        voiceSpeakingRef.current
    ) {

        console.log(
            "VOICE RESTART PAUSED BECAUSE AI IS SPEAKING"
        );

        return;
    }

    if (
        !voiceModeRef.current
    ) {

        return;
    }

    clearVoiceRestartTimer();

    voiceRestartTimerRef.current =
        setTimeout(() => {

            if (
                voiceModeRef.current &&
                !voiceSpeakingRef.current &&
                !voiceRecognitionRef.current
            ) {

                console.log(
                    "🔄 RESTARTING CONTINUOUS VOICE LISTENER"
                );

                startVoiceRecognition();
            }

        }, 500);
};

    try {

        recognition.start();

    } catch (error) {

        console.error(
            "VOICE START FAILED =",
            error
        );

        voiceRecognitionRef.current =
            null;

        setIsListening(false);
    }
};

const speakText = text => {

    if (
        !text ||
        !window.speechSynthesis
    ) {
        return;
    }

    console.log(
        "🔊 AI SPEAKING =",
        text
    );

    voiceSpeakingRef.current = true;

    const currentRecognition =
        voiceRecognitionRef.current;

    if (currentRecognition) {

        try {
            currentRecognition.onend = null;
            currentRecognition.stop();
        } catch (error) {

            console.log(
                "VOICE PAUSE BEFORE SPEAK ERROR =",
                error
            );
        }

        voiceRecognitionRef.current =
            null;

        setIsListening(false);
    }

    window.speechSynthesis.cancel();

    const utterance =
        new SpeechSynthesisUtterance(
            text
        );

    utterance.lang = "en-IN";
    utterance.rate = 1;
    utterance.pitch = 1;
    utterance.volume = 1;

    utterance.onend = () => {

        console.log(
            "🔊 AI SPEECH FINISHED"
        );

        voiceSpeakingRef.current =
            false;

        if (
            voiceModeRef.current &&
            !voiceRecognitionRef.current
        ) {

            setTimeout(() => {

                if (
                    voiceModeRef.current &&
                    !voiceRecognitionRef.current
                ) {

                    startVoiceRecognition();
                }

            }, 400);
        }
    };

    utterance.onerror = error => {

        console.log(
            "AI SPEECH ERROR =",
            error
        );

        voiceSpeakingRef.current =
            false;

        if (
            voiceModeRef.current &&
            !voiceRecognitionRef.current
        ) {

            setTimeout(() => {

                if (
                    voiceModeRef.current
                ) {

                    startVoiceRecognition();
                }

            }, 400);
        }
    };

    window.speechSynthesis.speak(
        utterance
    );
};


const handleVoiceInput = () => {

    if (voiceModeRef.current) {

        stopVoiceInput();

        return;
    }

    console.log(
        "🎤 CONTINUOUS VOICE MODE ON"
    );

    voiceModeRef.current =
        true;

    speakText(
        "Voice mode on hai. Main sun raha hoon."
    );
};

    // =========================================
    // START SCREEN SHARE
    // =========================================

    const handleStartScreenShare = async () => {

        console.log(
            "START SCREEN SHARE CLICKED"
        );

        setScreenError("");

        if (
            !navigator.mediaDevices ||
            !navigator.mediaDevices.getDisplayMedia
        ) {

            setScreenError(
                "Screen sharing is not supported in this browser."
            );

            return;
        }

        try {

            const stream =
                await navigator.mediaDevices
                    .getDisplayMedia({
                        video: true,
                        audio: false
                    });

            console.log(
                "SCREEN STREAM STARTED =",
                stream
            );

            screenStreamRef.current =
                stream;

            setIsScreenSharing(true);

            const videoTrack =
                stream.getVideoTracks()[0];

            if (videoTrack) {

                videoTrack.onended = () => {

                    console.log(
                        "SCREEN SHARING ENDED BY USER"
                    );

                    handleStopScreenShare();
                };
            }

        } catch (error) {

            console.log(
                "SCREEN SHARE ERROR =",
                error
            );

            if (
                error.name ===
                "NotAllowedError"
            ) {

                setScreenError(
                    "Screen sharing permission was cancelled or denied."
                );

            } else {

                setScreenError(
                    "Unable to start screen sharing."
                );
            }

            setIsScreenSharing(false);
        }
    };

    // =========================================
    // STOP SCREEN SHARE
    // =========================================

    const handleStopScreenShare = () => {

        console.log(
            "STOP SCREEN SHARE"
        );

        if (screenStreamRef.current) {

            screenStreamRef.current
                .getTracks()
                .forEach(track => {
                    track.stop();
                });

            screenStreamRef.current = null;
        }

        if (screenVideoRef.current) {
            screenVideoRef.current.srcObject =
                null;
        }

        setIsScreenSharing(false);
        setScreenError("");
        setSelectedImage(null);
        resetScreenContext();
setLiveScreenImageSrc("");
    };


    // =========================================
// PARSE AI VISION ANNOTATIONS
// =========================================

const extractVisionAnnotations = analysisText => {

    if (
        !analysisText ||
        typeof analysisText !== "string"
    ) {
        return [];
    }

    const startMarker =
        "VISION ANNOTATIONS:";

    const endMarker =
        "VISIBLE TEXT:";

    const startIndex =
        analysisText.indexOf(
            startMarker
        );

    if (startIndex === -1) {
        console.log(
            "VISION ANNOTATIONS SECTION NOT FOUND"
        );
        return [];
    }

    const jsonStart =
        startIndex +
        startMarker.length;

    let jsonText =
        analysisText
            .substring(jsonStart)
            .trim();

    const endIndex =
        jsonText.indexOf(
            endMarker
        );

    if (endIndex !== -1) {
        jsonText =
            jsonText
                .substring(0, endIndex)
                .trim();
    }

    jsonText =
        jsonText
            .replace(/^```json\s*/i, "")
            .replace(/^```\s*/i, "")
            .replace(/\s*```$/i, "")
            .trim();

    try {

        const parsed =
            JSON.parse(jsonText);

        if (
            parsed &&
            Array.isArray(
                parsed.annotations
            )
        ) {

            console.log(
                "✅ AI VISION ANNOTATIONS =",
                parsed.annotations
            );

            return parsed.annotations;
        }

    } catch (error) {

        console.log(
            "❌ VISION ANNOTATION JSON PARSE ERROR =",
            error
        );

        console.log(
            "RAW VISION ANNOTATION JSON =",
            jsonText
        );
    }

    return [];
};


// =========================================
// SEND ANNOTATIONS TO DESKTOP OVERLAY
// =========================================

const updateDesktopOverlay = async (
    annotations,
    visible = true
) => {

    try {

        const response =
            await fetch(
                "http://127.0.0.1:38475/overlay/update",
                {
                    method: "POST",

                    headers: {
                        "Content-Type":
                            "application/json"
                    },

                    body: JSON.stringify({
                        visible,
                        annotations:
                            Array.isArray(
                                annotations
                            )
                                ? annotations
                                : []
                    })
                }
            );

        if (!response.ok) {

            console.log(
                "DESKTOP OVERLAY UPDATE FAILED =",
                response.status
            );

            return;
        }

        const result =
            await response.json();

        console.log(
            "DESKTOP OVERLAY UPDATED =",
            result
        );

    } catch (error) {

        console.log(
            "DESKTOP OVERLAY BRIDGE ERROR =",
            error
        );
    }
};



const clearLiveDesktopOverlay = async () => {

    setLiveAnnotations([]);
    setLiveScreenVisible(false);

   setLiveAnnotationSession({
    active: false,
    target: "",
    contextText: "",
    annotations: []
});

    await updateDesktopOverlay(
        [],
        false
    );

    console.log(
        "🧹 LIVE DESKTOP OVERLAY CLEARED"
    );
};

const activateLiveAnnotationSession = async (
    target,
    contextText,
    annotations
) => {

    const safeTarget =
        (target || "").trim();

    const safeContext =
        (contextText || "").trim();

    const safeAnnotations =
        Array.isArray(annotations)
            ? annotations
            : [];

    if (
        safeAnnotations.length === 0
    ) {
        return;
    }

    setLiveAnnotationSession({
        active: true,
        target: safeTarget,
        contextText: safeContext,
        annotations: safeAnnotations
    });

    setLiveAnnotations(
        safeAnnotations
    );

    setLiveScreenVisible(
        true
    );

    await updateDesktopOverlay(
        safeAnnotations,
        true
    );

    console.log(
        "📌 LIVE ANNOTATION SESSION ACTIVE"
    );

    console.log(
        "🎯 LIVE TARGET =",
        safeTarget
    );
};

    // =========================================
    // CAPTURE CURRENT SCREEN
    // =========================================

    const captureScreenFrame = async (
    prompt = ""
) => {

        try {

            console.log(
                "📸 captureScreenFrame() STARTED"
            );

           const captureStartTime = performance.now();

const snapshot = await createScreenSnapshot();

if (!snapshot) {
    console.error(
        "❌ Screen snapshot capture failed"
    );
    return "";
}

const { file, blob } = snapshot;

console.log(
    "📸 SCREEN SNAPSHOT CAPTURED",
    blob.size,
    "bytes"
);

setLiveScreenImageSrc(
    createPreviewUrl(blob)
);

console.log(
    "📸 SCREEN SNAPSHOT CAPTURED",
    blob.size,
    "bytes"
);

            console.log(
                "🚀 Sending screen image to image analysis API..."
            );

            setIsAnalyzingImage(true);

           const visionStartTime =
    performance.now();

const result =
    await analyzeImage(
        file,
        prompt
    );

console.log(
    "⏱️ IMAGE API TOTAL TIME =",
    Math.round(
        performance.now() -
        visionStartTime
    ),
    "ms"
);

            console.log(
                "🤖 SCREEN ANALYSIS RESPONSE =",
                result
            );

            if (!result) {

                console.warn(
                    "⚠️ Image analysis returned empty result"
                );

                return "";
            }

            const analysisText =
                typeof result === "string"
                    ? result
                    : result.analysis ||
                      result.description ||
                      result.message ||
                      JSON.stringify(result);

            saveScreenContext(analysisText);

console.log("🧠 SCREEN CACHE SAVE VERIFY", {
    analysisLength: analysisText.length,
    cachedLength: getCachedScreenContext().length,
    saved: Boolean(getCachedScreenContext())
});

const detectedAnnotations =
    extractVisionAnnotations(
        analysisText
    );




// =========================================
// RESOLVE USER REQUESTED ANNOTATION TYPE
// =========================================

const annotationRequest =
    (prompt || "")
        .toLowerCase()
        .trim();

let requestedAnnotationType =
    "box";

if (
    /\bcircle\b|circle karo|circle kar|gola|gol karo/i
        .test(annotationRequest)
) {

    requestedAnnotationType =
        "circle";

} else if (
    /\barrow\b|arrow karo|arrow se|point karo|point kar/i
        .test(annotationRequest)
) {

    requestedAnnotationType =
        "arrow";

} else if (
    /\bnote\b|note karo|note dikhao/i
        .test(annotationRequest)
) {

    requestedAnnotationType =
        "note";

} else if (
    /\bbox\b|box karo|rectangle|square/i
        .test(annotationRequest)
) {

    requestedAnnotationType =
        "box";
}


// =========================================
// ENFORCE USER REQUESTED TYPE
// =========================================

const normalizedAnnotations =
    detectedAnnotations.map(
        annotation => ({
            ...annotation,
            type:
                requestedAnnotationType
        })
    );

    const annotationTarget =
    normalizedAnnotations?.find(
        annotation =>
            annotation?.text &&
            annotation.text.trim()
    )?.text ||
    prompt;

console.log(
    "🎯 DETECTED LIVE ANNOTATIONS =",
    detectedAnnotations
);

console.log(
    "🎯 REQUESTED ANNOTATION TYPE =",
    requestedAnnotationType
);

console.log(
    "🎯 NORMALIZED ANNOTATIONS =",
    normalizedAnnotations
);

const wantsVisualHighlight =
    /highlight|circle|box|mark|point|show me|show this|dikhao|dikha do|dikha|circle karo|box karo|mark karo|point karo|highlight karo|yahan dikhao|isko dikhao|is part ko dikhao|is jagah ko dikhao|locate|find this/i
        .test(prompt);

if (
    wantsVisualHighlight &&
    normalizedAnnotations.length > 0
) {

    await activateLiveAnnotationSession(
    annotationTarget,
    analysisText,
    normalizedAnnotations
);

} else if (
    !liveAnnotationSession.active
) {

    setLiveAnnotations(
        []
    );

    setLiveScreenVisible(
        false
    );

    await updateDesktopOverlay(
        [],
        false
    );

    console.log(
        "🧹 NO ACTIVE ANNOTATION SESSION"
    );

} else {

    console.log(
        "📌 EXISTING ANNOTATION SESSION KEPT"
    );
}

            console.log(
                "✅ FINAL SCREEN CONTEXT =",
                analysisText
            );

            setSelectedImage(file);

            console.log(
    "⏱️ TOTAL SCREEN ANALYSIS TIME =",
    Math.round(
        performance.now() -
        captureStartTime
    ),
    "ms"
);

            return analysisText;

        } catch (error) {

            console.error(
                "❌ SCREEN CAPTURE / ANALYSIS ERROR =",
                error
            );

            console.error(
                "❌ ERROR RESPONSE =",
                error?.response?.data
            );

            return "";

        } finally {

            setIsAnalyzingImage(false);
        }
    };

    // =========================================
// DOCUMENT SELECT / UPLOAD
// =========================================

const handleDocumentSelect = async event => {

    const files =
        Array.from(
            event.target.files || []
        );

    if (files.length === 0) {
        return;
    }

    try {

        const uploadedFiles = [];

        for (const file of files) {

            console.log(
                "DOCUMENT SELECTED =",
                file.name
            );

            if (
                file.type === "application/pdf" ||
                file.name.toLowerCase().endsWith(".pdf")
            ) {

                const result =
                    await uploadDocument(file);

                console.log(
                    "DOCUMENT UPLOAD RESPONSE =",
                    result
                );

                if (result?.id) {

                    setSelectedDocuments(
                        previous => [

                            ...previous,

                            result.id

                        ]
                    );

                    uploadedFiles.push(
                        {
                            id: result.id,
                            name: file.name
                        }
                    );

                }

            } else if (
                file.type.startsWith("image/")
            ) {

                setSelectedImage(file);
                setIsAnalyzingImage(true);

                try {

                    await analyzeImage(file);

                } finally {

                    setIsAnalyzingImage(false);

                }

            } else {

                console.warn(
                    "UNSUPPORTED DOCUMENT TYPE =",
                    file.name
                );

            }

        }

        if (uploadedFiles.length > 0) {

            setSelectedDocumentFiles(
                previous => [
                    ...previous,
                    ...uploadedFiles
                ]
            );

        }

    } catch (error) {

        console.error(
            "DOCUMENT UPLOAD ERROR =",
            error
        );

    } finally {

        event.target.value = "";

    }

};

    // =========================================
// CODE EDIT DIFF HELPERS
// =========================================

const extractDetectedFiles = data => {

    if (Array.isArray(data)) {
        return data
            .map(item => {
                if (typeof item === "string") {
                    return item;
                }

                return (
                    item?.filePath ||
                    item?.path ||
                    item?.relativeFilePath ||
                    null
                );
            })
            .filter(Boolean);
    }

    const files =
        data?.files ||
        data?.relevantFiles ||
        data?.paths ||
        data?.detectedFiles ||
        [];

    if (!Array.isArray(files)) {
        return [];
    }

    return files
        .map(item => {
            if (typeof item === "string") {
                return item;
            }

            return (
                item?.filePath ||
                item?.path ||
                item?.relativeFilePath ||
                null
            );
        })
        .filter(Boolean);
};


const handleRejectPreparedEdit = () => {

    console.log("PREPARED CODE EDIT REJECTED");

    const editIdToClear = preparedCodeEdit?.preparedEditId;
    setPreparedCodeEdit(null);
    setPreparedCodeEditRequest("");
    setIsPreparingCodeEdit(false);
    setIsApplyingPreparedCodeEdit(false);

    clearStagedPreparedEdit(editIdToClear);

    setMessages(prev => [
        ...prev,
        {
            role: "AI",
            content: "Changes rejected. No files were modified.",
            sources: []
        }
    ]);
};


const handleApprovePreparedEdit = async () => {

    if (!preparedCodeEdit || isApplyingPreparedCodeEdit) {
        return;
    }

    setIsApplyingPreparedCodeEdit(true);

    try {

        console.log(
            "APPROVING PREPARED CODE EDIT =",
            preparedCodeEdit.filePath
        );

        const expectedHash =
            preparedCodeEdit.expectedCurrentHash ||
            preparedCodeEdit.contentHash ||
            preparedCodeEdit.intellijSnapshot?.contentHash;

        const result =
            await applyPreparedCodeEdit(
                Number(selectedProjectId),
                preparedCodeEdit,
                preparedCodeEditRequest,
                expectedHash
            );

        console.log(
            "PREPARED EDIT APPLY RESULT =",
            result
        );

        const changedFiles =
            result?.changedFiles ||
            [];

        let message =
            result?.message ||
            "Prepared code changes applied successfully.";

        if (preparedCodeEdit.intellijSnapshot && result?.appliedContentHash) {
            try {
                const syncResult = await syncIntelliJContext({
                    relativeFilePath: preparedCodeEdit.intellijSnapshot.relativeFilePath,
                    expectedBaseHash: preparedCodeEdit.intellijSnapshot.contentHash,
                    expectedModificationStamp: preparedCodeEdit.intellijSnapshot.modificationStamp,
                    appliedContentHash: result.appliedContentHash
                });
                if (syncResult?.synchronized) {
                    message += "\n\nEditor synchronized successfully in IntelliJ.";
                }
            } catch (syncErr) {
                console.warn("IntelliJ synchronization rejected:", syncErr);
                message += `\n\nNotice: Backend write succeeded (Backup ID: ${result.backupId || "saved"}), but IntelliJ editor synchronization was rejected: ${syncErr.data?.error || syncErr.message}. Your active editor content was preserved.`;
            }
        }

        setMessages(prev => [
            ...prev,
            {
                role: "AI",
                content:
                    changedFiles.length > 0
                        ? `${message}\n\nChanged files:\n${changedFiles.join("\n")}`
                        : message,
                sources: []
            }
        ]);

        const editIdToClear = preparedCodeEdit?.preparedEditId;
        setPreparedCodeEdit(null);
        setPreparedCodeEditRequest("");
        clearStagedPreparedEdit(editIdToClear);

    } catch (error) {

        console.log(
            "APPROVE PREPARED EDIT ERROR =",
            error
        );

        setMessages(prev => [
            ...prev,
            {
                role: "AI",
                content:
                    error.response?.data?.message ||
                    error.response?.data?.error ||
                    "Failed to apply the approved changes.",
                sources: []
            }
        ]);

    } finally {

        setIsApplyingPreparedCodeEdit(false);
    }
};

    // =========================================
    // VOICE-STAGED INTELLIJ EDIT SYNC LISTENER
    // =========================================
    useEffect(() => {
        let isMounted = true;
        const checkStagedEdit = async () => {
            if (preparedCodeEdit || isPreparingCodeEdit || isApplyingPreparedCodeEdit) {
                return;
            }
            try {
                const data = await fetchStagedPreparedEdit();
                if (isMounted && data?.staged && data?.edit && !preparedCodeEdit) {
                    const edit = data.edit;
                    if (edit.projectId && (!selectedProjectId || String(selectedProjectId) !== String(edit.projectId))) {
                        setSelectedProjectId(String(edit.projectId));
                    }
                    setPreparedCodeEditRequest(edit.request || "Voice-originated IntelliJ code edit");
                    setPreparedCodeEdit({
                        ...edit,
                        filePath: edit.relativeFilePath,
                        intellijSnapshot: {
                            relativeFilePath: edit.relativeFilePath,
                            contentHash: edit.expectedCurrentHash,
                            modificationStamp: edit.modificationStamp,
                        },
                        expectedCurrentHash: edit.expectedCurrentHash,
                    });
                }
            } catch {
                // Ignore if Companion is not running
            }
        };

        const intervalId = setInterval(checkStagedEdit, 2500);
        return () => {
            isMounted = false;
            clearInterval(intervalId);
        };
    }, [preparedCodeEdit, isPreparingCodeEdit, isApplyingPreparedCodeEdit, selectedProjectId]);

    // =========================================
    // SEND MESSAGE
    // =========================================

    const handleSend = async () => {

        const currentMessage =
            message.trim();

        if (!currentMessage || sendingRef.current) {
            return;
        }


    // =================================
// LIVE ANNOTATION CONTEXT CONTROL
// =================================

const normalizedCurrentMessage =
    currentMessage
        .toLowerCase()
        .trim();

const clearOverlayKeywords = [
    "hide annotation",
    "hide overlay",
    "remove annotation",
    "remove overlay",
    "clear annotation",
    "clear overlay",
    "annotation hatao",
    "overlay hatao",
    "circle hatao",
    "box hatao",
    "circle remove karo",
    "box remove karo",
    "annotation band karo",
    "overlay band karo",
    "khatam",
    "done",
    "complete",
    "completed",
    "finish",
    "finished"
];

const desktopTaskKeywords = [
    "open calculator",
    "calculator kholo",
    "calculator khol",
    "open chrome",
    "chrome kholo",
    "chrome khol",
    "open whatsapp",
    "whatsapp kholo",
    "whatsapp khol",
    "open notepad",
    "notepad kholo",
    "notepad khol",
    "launch",
    "go to",
    "khol",
    "kholo"
];

const getMeaningfulWords = text => {

    const stopWords = new Set([
        "the",
        "is",
        "are",
        "a",
        "an",
        "and",
        "or",
        "to",
        "of",
        "in",
        "on",
        "for",
        "this",
        "that",
        "what",
        "why",
        "how",
        "please",
        "kya",
        "hai",
        "ko",
        "ka",
        "ki",
        "ke",
        "me",
        "mein",
        "par",
        "pe",
        "se",
        "ye",
        "wo",
        "isko",
        "isme",
        "iske",
        "iska",
        "mujhe",
        "batao",
        "samjhao",
        "karo",
        "kar",
        "do"
    ]);

    return [
        ...new Set(
            String(text || "")
                .toLowerCase()
                .replace(
                    /[^a-z0-9]+/g,
                    " "
                )
                .split(/\s+/)
                .map(word => word.trim())
                .filter(
                    word =>
                        word.length >= 3 &&
                        !stopWords.has(word)
                )
        )
    ];
};

const shouldKeepLiveAnnotationContext = (
    currentMessage,
    session
) => {

    if (
        !session?.active
    ) {
        return false;
    }

    const prompt =
        (currentMessage || "")
            .toLowerCase()
            .trim();

    if (!prompt) {
        return true;
    }

    const targetWords =
        getMeaningfulWords(
            session.target
        );

    const contextWords =
        getMeaningfulWords(
            session.contextText
        );

    const promptWords =
        getMeaningfulWords(
            prompt
        );

    const followUpPatterns = [
        "isko",
        "isme",
        "iske",
        "iska",
        "ye",
        "yeh",
        "wo",
        "usko",
        "uske",
        "is topic",
        "isi",
        "same",
        "continue",
        "aage",
        "aur batao",
        "samjhao",
        "samjha",
        "explain",
        "details",
        "detail me",
        "meaning",
        "matlab",
        "example",
        "examples",
        "next point",
        "next part"
    ];

    const isFollowUp =
        followUpPatterns.some(
            pattern =>
                prompt.includes(
                    pattern
                )
        );

    if (isFollowUp) {
        return true;
    }

    const targetMatch =
        targetWords.some(
            word =>
                promptWords.includes(
                    word
                )
        );

    if (targetMatch) {
        return true;
    }

    const contextMatches =
        contextWords.filter(
            word =>
                promptWords.includes(
                    word
                )
        ).length;

    return contextMatches >= 2;
};

const isExplicitClearOverlay =
    clearOverlayKeywords.some(
        keyword =>
            normalizedCurrentMessage.includes(
                keyword
            )
    );

const isDesktopTaskMessage =
    desktopTaskKeywords.some(
        keyword =>
            normalizedCurrentMessage.includes(
                keyword
            )
    );

const shouldClearLiveOverlay =
    isExplicitClearOverlay ||
    (
        isDesktopTaskMessage &&
        !shouldKeepLiveAnnotationContext(
            currentMessage,
            liveAnnotationSession
        )
    );

if (
    shouldClearLiveOverlay &&
    liveAnnotationSession.active
) {

    console.log(
        "🧹 LIVE ANNOTATION CONTEXT SWITCH / CLEAR"
    );

    await clearLiveDesktopOverlay();
}

        const currentDocumentIds =
    [...(selectedDocuments || [])];

const currentDocumentFiles =
    [...(selectedDocumentFiles || [])];


        touchCodeAgentActivity();


const userMessage = {
    role: "USER",
    content: currentMessage,
    documentFiles: currentDocumentFiles
};

        setMessages(prev => [
            ...prev,
            userMessage
        ]);

        resetChatInput();

     // ========================================
// BACKEND TASK CLASSIFICATION
// NO SEPARATE INTENT API REQUEST
// ========================================

let aiTaskType = null;

console.log(
    "TASK TYPE DELEGATED TO BACKEND"
);

// =================================
// VISUAL SCREEN REQUEST OVERRIDE
// =================================

const isVisualScreenRequest =
    isScreenSharing &&
    !(
        currentDocumentIds.length === 0 &&
        currentDocumentFiles.length === 0 &&
        !selectedImage &&
        isAutonomousTaskIntent(currentMessage)
    ) &&
    /\b(highlight|circle|box|mark|point|show me|show this|dikhao|dikha do|dikha|circle karo|box karo|mark karo|point karo|highlight karo|yahan dikhao|isko dikhao|is part ko dikhao|is jagah ko dikhao|locate|find this)\b/i
        .test(
            currentMessage
        );

if (isVisualScreenRequest) {

    console.log(
        "🖥️ VISUAL SCREEN REQUEST DETECTED"
    );

    console.log(
        "🤖 OVERRIDING AI TASK TYPE =",
        aiTaskType,
        "-> SIMPLE"
    );

    aiTaskType =
        "SIMPLE";
}

console.log(
    "FINAL AI TASK TYPE =",
    aiTaskType
);

        // Current Code Agent run ID
        let currentCodeAgentRunId = null;
        sendingRef.current = true;

        try {

                        // ==========================================
            // CHAT REPLY TO EXISTING WAITING TASK
            // ==========================================
            if (
                currentDocumentIds.length === 0 &&
                currentDocumentFiles.length === 0 &&
                !selectedImage
            ) {
                const taskState = await getAgentTaskState();

                if (taskState?.ok === false) {
                    throw new Error(
                        taskState.message || "Could not inspect waiting tasks."
                    );
                }

                const activeTasks = Array.isArray(taskState?.active_tasks)
                    ? taskState.active_tasks
                    : taskState?.active_task
                        ? [taskState.active_task]
                        : [];

                const waitingTasks = activeTasks.filter(task =>
                    String(task.status || "").toLowerCase() === "waiting_user" &&
                    task.requires_captcha_confirmation !== true &&
                    task.requires_external_ai_response !== true
                );

                const explicitTask = waitingTasks.find(task =>
                    currentMessage.includes(task.task_id)
                );

                if (waitingTasks.length > 1 && !explicitTask) {
                    const taskOptions = waitingTasks.map(task =>
                        `${task.task_id} — ${String(task.goal || "Waiting task").slice(0, 120)}`
                    ).join("\n");

                    setMessages(prev => [
                        ...prev,
                        {
                            role: "AI",
                            content:
                                "Multiple tasks are waiting for your reply. " +
                                "Please include the Task ID with your answer:\n\n" +
                                taskOptions,
                            sources: []
                        }
                    ]);

                    return;
                }

                const targetTask = explicitTask ||
                    (waitingTasks.length === 1 ? waitingTasks[0] : null);

                if (targetTask) {
                    let taskReply = currentMessage;

                    if (explicitTask) {
                        taskReply = currentMessage
                            .replace(explicitTask.task_id, "")
                            .replace(/^[\s:|,-]+/, "")
                            .trim();

                        if (!taskReply) {
                            setMessages(prev => [
                                ...prev,
                                {
                                    role: "AI",
                                    content:
                                        "Please include your answer after the Task ID.",
                                    sources: []
                                }
                            ]);

                            return;
                        }
                    }

                    setIsSending(true);

                    const result =
                        await submitAgentTaskUserResponse(
                            targetTask.task_id,
                            taskReply
                        );

                    if (result?.ok === false) {
                        throw new Error(
                            result.message || "Task reply could not be submitted."
                        );
                    }

                    setIsSending(false);

                    setMessages(prev => [
                        ...prev,
                        {
                            role: "AI",
                            content:
                                "Your reply has been linked to the existing task.\n\n" +
                                `Task ID: ${targetTask.task_id}\n` +
                                "Status: Queued\n\n" +
                                "AIForge will continue the same task. No new task was created.",
                            sources: []
                        }
                    ]);

                    return;
                }
            }

            if (
                currentDocumentIds.length === 0 &&
                currentDocumentFiles.length === 0 &&
                !selectedImage &&
                parseNaturalWorkspaceCommand(currentMessage)?.action === "discover_documents"
            ) {
                const docRes = await api.post("/api/v1/project-files/discover-documents", {
                    query: currentMessage,
                    limit: 10,
                });
                const docData = docRes.data || {};
                const docMatches = Array.isArray(docData.matches) ? docData.matches : [];
                const searchedList = (docData.searched_folders || [])
                    .map((f) => `- ${f.name}: ${f.path}`)
                    .join("\n");
                const formatted = docMatches.length > 0
                    ? `Found ${docMatches.length} matching document(s) across your authorized folders:\n\n` +
                      docMatches.map((m, idx) =>
                          `${idx + 1}. **${m.document_name}** (${String(m.file_type || "").toUpperCase()})\n` +
                          `   Folder: ${m.authorized_folder_name}\n` +
                          `   Path: \`${m.canonical_path}\`\n` +
                          `   Match: ${m.match_reason} (confidence: ${m.confidence})` +
                          (m.snippet ? `\n   Snippet: ${m.snippet}` : "")
                      ).join("\n\n") +
                      "\n\nOpen the AIForge Voice/Workspace page to inspect slides or pages in the Native Document Viewer."
                    : `${docData.message || "No matching documents found."}\n\nSearched authorized folders:\n${searchedList || "- None registered"}\n\nTo search Desktop, Documents, Downloads, or a study folder, authorize it in the AIForge Workspace.`;

                setMessages(prev => [
                    ...prev,
                    {
                        role: "AI",
                        content: formatted,
                        sources: []
                    }
                ]);
                return;
            }

            if (
                currentDocumentIds.length === 0 &&
                currentDocumentFiles.length === 0 &&
                !selectedImage &&
                isAutonomousTaskIntent(currentMessage)
            ) {
                await runAutonomousTaskSubmission({
                    goal: currentMessage,
                    projectId: selectedProjectId || null,
                    conversationId: currentConversationId || null,
                    linkConversation: true,
                    isFreelance: isFreelanceTaskIntent(currentMessage),
                    startAgentTask,
                    getAgentTaskById,
                    onConversationId: convId => {
                        if (!currentConversationId && convId) {
                            setCurrentConversationId(convId);
                            window.dispatchEvent(
                                new Event("aiforge-refresh-conversations")
                            );
                        }
                    },
                    onMessage: msg => setMessages(prev => [...prev, msg]),
                    onSendingChange: setIsSending,
                    isMounted: () => isMountedRef.current
                });

                return;
            }

            if (
                !isVisualScreenRequest &&
                selectedProjectId
            ) {
                try {
                    const classifiedType =
                        await classifyIntent(
                            currentMessage
                        );

                    if (
                        typeof classifiedType ===
                            "string" &&
                        classifiedType.trim() !== ""
                    ) {
                        aiTaskType =
                            classifiedType.trim();
                    }
                } catch (classifyError) {
                    console.warn(
                        "INTENT CLASSIFICATION FAILED =",
                        classifyError
                    );
                    aiTaskType = null;
                }
            }

            const isCodeAgentRequest =
                aiTaskType === "CODE_EDIT" ||
                aiTaskType === "PROJECT_ERROR_FIX";

            if (isCodeAgentRequest) {

                if (!selectedProjectId) {

                    setMessages(prev => [
                        ...prev,
                        {
                            role: "AI",
                            content:
                                "Pehle Active Project select karo.",
                            sources: []
                        }
                    ]);

                    return;
                }

                console.log(
                    "CODE AGENT MODE ACTIVATED"
                );

                console.log(
                    "ACTIVE PROJECT ID =",
                    selectedProjectId
                );

                let codeResult;

                // =================================
                // MULTI ERROR PROJECT REPAIR
                // =================================

                if (
                    aiTaskType ===
                    "PROJECT_ERROR_FIX"
                ) {

                    console.log(
                        "ROUTING TO MULTI ERROR FIX AGENT"
                    );

                    // Purana Agent state clear
                    clearCodeAgentIdleTimer();

                    // New unique run ID
                    currentCodeAgentRunId =
                        ++codeAgentRunIdRef.current;

                    codeAgentRunningRef.current =
                        true;

                    setCodeAgentProgress(null);
                    codeAgentProjectIdRef.current =
                    Number(selectedProjectId);
                    setCodeAgentHistory([]);
                    setIsCodeAgentPanelOpen(true);
                    setIsCodeAgentRunning(true);

                    // IMPORTANT:
                    // State update ka wait nahi karna.
                    // Timer directly start hoga.
                    startCodeAgentIdleTimer();

                   codeResult =
    await autoFixCode(
        Number(
            selectedProjectId
        ),
        currentMessage,
        currentConversationId
    );

    if (
    codeResult?.conversationId &&
    codeResult.conversationId !== currentConversationId
) {

    setCurrentConversationId(
        codeResult.conversationId
    );

    window.dispatchEvent(
        new Event(
            "aiforge-refresh-conversations"
        )
    );

    console.log(
        "CODE AGENT CONVERSATION ID =",
        codeResult.conversationId
    );
}

                    // Agar beech me New Chat,
                    // another conversation,
                    // ya 2-minute timeout hua,
                    // to old result ignore karo.
                    if (
                        currentCodeAgentRunId !==
                        codeAgentRunIdRef.current
                    ) {

                        console.log(
                            "OLD CODE AGENT RESULT IGNORED"
                        );

                        return;
                    }

               } else {
    // =================================
    // DIRECT USER CODE EDIT
    // =================================

    console.log(
        "ROUTING TO DIFF REVIEW CODE EDIT AGENT"
    );

    stopCodeAgent();

    clearCodeAgentIdleTimer();

    currentCodeAgentRunId =
        ++codeAgentRunIdRef.current;

    setPreparedCodeEdit(null);
    setPreparedCodeEditRequest(currentMessage);
    setIsPreparingCodeEdit(true);

    try {

        // =================================
        // STEP 1: DETECT RELEVANT FILE
        // =================================

        console.log(
            "DETECTING RELEVANT FILES..."
        );

        const detected =
            await detectRelevantFiles(
                Number(selectedProjectId),
                currentMessage
            );

        console.log(
            "DETECTED FILES =",
            detected
        );

        if (
            currentCodeAgentRunId !==
            codeAgentRunIdRef.current
        ) {
            console.log(
                "OLD CODE EDIT DETECTION RESULT IGNORED"
            );
            return;
        }

        const detectedFiles =
            extractDetectedFiles(detected);

        const primaryFile =
            detected?.primaryFile ||
            detected?.filePath ||
            detectedFiles[0];

        if (!primaryFile) {

            setMessages(prev => [
                ...prev,
                {
                    role: "AI",
                    content:
                        "I couldn't identify the file that should be edited.",
                    sources: []
                }
            ]);

            return;
        }

        console.log(
            "PRIMARY FILE =",
            primaryFile
        );

        // =================================
        // STEP 2: PREPARE EDIT
        // =================================

        console.log(
            "PREPARING CODE EDIT..."
        );

        let intellijSnapshot = null;
        try {
            intellijSnapshot = await fetchIntelliJContext();
        } catch {
            intellijSnapshot = null;
        }

        if (intellijSnapshot) {
            if (intellijSnapshot.isModified) {
                setMessages(prev => [
                    ...prev,
                    {
                        role: "AI",
                        content:
                            `Cannot prepare AI edit: The active file in IntelliJ ('${intellijSnapshot.relativeFilePath}') has unsaved modifications. Please save or revert your changes in IntelliJ before generating an edit.`,
                        sources: []
                    }
                ]);
                return;
            }
        }

        let targetFile = primaryFile;
        let expectedCurrentHash = null;

        if (intellijSnapshot && intellijSnapshot.relativeFilePath) {
            if (!targetFile || targetFile.toLowerCase() === intellijSnapshot.relativeFilePath.toLowerCase()) {
                targetFile = intellijSnapshot.relativeFilePath;
                expectedCurrentHash = intellijSnapshot.contentHash;
            }
        }

        const prepared =
            await prepareCodeEdit(
                Number(selectedProjectId),
                targetFile,
                currentMessage,
                expectedCurrentHash
            );

        console.log(
            "PREPARED CODE EDIT =",
            prepared
        );

        if (
            currentCodeAgentRunId !==
            codeAgentRunIdRef.current
        ) {
            console.log(
                "OLD PREPARED EDIT RESULT IGNORED"
            );
            return;
        }

        if (
            !prepared ||
            !prepared.filePath ||
            prepared.originalContent == null ||
            prepared.correctedContent == null
        ) {

            throw new Error(
                "Code Agent returned an invalid prepared edit."
            );
        }

        // =================================
        // STEP 3: SHOW DIFF
        // =================================

        const boundSnapshot =
            intellijSnapshot &&
            intellijSnapshot.relativeFilePath &&
            prepared.filePath &&
            intellijSnapshot.relativeFilePath.toLowerCase() === prepared.filePath.toLowerCase()
                ? intellijSnapshot
                : null;

        setPreparedCodeEdit({
            ...prepared,
            intellijSnapshot: boundSnapshot,
            expectedCurrentHash: expectedCurrentHash || prepared.contentHash
        });

        console.log(
            "DIFF REVIEW READY"
        );

    } catch (error) {

        console.log(
            "DIFF PREPARE ERROR =",
            error
        );

        if (
            currentCodeAgentRunId !==
            codeAgentRunIdRef.current
        ) {
            console.log(
                "OLD CODE EDIT ERROR IGNORED"
            );
            return;
        }

        setMessages(prev => [
            ...prev,
            {
                role: "AI",
                content:
                    error.response?.data?.message ||
                    error.response?.data?.error ||
                    error.message ||
                    "Failed to prepare code changes.",
                sources: []
            }
        ]);

    } finally {

        setIsPreparingCodeEdit(false);
    }

    return;
}

                const resultMessage =
                    codeResult?.message ||
                    "Code Agent request completed.";

                setMessages(prev => [
                    ...prev,
                    {
                        role: "AI",
                        content:
                            codeResult?.fixedFiles
                                ?.length > 0
                                ? `${resultMessage}\n\nFixed files:\n${codeResult.fixedFiles.join("\n")}`
                                : resultMessage,
                        sources: []
                    }
                ]);

                return;
            }

            // =================================
            // NORMAL CHAT
            // =================================

            let currentcontexts = "";

            const screenPrompt =
                currentMessage
                    .toLowerCase()
                    .trim();

            const screenKeywords = [
                "screen",
                "screenshot",
                "display",
                "what is on my screen",
                "what do you see",
                "look at my screen",
                "check my screen",
                "see my screen",
                "screen par",
                "screen pe",
                "screen me",
                "screen mein",
                "screen par kya",
                "screen pe kya",
                "screen me kya",
                "screen mein kya",
                "meri screen",
                "mere screen",
                "meri screen par",
                "meri screen pe",
                "meri screen me",
                "meri screen mein",
                "dekho screen",
                "screen dekho",
                "kya dikh raha",
                "kya dikh raha hai",
                "kya hai screen par",
                "kya hai screen pe",
                "error screen",
                "screen error",
                "screen par error",
                "screen pe error",
                "screen me error",
                "screen mein error",
                "browser me",
                "browser mein",
                "browser par",
                "browser pe"
            ];

         const visualCommandKeywords = [
    "highlight",
    "circle",
    "box",
    "mark",
    "point",
    "show me",
    "show this",
    "dikhao",
    "dikha do",
    "dikha",
    "circle karo",
    "box karo",
    "mark karo",
    "point karo",
    "highlight karo",
    "yahan dikhao",
    "isko dikhao",
    "is part ko dikhao",
    "is jagah ko dikhao",
    "locate",
    "find this"
];

const matchesWholeKeyword = (text, keyword) => {
    const escaped = keyword.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    return new RegExp(`\\b${escaped}\\b`, "i").test(text);
};

const hasVisualScreenRequest =
    visualCommandKeywords.some(
        keyword =>
            matchesWholeKeyword(screenPrompt, keyword)
    );

const needsFreshScreen =
    isScreenSharing &&
    (
        screenKeywords.some(
            keyword =>
                matchesWholeKeyword(screenPrompt, keyword)
        ) ||
        hasVisualScreenRequest
    );

const cachedScreenContext =
    getCachedScreenContext();

    console.log("📦 SCREEN CACHE READ VERIFY", {
    cachedLength: cachedScreenContext.length,
    hasContext: Boolean(cachedScreenContext),
    shouldRefresh: shouldRefreshScreenContext()
});

const mustCaptureFreshScreen =
    isScreenSharing &&
    (
        hasVisualScreenRequest ||
        !cachedScreenContext ||
        shouldRefreshScreenContext()
    );

if (needsFreshScreen) {

    console.log(
        "🖥️ SMART SCREEN REQUEST DETECTED"
    );

    if (mustCaptureFreshScreen) {

        console.log(
            "📸 FRESH SCREEN ANALYSIS REQUIRED"
        );

        const freshScreenAnalysis =
            await captureScreenFrame(currentMessage);

        if (
            freshScreenAnalysis &&
            freshScreenAnalysis.trim()
        ) {

            currentcontexts =
                freshScreenAnalysis;

            console.log(
                "✅ FRESH SCREEN CONTEXT ATTACHED"
            );

        } else {

            console.warn(
                "⚠️ SCREEN ANALYSIS EMPTY"
            );
        }

    } else if (cachedScreenContext) {

        console.log(
            "⚡ USING CACHED SCREEN CONTEXT"
        );

        currentcontexts =
            cachedScreenContext;
    }

} else {

    console.log(
        "💬 NORMAL CHAT → NO FRESH SCREEN CAPTURE"
    );
}


            console.log(
    "========== BEFORE SEND MESSAGE =========="
);

console.log(
    "CURRENT MESSAGE =",
    currentMessage
);

console.log(
    "CURRENT CONTEXTS =",
    currentcontexts
);

console.log(
    "CURRENT CONTEXTS LENGTH =",
    currentcontexts
        ? currentcontexts.length
        : 0
);

console.log(
    "CONVERSATION ID =",
    currentConversationId
);

console.log(
    "=========================================="
);


            // =================================
            // SEND NORMAL AI MESSAGE
            // =================================

            const finalPrompt =
                currentMessage;

            setIsSending(true);

            const response =
                await sendMessage(
                    finalPrompt,
                   currentDocumentIds,
                    currentConversationId,
                    currentcontexts,
                    selectedProjectId,
                    currentMessage,
                    aiTaskType,
                    useMemory
                );

                setSelectedDocuments([]);
                setSelectedDocumentFiles([]);

            // =================================
            // SAVE NEW CONVERSATION ID
            // =================================

            if (
                !currentConversationId &&
                response.conversationId
            ) {

                setCurrentConversationId(
                    response.conversationId
                );

                window.dispatchEvent(
                    new Event(
                        "aiforge-refresh-conversations"
                    )
                );

                console.log(
                    "New Conversation ID:",
                    response.conversationId
                );
            }

            setIsSending(false);

            // =================================
            // SHOW AI RESPONSE
            // =================================

            const aiMessage = {
                role: "AI",
                content: response.response,
                sources:
                    response.sources || []
            };

            setMessages(prev => [
                ...prev,
                aiMessage
            ]);

        } catch (error) {

            console.log(
                "CHAT ERROR =",
                error
            );

            // Agar old Code Agent request hai
            // aur ab tak invalid ho chuki hai,
            // to new chat me error mat daalo.
            if (
                currentCodeAgentRunId !== null &&
                currentCodeAgentRunId !==
                    codeAgentRunIdRef.current
            ) {

                console.log(
                    "OLD CODE AGENT ERROR IGNORED"
                );

                return;
            }

            setIsSending(false);

            if (
                currentCodeAgentRunId !== null
            ) {

                clearCodeAgentIdleTimer();
                codeAgentRunningRef.current =
                    false;

                setIsCodeAgentRunning(false);
            }

            setMessages(prev => [
                ...prev,
                {
                    role: "AI",
                    content:
                        error.response?.data
                            ?.message ||
                        error.message ||
                        "Something went wrong.",
                    sources: []
                }
            ]);
        } finally {
            sendingRef.current = false;
        }
    };

    // =========================================
    // SCROLL TO MESSAGE
    // =========================================

    const scrollToMessage = index => {

        const messageElement =
            messageRefs.current[index];

        if (!messageElement) {
            return;
        }

        messageElement.scrollIntoView({
            behavior: "smooth",
            block: "center"
        });
    };

    // =========================================
    // ENTER KEY SEND
    // =========================================

    const handleKeyDown = event => {

        if (
            event.key === "Enter" &&
            !event.shiftKey
        ) {

            event.preventDefault();

            handleSend();
        }
    };

    // =========================================
// CODE AGENT STAGE PROGRESS
// =========================================
const getCodeAgentStageInfo = status => {
    const stages = [
        {
            key: "DIAGNOSING",
            label: "Diagnosing"
        },
        {
            key: "ANALYZING",
            label: "Analyzing"
        },
        {
            key: "FIXING",
            label: "Fixing"
        },
        {
            key: "VALIDATING",
            label: "Validating"
        },
        {
            key: "COMPLETED",
            label: "Completed"
        }
    ];

    if (status === "FAILED") {
        return {
            stages,
            currentIndex: -1,
            failed: true,
            label: "Failed"
        };
    }

    if (status === "ROLLING_BACK") {
        return {
            stages: [
                ...stages.slice(0, 4),
                {
                    key: "ROLLING_BACK",
                    label: "Rolling back"
                },
                stages[4]
            ],
            currentIndex: 4,
            failed: false,
            label: "Rolling back"
        };
    }

    const currentIndex =
        stages.findIndex(
            stage => stage.key === status
        );

    return {
        stages,
        currentIndex:
            currentIndex >= 0
                ? currentIndex
                : 0,
        failed: false,
        label:
            stages[currentIndex]?.label ||
            "Starting"
    };
};

    // =========================================
    // UI
    // =========================================

    return (

        <div
            style={{
                height: "100vh",
                display: "flex",
                flexDirection: "column",
                overflow: "hidden",
                boxSizing: "border-box",
                padding: "18px 24px 12px"
            }}
        >
             <LiveScreenOverlay
            imageSrc={liveScreenImageSrc}
            annotations={liveAnnotations}
            visible={liveScreenVisible}
        />

            {isAgentTasksPanelOpen && (
                <div
                    role="presentation"
                    onMouseDown={event => {
                        if (event.target === event.currentTarget) {
                            setIsAgentTasksPanelOpen(false);
                        }
                    }}
                    style={{
                        position: "fixed",
                        inset: 0,
                        zIndex: 10000,
                        display: "flex",
                        alignItems: "center",
                        justifyContent: "center",
                        padding: "20px",
                        boxSizing: "border-box",
                        background: "rgba(2, 6, 23, 0.72)"
                    }}
                >
                    <div
                        role="dialog"
                        aria-modal="true"
                        aria-label="Voice and Agent Activity"
                        style={{
                            width: "min(1020px, 100%)",
                            maxHeight: "92vh",
                            overflowY: "auto",
                            border: "1px solid #334155",
                            borderRadius: "18px",
                            background: "#0b1020",
                            padding: "12px",
                            boxSizing: "border-box",
                            boxShadow: "0 24px 80px rgba(0,0,0,0.45)"
                        }}
                    >
                        <div style={{
                            display: "flex",
                            justifyContent: "space-between",
                            alignItems: "center",
                            gap: "12px",
                            padding: "8px 10px 0"
                        }}>
                            <div style={{ color: "#f8fafc", fontSize: "14px", fontWeight: 700 }}>
                                Shared Voice + Agent Activity
                                <div style={{ color: "#94a3b8", fontSize: "11px", fontWeight: 400, marginTop: "4px" }}>
                                    The same saved tasks, checkpoints and actions are visible from Chat and Voice.
                                </div>
                            </div>
                            <button
                                type="button"
                                onClick={() => setIsAgentTasksPanelOpen(false)}
                                aria-label="Close activity panel"
                                style={{
                                    padding: "7px 11px",
                                    border: "1px solid #475569",
                                    borderRadius: "9px",
                                    background: "#1e293b",
                                    color: "#f8fafc",
                                    cursor: "pointer"
                                }}
                            >
                                Close ✕
                            </button>
                        </div>
                        <AgentTasksPanel
                            title="Voice + Agent Activity"
                            description="Tasks started from either workspace are shown here with their status, current step, saved checkpoint and recorded actions."
                            placeholder="Describe a task for AIForge Chat or Voice…"
                        />
                    </div>
                </div>
            )}


            {/* =================================
                TOP CONTROLS
            ================================= */}

            <div
                style={{
                    flexShrink: 0,
                    position: "relative",
                    width: "100%",
                    maxWidth: "900px",
                    margin: "0 auto 10px",
                    minHeight: "42px",
                    display: "flex",
                    alignItems: "center"
                }}
            >

                {/* ACTIVE PROJECT */}

                <div
                    style={{
                        display: "flex",
                        alignItems: "center",
                        gap: "8px"
                    }}
                >

                    <label
                        style={{
                            whiteSpace: "nowrap",
                            fontSize: "13px",
                            color: "#6b7280"
                        }}
                    >
                        Project
                    </label>

                   <select
    key={
        currentConversationId === null
            ? "new-chat-project"
            : `conversation-project-${currentConversationId}`
    }
    autoComplete="off"
    value={selectedProjectId}
                        onChange={e =>
                            setSelectedProjectId(
                                e.target.value
                            )
                        }
                        disabled={
                            isLoadingProjects
                        }
                        style={{
                            padding: "7px 12px",
                            minWidth: "190px",
                            border: "1px solid #d1d5db",
                            borderRadius: "18px",
                            background: "#ffffff",
                            color: "#111827",
                            fontSize: "13px",
                            outline: "none",
                            cursor:
                                isLoadingProjects
                                    ? "not-allowed"
                                    : "pointer"
                        }}
                    >

                        <option value="">
                            {
                                isLoadingProjects
                                    ? "Loading projects..."
                                    : "Select Project"
                            }
                        </option>

                        {projects.map(project => (
                            <option
                                key={project.id}
                                value={project.id}
                            >
                                {project.name}
                            </option>
                        ))}

                    </select>

                    <button
                        type="button"
                        onClick={() => setIsAgentTasksPanelOpen(true)}
                        aria-label="Open Voice and Agent Activity"
                        title="View tasks started from Chat or Voice"
                        style={{
                            padding: "8px 12px",
                            border: "1px solid #cbd5e1",
                            borderRadius: "18px",
                            background: "#f8fafc",
                            color: "#1f2937",
                            fontSize: "12px",
                            fontWeight: 600,
                            cursor: "pointer",
                            whiteSpace: "nowrap"
                        }}
                    >
                        ⚙️ Voice & Agent Activity
                    </button>

                </div>

                {/* SHARE SCREEN */}

                <div
                    style={{
                        position: "absolute",
                        left: "50%",
                        transform:
                            "translateX(-50%)"
                    }}
                >

                    {!isScreenSharing ? (

                        <button
                            onClick={
                                handleStartScreenShare
                            }
                            style={{
                                padding: "8px 14px",
                                cursor: "pointer",
                                border:
                                    "1px solid #d1d5db",
                                borderRadius: "20px",
                                background: "#ffffff",
                                fontSize: "13px",
                                fontWeight: "500"
                            }}
                        >
                            🖥️ Share Screen
                        </button>

                    ) : (

                        <button
                            onClick={
                                handleStopScreenShare
                            }
                            style={{
                                padding: "8px 14px",
                                cursor: "pointer",
                                border:
                                    "1px solid #d1d5db",
                                borderRadius: "20px",
                                background: "#ffffff",
                                fontSize: "13px",
                                fontWeight: "500"
                            }}
                        >
                            ⏹ Stop Sharing
                        </button>
                    )}

                </div>

                {/* SCREEN STATUS */}

                {isScreenSharing && (
                    <span
                        style={{
                            position: "absolute",
                            right: "0",
                            fontSize: "12px",
                            color: "#16a34a",
                            whiteSpace: "nowrap"
                        }}
                    >
                        🟢 Active
                    </span>
                )}

            </div>

            {/* SCREEN ERROR */}

            {screenError && (
                <div
                    style={{
                        flexShrink: 0,
                        marginBottom: "10px",
                        color: "#dc2626",
                        fontSize: "13px"
                    }}
                >
                    {screenError}
                </div>
            )}

            {/* LIVE SCREEN PREVIEW */}

            {isScreenSharing && (
                <div
                    style={{
                        flexShrink: 0,
                        width: "100%",
                        maxWidth: "900px",
                        margin: "0 auto 8px",
                        border: "1px solid #ddd",
                        borderRadius: "10px",
                        padding: "8px",
                        boxSizing: "border-box"
                    }}
                >

                    <div
                        style={{
                            marginBottom: "6px"
                        }}
                    >
                        <strong>
                            🖥️ Live Screen Preview
                        </strong>
                    </div>

                    <video
                        ref={screenVideoRef}
                        autoPlay
                        muted
                        playsInline
                        style={{
                            width: "100%",
                            maxHeight: "300px",
                            objectFit: "contain",
                            background: "#111",
                            borderRadius: "6px"
                        }}
                    />

                    <button
                        onClick={
                            captureScreenFrame
                        }
                        style={{
                            marginTop: "8px",
                            padding: "8px 12px",
                            cursor: "pointer",
                            border:
                                "1px solid #d1d5db",
                            borderRadius: "7px",
                            background: "#ffffff"
                        }}
                    >
                        📸 Analyze Current Screen
                    </button>

                </div>
            )}

            {/* CODE AGENT */}

            {(
                codeAgentProgress ||
                isCodeAgentRunning ||
                codeAgentHistory.length > 0
            ) && (

                <div
                    style={{
                        flexShrink: 0,
                        width: "100%",
                        maxWidth: "900px",
                        margin: "0 auto 10px"
                    }}
                >

                    {/* FULL HORIZONTAL LINE */}

                    <div
                        style={{
                            width: "100%",
                            height: "1px",
                            background: "#e5e7eb",
                            marginBottom: "8px"
                        }}
                    />

                    {/* OPEN PANEL */}

                    {isCodeAgentPanelOpen ? (

                        <div
                            style={{
                                width: "100%",
                                border:
                                    "1px solid #d1d5db",
                                borderRadius: "10px",
                                background: "#ffffff",
                                boxSizing: "border-box",
                                overflow: "hidden"
                            }}
                        >

                            {/* PANEL HEADER */}

                            <div
                                style={{
                                    height: "40px",
                                    display: "flex",
                                    alignItems: "center",
                                    justifyContent:
                                        "space-between",
                                    padding:
                                        "0 10px 0 12px",
                                    background: "#f9fafb",
                                    borderBottom:
                                        "1px solid #e5e7eb"
                                }}
                            >

                                <div
                                    style={{
                                        display: "flex",
                                        alignItems: "center",
                                        gap: "7px",
                                        fontSize: "13px",
                                        fontWeight: "600"
                                    }}
                                >
                                    🤖 Code Agent

                                    {isCodeAgentRunning && (
                                        <span
                                            style={{
                                                fontSize: "11px",
                                                color: "#6b7280",
                                                fontWeight: "400"
                                            }}
                                        >
                                            Running
                                        </span>
                                    )}
                                </div>

                                <button
                                    onClick={() =>
                                        setIsCodeAgentPanelOpen(
                                            false
                                        )
                                    }
                                    style={{
                                        border: "none",
                                        background:
                                            "transparent",
                                        color: "#6b7280",
                                        cursor: "pointer",
                                        fontSize: "12px",
                                        padding: "5px 8px",
                                        borderRadius: "6px"
                                    }}
                                    onMouseEnter={e => {
                                        e.currentTarget.style.background =
                                            "#e5e7eb";
                                    }}
                                    onMouseLeave={e => {
                                        e.currentTarget.style.background =
                                            "transparent";
                                    }}
                                >
                                    Hide
                                </button>

                            </div>

                            {/* PANEL SCROLL AREA */}

                            <div
                                style={{
                                    maxHeight: "230px",
                                    overflowY: "auto",
                                    padding: "10px 12px",
                                    boxSizing: "border-box",
                                    scrollbarWidth: "thin"
                                }}
                            >

                            {/* =========================================
    AGENT PROGRESS BAR
    ========================================= */}
{codeAgentProgress && (() => {
    const stageInfo =
        getCodeAgentStageInfo(
            codeAgentProgress.status
        );

    const totalStages =
        stageInfo.stages.length;

    const completedStages =
        codeAgentProgress.status === "COMPLETED"
            ? totalStages
            : stageInfo.failed
                ? Math.max(
                    0,
                    stageInfo.currentIndex
                )
                : Math.max(
                    0,
                    stageInfo.currentIndex
                );

    const progressPercent =
        stageInfo.failed
            ? Math.max(
                8,
                Math.round(
                    (completedStages / totalStages) * 100
                )
            )
            : Math.round(
                ((completedStages + 1) / totalStages) * 100
            );

    return (
        <div
            style={{
                padding: "10px 12px",
                marginBottom: "10px",
                border: "1px solid #e5e7eb",
                borderRadius: "9px",
                background: "#fafafa"
            }}
        >
            <div
                style={{
                    display: "flex",
                    justifyContent: "space-between",
                    alignItems: "center",
                    marginBottom: "8px"
                }}
            >
                <div
                    style={{
                        fontSize: "12px",
                        fontWeight: "600",
                        color: "#111827"
                    }}
                >
                    Agent progress
                </div>

                <div
                    style={{
                        fontSize: "11px",
                        color: "#6b7280"
                    }}
                >
                    {stageInfo.label}
                </div>
            </div>

            <div
                style={{
                    width: "100%",
                    height: "6px",
                    background: "#e5e7eb",
                    borderRadius: "10px",
                    overflow: "hidden"
                }}
            >
                <div
                    style={{
                        width: `${progressPercent}%`,
                        height: "100%",
                        background:
                            codeAgentProgress.status === "FAILED"
                                ? "#dc2626"
                                : "#111827",
                        borderRadius: "10px",
                        transition: "width 0.35s ease"
                    }}
                />
            </div>

            <div
                style={{
                    display: "grid",
                    gridTemplateColumns:
                        `repeat(${stageInfo.stages.length}, 1fr)`,
                    gap: "4px",
                    marginTop: "9px"
                }}
            >
                {stageInfo.stages.map(
                    (stage, index) => {

                        const isCompleted =
                            codeAgentProgress.status ===
                            "COMPLETED"
                                ? true
                                : index <
                                    stageInfo.currentIndex;

                        const isCurrent =
                            !stageInfo.failed &&
                            index ===
                                stageInfo.currentIndex;

                        const isFailed =
                            stageInfo.failed &&
                            index ===
                                stageInfo.currentIndex;

                        return (
                            <div
                                key={stage.key}
                                style={{
                                    textAlign: "center",
                                    fontSize: "9px",
                                    color:
                                        isFailed
                                            ? "#dc2626"
                                            : isCompleted ||
                                              isCurrent
                                                ? "#111827"
                                                : "#9ca3af",
                                    fontWeight:
                                        isCurrent ||
                                        isFailed
                                            ? "600"
                                            : "400"
                                }}
                            >
                                <div
                                    style={{
                                        width: "8px",
                                        height: "8px",
                                        margin:
                                            "0 auto 4px",
                                        borderRadius: "50%",
                                        background:
                                            isFailed
                                                ? "#dc2626"
                                                : isCompleted
                                                    ? "#111827"
                                                    : isCurrent
                                                        ? "#6b7280"
                                                        : "#d1d5db"
                                    }}
                                />

                                {stage.label}
                            </div>
                        );
                    }
                )}
            </div>
        </div>
    );
})()}

                                {/* CURRENT STATUS */}

                                {codeAgentProgress && (
                                    <div
                                        style={{
                                            paddingBottom: "10px",
                                            borderBottom:
                                                codeAgentHistory.length >
                                                0
                                                    ? "1px solid #e5e7eb"
                                                    : "none"
                                        }}
                                    >

                                        <div
                                            style={{
                                                fontSize: "13px",
                                                fontWeight: "600"
                                            }}
                                        >

                                            {codeAgentProgress.status ===
                                                "DIAGNOSING" &&
                                                "🔍 Diagnosing..."}

                                            {codeAgentProgress.status ===
                                                "ANALYZING" &&
                                                "🧠 Analyzing errors..."}

                                            {codeAgentProgress.status ===
                                                "FIXING" &&
                                                "🔧 Fixing code..."}

                                            {codeAgentProgress.status ===
                                                "VALIDATING" &&
                                                "🧪 Validating changes..."}

                                            {codeAgentProgress.status ===
                                                "ROLLING_BACK" &&
                                                "↩️ Rolling back changes..."}

                                            {codeAgentProgress.status ===
                                                "COMPLETED" &&
                                                "✅ Repair completed"}

                                            {codeAgentProgress.status ===
                                                "FAILED" &&
                                                "❌ Repair failed"}

                                            {codeAgentProgress.status ===
                                                "IDLE" &&
                                                "💤 Code Agent idle"}

                                        </div>

                                        {codeAgentProgress.message && (
                                            <div
                                                style={{
                                                    marginTop: "4px",
                                                    fontSize: "12px",
                                                    color: "#6b7280"
                                                }}
                                            >
                                                {
                                                    codeAgentProgress.message
                                                }
                                            </div>
                                        )}

                                        {codeAgentProgress.round > 0 && (
                                            <div
                                                style={{
                                                    marginTop: "4px",
                                                    fontSize: "12px",
                                                    color: "#6b7280"
                                                }}
                                            >
                                                Round:{" "}
                                                {
                                                    codeAgentProgress.round
                                                }
                                            </div>
                                        )}

                                    </div>
                                )}

                                {/* AGENT TIMELINE */}

                                {codeAgentHistory.length > 0 && (
                                    <div
                                        style={{
                                            marginTop: "10px"
                                        }}
                                    >

                                        <div
                                            style={{
                                                fontWeight: "600",
                                                fontSize: "12px",
                                                marginBottom: "8px",
                                                color: "#374151"
                                            }}
                                        >
                                            Agent Timeline
                                        </div>

                                        {Object.entries(
                                            codeAgentHistory.reduce(
                                                (groups, item) => {

                                                    const round =
                                                        item.round > 0
                                                            ? `Round ${item.round}`
                                                            : "Agent";

                                                    if (
                                                        !groups[round]
                                                    ) {
                                                        groups[round] = [];
                                                    }

                                                    groups[round].push(
                                                        item
                                                    );

                                                    return groups;
                                                },
                                                {}
                                            )
                                        ).map(
                                            (
                                                [
                                                    roundName,
                                                    items
                                                ]
                                            ) => (

                                                <div
                                                    key={roundName}
                                                    style={{
                                                        marginBottom:
                                                            "10px"
                                                    }}
                                                >

                                                    <div
                                                        style={{
                                                            fontWeight:
                                                                "600",
                                                            marginBottom:
                                                                "6px",
                                                            fontSize:
                                                                "12px"
                                                        }}
                                                    >
                                                        {roundName}
                                                    </div>

                                                    <div
                                                        style={{
                                                            display:
                                                                "flex",
                                                            flexDirection:
                                                                "column",
                                                            gap: "6px",
                                                            paddingLeft:
                                                                "6px"
                                                        }}
                                                    >

                                                        {items.map(
                                                            (
                                                                item,
                                index
                            ) => (

                                <div
                                    key={`${item.timestamp}-${index}`}
                                    style={{
                                        padding:
                                            "7px 9px",
                                        borderRadius:
                                            "7px",
                                        background:
                                            "#f7f7f7",
                                        borderLeft:
                                            "3px solid #d1d5db"
                                    }}
                                >

                                    <div
                                        style={{
                                            fontWeight:
                                                "600",
                                            fontSize:
                                                "12px"
                                        }}
                                    >

                                        {item.status ===
                                            "DIAGNOSING" &&
                                            "🔍 Diagnosing"}

                                        {item.status ===
                                            "ANALYZING" &&
                                            "🧠 Analyzing"}

                                        {item.status ===
                                            "FIXING" &&
                                            "🔧 Fixing"}

                                        {item.status ===
                                            "VALIDATING" &&
                                            "🧪 Validating"}

                                        {item.status ===
                                            "ROLLING_BACK" &&
                                            "↩️ Rolling back"}

                                        {item.status ===
                                            "COMPLETED" &&
                                            "✅ Completed"}

                                        {item.status ===
                                            "FAILED" &&
                                            "❌ Failed"}

                                        {item.status ===
                                            "IDLE" &&
                                            "💤 Idle"}

                                        {![
                                            "DIAGNOSING",
                                            "ANALYZING",
                                            "FIXING",
                                            "VALIDATING",
                                            "ROLLING_BACK",
                                            "COMPLETED",
                                            "FAILED",
                                            "IDLE"
                                        ].includes(
                                            item.status
                                        ) &&
                                            item.status}

                                    </div>

                                    {item.message && (
                                        <div
                                            style={{
                                                marginTop:
                                                    "3px",
                                                fontSize:
                                                    "12px",
                                                color:
                                                    "#4b5563"
                                            }}
                                        >
                                            {
                                                item.message
                                            }
                                        </div>
                                    )}

                                    {item.checkpointId && (
                                        <div
                                            style={{
                                                marginTop:
                                                    "4px",
                                                fontSize:
                                                    "11px",
                                                color:
                                                    "#6b7280"
                                            }}
                                        >
                                            🔐 Checkpoint:{" "}
                                            {
                                                item.checkpointId
                                            }
                                        </div>
                                    )}

                                    {item.checkpointCommitHash && (
                                        <div
                                            style={{
                                                marginTop:
                                                    "3px",
                                                fontSize:
                                                    "11px",
                                                color:
                                                    "#6b7280"
                                            }}
                                        >
                                            Git Commit:{" "}
                                            {
                                                item.checkpointCommitHash
                                            }
                                        </div>
                                    )}

                                    {item.changedFiles &&
                                        item.changedFiles.length >
                                            0 && (
                                            <div
                                                style={{
                                                    marginTop:
                                                        "4px",
                                                    fontSize:
                                                        "11px"
                                                }}
                                            >
                                                <strong>
                                                    Changed Files:
                                                </strong>

                                                {item.changedFiles.map(
                                                    (
                                                        file,
                                                        fileIndex
                                                    ) => (
                                                        <div
                                                            key={`${file}-${fileIndex}`}
                                                        >
                                                            📄{" "}
                                                            {
                                                                file
                                                            }
                                                        </div>
                                                    )
                                                )}
                                            </div>
                                        )}

                                    {item.rollbackStatus && (
                                        <div
                                            style={{
                                                marginTop:
                                                    "4px",
                                                fontSize:
                                                    "11px",
                                                fontWeight:
                                                    "600"
                                            }}
                                        >
                                            ↩️ Rollback:{" "}
                                            {
                                                item.rollbackStatus
                                            }
                                        </div>
                                    )}

                                </div>
                            )
                        )}

                    </div>

                </div>
                                            )
                                        )}

                                    </div>
                                )}

                            </div>

                        </div>

                    ) : (

                        /* HIDDEN PANEL BAR */

                        <button
                            onClick={() =>
                                setIsCodeAgentPanelOpen(
                                    true
                                )
                            }
                            style={{
                                width: "100%",
                                height: "34px",
                                border:
                                    "1px solid #d1d5db",
                                borderRadius: "8px",
                                background: "#f9fafb",
                                color: "#4b5563",
                                cursor: "pointer",
                                fontSize: "12px",
                                textAlign: "left",
                                padding: "0 12px"
                            }}
                        >
                            🤖 Code Agent{" "}
                            <span
                                style={{
                                    color: "#9ca3af"
                                }}
                            >
                                — Show
                            </span>
                        </button>
                    )}

                </div>
            )}

            {/* =================================
                CHAT MESSAGES
            ================================= */}

        <div
    ref={chatMessagesRef}
    style={{
        flex: 1,
        minHeight: 0,
        width: "100%",
        maxWidth: "900px",
        margin: "0 auto 10px",
        overflowY: "auto",
        padding: "20px 28px 40px 10px",
        boxSizing: "border-box",
        border: "none",
        scrollbarWidth: "thin",
        position: "relative"
    }}
>

    {/* =================================
    QUESTION NAVIGATION RAIL
================================= */}

<div
    style={{
        position: "absolute",
        top: "18px",
        right: "7px",
        bottom: "28px",
        width: "16px",
        display: "flex",
        justifyContent: "center",
        pointerEvents: "none",
        zIndex: 5
    }}
>
    <div
        style={{
            width: "2px",
            height: "100%",
            background: "#e5e7eb",
            borderRadius: "2px"
        }}
    />
</div>

                {messages.map((msg, index) => (

                    <div
                        key={index}
                        ref={element => {
                            messageRefs.current[index] =
                                element;
                        }}
                        style={{
                            position: "relative",
                            width: "100%"
                        }}
                    >

<ChatMessage
    role={msg.role}
    content={msg.content}
    documentFiles={msg.documentFiles}
/>

                 {msg.role === "USER" && (
    <div
        onClick={() => scrollToMessage(index)}
        onMouseEnter={() =>
            setHoveredMessageIndex(index)
        }
        onMouseLeave={() =>
            setHoveredMessageIndex(null)
        }
        style={{
            position: "absolute",
            right: "-22px",
            top: "50%",
            transform: "translateY(-50%)",
            width: "18px",
            height: "18px",
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            cursor: "pointer",
            zIndex: 10
        }}
        title={msg.content}
    >
        <div
            style={{
                width:
                    hoveredMessageIndex === index
                        ? "15px"
                        : "11px",
                height: "2px",
                borderRadius: "2px",
                background:
                    hoveredMessageIndex === index
                        ? "#111827"
                        : "#bfc3c8",
                transition: "all 0.15s ease"
            }}
        />

        {hoveredMessageIndex === index && (
            <div
                style={{
                    position: "absolute",
                    right: "24px",
                    top: "50%",
                    transform:
                        "translateY(-50%)",
                    width: "220px",
                    maxHeight: "44px",
                    padding: "7px 10px",
                    background: "#111827",
                    color: "#ffffff",
                    borderRadius: "7px",
                    fontSize: "12px",
                    lineHeight: "1.4",
                    boxShadow:
                        "0 6px 18px rgba(0,0,0,0.22)",
                    overflow: "hidden",
                    display: "-webkit-box",
                    WebkitLineClamp: 2,
                    WebkitBoxOrient: "vertical",
                    wordBreak: "break-word",
                    zIndex: 50
                }}
            >
                {msg.content?.length > 90
                    ? `${msg.content.substring(
                          0,
                          90
                      )}...`
                    : msg.content}
            </div>
        )}
    </div>
)}

                    </div>
                ))}

                {/* AI THINKING */}

                {isSending && (

                    <div
                        style={{
                            display: "flex",
                            justifyContent:
                                "flex-start",
                            marginBottom: "18px"
                        }}
                    >

                        <div
                            style={{
                                padding:
                                    "10px 14px",
                                color: "#6b7280",
                                fontSize: "14px",
                                fontStyle: "italic"
                            }}
                        >
                            AI is thinking{" "}
                            {thinkingDots}
                        </div>

                    </div>
                )}

            </div>

            {/* SELECTED IMAGE */}

            {selectedImage && (

                <div
                    style={{
                        flexShrink: 0,
                        width: "100%",
                        maxWidth: "900px",
                        margin: "0 auto 8px",
                        display: "flex",
                        alignItems: "center"
                    }}
                >

                    <div
                        style={{
                            display: "inline-flex",
                            alignItems: "center",
                            gap: "8px",
                            padding: "7px 11px",
                            border:
                                "1px solid #d1d5db",
                            borderRadius: "10px",
                            background: "#f9fafb",
                            fontSize: "13px",
                            maxWidth: "100%"
                        }}
                    >

                        <span>
                            📎
                        </span>

                        <span
                            style={{
                                maxWidth: "300px",
                                overflow: "hidden",
                                textOverflow:
                                    "ellipsis",
                                whiteSpace:
                                    "nowrap"
                            }}
                        >
                            {selectedImage.name}
                        </span>

                        <span
                            style={{
                                color: "#6b7280"
                            }}
                        >
                            {isAnalyzingImage
                                ? "Analyzing..."
                                : "Ready"}
                        </span>

                    </div>

                </div>
            )}

{selectedDocumentFiles.length > 0 && (
    <div
        style={{
            display: "flex",
            flexWrap: "wrap",
            gap: "8px",
            marginBottom: "8px"
        }}
    >
        {selectedDocumentFiles.map(
            document => (
                <div
                    key={document.id}
                    style={{
                        display: "flex",
                        alignItems: "center",
                        gap: "8px",
                        padding: "7px 11px",
                        border: "1px solid #d1d5db",
                        borderRadius: "10px",
                        background: "#f9fafb",
                        fontSize: "13px",
                        maxWidth: "100%"
                    }}
                >
                    <span>📎</span>

                    <span
                        style={{
                            maxWidth: "300px",
                            overflow: "hidden",
                            textOverflow: "ellipsis",
                            whiteSpace: "nowrap"
                        }}
                    >
                        {document.name}
                    </span>

                    <span
                        style={{
                            color: "#6b7280"
                        }}
                    >
                        Ready
                    </span>
                </div>
            )
        )}
    </div>
)}

            {/* PREPARED CODE EDIT REVIEW */}

            {preparedCodeEdit && preparedCodeEdit.filePath && (
                <div
                    style={{
                        flexShrink: 0,
                        width: "100%",
                        maxWidth: "900px",
                        margin: "0 auto 10px",
                        padding: "12px 14px",
                        border: "1px solid #d1d5db",
                        borderRadius: "12px",
                        background: "#f9fafb",
                        boxSizing: "border-box",
                        boxShadow: "0 1px 4px rgba(0,0,0,0.06)"
                    }}
                >
                    <div
                        style={{
                            display: "flex",
                            justifyContent: "space-between",
                            alignItems: "center",
                            flexWrap: "wrap",
                            gap: "8px",
                            marginBottom: "8px"
                        }}
                    >
                        <div style={{ fontSize: "14px", fontWeight: 600, color: "#111827" }}>
                            Prepared Edit: {preparedCodeEdit.filePath}
                            {preparedCodeEdit.projectName ? ` (${preparedCodeEdit.projectName})` : ""}
                        </div>
                        <div style={{ fontSize: "12px", color: "#92400e", background: "#fef3c7", padding: "3px 8px", borderRadius: "6px" }}>
                            Review required — no files will be changed until you approve this edit.
                        </div>
                    </div>

                    {preparedCodeEditRequest && (
                        <div style={{ fontSize: "13px", color: "#374151", marginBottom: "6px" }}>
                            <strong>Request:</strong> {preparedCodeEditRequest}
                        </div>
                    )}

                    {preparedCodeEdit.diffSummary && (
                        <div style={{ fontSize: "13px", color: "#4b5563", marginBottom: "8px" }}>
                            <strong>Summary:</strong> {preparedCodeEdit.diffSummary}
                        </div>
                    )}

                    <div
                        style={{
                            display: "grid",
                            gridTemplateColumns: "repeat(auto-fit, minmax(280px, 1fr))",
                            gap: "10px",
                            marginBottom: "10px"
                        }}
                    >
                        <div>
                            <div style={{ fontSize: "12px", fontWeight: 600, color: "#4b5563", marginBottom: "4px" }}>
                                Original
                            </div>
                            <pre
                                style={{
                                    margin: 0,
                                    padding: "8px 10px",
                                    maxHeight: "220px",
                                    overflow: "auto",
                                    whiteSpace: "pre-wrap",
                                    overflowWrap: "anywhere",
                                    background: "#ffffff",
                                    border: "1px solid #e5e7eb",
                                    borderRadius: "8px",
                                    fontSize: "12px",
                                    lineHeight: "1.45"
                                }}
                            >
                                {preparedCodeEdit.originalContent ?? ""}
                            </pre>
                        </div>

                        <div>
                            <div style={{ fontSize: "12px", fontWeight: 600, color: "#4b5563", marginBottom: "4px" }}>
                                Proposed
                            </div>
                            <pre
                                style={{
                                    margin: 0,
                                    padding: "8px 10px",
                                    maxHeight: "220px",
                                    overflow: "auto",
                                    whiteSpace: "pre-wrap",
                                    overflowWrap: "anywhere",
                                    background: "#ffffff",
                                    border: "1px solid #e5e7eb",
                                    borderRadius: "8px",
                                    fontSize: "12px",
                                    lineHeight: "1.45"
                                }}
                            >
                                {preparedCodeEdit.correctedContent ?? ""}
                            </pre>
                        </div>
                    </div>

                    <div style={{ display: "flex", justifyContent: "flex-end", gap: "8px" }}>
                        <button
                            type="button"
                            onClick={handleRejectPreparedEdit}
                            disabled={isApplyingPreparedCodeEdit}
                            style={{
                                padding: "7px 14px",
                                borderRadius: "8px",
                                border: "1px solid #d1d5db",
                                background: "#ffffff",
                                color: "#111827",
                                fontSize: "13px",
                                fontWeight: 500,
                                cursor: isApplyingPreparedCodeEdit ? "not-allowed" : "pointer",
                                opacity: isApplyingPreparedCodeEdit ? 0.6 : 1
                            }}
                        >
                            Reject
                        </button>
                        <button
                            type="button"
                            onClick={handleApprovePreparedEdit}
                            disabled={isApplyingPreparedCodeEdit}
                            style={{
                                padding: "7px 14px",
                                borderRadius: "8px",
                                border: "none",
                                background: "#111827",
                                color: "#ffffff",
                                fontSize: "13px",
                                fontWeight: 500,
                                cursor: isApplyingPreparedCodeEdit ? "not-allowed" : "pointer",
                                opacity: isApplyingPreparedCodeEdit ? 0.6 : 1
                            }}
                        >
                            {isApplyingPreparedCodeEdit ? "Applying..." : "Approve & Apply"}
                        </button>
                    </div>
                </div>
            )}

            {/* CHAT INPUT */}

            <div
                style={{
                    flexShrink: 0,
                    width: "100%",
                    maxWidth: "900px",
                    margin: "0 auto 10px",
                    display: "flex",
                    gap: "8px",
                    alignItems: "center",
                    padding: "5px 7px",
                    border:
                        "1px solid #d1d5db",
                    borderRadius: "28px",
                    background: "#ffffff",
                    boxSizing: "border-box",
                    boxShadow:
                        "0 1px 4px rgba(0,0,0,0.08)"
                }}
            >

                {/* TEXTAREA */}

                <textarea
                    ref={messageInputRef}
                    style={{
                        flex: 1,
                        minWidth: 0,
                        minHeight: "46px",
                        maxHeight: "150px",
                        padding: "10px 12px",
                        fontSize: "15px",
                        border: "none",
                        borderRadius: "20px",
                        outline: "none",
                        resize: "none",
                        boxSizing: "border-box",
                        background:
                            "transparent",
                        fontFamily: "inherit",
                        lineHeight: "1.4",
                        overflowY: "auto"
                    }}
                    onFocus={e => {
                        e.currentTarget.parentElement.style.border =
                            "1px solid #9ca3af";
                    }}
                    onBlur={e => {
                        e.currentTarget.parentElement.style.border =
                            "1px solid #d1d5db";
                    }}
                    value={message}
                    onChange={e => {

                        setMessage(
                            e.target.value
                        );

                        // Typing = user activity
                        // Code Agent ka idle timer reset
                        if (
                            codeAgentRunningRef.current
                        ) {
                            startCodeAgentIdleTimer();
                        }

                        e.target.style.height =
                            "auto";

                        e.target.style.height =
                            Math.min(
                                e.target.scrollHeight,
                                150
                            ) + "px";
                    }}
                    onKeyDown={handleKeyDown}
                    placeholder={
                        isListening
                            ? "Listening..."
                            : "Ask anything..."
                    }
                    rows={1}
                />

                {/* IMAGE */}

                <label
                    title="Attach image"
                    style={{
                        width: "40px",
                        height: "40px",
                        display: "flex",
                        alignItems: "center",
                        justifyContent:
                            "center",
                        cursor: "pointer",
                        border: "none",
                        borderRadius: "50%",
                        boxSizing: "border-box",
                        background:
                            "transparent",
                        fontSize: "18px",
                        flexShrink: 0
                    }}
                    onMouseEnter={e => {
                        e.currentTarget.style.background =
                            "#f3f4f6";
                    }}
                    onMouseLeave={e => {
                        e.currentTarget.style.background =
                            "transparent";
                    }}
                >
                    📎

               <input
    type="file"
    accept="image/*,.pdf,application/pdf"
    multiple
    onChange={
        handleDocumentSelect
    }
    style={{
        display: "none"
    }}
/>
                </label>

                {/* MIC */}

              <button
    title={
        isListening
            ? "Voice command mode is active. Say stop voice to stop."
            : "Start continuous voice command mode"
    }
    onClick={handleVoiceInput}
    style={{
        width: "40px",
        height: "40px",
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        cursor: "pointer",
        borderRadius: "50%",
        border: "none",
        background: isListening
            ? "#fee2e2"
            : "transparent",
        color: isListening
            ? "#dc2626"
            : "#111827",
        fontSize: "18px",
        boxSizing: "border-box",
        flexShrink: 0
    }}
    onMouseEnter={e => {

        if (!isListening) {
            e.currentTarget.style.background =
                "#f3f4f6";
        }

    }}
    onMouseLeave={e => {

        e.currentTarget.style.background =
            isListening
                ? "#fee2e2"
                : "transparent";

    }}
>
    {isListening ? "🛑" : "🎤"}
</button>

                <button
                    type="button"
                    data-testid="chat-memory-toggle"
                    aria-pressed={useMemory}
                    title={useMemory ? "Memory is enabled for this chat (click to disable)" : "Memory is disabled for this chat (click to enable)"}
                    onClick={() => setUseMemory((prev) => !prev)}
                    style={{
                        height: "34px",
                        padding: "0 10px",
                        display: "flex",
                        alignItems: "center",
                        gap: "5px",
                        cursor: "pointer",
                        borderRadius: "9999px",
                        border: useMemory ? "1px solid #059669" : "1px solid #cbd5e1",
                        background: useMemory ? "#ecfdf5" : "#f8fafc",
                        color: useMemory ? "#065f46" : "#475569",
                        fontSize: "12px",
                        fontWeight: 600,
                        flexShrink: 0
                    }}
                >
                    <span>{useMemory ? "Memory: ON" : "Memory: OFF"}</span>
                </button>


                {/* SEND */}

                <button
                    title="Send message"
                    onClick={handleSend}
                   disabled={
    !message.trim() ||
    isSending ||
    isPreparingCodeEdit ||
    isApplyingPreparedCodeEdit
}
                    style={{
                        width: "40px",
                        height: "40px",
                        display: "flex",
                        alignItems:
                            "center",
                        justifyContent:
                            "center",
                        cursor:
                            message.trim() &&
                            !isSending
                                ? "pointer"
                                : "not-allowed",
                        borderRadius: "50%",
                        border: "none",
                        background:
                            message.trim() &&
                            !isSending
                                ? "#111827"
                                : "#d1d5db",
                        color: "#ffffff",
                        fontSize: "20px",
                        fontWeight: "600",
                        boxSizing:
                            "border-box",
                        transition:
                            "background 0.15s, transform 0.15s",
                        flexShrink: 0
                    }}
                    onMouseEnter={e => {

                        if (
                            message.trim() &&
                            !isSending
                        ) {

                            e.currentTarget.style.background =
                                "#1f2937";

                            e.currentTarget.style.transform =
                                "scale(1.05)";
                        }
                    }}
                    onMouseLeave={e => {

                        e.currentTarget.style.background =
                            message.trim() &&
                            !isSending
                                ? "#111827"
                                : "#d1d5db";

                        e.currentTarget.style.transform =
                            "scale(1)";
                    }}
                >
                    ↑
                </button>

            </div>

        </div>
    );
}

export default ChatBox;