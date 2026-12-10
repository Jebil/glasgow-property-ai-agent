/**
 * Typed HTTP client helpers for /api/properties & /api/chat endpoints (REF-06 & Phase 3).
 */
window.PropertyAgentApi = (function () {
    async function fetchJson(url, options) {
        const res = await fetch(url, options);
        if (!res.ok) {
            const errData = await res.json().catch(function () { return {}; });
            const msg = errData.message || errData.status || errData.error || ('HTTP ' + res.status);
            const err = new Error(msg);
            err.status = res.status;
            err.payload = errData;
            throw err;
        }
        return res.json();
    }

    return {
        getAuthStatus: function () {
            return fetchJson('/api/auth/status');
        },
        localLogin: function (passcode, maybePassword) {
            const code = arguments.length >= 2 ? maybePassword : passcode;
            return fetchJson('/api/auth/login', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ passcode: code })
            });
        },
        localLogout: function () {
            return fetchJson('/api/auth/logout', { method: 'POST' });
        },
        getCurrentUser: function () {
            return fetchJson('/api/me');
        },
        getPreferences: function () {
            return fetchJson('/api/me/preferences');
        },
        savePreferences: function (payload) {
            return fetchJson('/api/me/preferences', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
        },
        getSavedStations: function () {
            return fetchJson('/api/me/saved-stations');
        },
        createSavedStation: function (payload) {
            return fetchJson('/api/me/saved-stations', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
        },
        updateSavedStation: function (id, payload) {
            return fetchJson('/api/me/saved-stations/' + encodeURIComponent(id), {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
        },
        deleteSavedStation: function (id) {
            return fetchJson('/api/me/saved-stations/' + encodeURIComponent(id), {
                method: 'DELETE'
            });
        },
        getMyScrapeSchedule: function () {
            return fetchJson('/api/me/scrape-schedule');
        },
        saveMyScrapeSchedule: function (payload) {
            return fetchJson('/api/me/scrape-schedule', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
        },
        getPropertyComments: function (listingId) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/comments');
        },
        addPropertyComment: function (listingId, body) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/comments', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ body: body })
            });
        },
        updatePropertyComment: function (listingId, commentId, body) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/comments/' + encodeURIComponent(commentId), {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ body: body })
            });
        },
        deletePropertyComment: function (listingId, commentId) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/comments/' + encodeURIComponent(commentId), {
                method: 'DELETE'
            });
        },
        getScrapeStatus: function () {
            return fetchJson('/api/properties/scrape-status');
        },
        getStations: function () {
            return fetchJson('/api/properties/stations');
        },
        getTransitMapData: function (center, secondCenter, abortSignal) {
            const params = new URLSearchParams();
            if (center) params.set('center', center);
            if (secondCenter) params.set('secondCenter', secondCenter);
            const qs = params.toString();
            const opts = abortSignal ? { signal: abortSignal } : undefined;
            return fetchJson('/api/properties/transit-map-data' + (qs ? '?' + qs : ''), opts);
        },
        getWorkflowSummary: function () {
            return fetchJson('/api/properties/workflow-summary');
        },
        updateWorkflow: function (listingId, payload) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/workflow', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
        },
        uploadHomeReportFile: function (listingId, file) {
            const formData = new FormData();
            formData.append('file', file);
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/home-report', {
                method: 'POST',
                body: formData
            });
        },
        analyzeHomeReportText: function (listingId, rawText) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/home-report-text', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ rawText: rawText })
            });
        },
        getLlmStatus: function () {
            return fetchJson('/api/properties/llm-status');
        },
        getSuggestions: function () {
            return fetchJson('/api/properties/suggestions');
        },
        getLogs: function (lines) {
            return fetchJson('/api/properties/logs?lines=' + (lines || 220));
        },
        getEmbeddingStats: function () {
            return fetchJson('/api/properties/embedding-stats');
        },
        triggerEmbedAll: async function () {
            const res = await fetch('/api/properties/embed-all', { method: 'POST' });
            const data = await res.json().catch(function () { return {}; });
            return { ok: res.ok, status: res.status, data: data };
        },
        semanticSearch: function (query, abortSignal) {
            const opts = abortSignal ? { signal: abortSignal } : undefined;
            return fetchJson('/api/properties/semantic-search?q=' + encodeURIComponent(query), opts);
        },
        getPropertyDetail: function (listingId) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId));
        },
        inspectProperty: function (listingId, filters) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/inspect', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(filters || {})
            });
        },
        researchCommute: function (listingId, targetLocation, transportModes, abortSignal) {
            return fetchJson('/api/properties/' + encodeURIComponent(listingId) + '/commute-research', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    targetLocation: targetLocation,
                    transportModes: transportModes
                }),
                signal: abortSignal
            });
        },
        rankProperties: function (filters, abortSignal) {
            return fetchJson('/api/properties/rank', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(filters),
                signal: abortSignal
            });
        },
        triggerScrape: async function (filters, force) {
            const url = '/api/properties/scrape' + (force ? '?force=true' : '');
            const res = await fetch(url, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(filters)
            });
            const data = await res.json().catch(function () { return {}; });
            if (!res.ok && res.status !== 409) {
                throw new Error(data.message || data.status || data.error || ('HTTP ' + res.status));
            }
            data._httpStatus = res.status;
            return data;
        },
        getScrapeJobs: function () {
            return fetchJson('/api/properties/scrape/jobs');
        },
        checkScrapeCoverage: function (filters, abortSignal) {
            return fetchJson('/api/properties/scrape/coverage', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(filters || {}),
                signal: abortSignal
            });
        },
        cancelScrapeQueueJob: function (jobId) {
            return fetchJson('/api/properties/scrape/jobs/' + encodeURIComponent(jobId), {
                method: 'DELETE'
            });
        },
        reanalyzeLlm: async function (onlyFailed) {
            const url = '/api/properties/reanalyze-llm?limit=0&onlyFailed=' + (onlyFailed ? 'true' : 'false');
            const res = await fetch(url, { method: 'POST' });
            const data = await res.json().catch(function () { return {}; });
            if (!res.ok && res.status !== 409) {
                throw new Error(data.message || data.status || data.error || ('HTTP ' + res.status));
            }
            return data;
        },
        clearDatabase: async function () {
            const res = await fetch('/api/properties/clear?confirm=true', { method: 'DELETE' });
            const data = await res.json().catch(function () { return {}; });
            return { ok: res.ok, status: res.status, data: data };
        },
        cancelJob: function () {
            return fetchJson('/api/properties/cancel-job', { method: 'POST' });
        },
        getScrapeQueueStats: function () {
            return fetchJson('/api/properties/scrape/queue-stats');
        },
        resumeScrapeQueue: async function (includeFailed) {
            const url = '/api/properties/scrape/resume?includeFailed=' + (includeFailed ? 'true' : 'false');
            const res = await fetch(url, { method: 'POST' });
            const data = await res.json().catch(function () { return {}; });
            if (!res.ok && res.status !== 409) {
                throw new Error(data.message || data.status || data.error || ('HTTP ' + res.status));
            }
            return data;
        },
        reconcileMetadata: async function () {
            const res = await fetch('/api/properties/reconcile-metadata', { method: 'POST' });
            const data = await res.json().catch(function () { return {}; });
            if (!res.ok) {
                throw new Error(data.message || data.status || data.error || ('HTTP ' + res.status));
            }
            return data;
        },
        triggerDailyScheduleNow: async function () {
            const res = await fetch('/api/properties/scrape/schedule/trigger', { method: 'POST' });
            const data = await res.json().catch(function () { return {}; });
            if (!res.ok && res.status !== 409) {
                throw new Error(data.message || data.status || data.error || ('HTTP ' + res.status));
            }
            return data;
        },
        getAdminRailScheduleStatus: function () {
            return fetchJson('/api/admin/rail-schedule/status');
        },
        syncAdminRailSchedule: async function (payload) {
            const res = await fetch('/api/admin/rail-schedule/sync', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
            const data = await res.json().catch(function () { return {}; });
            if (!res.ok && res.status !== 409) {
                throw new Error(data.message || data.status || data.error || ('HTTP ' + res.status));
            }
            data._httpStatus = res.status;
            return data;
        },
        recompileAdminRailSchedule: async function (refreshPropertyCommutes) {
            const res = await fetch('/api/admin/rail-schedule/recompile', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ refreshPropertyCommutes: Boolean(refreshPropertyCommutes) })
            });
            const data = await res.json().catch(function () { return {}; });
            if (!res.ok && res.status !== 409) {
                throw new Error(data.message || data.status || data.error || ('HTTP ' + res.status));
            }
            data._httpStatus = res.status;
            return data;
        },
        recalculateAdminRailCommutes: function () {
            return fetchJson('/api/admin/rail-schedule/recalculate-db', { method: 'POST' });
        },
        chat: function (payload, abortSignal) {
            return fetchJson('/api/chat', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload),
                signal: abortSignal
            });
        },
        chatStream: async function (payload, handlers, abortSignal) {
            const h = handlers || {};
            let donePayload = null;
            let streamStarted = false;

            const res = await fetch('/api/chat/stream', {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                    'Accept': 'text/event-stream'
                },
                body: JSON.stringify(payload),
                signal: abortSignal
            });

            if (!res.ok) {
                if (res.status === 404 || res.status === 405 || res.status === 501) {
                    return this.chat(payload, abortSignal);
                }
                const errData = await res.json().catch(function () { return {}; });
                throw new Error(errData.message || errData.error || ('HTTP ' + res.status));
            }
            if (!res.body) {
                return this.chat(payload, abortSignal);
            }

            const reader = res.body.getReader();
            const decoder = new TextDecoder('utf-8');
            let buffer = '';

            const dispatchEvent = function (eventName, rawData) {
                if (!rawData) return;
                let parsed;
                try {
                    parsed = JSON.parse(rawData);
                } catch (e) {
                    return;
                }
                if (eventName === 'status' && h.onStatus) {
                    h.onStatus(parsed.message || '');
                } else if (eventName === 'thinking' && h.onThinking) {
                    h.onThinking(parsed.thinking || '');
                } else if (eventName === 'tool' && h.onTool) {
                    h.onTool(parsed.tool || '');
                } else if (eventName === 'token' && h.onToken) {
                    h.onToken(parsed.delta || '', parsed.text || '');
                } else if (eventName === 'done') {
                    donePayload = parsed;
                    if (h.onDone) h.onDone(parsed);
                } else if (eventName === 'error') {
                    const err = new Error(parsed.error || parsed.message || 'Chat stream failed');
                    err.isStreamError = true;
                    throw err;
                }
            };

            const processBlock = function (block) {
                if (!block || !block.trim()) return;
                let eventName = 'message';
                const dataLines = [];
                for (const line of block.split(/\r?\n/)) {
                    if (line.startsWith('event:')) {
                        eventName = line.slice(6).trim();
                    } else if (line.startsWith('data:')) {
                        dataLines.push(line.slice(5).trim());
                    }
                }
                if (dataLines.length > 0) {
                    dispatchEvent(eventName, dataLines.join('\n'));
                }
            };

            try {
                while (true) {
                    const { value, done } = await reader.read();
                    if (done) {
                        buffer += decoder.decode();
                        break;
                    }
                    if (value && value.length > 0) {
                        streamStarted = true;
                    }
                    buffer += decoder.decode(value, { stream: true });
                    let match;
                    while ((match = /\r?\n\r?\n/.exec(buffer)) !== null) {
                        const block = buffer.slice(0, match.index);
                        buffer = buffer.slice(match.index + match[0].length);
                        processBlock(block);
                    }
                }
                if (buffer.trim()) {
                    processBlock(buffer);
                }
                if (donePayload) {
                    return donePayload;
                }
                throw new Error('Chat stream ended before completion event arrived');
            } catch (e) {
                if (e && (e.name === 'AbortError' || e.isStreamError || streamStarted)) {
                    throw e;
                }
                return this.chat(payload, abortSignal);
            } finally {
                try { reader.cancel().catch(function () {}); } catch (e) {}
                try { reader.releaseLock(); } catch (e) {}
            }
        }
    };
})();
