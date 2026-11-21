import {
    getConversations,
    renameConversation,
    deleteConversation,
    pinConversation,
    unpinConversation
} from "../services/chatService";

import {
    useEffect,
    useState
} from "react";


function Sidebar({ handleNewChat }) {

    // =========================================
    // SIDEBAR STATE
    // =========================================

    const [conversations, setConversations] =
        useState([]);

    const [activeConversationId, setActiveConversationId] =
        useState(null);

    const [openMenuId, setOpenMenuId] =
        useState(null);

    const [hoveredConversationId, setHoveredConversationId] =
        useState(null);


    // =========================================
    // RENAME CONVERSATION
    // =========================================

    const handleRename = async (
        conversationId,
        currentTitle
    ) => {

        const newTitle =
            window.prompt(
                "Enter new conversation title:",
                currentTitle
            );


        if (
            !newTitle ||
            !newTitle.trim()
        ) {
            return;
        }


        try {

            await renameConversation(
                conversationId,
                newTitle.trim()
            );


            setOpenMenuId(
                null
            );


            await loadConversations();

        } catch (error) {

            console.error(
                "RENAME CONVERSATION ERROR =",
                error
            );

        }

    };


    // =========================================
    // DELETE CONVERSATION
    // =========================================

    const handleDelete = async (
        conversationId
    ) => {

        const confirmed =
            window.confirm(
                "Delete this conversation?"
            );


        if (!confirmed) {
            return;
        }


        try {

            await deleteConversation(
                conversationId
            );


            setConversations(
                prev =>
                    prev.filter(
                        conversation =>
                            conversation.id !==
                            conversationId
                    )
            );


            setOpenMenuId(
                null
            );


            if (
                activeConversationId ===
                conversationId
            ) {

                setActiveConversationId(
                    null
                );


                window.dispatchEvent(
                    new Event(
                        "aiforge-new-chat"
                    )
                );

            }

        } catch (error) {

            console.error(
                "DELETE CONVERSATION ERROR =",
                error
            );

        }

    };


    // =========================================
    // PIN / UNPIN
    // =========================================

    const handlePinToggle = async (
        conversation
    ) => {

        try {

            if (
                conversation.pinned
            ) {

                await unpinConversation(
                    conversation.id
                );

            } else {

                await pinConversation(
                    conversation.id
                );

            }


            setOpenMenuId(
                null
            );


            await loadConversations();

        } catch (error) {

            console.error(
                "PIN TOGGLE ERROR =",
                error
            );

        }

    };


    // =========================================
    // LOAD CONVERSATIONS
    // =========================================

    const loadConversations =
        async () => {

            try {

                const data =
                    await getConversations();


                console.log(
                    "CONVERSATIONS WITH PROJECTS =",
                    data
                );


                const sortedConversations =
                    Array.isArray(data)
                        ? [...data].sort(
                            (a, b) => {

                                if (
                                    a.pinned &&
                                    !b.pinned
                                ) {

                                    return -1;

                                }


                                if (
                                    !a.pinned &&
                                    b.pinned
                                ) {

                                    return 1;

                                }


                                return 0;

                            }
                        )
                        : [];


                setConversations(
                    sortedConversations
                );

            } catch (error) {

                console.error(
                    "Failed to load conversations:",
                    error
                );

            }

        };


    // =========================================
    // INITIAL LOAD + REFRESH + NEW CHAT
    // =========================================

    useEffect(() => {

        loadConversations();


        const handleRefresh =
            () => {

                loadConversations();

            };


        const handleNewChatEvent =
            () => {

                setActiveConversationId(
                    null
                );

                setOpenMenuId(
                    null
                );

                setHoveredConversationId(
                    null
                );

            };


        window.addEventListener(
            "aiforge-refresh-conversations",
            handleRefresh
        );


        window.addEventListener(
            "aiforge-new-chat",
            handleNewChatEvent
        );


        return () => {

            window.removeEventListener(
                "aiforge-refresh-conversations",
                handleRefresh
            );


            window.removeEventListener(
                "aiforge-new-chat",
                handleNewChatEvent
            );

        };

    }, []);


    // =========================================
    // CLOSE OPEN MENU WHEN CLICKING ELSEWHERE
    // =========================================

    useEffect(() => {

        const handleDocumentClick = (
            event
        ) => {

            if (
                !event.target.closest(
                    "[data-conversation-menu]"
                )
            ) {

                setOpenMenuId(
                    null
                );

            }

        };


        document.addEventListener(
            "click",
            handleDocumentClick
        );


        return () => {

            document.removeEventListener(
                "click",
                handleDocumentClick
            );

        };

    }, []);


    // =========================================
    // OPEN CONVERSATION
    // =========================================

    const handleConversationClick = (
        conversation
    ) => {

        setActiveConversationId(
            conversation.id
        );


        setOpenMenuId(
            null
        );


        window.dispatchEvent(
            new CustomEvent(
                "aiforge-load-conversation",
                {
                    detail: {

                        conversationId:
                            conversation.id,

                        selectedProjectId:
                            conversation.selectedProjectId

                    }
                }
            )
        );

    };


    // =========================================
    // UI
    // =========================================

    return (

        <aside
            style={{
                width: "230px",
                height: "100vh",
                background: "#111827",
                color: "white",
                padding: "14px 10px",
                boxSizing: "border-box",
                display: "flex",
                flexDirection: "column",
                flexShrink: 0,
                overflow: "hidden",
                position: "relative"
            }}
        >

            {/* =================================
                LOGO
            ================================= */}

            <div
                style={{
                    padding:
                        "8px 8px 14px",
                    fontSize:
                        "22px",
                    fontWeight:
                        "700",
                    color:
                        "#ffffff",
                    textAlign:
                        "left"
                }}
            >

                AIForge

            </div>


            {/* =================================
                NEW CHAT
            ================================= */}

            <button
                onClick={() => {

                    setActiveConversationId(
                        null
                    );

                    setOpenMenuId(
                        null
                    );

                    setHoveredConversationId(
                        null
                    );

                    handleNewChat();

                }}
                onMouseEnter={e => {

                    e.currentTarget.style.background =
                        "#374151";

                }}
                onMouseLeave={e => {

                    e.currentTarget.style.background =
                        "#1f2937";

                }}
                style={{
                    width:
                        "100%",
                    padding:
                        "10px 12px",
                    marginBottom:
                        "10px",
                    border:
                        "1px solid #374151",
                    borderRadius:
                        "8px",
                    background:
                        "#1f2937",
                    color:
                        "#ffffff",
                    cursor:
                        "pointer",
                    fontSize:
                        "14px",
                    fontWeight:
                        "500",
                    textAlign:
                        "left",
                    transition:
                        "background 0.15s"
                }}
            >

                + New Chat

            </button>


            {/* =================================
                CHATS HEADING
            ================================= */}

            <div
                style={{
                    flexShrink: 0,
                    fontSize:
                        "11px",
                    fontWeight:
                        "600",
                    color:
                        "#9ca3af",
                    padding:
                        "6px 8px",
                    marginBottom:
                        "2px",
                    textTransform:
                        "uppercase",
                    letterSpacing:
                        "0.5px"
                }}
            >

                Chats

            </div>


            {/* =================================
                CONVERSATION LIST
            ================================= */}

            <div
                style={{
                    flex: 1,
                    minHeight: 0,
                    overflowY:
                        "auto",
                    overflowX:
                        "hidden",
                    paddingRight:
                        "3px",
                    marginTop:
                        "2px",
                    scrollbarWidth:
                        "thin"
                }}
            >

                {
                    conversations.map(
                        conversation => (

                            <div
                                key={
                                    conversation.id
                                }
                                onMouseEnter={() =>
                                    setHoveredConversationId(
                                        conversation.id
                                    )
                                }
                                onMouseLeave={() =>
                                    setHoveredConversationId(
                                        null
                                    )
                                }
                                style={{
                                    position:
                                        "relative",
                                    marginBottom:
                                        "3px"
                                }}
                            >

                                {/* =================================
                                    CONVERSATION ITEM
                                ================================= */}

                                <div
                                    onClick={() =>
                                        handleConversationClick(
                                            conversation
                                        )
                                    }
                                    style={{
                                        minHeight:
                                            "38px",
                                        padding:
                                            "7px 8px",
                                        paddingRight:
                                            "38px",
                                        cursor:
                                            "pointer",
                                        background:
                                            activeConversationId ===
                                            conversation.id
                                                ? "#374151"
                                                : "transparent",
                                        border:
                                            activeConversationId ===
                                            conversation.id
                                                ? "1px solid #4b5563"
                                                : "1px solid transparent",
                                        borderRadius:
                                            "7px",
                                        boxSizing:
                                            "border-box",
                                        display:
                                            "flex",
                                        alignItems:
                                            "center",
                                        transition:
                                            "background 0.15s, border 0.15s"
                                    }}
                                    onMouseEnter={e => {

                                        setHoveredConversationId(
                                            conversation.id
                                        );


                                        if (
                                            activeConversationId !==
                                            conversation.id
                                        ) {

                                            e.currentTarget.style.background =
                                                "#2d3748";

                                        }

                                    }}
                                    onMouseLeave={e => {

                                        setHoveredConversationId(
                                            null
                                        );


                                        if (
                                            activeConversationId !==
                                            conversation.id
                                        ) {

                                            e.currentTarget.style.background =
                                                "transparent";

                                        }

                                    }}
                                >

                                    {/* TITLE */}

                                    <span
                                        title={
                                            conversation.title ||
                                            "New conversation"
                                        }
                                        style={{
                                            display:
                                                "block",
                                            width:
                                                "100%",
                                            overflow:
                                                "hidden",
                                            textOverflow:
                                                "ellipsis",
                                            whiteSpace:
                                                "nowrap",
                                            fontSize:
                                                "13px"
                                        }}
                                    >

                                        {
                                            conversation.pinned && (

                                                <span
                                                    style={{
                                                        marginRight:
                                                            "6px",
                                                        fontSize:
                                                            "11px"
                                                    }}
                                                >
                                                    📌
                                                </span>

                                            )
                                        }


                                        {
                                            conversation.title ||
                                            "New conversation"
                                        }

                                    </span>

                                </div>


                                {/* =================================
                                    THREE DOT MENU
                                ================================= */}

                                <div
                                    data-conversation-menu
                                    style={{
                                        position:
                                            "absolute",
                                        right:
                                            "5px",
                                        top:
                                            "4px"
                                    }}
                                >

                                    <button
                                        onClick={e => {

                                            e.stopPropagation();


                                            setOpenMenuId(
                                                openMenuId ===
                                                conversation.id
                                                    ? null
                                                    : conversation.id
                                            );

                                        }}
                                        style={{
                                            width:
                                                "30px",
                                            height:
                                                "30px",
                                            border:
                                                "none",
                                            borderRadius:
                                                "6px",
                                            background:
                                                openMenuId ===
                                                conversation.id
                                                    ? "#374151"
                                                    : "transparent",
                                            color:
                                                "#d1d5db",
                                            cursor:
                                                "pointer",
                                            fontSize:
                                                "20px",
                                            lineHeight:
                                                "20px",
                                            opacity:
                                                hoveredConversationId ===
                                                    conversation.id ||
                                                openMenuId ===
                                                    conversation.id
                                                    ? 1
                                                    : 0,
                                            transition:
                                                "opacity 0.15s, background 0.15s"
                                        }}
                                        title="Conversation options"
                                    >

                                        ⋯

                                    </button>


                                    {/* =================================
                                        MENU
                                    ================================= */}

                                    {
                                        openMenuId ===
                                        conversation.id && (

                                            <div
                                                style={{
                                                    position:
                                                        "absolute",
                                                    top:
                                                        "34px",
                                                    right:
                                                        "0",
                                                    width:
                                                        "145px",
                                                    background:
                                                        "#ffffff",
                                                    color:
                                                        "#111827",
                                                    border:
                                                        "1px solid #d1d5db",
                                                    borderRadius:
                                                        "8px",
                                                    boxShadow:
                                                        "0 8px 20px rgba(0,0,0,0.25)",
                                                    padding:
                                                        "5px",
                                                    zIndex:
                                                        100
                                                }}
                                            >

                                                {/* RENAME */}

                                                <button
                                                    onClick={e => {

                                                        e.stopPropagation();


                                                        handleRename(
                                                            conversation.id,
                                                            conversation.title
                                                        );

                                                    }}
                                                    style={{
                                                        width:
                                                            "100%",
                                                        border:
                                                            "none",
                                                        background:
                                                            "transparent",
                                                        color:
                                                            "#111827",
                                                        textAlign:
                                                            "left",
                                                        padding:
                                                            "8px 9px",
                                                        borderRadius:
                                                            "6px",
                                                        cursor:
                                                            "pointer",
                                                        fontSize:
                                                            "13px"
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

                                                    ✏️ Rename

                                                </button>


                                                {/* PIN / UNPIN */}

                                                <button
                                                    onClick={e => {

                                                        e.stopPropagation();


                                                        handlePinToggle(
                                                            conversation
                                                        );

                                                    }}
                                                    style={{
                                                        width:
                                                            "100%",
                                                        border:
                                                            "none",
                                                        background:
                                                            "transparent",
                                                        color:
                                                            "#111827",
                                                        textAlign:
                                                            "left",
                                                        padding:
                                                            "8px 9px",
                                                        borderRadius:
                                                            "6px",
                                                        cursor:
                                                            "pointer",
                                                        fontSize:
                                                            "13px"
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

                                                    {
                                                        conversation.pinned
                                                            ? "📌 Unpin"
                                                            : "📍 Pin"
                                                    }

                                                </button>


                                                {/* DELETE */}

                                                <button
                                                    onClick={e => {

                                                        e.stopPropagation();


                                                        handleDelete(
                                                            conversation.id
                                                        );

                                                    }}
                                                    style={{
                                                        width:
                                                            "100%",
                                                        border:
                                                            "none",
                                                        background:
                                                            "transparent",
                                                        color:
                                                            "#dc2626",
                                                        textAlign:
                                                            "left",
                                                        padding:
                                                            "8px 9px",
                                                        borderRadius:
                                                            "6px",
                                                        cursor:
                                                            "pointer",
                                                        fontSize:
                                                            "13px"
                                                    }}
                                                    onMouseEnter={e => {

                                                        e.currentTarget.style.background =
                                                            "#fef2f2";

                                                    }}
                                                    onMouseLeave={e => {

                                                        e.currentTarget.style.background =
                                                            "transparent";

                                                    }}
                                                >

                                                    🗑️ Delete

                                                </button>

                                            </div>

                                        )
                                    }

                                </div>

                            </div>

                        )
                    )
                }

            </div>

        </aside>

    );

}


export default Sidebar;