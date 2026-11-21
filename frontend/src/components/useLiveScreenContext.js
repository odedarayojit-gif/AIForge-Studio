import { useCallback, useEffect, useRef, useState } from "react";

const SAMPLE_INTERVAL_MS = 1200;
const SAMPLE_WIDTH = 48;
const SAMPLE_HEIGHT = 27;
const CHANGE_AVERAGE_THRESHOLD = 10;
const CHANGE_PIXEL_THRESHOLD = 35;
const CHANGE_RATIO_THRESHOLD = 0.10;
const MAX_SCREEN_DIMENSION = 1600;
const JPEG_QUALITY = 0.72;
const POST_ANALYSIS_SETTLE_MS = 5000;

function getLuminanceSignature(video, canvasRef) {
    if (!video || !video.videoWidth || !video.videoHeight) {
        return null;
    }

    let canvas = canvasRef.current;

    if (!canvas) {
        canvas = document.createElement("canvas");
        canvas.width = SAMPLE_WIDTH;
        canvas.height = SAMPLE_HEIGHT;
        canvasRef.current = canvas;
    }

    const context = canvas.getContext("2d", {
        alpha: false,
        willReadFrequently: true
    });

    if (!context) {
        return null;
    }

    context.drawImage(
        video,
        0,
        0,
        SAMPLE_WIDTH,
        SAMPLE_HEIGHT
    );

    const pixels = context.getImageData(
        0,
        0,
        SAMPLE_WIDTH,
        SAMPLE_HEIGHT
    ).data;

    const signature = new Uint8Array(
        SAMPLE_WIDTH * SAMPLE_HEIGHT
    );

    for (let pixel = 0; pixel < signature.length; pixel++) {
        const offset = pixel * 4;
        const red = pixels[offset];
        const green = pixels[offset + 1];
        const blue = pixels[offset + 2];

        signature[pixel] = Math.round(
            red * 0.2126 +
            green * 0.7152 +
            blue * 0.0722
        );
    }

    return signature;
}

function compareSignatures(previous, current) {
    if (!previous || !current || previous.length !== current.length) {
        return {
            changed: true,
            averageDifference: 255,
            changedRatio: 1
        };
    }

    let totalDifference = 0;
    let changedPixels = 0;

    const regions = {
        left: { total: 0, changed: 0 },
        right: { total: 0, changed: 0 },
        top: { total: 0, changed: 0 },
        bottom: { total: 0, changed: 0 }
    };

    for (let index = 0; index < current.length; index++) {
        const difference = Math.abs(
            current[index] - previous[index]
        );

        const x = index % SAMPLE_WIDTH;
        const y = Math.floor(index / SAMPLE_WIDTH);

        totalDifference += difference;

        const isChanged =
            difference >= CHANGE_PIXEL_THRESHOLD;

        if (x < SAMPLE_WIDTH / 2) {
            regions.left.total++;
            if (isChanged) regions.left.changed++;
        } else {
            regions.right.total++;
            if (isChanged) regions.right.changed++;
        }

        if (y < SAMPLE_HEIGHT / 2) {
            regions.top.total++;
            if (isChanged) regions.top.changed++;
        } else {
            regions.bottom.total++;
            if (isChanged) regions.bottom.changed++;
        }

        if (isChanged) changedPixels++;
    }

    const averageDifference =
        totalDifference / current.length;

    const changedRatio =
        changedPixels / current.length;

    return {
        changed:
            averageDifference >= CHANGE_AVERAGE_THRESHOLD ||
            changedRatio >= CHANGE_RATIO_THRESHOLD,

        averageDifference,
        changedRatio,

        leftChangedRatio:
            regions.left.changed / regions.left.total,

        rightChangedRatio:
            regions.right.changed / regions.right.total,

        topChangedRatio:
            regions.top.changed / regions.top.total,

        bottomChangedRatio:
            regions.bottom.changed / regions.bottom.total
    };
}

function waitForVideoFrame(video, timeoutMs = 2500) {
    if (video.videoWidth > 0 && video.videoHeight > 0) {
        return Promise.resolve(true);
    }

    return new Promise(resolve => {
        let completed = false;

        const finish = value => {
            if (completed) {
                return;
            }

            completed = true;
            clearTimeout(timeoutId);
            video.removeEventListener("loadedmetadata", onReady);
            video.removeEventListener("loadeddata", onReady);
            resolve(value);
        };

        const onReady = () => {
            finish(video.videoWidth > 0 && video.videoHeight > 0);
        };

        const timeoutId = setTimeout(
            () => finish(false),
            timeoutMs
        );

        video.addEventListener("loadedmetadata", onReady, {
            once: true
        });
        video.addEventListener("loadeddata", onReady, {
            once: true
        });
    });
}

export default function useLiveScreenContext({
    isScreenSharing,
    screenVideoRef,
    screenStreamRef
}) {
    const contextRef = useRef({
        analysis: "",
        dirty: true,
        lastAnalyzedAt: 0,
        lastSampleSignature: null,
        changeDetectedAt: 0
    });

    const sampleCanvasRef = useRef(null);
    const previewUrlRef = useRef("");
    const [contextStatus, setContextStatus] = useState({
        hasContext: false,
        dirty: true,
        lastAnalyzedAt: null,
        changeDetectedAt: null,
        averageDifference: 0,
        changedRatio: 0
    });

    const updateStatus = useCallback(patch => {
        setContextStatus(previous => ({
            ...previous,
            ...patch
        }));
    }, []);

    const markScreenContextDirty = useCallback((reason = "screen-change") => {
        contextRef.current.dirty = true;
        contextRef.current.changeDetectedAt = Date.now();

        updateStatus({
            dirty: true,
            changeDetectedAt: contextRef.current.changeDetectedAt,
            changeReason: reason
        });
    }, [updateStatus]);

    const saveScreenContext = useCallback(analysis => {
        if (typeof analysis !== "string" || !analysis.trim()) {
            return;
        }

        const now = Date.now();

        contextRef.current.analysis = analysis.trim();
        contextRef.current.dirty = false;
        contextRef.current.lastAnalyzedAt = now;
        contextRef.current.changeDetectedAt = 0;

        updateStatus({
            hasContext: true,
            dirty: false,
            lastAnalyzedAt: now,
            changeDetectedAt: null
        });
    }, [updateStatus]);

    const getCachedScreenContext = useCallback(() => {
        return contextRef.current.analysis || "";
    }, []);

    const shouldRefreshScreenContext = useCallback((forceRefresh = false) => {
        return Boolean(
            forceRefresh ||
            contextRef.current.dirty ||
            !contextRef.current.analysis
        );
    }, []);

    const createScreenSnapshot = useCallback(async () => {
        const video = screenVideoRef.current;
        const stream = screenStreamRef.current;

        if (!video) {
            throw new Error("Screen video element is not available.");
        }

        if (!stream) {
            throw new Error("Screen stream is not available.");
        }

        const videoTrack = stream.getVideoTracks()[0];

        if (!videoTrack || videoTrack.readyState !== "live") {
            throw new Error("Screen video track is not live.");
        }

        const videoReady = await waitForVideoFrame(video);

        if (!videoReady) {
            throw new Error("Screen video frame is not ready.");
        }

        const sourceWidth = video.videoWidth;
        const sourceHeight = video.videoHeight;

        const scale = Math.min(
            1,
            MAX_SCREEN_DIMENSION / Math.max(sourceWidth, sourceHeight)
        );

        const width = Math.max(1, Math.round(sourceWidth * scale));
        const height = Math.max(1, Math.round(sourceHeight * scale));

        const canvas = document.createElement("canvas");
        canvas.width = width;
        canvas.height = height;

        const context = canvas.getContext("2d", {
            alpha: false
        });

        if (!context) {
            throw new Error("Could not create screen capture canvas.");
        }

        context.drawImage(video, 0, 0, width, height);

        const blob = await new Promise((resolve, reject) => {
            canvas.toBlob(
                result => {
                    if (result) {
                        resolve(result);
                    } else {
                        reject(
                            new Error("Could not encode the screen image.")
                        );
                    }
                },
                "image/jpeg",
                JPEG_QUALITY
            );
        });

        const file = new File(
            [blob],
            `screen-${Date.now()}.jpg`,
            { type: "image/jpeg" }
        );

        return {
            file,
            blob,
            width,
            height,
            sourceWidth,
            sourceHeight
        };
    }, [screenVideoRef, screenStreamRef]);

    const createPreviewUrl = useCallback(blob => {
        if (!(blob instanceof Blob)) {
            return "";
        }

        const nextUrl = URL.createObjectURL(blob);

        if (previewUrlRef.current) {
            URL.revokeObjectURL(previewUrlRef.current);
        }

        previewUrlRef.current = nextUrl;
        return nextUrl;
    }, []);

    const revokePreviewUrl = useCallback(() => {
        if (previewUrlRef.current) {
            URL.revokeObjectURL(previewUrlRef.current);
            previewUrlRef.current = "";
        }
    }, []);

    const resetScreenContext = useCallback(() => {
        contextRef.current = {
            analysis: "",
            dirty: true,
            lastAnalyzedAt: 0,
            lastSampleSignature: null,
            changeDetectedAt: 0
        };

        updateStatus({
            hasContext: false,
            dirty: true,
            lastAnalyzedAt: null,
            changeDetectedAt: null,
            averageDifference: 0,
            changedRatio: 0,
            changeReason: "reset"
        });

        revokePreviewUrl();
    }, [revokePreviewUrl, updateStatus]);

    useEffect(() => {
        if (!isScreenSharing) {
            contextRef.current.lastSampleSignature = null;
            return undefined;
        }

        let disposed = false;
        let sampling = false;

        const sampleScreen = () => {
            if (disposed || sampling) {
                return;
            }

            const video = screenVideoRef.current;
            const stream = screenStreamRef.current;

            if (!video || !stream) {
                return;
            }

            const track = stream.getVideoTracks()[0];

            if (!track || track.readyState !== "live") {
                return;
            }

            sampling = true;

            try {
                const signature = getLuminanceSignature(
                    video,
                    sampleCanvasRef
                );

                if (!signature) {
                    return;
                }

                const previous =
                    contextRef.current.lastSampleSignature;

                const comparison = compareSignatures(
                    previous,
                    signature
                );

                contextRef.current.lastSampleSignature = signature;

                if (previous && comparison.changed) {

    const recentlyAnalyzed =
        contextRef.current.lastAnalyzedAt > 0 &&
        Date.now() - contextRef.current.lastAnalyzedAt <
            POST_ANALYSIS_SETTLE_MS;

    if (recentlyAnalyzed) {

        console.log(
            "⏳ POST-ANALYSIS UI CHANGE IGNORED",
            comparison
        );

    } else if (!contextRef.current.dirty) {

        markScreenContextDirty("visual-change-detected");

        console.log(
            "🖥️ REAL SCREEN CHANGE DETECTED — CACHE MARKED STALE",
            comparison
        );
    }

    updateStatus({
        averageDifference: Number(
            comparison.averageDifference.toFixed(2)
        ),
        changedRatio: Number(
            comparison.changedRatio.toFixed(3)
        )
    });
}
            } catch (error) {
                console.warn(
                    "LIVE SCREEN CHANGE DETECTION FAILED =",
                    error
                );
            } finally {
                sampling = false;
            }
        };

        sampleScreen();

        const intervalId = setInterval(
            sampleScreen,
            SAMPLE_INTERVAL_MS
        );

        return () => {
            disposed = true;
            clearInterval(intervalId);
        };
    }, [
        isScreenSharing,
        screenVideoRef,
        screenStreamRef,
        markScreenContextDirty,
        updateStatus
    ]);

    useEffect(() => {
        return () => {
            revokePreviewUrl();
        };
    }, [revokePreviewUrl]);

    return {
        contextStatus,
        createScreenSnapshot,
        createPreviewUrl,
        revokePreviewUrl,
        getCachedScreenContext,
        shouldRefreshScreenContext,
        saveScreenContext,
        markScreenContextDirty,
        resetScreenContext
    };
}
