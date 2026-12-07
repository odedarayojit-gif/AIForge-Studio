export const MAX_SCREEN_FRAME_BYTES = 4 * 1024 * 1024;
export const MAX_SCREEN_FRAME_WIDTH = 1600;
export const MAX_SCREEN_FRAME_HEIGHT = 1000;

/**
 * Extracts a single JPEG frame on-demand from an already-authorized MediaStream.
 * Never requests getDisplayMedia, never persists frames, and always releases
 * temporary video/canvas resources in a finally block.
 */
export async function captureSingleFrameFromStream(stream, options = {}) {
    if (!stream || stream.active === false) {
        return {
            ok: false,
            errorStatus: "screen_share_unavailable",
            errorMessage: "Screen share MediaStream is missing or inactive."
        };
    }

    const tracks = typeof stream.getVideoTracks === "function" ? stream.getVideoTracks() : [];
    if (!Array.isArray(tracks) || tracks.length === 0) {
        return {
            ok: false,
            errorStatus: "screen_share_unavailable",
            errorMessage: "Screen share MediaStream has zero video tracks."
        };
    }

    const track = tracks[0];
    if (!track || track.readyState === "ended") {
        return {
            ok: false,
            errorStatus: "screen_share_unavailable",
            errorMessage: "Screen share video track has ended."
        };
    }

    const doc = options.document || (typeof document !== "undefined" ? document : null);
    if (!doc || typeof doc.createElement !== "function") {
        return {
            ok: false,
            errorStatus: "frame_encoding_failed",
            errorMessage: "Browser document/canvas environment is unavailable."
        };
    }

    const maxBytes = Number(options.maxBytes || MAX_SCREEN_FRAME_BYTES);
    const quality = Number(options.quality || 0.72);
    const video = doc.createElement("video");
    const canvas = doc.createElement("canvas");

    try {
        video.muted = true;
        video.playsInline = true;
        video.srcObject = stream;

        if (typeof video.play === "function") {
            try {
                await video.play();
            } catch {
                // Some environments populate videoWidth/Height without explicit play()
            }
        }

        if (!(video.videoWidth > 0 && video.videoHeight > 0)) {
            await new Promise((resolve) => {
                let settled = false;
                const done = () => {
                    if (!settled) {
                        settled = true;
                        resolve();
                    }
                };
                if (typeof video.addEventListener === "function") {
                    video.addEventListener("loadedmetadata", done, { once: true });
                }
                setTimeout(done, 400);
            });
        }

        const rawW = Number(video.videoWidth || 0);
        const rawH = Number(video.videoHeight || 0);
        if (!(rawW > 0 && rawH > 0)) {
            return {
                ok: false,
                errorStatus: "invalid_frame_dimensions",
                errorMessage: "Captured video dimensions are unavailable."
            };
        }

        const scale = Math.min(1, MAX_SCREEN_FRAME_WIDTH / rawW, MAX_SCREEN_FRAME_HEIGHT / rawH);
        const width = Math.max(1, Math.round(rawW * scale));
        const height = Math.max(1, Math.round(rawH * scale));

        canvas.width = width;
        canvas.height = height;
        const ctx = typeof canvas.getContext === "function" ? canvas.getContext("2d") : null;
        if (!ctx || typeof ctx.drawImage !== "function") {
            return {
                ok: false,
                errorStatus: "frame_encoding_failed",
                errorMessage: "Canvas 2D context is unavailable."
            };
        }

        ctx.drawImage(video, 0, 0, width, height);
        const dataUrl = typeof canvas.toDataURL === "function" ? canvas.toDataURL("image/jpeg", quality) : "";
        if (!dataUrl || !dataUrl.startsWith("data:image/jpeg;base64,")) {
            return {
                ok: false,
                errorStatus: "frame_encoding_failed",
                errorMessage: "Canvas JPEG encoding failed."
            };
        }

        const frameBase64 = dataUrl.slice("data:image/jpeg;base64,".length).trim();
        if (!frameBase64) {
            return {
                ok: false,
                errorStatus: "frame_encoding_failed",
                errorMessage: "Encoded JPEG frame is empty."
            };
        }

        const approxBytes = Math.floor((frameBase64.length * 3) / 4);
        if (approxBytes > maxBytes) {
            return {
                ok: false,
                errorStatus: "frame_too_large",
                errorMessage: "Encoded JPEG frame exceeds size limit."
            };
        }

        return {
            ok: true,
            mimeType: "image/jpeg",
            width,
            height,
            frameBase64
        };
    } catch (err) {
        return {
            ok: false,
            errorStatus: "frame_encoding_failed",
            errorMessage: err?.message || "Failed to capture frame from MediaStream."
        };
    } finally {
        try {
            video.srcObject = null;
            if (typeof video.remove === "function") video.remove();
        } catch {
            // ignore cleanup errors
        }
        try {
            canvas.width = 0;
            canvas.height = 0;
            if (typeof canvas.remove === "function") canvas.remove();
        } catch {
            // ignore cleanup errors
        }
    }
}
