import assert from "node:assert/strict";
import test from "node:test";
import { captureSingleFrameFromStream } from "./screenCapture.js";

function makeMockDocument({
    videoWidth = 1920,
    videoHeight = 1080,
    dataUrl = "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/2w==",
    drawThrows = false
} = {}) {
    const created = { video: null, canvas: null };
    const doc = {
        createElement(tag) {
            if (tag === "video") {
                const v = {
                    muted: false,
                    playsInline: false,
                    srcObject: null,
                    videoWidth,
                    videoHeight,
                    removed: false,
                    play: async () => {},
                    addEventListener: () => {},
                    remove() {
                        this.removed = true;
                    }
                };
                created.video = v;
                return v;
            }
            if (tag === "canvas") {
                const c = {
                    width: 0,
                    height: 0,
                    removed: false,
                    getContext() {
                        return {
                            drawImage() {
                                if (drawThrows) {
                                    throw new Error("canvas draw failed");
                                }
                            }
                        };
                    },
                    toDataURL() {
                        return dataUrl;
                    },
                    remove() {
                        this.removed = true;
                    }
                };
                created.canvas = c;
                return c;
            }
            throw new Error(`Unexpected tag ${tag}`);
        }
    };
    return { doc, created };
}

test("captureSingleFrameFromStream extracts one scaled JPEG frame and releases video/canvas resources", async () => {
    const stream = {
        active: true,
        getVideoTracks: () => [{ readyState: "live" }]
    };
    const { doc, created } = makeMockDocument({ videoWidth: 3200, videoHeight: 2000 });
    const res = await captureSingleFrameFromStream(stream, { document: doc });
    assert.equal(res.ok, true);
    assert.equal(res.mimeType, "image/jpeg");
    assert.equal(res.width, 1600);
    assert.equal(res.height, 1000);
    assert.ok(res.frameBase64.length > 0);
    // Cleanup verified
    assert.equal(created.video.srcObject, null);
    assert.equal(created.video.removed, true);
    assert.equal(created.canvas.width, 0);
    assert.equal(created.canvas.height, 0);
    assert.equal(created.canvas.removed, true);
});

test("captureSingleFrameFromStream rejects missing, ended, and zero-track streams", async () => {
    const { doc } = makeMockDocument();
    const missing = await captureSingleFrameFromStream(null, { document: doc });
    assert.equal(missing.ok, false);
    assert.equal(missing.errorStatus, "screen_share_unavailable");

    const inactive = await captureSingleFrameFromStream({ active: false, getVideoTracks: () => [{ readyState: "live" }] }, { document: doc });
    assert.equal(inactive.ok, false);
    assert.equal(inactive.errorStatus, "screen_share_unavailable");

    const zeroTracks = await captureSingleFrameFromStream({ active: true, getVideoTracks: () => [] }, { document: doc });
    assert.equal(zeroTracks.ok, false);
    assert.equal(zeroTracks.errorStatus, "screen_share_unavailable");

    const endedTrack = await captureSingleFrameFromStream({ active: true, getVideoTracks: () => [{ readyState: "ended" }] }, { document: doc });
    assert.equal(endedTrack.ok, false);
    assert.equal(endedTrack.errorStatus, "screen_share_unavailable");
});

test("captureSingleFrameFromStream rejects unavailable dimensions, encoding failures, and oversized frames", async () => {
    const liveStream = { active: true, getVideoTracks: () => [{ readyState: "live" }] };

    const zeroDim = makeMockDocument({ videoWidth: 0, videoHeight: 0 });
    const dimRes = await captureSingleFrameFromStream(liveStream, { document: zeroDim.doc });
    assert.equal(dimRes.ok, false);
    assert.equal(dimRes.errorStatus, "invalid_frame_dimensions");

    const badEncode = makeMockDocument({ dataUrl: "" });
    const encRes = await captureSingleFrameFromStream(liveStream, { document: badEncode.doc });
    assert.equal(encRes.ok, false);
    assert.equal(encRes.errorStatus, "frame_encoding_failed");

    const drawErr = makeMockDocument({ drawThrows: true });
    const drawRes = await captureSingleFrameFromStream(liveStream, { document: drawErr.doc });
    assert.equal(drawRes.ok, false);
    assert.equal(drawRes.errorStatus, "frame_encoding_failed");

    const oversized = makeMockDocument({ dataUrl: "data:image/jpeg;base64," + "A".repeat(400) });
    const sizeRes = await captureSingleFrameFromStream(liveStream, { document: oversized.doc, maxBytes: 100 });
    assert.equal(sizeRes.ok, false);
    assert.equal(sizeRes.errorStatus, "frame_too_large");
});
