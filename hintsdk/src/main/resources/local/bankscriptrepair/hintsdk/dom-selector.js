(() => {
    const tags = new Set(__TAGS__);
    const trusted = new Set(__TRUSTED__);
    const omit = new Set(["script", "style", "iframe", "object", "embed", "template", "svg", "math"]);
    const attributes = ["id", "class", "name"];
    const attributeToken = /^[^\s\u0000-\u001f\u007f-\u009f]{1,64}$/u;
    const maxNodes = __MAX_NODES__;
    const maxDepth = __MAX_DEPTH__;
    const maxBytes = __MAX_BYTES__;
    const aliasPrefix = "ngwi-alias-";
    const encoder = new TextEncoder();
    let key;
    let current;

    async function sanitize(body, deadline) {
        const rows = [];
        const aliases = new Map();
        let visited = 0;
        let bytes = 0;
        function visit(node, depth) {
            if (++visited > maxNodes || depth > maxDepth || performance.now() >= deadline) throw Error();
            if (omit.has(node.localName) || node.namespaceURI !== "http://www.w3.org/1999/xhtml") return;
            const tag = tags.has(node.localName) ? node.localName : "div";
            const fields = attributes.map(name => {
                const value = node.getAttribute(name);
                if (!value || value.length > 160) return [];
                const tokens = name === "class" ? value.trim().split(/\s+/) : [value];
                return tokens.filter(token => attributeToken.test(token)).map(token => {
                    if (trusted.has(token)) {
                        bytes += token.length + 1;
                        return token;
                    }
                    bytes += aliasPrefix.length + 32 + 1;
                    if (!aliases.has(token)) {
                        if (aliases.size >= 256) throw Error();
                        aliases.set(token, null);
                    }
                    return token;
                });
            });
            bytes += String(depth).length + tag.length + 5;
            if (bytes > maxBytes) throw Error();
            rows.push([depth, tag, ...fields]);
            for (let child = node.firstElementChild; child; child = child.nextElementSibling) {
                visit(child, depth + 1);
            }
        }
        visit(body, 0);
        if (aliases.size) {
            if (!globalThis.crypto?.subtle) return null;
            key ??= crypto.subtle.importKey("raw",
                Uint8Array.from("__KEY__".match(/../g), pair => parseInt(pair, 16)),
                {name: "HMAC", hash: "SHA-256"}, false, ["sign"]);
            const signingKey = await key;
            if (performance.now() >= deadline) return null;
            await Promise.all([...aliases.keys()].map(async token => {
                const digest = await crypto.subtle.sign("HMAC", signingKey, encoder.encode(token));
                const alias = Array.from(new Uint8Array(digest).subarray(0, 16),
                    byte => byte.toString(16).padStart(2, "0")).join("");
                aliases.set(token, aliasPrefix + alias);
            }));
        }
        if (performance.now() >= deadline) return null;
        const result = rows.map(([depth, tag, ...fields]) =>
            [depth, tag, ...fields.map(tokens => tokens.map(token => {
                if (trusted.has(token)) return token;
                const alias = aliases.get(token);
                if (!alias) throw Error();
                return alias;
            }).join(" "))]
                .join("\t")).join("\n");
        return result.length <= maxBytes ? result : null;
    }

    function query(root, request) {
        if (root !== document || top !== self || !/^[0-9a-f]{1,16}:[1-9][0-9]{0,3}$/.test(request)) return null;
        if (current?.request !== request) {
            const budget = Number(request.split(":")[1]);
            const capture = {request, deadline: performance.now() + budget, done: false, result: null};
            current = capture;
            if (document.body) {
                sanitize(document.body, capture.deadline)
                    .then(result => { capture.result = result; }, () => {})
                    .finally(() => { capture.done = true; });
            } else {
                capture.done = true;
            }
        }
        if (!current.done && performance.now() < current.deadline) return null;
        // The detached element never enters the document. A missing attribute is a failed capture.
        const carrier = document.createElement("div");
        if (current.result !== null && performance.now() < current.deadline) {
            carrier.setAttribute("data-ngwi-evidence", current.result);
        }
        return carrier;
    }

    return {query, queryAll(root, request) {
        const result = query(root, request);
        return result ? [result] : [];
    }};
})()
