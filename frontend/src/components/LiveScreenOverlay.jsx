import { useEffect, useRef, useState } from "react";

export default function LiveScreenOverlay({
    imageSrc,
    annotations = [],
    visible = false,
    autoHideAfter = 0,
    onHidden
}) {
    const canvasRef = useRef(null);
    const [prevVisible, setPrevVisible] = useState(visible);
    const [isMounted, setIsMounted] = useState(visible);
    const [isFading, setIsFading] = useState(false);

    if (visible !== prevVisible) {
        setPrevVisible(visible);

        if (visible) {
            setIsMounted(true);
            setIsFading(false);
        } else if (isMounted) {
            setIsFading(true);
        }
    }

    useEffect(() => {
        let hideTimer = null;
        let removeTimer = null;

        if (visible && isMounted) {
            if (autoHideAfter > 0) {
                hideTimer = setTimeout(() => {
                    setIsFading(true);

                    removeTimer = setTimeout(() => {
                        setIsMounted(false);

                        if (onHidden) {
                            onHidden();
                        }
                    }, 500);
                }, autoHideAfter);
            }
        } else if (!visible && isMounted) {
            removeTimer = setTimeout(() => {
                setIsMounted(false);

                if (onHidden) {
                    onHidden();
                }
            }, 500);
        }

        return () => {
            if (hideTimer) {
                clearTimeout(hideTimer);
            }

            if (removeTimer) {
                clearTimeout(removeTimer);
            }
        };
    }, [
        visible,
        autoHideAfter,
        onHidden,
        isMounted
    ]);

    useEffect(() => {
        const canvas = canvasRef.current;

        if (
            !canvas ||
            !isMounted ||
            !imageSrc
        ) {
            return;
        }

        const ctx =
            canvas.getContext("2d");

        if (!ctx) {
            return;
        }

        const image = new Image();

        image.onload = () => {
            canvas.width =
                image.naturalWidth;

            canvas.height =
                image.naturalHeight;

            ctx.clearRect(
                0,
                0,
                canvas.width,
                canvas.height
            );

            for (const annotation of annotations) {

                const {
                    type = "box",
                    x = 0,
                    y = 0,
                    width = 0,
                    height = 0,
                    text = ""
                } = annotation;

                // =====================================
                // BOX
                // =====================================

                if (type === "box") {

                    ctx.lineWidth = 5;
                    ctx.strokeStyle =
                        "#00ff88";

                    ctx.strokeRect(
                        x,
                        y,
                        width,
                        height
                    );
                }

                // =====================================
                // CIRCLE
                // =====================================

                if (type === "circle") {

                    ctx.lineWidth = 5;
                    ctx.strokeStyle =
                        "#00ff88";

                    ctx.beginPath();

                    ctx.ellipse(
                        x + width / 2,
                        y + height / 2,
                        Math.max(
                            width / 2,
                            10
                        ),
                        Math.max(
                            height / 2,
                            10
                        ),
                        0,
                        0,
                        Math.PI * 2
                    );

                    ctx.stroke();
                }

                // =====================================
                // ARROW
                // =====================================

                if (type === "arrow") {

                    const startX = x;
                    const startY = y;

                    const endX =
                        x + width;

                    const endY =
                        y + height;

                    const headLength = 20;

                    const angle =
                        Math.atan2(
                            endY - startY,
                            endX - startX
                        );

                    ctx.lineWidth = 5;
                    ctx.strokeStyle =
                        "#00ff88";
                    ctx.fillStyle =
                        "#00ff88";

                    ctx.beginPath();

                    ctx.moveTo(
                        startX,
                        startY
                    );

                    ctx.lineTo(
                        endX,
                        endY
                    );

                    ctx.stroke();

                    ctx.beginPath();

                    ctx.moveTo(
                        endX,
                        endY
                    );

                    ctx.lineTo(
                        endX -
                            headLength *
                                Math.cos(
                                    angle -
                                    Math.PI / 6
                                ),
                        endY -
                            headLength *
                                Math.sin(
                                    angle -
                                    Math.PI / 6
                                )
                    );

                    ctx.lineTo(
                        endX -
                            headLength *
                                Math.cos(
                                    angle +
                                    Math.PI / 6
                                ),
                        endY -
                            headLength *
                                Math.sin(
                                    angle +
                                    Math.PI / 6
                                )
                    );

                    ctx.closePath();

                    ctx.fill();
                }

                // =====================================
                // LABEL FOR BOX / CIRCLE
                // =====================================

                if (
                    text &&
                    (
                        type === "box" ||
                        type === "circle"
                    )
                ) {

                    ctx.font =
                        "bold 24px Arial";

                    const padding = 8;

                    const metrics =
                        ctx.measureText(text);

                    const textWidth =
                        metrics.width +
                        padding * 2;

                    const textHeight =
                        38;

                    const textX = x;

                    const textY =
                        Math.max(
                            y -
                                textHeight -
                                6,
                            0
                        );

                    ctx.fillStyle =
                        "rgba(0, 0, 0, 0.85)";

                    ctx.fillRect(
                        textX,
                        textY,
                        textWidth,
                        textHeight
                    );

                    ctx.fillStyle =
                        "#ffffff";

                    ctx.fillText(
                        text,
                        textX + padding,
                        textY + 27
                    );
                }

                // =====================================
                // NOTE
                // =====================================

                if (type === "note" && text) {

                    const padding = 14;

                    const maxWidth = 360;

                    const lineHeight = 28;

                    ctx.font =
                        "bold 22px Arial";

                    const words =
                        text.split(" ");

                    const lines = [];

                    let currentLine = "";

                    for (const word of words) {

                        const testLine =
                            currentLine
                                ? currentLine +
                                  " " +
                                  word
                                : word;

                        const widthCheck =
                            ctx.measureText(
                                testLine
                            ).width;

                        if (
                            widthCheck >
                            maxWidth
                        ) {
                            if (currentLine) {
                                lines.push(
                                    currentLine
                                );
                            }

                            currentLine = word;
                        } else {
                            currentLine =
                                testLine;
                        }
                    }

                    if (currentLine) {
                        lines.push(
                            currentLine
                        );
                    }

                    const noteWidth =
                        maxWidth +
                        padding * 2;

                    const noteHeight =
                        lines.length *
                            lineHeight +
                        padding * 2;

                    ctx.fillStyle =
                        "rgba(255, 255, 210, 0.96)";

                    ctx.fillRect(
                        x,
                        y,
                        noteWidth,
                        noteHeight
                    );

                    ctx.lineWidth = 2;

                    ctx.strokeStyle =
                        "#444444";

                    ctx.strokeRect(
                        x,
                        y,
                        noteWidth,
                        noteHeight
                    );

                    ctx.fillStyle =
                        "#111111";

                    lines.forEach(
                        (line, index) => {

                            ctx.fillText(
                                line,
                                x + padding,
                                y +
                                    padding +
                                    20 +
                                    index *
                                        lineHeight
                            );
                        }
                    );
                }
            }
        };

        image.src = imageSrc;

        return () => {
            image.onload = null;
        };
    }, [
        imageSrc,
        annotations,
        isMounted
    ]);

    if (
        !isMounted ||
        !imageSrc
    ) {
        return null;
    }

    return (
        <div
            style={{
                position: "relative",
                width: "100%",
                maxWidth: "1400px",
                margin: "0 auto",
                overflow: "hidden",
                borderRadius: "12px",
                opacity: isFading ? 0 : 1,
                transition:
                    "opacity 0.5s ease"
            }}
        >
            <img
                src={imageSrc}
                alt="Live screen"
                style={{
                    display: "block",
                    width: "100%",
                    height: "auto"
                }}
            />

            <canvas
                ref={canvasRef}
                style={{
                    position: "absolute",
                    inset: 0,
                    width: "100%",
                    height: "100%",
                    pointerEvents: "none"
                }}
            />
        </div>
    );
}