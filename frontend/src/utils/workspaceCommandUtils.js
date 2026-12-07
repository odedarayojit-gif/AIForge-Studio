export function parseNaturalWorkspaceCommand(rawCommand) {
    const text = String(rawCommand || "").trim();
    const lower = text.toLowerCase();
    if (!text) return null;

    if (/\b(run|execute)\b.*\b(test|tests)\b/.test(lower)) {
        if (/\b(backend|maven|java|spring)\b/.test(lower)) {
            return { action: "run_tests", suite: "backend_maven" };
        }
        if (/\b(frontend|vitest|node|react|ui)\b/.test(lower)) {
            return { action: "run_tests", suite: "frontend_vitest" };
        }
        if (/\b(python|voice|unittest|pytest)\b/.test(lower)) {
            return { action: "run_tests", suite: "python_unittest" };
        }
        return { action: "run_tests", suite: "auto" };
    }

    if (/\b(save)\b/.test(lower) && /\b(change|changes|file|edit)\b/.test(lower)) {
        return { action: "save_file" };
    }

    if (/\b(ppt|pptx|pdf|docx|presentation|slides|notes|document|documents)\b/.test(lower)
        && /\b(find|search|locate|open|show|get)\b/.test(lower)) {
        return { action: "discover_documents", query: text };
    }

    const explainLineMatch = lower.match(/\bexplain\b.*\bline\s+(\d+)\b/);
    if (explainLineMatch || /\bexplain\b.*\b(this\s+method|current|code|file|function)\b/.test(lower)) {
        return {
            action: "explain_current",
            lineNumber: explainLineMatch ? Number(explainLineMatch[1]) : null,
        };
    }

    const gotoMatch = text.match(/\b(?:go\s+to|navigate\s+to|jump\s+to)\s+(?:the\s+)?(?:method|class|function|symbol|line)?\s*([A-Za-z0-9_.$#-]+)\b/i);
    if (gotoMatch) {
        const target = gotoMatch[1];
        if (/^\d+$/.test(target)) {
            return { action: "goto_line", lineNumber: Number(target) };
        }
        return { action: "navigate_symbol", target };
    }

    const openMatch = text.match(/\b(?:open|show(?:\s+me)?|view|edit)\s+(?:the\s+(?:current|selected)\s+)?(?:file\s+)?([A-Za-z0-9_./\\-]+\.[A-Za-z0-9]+)\b/i);
    if (openMatch) {
        return { action: "open_file", target: openMatch[1] };
    }

    const findMatch = text.match(/\b(?:find|search(?:\s+for)?|locate)\s+([A-Za-z0-9_./\\-]+)\b/i);
    if (findMatch) {
        return { action: "navigate_symbol", target: findMatch[1] };
    }

    return { action: "navigate_symbol", target: text };
}

export function computeLineDiff(baseText, editedText) {
    const a = String(baseText || "").split("\n");
    const b = String(editedText || "").split("\n");
    const maxLen = Math.max(a.length, b.length);
    const rows = [];
    for (let i = 0; i < maxLen; i += 1) {
        const oldLine = i < a.length ? a[i] : null;
        const newLine = i < b.length ? b[i] : null;
        if (oldLine === newLine) {
            rows.push({ type: "equal", line: i + 1, text: newLine });
        } else {
            if (oldLine !== null) {
                rows.push({ type: "remove", line: i + 1, text: oldLine });
            }
            if (newLine !== null) {
                rows.push({ type: "add", line: i + 1, text: newLine });
            }
        }
    }
    return rows;
}
