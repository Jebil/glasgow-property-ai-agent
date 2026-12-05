/**
 * AI chat assistant messaging, SSE status/thinking rendering, and UI action dispatch mixed into propertyAgentApp().
 */
(function initChatMethods(global) {
    'use strict';

    const State = global.PropertyAgentState;
    const Api = global.PropertyAgentApi;

    global.PropertyAgentChatMethods = {
        isMessageDetailsVisible(m) {
            if (!m) return false;
            return typeof m.showDetails === 'boolean' ? m.showDetails : !!this.chatShowDetails;
        },

        toggleMessageDetails(m) {
            if (!m) return;
            m.showDetails = !this.isMessageDetailsVisible(m);
        },

        clearMessageDetailsOverrides() {
            for (const msg of (this.chatMessages || [])) {
                if (msg && msg.role === 'assistant') {
                    msg.showDetails = null;
                }
            }
        },

        toggleChatDetails() {
            this.chatShowDetails = !this.chatShowDetails;
            this.clearMessageDetailsOverrides();
            State.savePersistedChatShowDetails(this.chatShowDetails);
        },

        persistChatState() {
            State.savePersistedChatMessages(this.chatMessages);
            State.savePersistedChatShowDetails(this.chatShowDetails);
        },

        clearChat() {
            if (this.chatAbortController) {
                try { this.chatAbortController.abort(); } catch (e) {}
                this.chatAbortController = null;
            }
            this.chatSequenceId++;
            this.chatMessages = [];
            this.chatInput = '';
            this.chatBusy = false;
            this.chatLiveStatus = '';
            this.chatLiveTools = [];
            this.chatLiveThinking = '';
            this.chatLiveReply = '';
            this.persistChatState();
        },

        scrollChat() {
            this.$nextTick(() => {
                const el = this.$refs.chatBody;
                if (el) el.scrollTop = el.scrollHeight;
            });
        },

        buildChatContext() {
            const f = this.buildSanitizedFilters();
            f.resultsShown = (this.results || []).length;
            f.totalIndexedProperties = this.totalIndexedCount;
            const top = (this.results || []).slice(0, 50).map((r, idx) => ({
                rank: idx + 1,
                displayRank: '#' + (idx + 1),
                listingId: r.listingId,
                address: r.address,
                type: r.propertyType,
                priceGbp: r.priceGbp,
                bedrooms: r.bedrooms,
                score: r.overallScore,
                targetDestination: r.targetDestination,
                bestTransitMode: r.bestTransitMode,
                transitStopName: r.transitStopName,
                doorToTargetMins: r.doorToTargetMins,
                station: r.nearestStationName,
                stationFreeParking: !!(r.stationProfile && r.stationProfile.freeParkAndRide),
                stationParkingSpaces: r.stationProfile ? (r.stationProfile.parkAndRideSpaces || 0) : 0,
                stationParkingFee: r.stationProfile ? (r.stationProfile.parkingFeeSummary || '') : '',
                stationAccessibilityCategory: r.stationProfile ? (r.stationProfile.accessibilityCategory || '') : '',
                stationParkingLocation: r.stationProfile ? (r.stationProfile.parkingLocation || '') : '',
                stationFacilities: r.stationProfile ? (r.stationProfile.stationFacilities || '') : '',
                stationNearestPaidParking: r.stationProfile ? (r.stationProfile.nearestPaidParking || '') : ''
            }));
            return { filters: f, topResults: top };
        },

        async sendChat() {
            const text = (this.chatInput || '').trim();
            if (!text || this.chatBusy) return;
            const lower = text.toLowerCase();
            if (text === '/clear' || lower === 'clear' || lower === 'clear chat' || lower === 'clear session' || lower === 'reset chat' || lower === 'reset session') {
                this.clearChat();
                return;
            }
            if (lower === 'show thinking' || lower === 'show actions' || lower === 'view actions') {
                this.chatInput = '';
                this.chatShowDetails = true;
                this.clearMessageDetailsOverrides();
                this.chatMessages.push({
                    role: 'assistant',
                    content: '⚡ Enabled detailed thinking and tool actions display.'
                });
                this.persistChatState();
                this.scrollChat();
                return;
            }
            if (text === '/thinking' || text === '/actions' || lower === 'toggle actions') {
                this.chatInput = '';
                this.chatShowDetails = !this.chatShowDetails;
                this.clearMessageDetailsOverrides();
                this.chatMessages.push({
                    role: 'assistant',
                    content: this.chatShowDetails ? '⚡ Enabled detailed thinking and tool actions display.' : '👁️ Hidden detailed thinking and tool actions.'
                });
                this.persistChatState();
                this.scrollChat();
                return;
            }
            if (lower === 'hide thinking' || lower === 'hide actions') {
                this.chatInput = '';
                this.chatShowDetails = false;
                this.clearMessageDetailsOverrides();
                this.chatMessages.push({ role: 'assistant', content: '👁️ Hidden detailed thinking and tool actions.' });
                this.persistChatState();
                this.scrollChat();
                return;
            }

            if (this.chatAbortController) {
                try { this.chatAbortController.abort(); } catch (e) {}
            }
            this.chatAbortController = new AbortController();
            const seq = ++this.chatSequenceId;

            this.chatMessages.push({ role: 'user', content: text });
            this.persistChatState();
            this.chatInput = '';
            this.chatBusy = true;
            this.chatLiveStatus = 'AI is thinking…';
            this.chatLiveTools = [];
            this.chatLiveThinking = '';
            this.chatLiveReply = '';
            this.scrollChat();
            try {
                const ctx = this.buildChatContext();
                const data = await Api.chatStream({
                    messages: this.chatMessages.slice(-20).map(m => ({ role: m.role, content: m.content })),
                    filters: ctx.filters,
                    topResults: ctx.topResults
                }, {
                    onStatus: (msg) => {
                        if (seq !== this.chatSequenceId) return;
                        this.chatLiveStatus = msg || 'AI is thinking…';
                        this.scrollChat();
                    },
                    onThinking: (th) => {
                        if (seq !== this.chatSequenceId) return;
                        if (th) {
                            this.chatLiveThinking = th;
                            this.scrollChat();
                        }
                    },
                    onTool: (toolStr) => {
                        if (seq !== this.chatSequenceId) return;
                        this.chatLiveReply = '';
                        if (toolStr) {
                            this.chatLiveTools = [...this.chatLiveTools, toolStr];
                            this.scrollChat();
                        }
                    },
                    onToken: (delta, fullText) => {
                        if (seq !== this.chatSequenceId) return;
                        this.chatLiveReply = fullText || (this.chatLiveReply + (delta || ''));
                        this.scrollChat();
                    }
                }, this.chatAbortController.signal);
                if (seq !== this.chatSequenceId) return;

                const hasClear = (data.actions || []).some(a => a.type === 'clear_session');
                if (hasClear) {
                    this.clearChat();
                    this.chatMessages.push({
                        role: 'assistant',
                        content: data.reply || 'AI session cleared. How can I help you afresh?',
                        tools: data.toolTrace || [],
                        actions: data.actions || [],
                        thinking: data.thinking || '',
                        showDetails: null
                    });
                } else {
                    this.chatMessages.push({
                        role: 'assistant',
                        content: (data && typeof data.reply === 'string' && data.reply) ? data.reply : 'No response received.',
                        tools: (data && data.toolTrace) || [],
                        actions: (data && data.actions) || [],
                        thinking: (data && data.thinking) || '',
                        showDetails: null
                    });
                }
                this.persistChatState();
                for (const action of (data.actions || [])) {
                    if (action.type !== 'clear_session') {
                        await this.applyChatAction(action);
                    }
                }
            } catch (e) {
                if (e && e.name === 'AbortError') return;
                if (seq !== this.chatSequenceId) return;
                this.chatMessages.push({ role: 'assistant', content: 'Sorry, the assistant request failed: ' + e.message });
                this.persistChatState();
            } finally {
                if (seq === this.chatSequenceId) {
                    this.chatBusy = false;
                    this.chatLiveStatus = '';
                    this.chatLiveTools = [];
                    this.chatLiveThinking = '';
                    this.chatLiveReply = '';
                    this.scrollChat();
                }
            }
        },

        async applyChatAction(action) {
            if (!action || !action.type) return;
            if (action.type === 'apply_filters') {
                const jobRunning = !!(this.scrapeJob && this.scrapeJob.running);
                const allowed = ['maxPrice', 'minBedrooms', 'radiusMiles', 'centerLocation', 'maxDoorToCentralCommuteMins',
                    'minServicesPerHour', 'requireFreeStationParking', 'requireStepFreeCategoryA', 'propertyTypes', 'transportModes',
                    'secondCenterLocation', 'maxSecondCommuteMins', 'firstTimeBuyer', 'additionalDwelling', 'depositPct',
                    'maxUpfrontCashGbp', 'offersOverPremiumPct', 'workflowFilter'];
                for (const key of allowed) {
                    if (action.filters && action.filters[key] !== undefined) {
                        if (jobRunning && (key === 'centerLocation' || key === 'radiusMiles')) {
                            continue;
                        }
                        this.filters[key] = action.filters[key];
                    }
                }
                if (action.filters && Object.prototype.hasOwnProperty.call(action.filters, 'offersOverPremiumPct')) {
                    const pct = action.filters.offersOverPremiumPct;
                    const nextVal = (pct === null || pct === undefined || pct === '') ? 'AUTO' : String(pct);
                    this.offersOverSelectValue = nextVal;
                    if (typeof this.isCustomOffersOver === 'function' && this.isCustomOffersOver()) {
                        this.$nextTick(() => { this.offersOverSelectValue = nextVal; });
                    }
                }
                if (action.filters && Object.prototype.hasOwnProperty.call(action.filters, 'depositPct')) {
                    const dep = action.filters.depositPct;
                    if (typeof this.isCustomDepositPct === 'function' && this.isCustomDepositPct()) {
                        this.$nextTick(() => { this.filters.depositPct = dep; });
                    }
                }
                if (action.filters && Object.prototype.hasOwnProperty.call(action.filters, 'secondCenterLocation')) {
                    const sec = action.filters.secondCenterLocation;
                    this.showSecondCommuter = Boolean(sec && String(sec).trim());
                }
                if (action.filters) {
                    if (action.filters.additionalDwelling) {
                        this.filters.firstTimeBuyer = false;
                    } else if (action.filters.firstTimeBuyer) {
                        this.filters.additionalDwelling = false;
                    }
                }
                if (action.clearCriteria) {
                    this.filters.dynamicCriteria = [];
                }
                for (const c of (action.addCriteria || [])) {
                    const exists = this.filters.dynamicCriteria.some(x => x.rule.toLowerCase() === c.rule.toLowerCase());
                    if (!exists) this.filters.dynamicCriteria.unshift({ rule: c.rule, priority: c.priority || 'HIGH' });
                }
                this.filters.bypassHardFilters = false;
                await this.runRanker();
            } else if (action.type === 'open_property') {
                const id = action.listingId;
                let prop = (this.results || []).find(p => String(p.listingId) === String(id));
                if (!prop) {
                    try {
                        prop = await Api.inspectProperty(id, this.buildSanitizedFilters());
                    } catch (e) {
                        console.warn('Could not load property for modal', e);
                    }
                }
                if (prop) {
                    await this.openPropertyModal(prop);
                }
            } else if (action.type === 'refresh_workflow') {
                await this.loadWorkflowSummary();
                await this.runRanker();
            } else if (action.type === 'fetch_started') {
                this.scrapeBannerDismissed = false;
                await this.loadScrapeStatus(true);
                this.startFallbackPollingIfNeeded();
            } else if (action.type === 'clear_session') {
                this.clearChat();
            }
        },

        formatChatMessage(text) {
            if (typeof text !== 'string' || !text) return '';
            const escaped = text
                .replace(/&/g, '&amp;')
                .replace(/</g, '&lt;')
                .replace(/>/g, '&gt;')
                .replace(/"/g, '&quot;')
                .replace(/'/g, '&#39;');
            const codeTokens = [];
            const withTokens = escaped.replace(/`([^`\n]+)`/g, (_, code) => {
                const token = '\u0000CODE' + codeTokens.length + '\u0000';
                codeTokens.push('<code>' + code + '</code>');
                return token;
            });
            const bolded = withTokens.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
            return bolded.replace(/\u0000CODE(\d+)\u0000/g, (_, idx) => codeTokens[Number(idx)] || '');
        }
    };
})(window);
