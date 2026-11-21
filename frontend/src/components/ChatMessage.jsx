import { useEffect, useRef, useState } from "react";


function ChatMessage({
    role,
    content,
    documentFiles
}) {

    const [isSpeaking, setIsSpeaking] =
        useState(false);

    const [isPaused, setIsPaused] =
        useState(false);

    const [voices, setVoices] =
        useState([]);

    const utteranceRef =
        useRef(null);


    // ==========================================
    // REMOVE AI RESPONSE METADATA FROM UI
    // ==========================================

    const cleanDisplayContent = (text) => {

        if (!text) {
            return "";
        }

        return text
            .replace(
                /^\s*Language:\s*[^\n]*\n?/i,
                ""
            )
            .replace(
                /^\s*Script:\s*[^\n]*\n?/i,
                ""
            )
            .replace(
                /^\s*Style:\s*[^\n]*\n?/i,
                ""
            )
            .replace(
                /^\s*Decision Source:\s*[^\n]*\n?/i,
                ""
            )
            .trim();

    };


    const displayContent =
        cleanDisplayContent(content);


    // ==========================================
    // LOAD AVAILABLE BROWSER VOICES
    // ==========================================

    useEffect(() => {

        const loadVoices = () => {

            const availableVoices =
                window.speechSynthesis.getVoices();

            console.log(
                "AVAILABLE VOICES =",
                availableVoices
            );

            setVoices(
                availableVoices
            );

        };


        loadVoices();


        window.speechSynthesis.addEventListener(
            "voiceschanged",
            loadVoices
        );


        return () => {

            window.speechSynthesis.removeEventListener(
                "voiceschanged",
                loadVoices
            );

        };

    }, []);


    // ==========================================
    // CLEAN MARKDOWN BEFORE SPEAKING
    // ==========================================

    const cleanTextForSpeech = (text) => {

        if (!text) {
            return "";
        }

        return text

            // Remove code blocks
            .replace(
                /```[\s\S]*?```/g,
                " "
            )

            // Markdown links
            .replace(
                /\[([^\]]+)\]\(([^)]+)\)/g,
                "$1"
            )

            // Remove raw URLs
            .replace(
                /https?:\/\/\S+/g,
                ""
            )

            // Remove markdown bold
            .replace(
                /\*\*/g,
                ""
            )

            // Remove remaining *
            .replace(
                /\*/g,
                ""
            )

            // Remove markdown headings
            .replace(
                /#{1,6}\s*/g,
                ""
            )

            // Remove backticks
            .replace(
                /`/g,
                ""
            )

            // Remove bullet points
            .replace(
                /^\s*[-•]\s*/gm,
                ""
            )

            // Remove >
            .replace(
                /^\s*>\s*/gm,
                ""
            )

            // Convert multiple spaces/newlines
            .replace(
                /\s+/g,
                " "
            )

            .trim();

    };


    // ==========================================
    // START SPEAKING
    // ==========================================

    const handleSpeak = () => {

        console.log(
            "LISTEN CLICKED"
        );


        // Browser support check

        if (
            !("speechSynthesis" in window)
        ) {

            alert(
                "Text-to-speech is not supported in this browser."
            );

            return;

        }


        // Empty response check

        if (
            !displayContent ||
            !displayContent.trim()
        ) {

            console.log(
                "NO CONTENT TO SPEAK"
            );

            return;

        }


        // Stop previous speech

        window.speechSynthesis.cancel();


        // ======================================
        // CLEAN TEXT
        // ======================================

        const cleanedText =
            cleanTextForSpeech(
                displayContent
            );


        console.log(
            "ORIGINAL TEXT =",
            displayContent
        );

        console.log(
            "CLEAN SPEECH TEXT =",
            cleanedText
        );


        if (!cleanedText) {

            console.log(
                "NO CLEAN TEXT AVAILABLE"
            );

            return;

        }


        // ======================================
        // CREATE SPEECH
        // ======================================

        const utterance =
            new SpeechSynthesisUtterance(
                cleanedText
            );


        // ======================================
        // SELECT BEST VOICE
        // ======================================

        /*
         * Priority:
         *
         * 1. Hindi India
         * 2. English India
         * 3. Any Hindi
         * 4. Any English
         * 5. First available voice
         */

        const selectedVoice =

            // Hindi India
            voices.find(
                voice =>
                    voice.lang
                        ?.toLowerCase() ===
                    "hi-in"
            )

            ||

            // English India
            voices.find(
                voice =>
                    voice.lang
                        ?.toLowerCase() ===
                    "en-in"
            )

            ||

            // Any Hindi
            voices.find(
                voice =>
                    voice.lang
                        ?.toLowerCase()
                        .startsWith("hi")
            )

            ||

            // Any English
            voices.find(
                voice =>
                    voice.lang
                        ?.toLowerCase()
                        .startsWith("en")
            )

            ||

            // Last fallback
            voices[0];


        // ======================================
        // APPLY VOICE
        // ======================================

        if (selectedVoice) {

            utterance.voice =
                selectedVoice;

            utterance.lang =
                selectedVoice.lang;


            console.log(
                "SELECTED VOICE =",
                selectedVoice.name
            );

            console.log(
                "SELECTED LANGUAGE =",
                selectedVoice.lang
            );

        } else {

            /*
             * Agar browser ne voice list
             * provide nahi ki
             */

            utterance.lang =
                "hi-IN";


            console.log(
                "NO VOICE FOUND - USING hi-IN"
            );

        }


        // ======================================
        // VOICE SETTINGS
        // ======================================

        utterance.rate =
            0.95;

        utterance.pitch =
            1;

        utterance.volume =
            1;


        // Save current utterance

        utteranceRef.current =
            utterance;


        // ======================================
        // SPEECH START EVENT
        // ======================================

        utterance.onstart = () => {

            console.log(
                "SPEECH STARTED"
            );

            setIsSpeaking(
                true
            );

            setIsPaused(
                false
            );

        };


        // ======================================
        // SPEECH END EVENT
        // ======================================

        utterance.onend = () => {

            console.log(
                "SPEECH ENDED"
            );

            setIsSpeaking(
                false
            );

            setIsPaused(
                false
            );

            utteranceRef.current =
                null;

        };


        // ======================================
        // SPEECH ERROR
        // ======================================

        utterance.onerror = (
            event
        ) => {

            console.log(
                "SPEECH ERROR =",
                event.error
            );

            console.log(
                "SPEECH ERROR EVENT =",
                event
            );

            setIsSpeaking(
                false
            );

            setIsPaused(
                false
            );

            utteranceRef.current =
                null;

        };


        // ======================================
        // START SPEECH
        // ======================================

        setTimeout(
            () => {

                console.log(
                    "STARTING SPEECH..."
                );

                window.speechSynthesis.speak(
                    utterance
                );

            },
            100
        );

    };


    // ==========================================
    // PAUSE
    // ==========================================

    const handlePause = () => {

        console.log(
            "PAUSE CLICKED"
        );


        if (
            window.speechSynthesis.speaking &&
            !window.speechSynthesis.paused
        ) {

            window.speechSynthesis.pause();

            setIsPaused(
                true
            );

        }

    };


    // ==========================================
    // RESUME
    // ==========================================

    const handleResume = () => {

        console.log(
            "RESUME CLICKED"
        );


        if (
            window.speechSynthesis.paused
        ) {

            window.speechSynthesis.resume();

            setIsPaused(
                false
            );

        }

    };


    // ==========================================
    // STOP
    // ==========================================

    const handleStop = () => {

        console.log(
            "STOP CLICKED"
        );


        window.speechSynthesis.cancel();

        setIsSpeaking(
            false
        );

        setIsPaused(
            false
        );

        utteranceRef.current =
            null;

    };


    // ==========================================
    // UI
    // ==========================================

   return (

    <div
       style={{
    width: "100%",
    display: "flex",
    justifyContent:
        role === "USER"
            ? "flex-end"
            : "flex-start",
    marginBottom: "28px"
}}
    >

        <div
     style={{
    maxWidth:
        role === "USER"
            ? "80%"
            : "760px",
    width:
        role === "USER"
            ? "fit-content"
            : "100%",
    display: "flex",
    flexDirection: "column",
    alignItems:
        role === "USER"
            ? "flex-end"
            : "flex-start"
}}
        >

         


            {/* =================================
                MESSAGE BUBBLE
            ================================= */}

            {
    role === "USER" &&
    documentFiles &&
    documentFiles.length > 0 && (

        <div
            style={{
                display: "flex",
                flexDirection: "column",
                gap: "6px",
                alignItems: "flex-end",
                marginBottom: "6px"
            }}
        >

            {
                documentFiles.map(
                    document => (

                        <div
                            key={document.id}
                            style={{
                                display: "flex",
                                alignItems: "center",
                                gap: "8px",
                                padding: "7px 11px",
                                border:
                                    "1px solid #d1d5db",
                                borderRadius:
                                    "10px",
                                background:
                                    "#f9fafb",
                                fontSize: "13px",
                                maxWidth: "360px"
                            }}
                        >

                            <span>
                                📎
                            </span>

                            <span
                                style={{
                                    maxWidth: "260px",
                                    overflow: "hidden",
                                    textOverflow:
                                        "ellipsis",
                                    whiteSpace:
                                        "nowrap"
                                }}
                            >
                                {document.name}
                            </span>

                            <span
                                style={{
                                    color:
                                        "#6b7280"
                                }}
                            >
                                Ready
                            </span>

                        </div>

                    )
                )
            }

        </div>

    )
}

            <div
            style={{
    padding:
        role === "USER"
            ? "10px 14px"
            : "2px 0",
    borderRadius:
        role === "USER"
            ? "16px 16px 4px 16px"
            : "0",
   background:
    role === "USER"
        ? "#f3f4f6"
        : "transparent",
    color: "#111827",
    fontSize: "14px",
    lineHeight: "1.5",
    whiteSpace: "pre-wrap",
    wordBreak: "break-word"
}}
            >

                {
                    displayContent
                }

            </div>


            {/* =================================
                AI VOICE CONTROLS
            ================================= */}

            {
                role === "AI" && (

                    <div
                        style={{
                            marginTop: "7px"
                        }}
                    >

                        {
                            !isSpeaking && (

                                <button
                                    onClick={
                                        handleSpeak
                                    }
                                    style={{
                                        padding:
                                            "5px 9px",
                                        fontSize:
                                            "12px",
                                        cursor:
                                            "pointer",
                                        border:
                                            "1px solid #d1d5db",
                                        borderRadius:
                                            "7px",
                                        background:
                                            "#ffffff"
                                    }}
                                >

                                    🔊 Listen

                                </button>

                            )
                        }


                        {
                            isSpeaking &&
                            !isPaused && (

                                <button
                                    onClick={
                                        handlePause
                                    }
                                    style={{
                                        padding:
                                            "5px 9px",
                                        fontSize:
                                            "12px",
                                        cursor:
                                            "pointer",
                                        border:
                                            "1px solid #d1d5db",
                                        borderRadius:
                                            "7px",
                                        background:
                                            "#ffffff"
                                    }}
                                >

                                    ⏸ Pause

                                </button>

                            )
                        }


                        {
                            isSpeaking &&
                            isPaused && (

                                <button
                                    onClick={
                                        handleResume
                                    }
                                    style={{
                                        padding:
                                            "5px 9px",
                                        fontSize:
                                            "12px",
                                        cursor:
                                            "pointer",
                                        border:
                                            "1px solid #d1d5db",
                                        borderRadius:
                                            "7px",
                                        background:
                                            "#ffffff"
                                    }}
                                >

                                    ▶ Resume

                                </button>

                            )
                        }


                        {
                            isSpeaking && (

                                <button
                                    onClick={
                                        handleStop
                                    }
                                    style={{
                                        marginLeft:
                                            "6px",
                                        padding:
                                            "5px 9px",
                                        fontSize:
                                            "12px",
                                        cursor:
                                            "pointer",
                                        border:
                                            "1px solid #d1d5db",
                                        borderRadius:
                                            "7px",
                                        background:
                                            "#ffffff"
                                    }}
                                >

                                    ⏹ Stop

                                </button>

                            )
                        }


                        {
                            isSpeaking &&
                            !isPaused && (

                                <span
                                    style={{
                                        marginLeft:
                                            "8px",
                                        fontSize:
                                            "12px",
                                        color:
                                            "#6b7280"
                                    }}
                                >

                                    🔊 Speaking...

                                </span>

                            )
                        }


                        {
                            isPaused && (

                                <span
                                    style={{
                                        marginLeft:
                                            "8px",
                                        fontSize:
                                            "12px",
                                        color:
                                            "#6b7280"
                                    }}
                                >

                                    ⏸ Paused

                                </span>

                            )
                        }

                    </div>

                )
            }


        </div>

    </div>

);

}


export default ChatMessage;