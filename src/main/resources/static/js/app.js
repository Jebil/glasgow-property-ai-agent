/**
 * Alpine.js root controller for Glasgow Commuter & Family Layout AI Property Ranker (REF-05, REF-06, SIMP-05 & Phase 3).
 */
window.propertyAgentApp = function propertyAgentApp() {
    const State = window.PropertyAgentState;
    const Api = window.PropertyAgentApi;
    const MapEngine = window.GlasgowTransitMap;

    function clampNum(val, fallback, min, max) {
        const n = (val === '' || val === null || val === undefined) ? NaN : Number(val);
        if (!Number.isFinite(n)) return fallback;
        return Math.max(min, Math.min(max, n));
    }

    function clampInt(val, fallback, min, max) {
        return Math.round(clampNum(val, fallback, min, max));
    }

    return {
        allPropertyTypes: State.ALL_PROPERTY_TYPES,
        allTransportModes: State.ALL_TRANSPORT_MODES,
        viewingStatusOptions: State.VIEWING_STATUS_OPTIONS,
        placeholderImageUrl: '/img/placeholder.svg',
        suggestions: [],
        stations: [],
        results: [],
        totalIndexedCount: 0,
        selectedProperty: null,
        activeModalPhoto: '',
        modalDetailLoading: false,
        modalDetailError: '',
        newRuleText: '',
        newRulePriority: 'HIGH',
        semanticQuery: '',
        semanticQueryActive: '',
        searchingSemantic: false,
        semanticResults: null,
        semanticAbortController: null,
        semanticSequenceId: 0,
        embeddingStats: { totalProperties: 0, embeddedProperties: 0, totalChunks: 0, embeddingModel: 'nomic-embed-text' },
        embeddingInProgress: false,
        embedPollTimer: null,
        embedPollErrors: 0,
        scraping: false,
        cancellingJob: false,
        clearingDb: false,
        scrapeStatus: '',
        reanalyzing: false,
        scrapeBannerDismissed: false,
        scrapePollTimer: null,
        pollingInFlight: false,
        scrapeJob: State.createDefaultScrapeJob(),
        llmStatus: {},
        ranking: false,
        rankStatus: '',
        rankSequenceId: 0,
        rankAbortController: null,
        rankDebounceTimer: null,
        scrapeEventSource: null,
        sseConnected: false,
        sseReconnectTimer: null,
        pagehideBound: false,
        showLogs: false,
        logFilePath: './logs/property-agent.log',
        logLines: [],
        commuteReports: {},
        commuteAbortControllers: {},
        commuteSeqByListing: {},
        filters: State.createInitialFilters(),

        // AI chat assistant
        chatOpen: false,
        chatInput: '',
        chatBusy: false,
        chatAbortController: null,
        chatSequenceId: 0,
        chatShowDetails: State.loadPersistedChatShowDetails(),
        chatMessages: State.loadPersistedChatMessages(),
        chatLiveStatus: '',
        chatLiveTools: [],
        chatLiveThinking: '',
        chatLiveReply: '',
        chatHints: [
            'Summarise my current filters',
            'Why is property #1 marked with off-street parking?',
            'What is the average price of detached homes in Bearsden?',
            'Show recent error logs',
            'Fetch latest listings from Rightmove for Glasgow Central'
        ],

        // Phase 3 UI & Domain State (FEAT-01 .. FEAT-07)
        showSecondCommuter: false,
        showScottishFinance: true,
        offersOverSelectValue: 'AUTO',
        viewMode: 'LIST', // 'LIST', 'SPLIT', 'MAP'
        transitMapData: null,
        transitAbortController: null,
        transitSequenceId: 0,
        lastTransitMapKey: '',
        mapController: null,
        mapPreviewProperty: null,
        mapLayers: { rail: true, subway: true, schools: false, radius: true },
        workflowSummary: { shortlistedCount: 0, hiddenCount: 0, homeReportsCount: 0 },
        compareIds: [],
        compareCache: {},
        showCompareModal: false,
        modalViewingStatus: 'NONE',
        modalViewingNotes: '',
        savingWorkflow: false,
        workflowSavedMsg: '',
        hrRawText: '',
        hrAnalyzing: false,
        hrStatusMsg: '',
        hrErrorMsg: '',

        safeExternalUrl(url) {
            if (typeof url !== 'string') return '#';
            const trimmed = url.trim();
            if (!trimmed) return '#';
            if (trimmed.startsWith('/') && !trimmed.startsWith('//')) return trimmed;
            if (/^https?:\/\//i.test(trimmed)) return trimmed;
            return '#';
        },

        buildSanitizedFilters() {
            const copy = JSON.parse(JSON.stringify(this.filters));
            copy.radiusMiles = clampNum(copy.radiusMiles, 15.0, 0.5, 50.0);
            copy.minServicesPerHour = clampInt(copy.minServicesPerHour, 0, 0, 60);
            copy.maxPrice = clampInt(copy.maxPrice, 500000, 0, 10000000);
            copy.minBedrooms = clampInt(copy.minBedrooms, 1, 0, 15);
            copy.maxDoorToCentralCommuteMins = clampInt(copy.maxDoorToCentralCommuteMins, 45, 5, 240);
            copy.maxSecondCommuteMins = clampInt(copy.maxSecondCommuteMins, 45, 5, 240);
            copy.depositPct = clampInt(copy.depositPct, 15, 0, 100);
            copy.maxUpfrontCashGbp = clampInt(copy.maxUpfrontCashGbp, 0, 0, 10000000);
            if (copy.offersOverPremiumPct !== null && copy.offersOverPremiumPct !== undefined && copy.offersOverPremiumPct !== '') {
                copy.offersOverPremiumPct = clampInt(copy.offersOverPremiumPct, 0, -20, 50);
            } else {
                copy.offersOverPremiumPct = null;
            }
            if (copy.additionalDwelling) {
                copy.firstTimeBuyer = false;
            }
            return copy;
        },

        handleEscapeKey() {
            if (this.showCompareModal) {
                this.showCompareModal = false;
            } else if (this.selectedProperty !== null) {
                this.selectedProperty = null;
            } else if (this.chatOpen) {
                this.chatOpen = false;
            }
        },

        cleanupResources() {
            if (this.rankDebounceTimer) {
                clearTimeout(this.rankDebounceTimer);
                this.rankDebounceTimer = null;
            }
            if (this.scrapePollTimer) {
                clearInterval(this.scrapePollTimer);
                this.scrapePollTimer = null;
            }
            if (this.embedPollTimer) {
                clearTimeout(this.embedPollTimer);
                this.embedPollTimer = null;
            }
            if (this.sseReconnectTimer) {
                clearTimeout(this.sseReconnectTimer);
                this.sseReconnectTimer = null;
            }
            if (this.scrapeEventSource) {
                try { this.scrapeEventSource.close(); } catch (e) {}
                this.scrapeEventSource = null;
            }
            this.sseConnected = false;
            for (const ctrl of [this.rankAbortController, this.transitAbortController, this.semanticAbortController, this.chatAbortController]) {
                if (ctrl) {
                    try { ctrl.abort(); } catch (e) {}
                }
            }
            for (const k of Object.keys(this.commuteAbortControllers || {})) {
                try { this.commuteAbortControllers[k].abort(); } catch (e) {}
            }
            this.commuteAbortControllers = {};
            if (this.mapController && typeof this.mapController.destroy === 'function') {
                this.mapController.destroy();
                this.mapController = null;
            }
        },

        async initApp() {
            if (!this.pagehideBound) {
                this.pagehideBound = true;
                window.addEventListener('pagehide', () => this.cleanupResources());
            }
            await this.loadScrapeStatus(true);
            this.initSse();
            await Promise.all([
                this.loadLlmStatus(),
                this.loadStations(),
                this.loadSuggestions(),
                this.fetchEmbeddingStats(),
                this.loadWorkflowSummary()
            ]);
            if (this.embeddingInProgress) {
                this.startEmbeddingPoll();
            }
            await this.runRanker();
            await this.loadLogs();
        },

        async loadWorkflowSummary() {
            try {
                this.workflowSummary = await Api.getWorkflowSummary();
            } catch (e) {}
        },

        async loadTransitMapData() {
            const center = (this.filters.centerLocation || '').trim();
            const second = (this.filters.secondCenterLocation || '').trim();
            const hubKey = center + '|' + second;
            if (hubKey === this.lastTransitMapKey && this.transitMapData) {
                return;
            }
            if (this.transitAbortController) {
                try { this.transitAbortController.abort(); } catch (e) {}
            }
            this.transitAbortController = new AbortController();
            const seq = ++this.transitSequenceId;
            try {
                const data = await Api.getTransitMapData(center, second, this.transitAbortController.signal);
                if (seq === this.transitSequenceId) {
                    this.transitMapData = data;
                    this.lastTransitMapKey = hubKey;
                    this.refreshMap(false);
                }
            } catch (e) {
                if (e && e.name === 'AbortError') return;
            }
        },

        setViewMode(mode) {
            this.viewMode = mode;
            if (mode === 'SPLIT' || mode === 'MAP') {
                this.$nextTick(() => {
                    if (this.viewMode !== 'SPLIT' && this.viewMode !== 'MAP') return;
                    this.ensureMapInitialized();
                    this.refreshMap(true);
                });
            }
        },

        ensureMapInitialized() {
            if (this.mapController) return;
            const canvas = this.$refs && this.$refs.transitMapCanvas;
            if (!canvas || !MapEngine) return;
            this.mapController = MapEngine.createController(canvas, {
                onSelectProperty: (prop) => {
                    this.mapPreviewProperty = prop;
                }
            });
            this.mapController.setLayers(this.mapLayers);
        },

        refreshMap(autoFit) {
            if (this.viewMode !== 'SPLIT' && this.viewMode !== 'MAP') return;
            this.ensureMapInitialized();
            if (!this.mapController) return;
            this.mapController.updateData(this.transitMapData, this.results, this.filters, !!autoFit);
        },

        toggleMapLayer(layerKey) {
            this.mapLayers[layerKey] = !this.mapLayers[layerKey];
            if (this.mapController) {
                this.mapController.setLayers(this.mapLayers);
            }
        },

        mapZoom(factor) {
            if (this.mapController) {
                this.mapController.zoomBy(factor);
            }
        },

        mapResetFit() {
            if (this.mapController) {
                this.mapController.fitBounds();
            }
        },

        focusPropertyOnMap(prop) {
            if (!prop) return;
            const needsModeSwitch = this.viewMode === 'LIST';
            if (needsModeSwitch) {
                this.viewMode = 'SPLIT';
            }
            this.mapPreviewProperty = prop;
            this.$nextTick(() => {
                if (this.viewMode !== 'SPLIT' && this.viewMode !== 'MAP') return;
                this.ensureMapInitialized();
                if (needsModeSwitch) {
                    this.refreshMap(true);
                }
                if (this.mapController) {
                    this.mapController.selectListing(prop.listingId);
                }
            });
        },

        toggleSecondCommuter() {
            this.showSecondCommuter = !this.showSecondCommuter;
            if (!this.showSecondCommuter && this.filters.secondCenterLocation) {
                this.filters.secondCenterLocation = '';
                this.runRanker();
            }
        },

        onOffersOverModeChange() {
            if (this.offersOverSelectValue === 'AUTO') {
                this.filters.offersOverPremiumPct = null;
            } else {
                const parsed = parseInt(this.offersOverSelectValue, 10);
                this.filters.offersOverPremiumPct = isNaN(parsed) ? null : parsed;
            }
            this.triggerRanker(80);
        },

        setWorkflowTab(tab) {
            this.filters.workflowFilter = tab;
            this.runRanker();
        },

        syncWorkflowAcrossState(listingId, updated) {
            if (!listingId || !updated) return;
            const match = (this.results || []).find(r => r.listingId === listingId);
            if (match) match.workflow = updated;
            if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                this.selectedProperty.workflow = updated;
            }
            if (this.mapPreviewProperty && this.mapPreviewProperty.listingId === listingId) {
                this.mapPreviewProperty.workflow = updated;
            }
            if (this.compareCache && this.compareCache[listingId]) {
                this.compareCache[listingId].workflow = updated;
            }
        },

        async fetchEmbeddingStats() {
            this.embeddingStats = await Api.getEmbeddingStats();
            if (typeof this.embeddingStats.embeddingInProgress === 'boolean') {
                this.embeddingInProgress = this.embeddingStats.embeddingInProgress;
            }
        },

        startEmbeddingPoll() {
            if (this.embedPollTimer) {
                clearTimeout(this.embedPollTimer);
                this.embedPollTimer = null;
            }
            this.embedPollErrors = 0;
            const pollEmbeddings = async () => {
                try {
                    await this.fetchEmbeddingStats();
                    this.embedPollErrors = 0;
                    if (this.embeddingStats && this.embeddingStats.embeddingInProgress) {
                        this.embedPollTimer = setTimeout(pollEmbeddings, 1500);
                    } else {
                        this.embedPollTimer = null;
                        this.embeddingInProgress = false;
                        if (this.filters.dynamicCriteria.length > 0) {
                            this.runRanker();
                        }
                    }
                } catch (e) {
                    this.embedPollErrors += 1;
                    if (this.embedPollErrors >= 5) {
                        this.embedPollTimer = null;
                        this.embeddingInProgress = false;
                        this.scrapeStatus = 'Embedding stats polling paused: ' + (e.message || 'network error');
                    } else {
                        this.embedPollTimer = setTimeout(pollEmbeddings, 2500);
                    }
                }
            };
            this.embedPollTimer = setTimeout(pollEmbeddings, 1000);
        },

        async triggerEmbedAll() {
            if (this.embeddingInProgress) return;
            this.embeddingInProgress = true;
            try {
                const res = await Api.triggerEmbedAll();
                if (!res.ok) {
                    try { await this.fetchEmbeddingStats(); } catch (ignored) {}
                    if (!this.embeddingStats.embeddingInProgress) {
                        this.embeddingInProgress = false;
                    } else {
                        this.startEmbeddingPoll();
                    }
                    if (res.data && res.data.message) {
                        this.scrapeStatus = res.data.message;
                    }
                    return;
                }
                this.startEmbeddingPoll();
            } catch (e) {
                this.embeddingInProgress = false;
                this.scrapeStatus = 'Failed to start vector embedding sync: ' + (e.message || 'error');
            }
        },

        async runSemanticSearch() {
            const q = this.semanticQuery.trim();
            if (!q) return;

            if (this.semanticAbortController) {
                try { this.semanticAbortController.abort(); } catch (e) {}
            }
            this.semanticAbortController = new AbortController();
            const seq = ++this.semanticSequenceId;

            const prevQ = (this.semanticQueryActive || '').trim();
            if (prevQ && prevQ.toLowerCase() !== q.toLowerCase()) {
                const prevIdx = this.filters.dynamicCriteria.findIndex(c => c.rule.toLowerCase() === prevQ.toLowerCase());
                if (prevIdx !== -1) {
                    this.filters.dynamicCriteria.splice(prevIdx, 1);
                }
            }

            this.searchingSemantic = true;
            this.semanticQueryActive = q;

            const existingIdx = this.filters.dynamicCriteria.findIndex(c => c.rule.toLowerCase() === q.toLowerCase());
            if (existingIdx === -1) {
                this.filters.dynamicCriteria.unshift({ rule: q, priority: 'HIGH' });
            }
            this.runRanker();

            try {
                const data = await Api.semanticSearch(q, this.semanticAbortController.signal);
                if (seq === this.semanticSequenceId) {
                    this.semanticResults = data.results || [];
                }
            } catch (e) {
                if (e && e.name === 'AbortError') return;
                if (seq === this.semanticSequenceId) {
                    this.semanticResults = [];
                    this.rankStatus = 'Semantic search error: ' + (e.message || 'error');
                }
            } finally {
                if (seq === this.semanticSequenceId) {
                    this.searchingSemantic = false;
                }
            }
        },

        clearSemanticSearch() {
            if (this.semanticAbortController) {
                try { this.semanticAbortController.abort(); } catch (e) {}
            }
            this.semanticSequenceId++;
            this.searchingSemantic = false;
            const q = (this.semanticQueryActive || '').toLowerCase();
            this.semanticResults = null;
            this.semanticQuery = '';
            this.semanticQueryActive = '';
            if (q) {
                const idx = this.filters.dynamicCriteria.findIndex(c => c.rule.toLowerCase() === q);
                if (idx !== -1) {
                    this.filters.dynamicCriteria.splice(idx, 1);
                    this.runRanker();
                }
            }
        },

        scrapeScopeWarning() {
            if (!this.scrapeJob || this.scrapeJob.running || this.totalIndexedCount === 0) return '';
            const hasScope = (this.scrapeJob.lastScrapedMaxPrice > 0)
                || (this.scrapeJob.lastScrapedRadiusMiles > 0)
                || (Array.isArray(this.scrapeJob.lastScrapedPropertyTypes) && this.scrapeJob.lastScrapedPropertyTypes.length > 0);
            if (!hasScope) return '';
            const reasons = [];
            if (this.scrapeJob.lastScrapedMaxPrice > 0 && Number(this.filters.maxPrice) > this.scrapeJob.lastScrapedMaxPrice) {
                reasons.push('Max Price (£' + Number(this.filters.maxPrice).toLocaleString() + ' > scraped £' + Number(this.scrapeJob.lastScrapedMaxPrice).toLocaleString() + ')');
            }
            if (this.scrapeJob.lastScrapedRadiusMiles > 0 && Number(this.filters.radiusMiles) > this.scrapeJob.lastScrapedRadiusMiles + 0.5) {
                reasons.push('Radius (' + this.filters.radiusMiles + ' mi > scraped ' + this.scrapeJob.lastScrapedRadiusMiles + ' mi)');
            }
            const minBeds = Number(this.filters.minBedrooms);
            if (Number.isFinite(minBeds) && minBeds > 0 && minBeds < (this.scrapeJob.lastScrapedMinBedrooms || 1)) {
                reasons.push('Min Beds (' + minBeds + ' < scraped ' + this.scrapeJob.lastScrapedMinBedrooms + ')');
            }
            const scrapedTypes = (this.scrapeJob.lastScrapedPropertyTypes || []).map(t => t.toLowerCase());
            if (scrapedTypes.length > 0 && scrapedTypes.length < 5) {
                const missingTypes = (this.filters.propertyTypes || []).filter(t => !scrapedTypes.includes(t.toLowerCase()));
                if (missingTypes.length > 0) {
                    reasons.push('Types (' + missingTypes.join(', ') + ' excluded in last scrape)');
                }
            }
            if (reasons.length === 0) return '';
            return 'Live sliders exceed last portal scrape scope: ' + reasons.join(' • ') + '.';
        },

        scrapeProgressPercent() {
            if (!this.scrapeJob || !this.scrapeJob.running) return 100;
            if (this.scrapeJob.currentImageTotal > 0) {
                return Math.max(6, Math.min(98, Math.round((this.scrapeJob.currentImageIndex / this.scrapeJob.currentImageTotal) * 100)));
            }
            if (this.scrapeJob.currentCorridorMaxPages > 0 && this.scrapeJob.currentPage > 0) {
                return Math.max(8, Math.min(95, Math.round((this.scrapeJob.currentPage / this.scrapeJob.currentCorridorMaxPages) * 100)));
            }
            if (this.scrapeJob.corridorsTotal > 0) {
                return Math.max(8, Math.min(95, Math.round((this.scrapeJob.corridorsCompleted / this.scrapeJob.corridorsTotal) * 100)));
            }
            return 15;
        },

        async loadScrapeStatus(syncScopeIfRunning = false) {
            try {
                const data = await Api.getScrapeStatus();
                this.scrapeJob = State.createDefaultScrapeJob(data);
                this.scraping = !!data.running;
                if (typeof data.totalIndexedCount === 'number') {
                    this.totalIndexedCount = data.totalIndexedCount;
                }
                if (syncScopeIfRunning && data.running && data.jobType === 'SCRAPE_AND_INDEX') {
                    if (data.targetCenter) this.filters.centerLocation = data.targetCenter;
                    if (data.targetRadiusMiles) this.filters.radiusMiles = data.targetRadiusMiles;
                }
                if (data.running) {
                    this.scrapeBannerDismissed = false;
                    this.startFallbackPollingIfNeeded();
                }
            } catch (e) {}
        },

        stopFallbackPolling() {
            if (this.scrapePollTimer) {
                clearInterval(this.scrapePollTimer);
                this.scrapePollTimer = null;
            }
        },

        initSse() {
            if (this.sseReconnectTimer) {
                clearTimeout(this.sseReconnectTimer);
                this.sseReconnectTimer = null;
            }
            if (!window.EventSource || this.scrapeEventSource) {
                if (!window.EventSource) this.startFallbackPollingIfNeeded();
                return;
            }
            try {
                const es = new EventSource('/api/properties/scrape-events');
                es.onopen = () => {
                    this.sseConnected = true;
                    this.stopFallbackPolling();
                };
                es.addEventListener('status', async (e) => {
                    this.sseConnected = true;
                    this.stopFallbackPolling();
                    try {
                        const data = JSON.parse(e.data);
                        const prevNewly = this.scrapeJob ? (this.scrapeJob.newlyIndexedCount || 0) : 0;
                        const prevTotal = this.totalIndexedCount;
                        const wasRunning = this.scrapeJob && this.scrapeJob.running;

                        this.scrapeJob = State.createDefaultScrapeJob(data);
                        this.scraping = !!data.running;
                        if (!wasRunning && data.running) {
                            this.scrapeBannerDismissed = false;
                            this.cancellingJob = false;
                        } else if (!data.running) {
                            this.cancellingJob = false;
                        }
                        if (typeof data.totalIndexedCount === 'number') {
                            this.totalIndexedCount = data.totalIndexedCount;
                        }

                        if ((data.newlyIndexedCount || 0) > prevNewly || data.totalIndexedCount !== prevTotal) {
                            await this.loadSuggestions();
                            this.triggerRanker(150);
                        }
                        if (wasRunning && !data.running) {
                            this.scrapeStatus = data.statusMessage || '';
                            await this.loadLlmStatus();
                            await this.loadSuggestions();
                            await this.fetchEmbeddingStats();
                            await this.loadWorkflowSummary();
                            await this.runRanker();
                            if (this.showLogs) await this.loadLogs();
                        }
                    } catch (err) {}
                });
                es.onerror = () => {
                    this.sseConnected = false;
                    if (this.scrapeJob && this.scrapeJob.running) {
                        this.startFallbackPollingIfNeeded();
                    }
                    if (es.readyState === EventSource.CLOSED) {
                        try { es.close(); } catch (err) {}
                        if (this.scrapeEventSource === es) {
                            this.scrapeEventSource = null;
                        }
                        if (!this.sseReconnectTimer) {
                            this.sseReconnectTimer = setTimeout(() => {
                                this.sseReconnectTimer = null;
                                this.initSse();
                            }, 5000);
                        }
                    }
                };
                this.scrapeEventSource = es;
            } catch (err) {
                this.sseConnected = false;
                this.startFallbackPollingIfNeeded();
            }
        },

        startFallbackPollingIfNeeded() {
            if (this.sseConnected || this.scrapePollTimer) return;
            this.scrapePollTimer = setInterval(async () => {
                if (this.sseConnected) {
                    this.stopFallbackPolling();
                    return;
                }
                if (this.pollingInFlight) return;
                this.pollingInFlight = true;
                try {
                    const prevTotal = this.totalIndexedCount;
                    const prevNewly = this.scrapeJob ? (this.scrapeJob.newlyIndexedCount || 0) : 0;
                    const wasRunning = this.scrapeJob && this.scrapeJob.running;
                    const data = await Api.getScrapeStatus();
                    this.scrapeJob = State.createDefaultScrapeJob(data);
                    this.scraping = !!data.running;
                    if (!wasRunning && data.running) {
                        this.scrapeBannerDismissed = false;
                        this.cancellingJob = false;
                    }
                    if (typeof data.totalIndexedCount === 'number') {
                        this.totalIndexedCount = data.totalIndexedCount;
                    }

                    if ((data.newlyIndexedCount || 0) > prevNewly || data.totalIndexedCount !== prevTotal) {
                        await this.loadSuggestions();
                        await this.runRanker();
                    }
                    if (this.showLogs) {
                        await this.loadLogs();
                    }

                    if (!data.running) {
                        this.cancellingJob = false;
                        this.stopFallbackPolling();
                        this.scrapeStatus = data.statusMessage || '';
                        await this.loadLlmStatus();
                        await this.loadSuggestions();
                        await this.fetchEmbeddingStats();
                        await this.loadWorkflowSummary();
                        await this.runRanker();
                        await this.loadLogs();
                    }
                } catch (e) {
                } finally {
                    this.pollingInFlight = false;
                }
            }, 2000);
        },

        async loadStations() {
            try {
                this.stations = await Api.getStations();
            } catch (e) {
                this.stations = [];
            }
        },

        async loadLlmStatus() {
            try {
                this.llmStatus = await Api.getLlmStatus();
            } catch (e) {
                this.llmStatus = { modeDescription: 'LLM Status Check Failed' };
            }
        },

        async openPropertyModal(prop) {
            if (!prop) return;
            const listingId = prop.listingId;
            this.selectedProperty = prop;
            this.modalViewingStatus = (prop.workflow && prop.workflow.viewingStatus) ? prop.workflow.viewingStatus : 'NONE';
            this.modalViewingNotes = (prop.workflow && prop.workflow.viewingNotes) ? prop.workflow.viewingNotes : '';
            this.workflowSavedMsg = '';
            this.hrStatusMsg = '';
            this.hrErrorMsg = '';
            this.hrRawText = '';
            this.modalDetailLoading = false;
            this.modalDetailError = '';
            const validPhotos = Array.isArray(prop.allImageUrls)
                ? prop.allImageUrls.filter(u => this.isRealMediaUrl(u))
                : [];
            this.activeModalPhoto = validPhotos.length > 0
                ? validPhotos[0]
                : (this.isRealMediaUrl(prop.thumbnailUrl) ? prop.thumbnailUrl : this.placeholderImageUrl);
            if (!prop.rawDescription || !prop.llmResponseLog) {
                this.modalDetailLoading = true;
                try {
                    const detail = await Api.getPropertyDetail(listingId);
                    prop.rawDescription = detail.rawDescription || '';
                    prop.llmResponseLog = detail.llmResponseLog || '';
                    if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                        this.selectedProperty.rawDescription = prop.rawDescription;
                        this.selectedProperty.llmResponseLog = prop.llmResponseLog;
                    }
                } catch (e) {
                    if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                        this.modalDetailError = 'Could not load full description: ' + (e.message || 'request failed');
                    }
                    console.warn('Could not fetch full property detail', e);
                } finally {
                    if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                        this.modalDetailLoading = false;
                    }
                }
            }
        },

        isRealMediaUrl(url) {
            return typeof url === 'string' && url.trim() !== '' && !url.endsWith('/placeholder.jpg');
        },

        realPhotoCount(prop) {
            if (!prop) return 0;
            if (Array.isArray(prop.allImageUrls) && prop.allImageUrls.length > 0) {
                return prop.allImageUrls.filter(u => this.isRealMediaUrl(u)).length;
            }
            return this.isRealMediaUrl(prop.thumbnailUrl) ? 1 : 0;
        },

        realFloorplanUrls(prop) {
            if (!prop) return [];
            const candidates = (Array.isArray(prop.allFloorplanUrls) && prop.allFloorplanUrls.length > 0)
                ? prop.allFloorplanUrls
                : (prop.floorplanUrl ? [prop.floorplanUrl] : []);
            return candidates.filter(u => this.isRealMediaUrl(u));
        },

        realMediaCount(prop) {
            return this.realPhotoCount(prop) + this.realFloorplanUrls(prop).length;
        },

        async runCommuteResearch(prop) {
            if (!prop) return;
            const listingId = prop.listingId;
            if (this.commuteAbortControllers[listingId]) {
                try { this.commuteAbortControllers[listingId].abort(); } catch (e) {}
            }
            const controller = new AbortController();
            this.commuteAbortControllers[listingId] = controller;
            const seq = (this.commuteSeqByListing[listingId] || 0) + 1;
            this.commuteSeqByListing[listingId] = seq;

            this.commuteReports = {
                ...this.commuteReports,
                [listingId]: {
                    loading: true,
                    report: this.commuteReports[listingId] ? this.commuteReports[listingId].report : null,
                    showThinking: false,
                    showDossier: false,
                    hidden: false
                }
            };
            try {
                const data = await Api.researchCommute(
                    listingId,
                    this.filters.centerLocation,
                    this.filters.transportModes,
                    controller.signal
                );
                if (this.commuteSeqByListing[listingId] !== seq) return;
                this.commuteReports = {
                    ...this.commuteReports,
                    [listingId]: {
                        loading: false,
                        report: data,
                        showThinking: false,
                        showDossier: false,
                        hidden: false
                    }
                };
                if (this.showLogs) {
                    await this.loadLogs();
                }
            } catch (e) {
                if (e && e.name === 'AbortError') return;
                if (this.commuteSeqByListing[listingId] !== seq) return;
                this.commuteReports = {
                    ...this.commuteReports,
                    [listingId]: {
                        loading: false,
                        report: {
                            modelUsed: 'Error',
                            targetLocation: this.filters.centerLocation || 'Glasgow Central',
                            llmThinking: '',
                            llmCommuteBreakdown: 'Failed to run LLM commute research: ' + e.message,
                            groundedDossier: ''
                        },
                        showThinking: false,
                        showDossier: false,
                        hidden: false
                    }
                };
            } finally {
                if (this.commuteAbortControllers[listingId] === controller) {
                    delete this.commuteAbortControllers[listingId];
                }
            }
        },

        isCommuteLoading(listingId) {
            return !!(this.commuteReports && this.commuteReports[listingId] && this.commuteReports[listingId].loading);
        },

        hasCommuteReport(listingId) {
            return !!(this.commuteReports && this.commuteReports[listingId] && this.commuteReports[listingId].report);
        },

        isCommuteVisible(listingId) {
            return !!(this.commuteReports && this.commuteReports[listingId] && this.commuteReports[listingId].report && !this.commuteReports[listingId].hidden);
        },

        getCommuteReport(listingId) {
            return (this.commuteReports && this.commuteReports[listingId]) ? this.commuteReports[listingId].report : null;
        },

        getCommuteButtonLabel(listingId) {
            if (this.isCommuteLoading(listingId)) return 'Generating ScotRail/OSM + Gemma Research...';
            if (this.hasCommuteReport(listingId)) return 'Refresh LLM Commute Breakdown';
            return 'LLM Commute Breakdown';
        },

        toggleThinking(listingId) {
            if (!this.commuteReports[listingId]) return;
            this.commuteReports[listingId].showThinking = !this.commuteReports[listingId].showThinking;
            this.commuteReports = { ...this.commuteReports };
        },

        toggleDossier(listingId) {
            if (!this.commuteReports[listingId]) return;
            this.commuteReports[listingId].showDossier = !this.commuteReports[listingId].showDossier;
            this.commuteReports = { ...this.commuteReports };
        },

        closeCommuteReport(listingId) {
            if (!this.commuteReports[listingId]) return;
            this.commuteReports[listingId].hidden = true;
            this.commuteReports = { ...this.commuteReports };
        },

        async reanalyzeLlm(onlyFailed = false) {
            if (this.scrapeJob && this.scrapeJob.running) {
                this.scrapeBannerDismissed = false;
                return;
            }
            this.reanalyzing = true;
            this.cancellingJob = false;
            this.scrapeBannerDismissed = false;
            try {
                const data = await Api.reanalyzeLlm(onlyFailed);
                this.scrapeJob = State.createDefaultScrapeJob(data);
                this.scraping = !!data.running;
                if (typeof data.totalIndexedCount === 'number') {
                    this.totalIndexedCount = data.totalIndexedCount;
                }
                this.scrapeStatus = data.statusMessage || '';
                if (data.running) {
                    this.startFallbackPollingIfNeeded();
                }
            } catch (e) {
                this.scraping = false;
                this.scrapeStatus = 'Failed to start LLM re-analysis: ' + (e.message || 'error');
            } finally {
                this.reanalyzing = false;
            }
        },

        async toggleLogs() {
            this.showLogs = !this.showLogs;
            if (this.showLogs) {
                await this.loadLogs();
            }
        },

        async loadLogs() {
            try {
                const data = await Api.getLogs(220);
                this.logFilePath = data.logFilePath;
                this.totalIndexedCount = data.totalIndexedCount;
                this.logLines = data.lines || [];
            } catch (e) {
                this.logLines = ['Failed to load logs: ' + e.message];
            }
        },

        async loadSuggestions() {
            try {
                this.suggestions = await Api.getSuggestions();
            } catch (e) {
                this.suggestions = [];
            }
        },

        availableSuggestions() {
            const active = this.filters.dynamicCriteria.map(c => c.rule.toLowerCase());
            return this.suggestions.filter(s => !active.includes(s.toLowerCase()));
        },

        addCriterion() {
            if (!this.newRuleText.trim()) return;
            this.filters.dynamicCriteria.push({
                rule: this.newRuleText.trim(),
                priority: this.newRulePriority
            });
            this.newRuleText = '';
            this.runRanker();
        },

        addSuggestion(sug) {
            this.filters.dynamicCriteria.push({ rule: sug, priority: 'HIGH' });
            this.runRanker();
        },

        removeCriterion(idx) {
            const removed = this.filters.dynamicCriteria[idx];
            this.filters.dynamicCriteria.splice(idx, 1);
            if (removed && this.semanticQueryActive && removed.rule.toLowerCase() === this.semanticQueryActive.toLowerCase()) {
                this.semanticResults = null;
                this.semanticQuery = '';
                this.semanticQueryActive = '';
            }
            this.runRanker();
        },

        clearAllCriteria() {
            this.filters.dynamicCriteria = [];
            this.semanticResults = null;
            this.semanticQuery = '';
            this.semanticQueryActive = '';
            this.runRanker();
        },

        showAllDbProperties() {
            this.filters.bypassHardFilters = true;
            this.runRanker();
        },

        relaxSidebarFilters() {
            this.filters.bypassHardFilters = false;
            if (!this.scrapeJob || !this.scrapeJob.running) {
                this.filters.radiusMiles = 25.0;
            }
            this.filters.maxDoorToCentralCommuteMins = 60;
            this.filters.maxSecondCommuteMins = 60;
            this.filters.minServicesPerHour = 1;
            this.filters.maxPrice = Math.max(Number(this.filters.maxPrice) || 0, 500000);
            this.filters.maxUpfrontCashGbp = 0;
            this.filters.minBedrooms = 1;
            this.filters.requireFreeStationParking = false;
            this.filters.requireStepFreeCategoryA = false;
            this.runRanker();
        },

        // ---- AI chat assistant ----
        toggleChat() {
            this.chatOpen = !this.chatOpen;
            if (this.chatOpen) this.scrollChat();
        },

        ...(window.PropertyAgentWorkflowMethods || {}),
        ...(window.PropertyAgentChatMethods || {}),

        resetDefaultCriteria() {
            this.filters.bypassHardFilters = false;
            this.filters.dynamicCriteria = State.createResetCriteria();
            this.runRanker();
        },

        triggerRanker(delayMs = 250) {
            this.filters.bypassHardFilters = false;
            if (this.rankDebounceTimer) {
                clearTimeout(this.rankDebounceTimer);
            }
            this.rankDebounceTimer = setTimeout(() => {
                this.runRanker();
            }, delayMs);
        },

        async runRanker() {
            if (this.rankDebounceTimer) {
                clearTimeout(this.rankDebounceTimer);
                this.rankDebounceTimer = null;
            }
            if (this.rankAbortController) {
                try { this.rankAbortController.abort(); } catch (e) {}
            }
            this.rankAbortController = new AbortController();
            const signal = this.rankAbortController.signal;
            const seq = ++this.rankSequenceId;

            this.ranking = true;
            void this.loadTransitMapData();
            try {
                const payload = this.buildSanitizedFilters();
                const data = await Api.rankProperties(payload, signal);
                if (seq === this.rankSequenceId) {
                    this.results = data;
                    for (const p of data) {
                        if (this.compareIds.includes(p.listingId)) {
                            this.compareCache[p.listingId] = p;
                        }
                    }
                    if (this.mapPreviewProperty) {
                        const updatedPreview = data.find(r => r.listingId === this.mapPreviewProperty.listingId);
                        this.mapPreviewProperty = updatedPreview || null;
                    }
                    this.refreshMap(false);
                    const topInfo = this.results.length > 0
                        ? `Top: ${this.results[0].address} (${this.results[0].overallScore}/100)`
                        : 'No matching properties';
                    const now = new Date().toLocaleTimeString();
                    this.rankStatus = `✓ Ranked ${this.results.length} properties at ${now} — ${topInfo}`;
                }
                if (this.showLogs) {
                    await this.loadLogs();
                }
            } catch (e) {
                if (e && e.name === 'AbortError') {
                    return;
                }
                if (seq === this.rankSequenceId) {
                    this.rankStatus = 'Rank error: ' + e.message;
                }
            } finally {
                if (seq === this.rankSequenceId) {
                    this.ranking = false;
                }
            }
        },

        async syncRightmove() {
            if (this.scrapeJob && this.scrapeJob.running) {
                this.scrapeBannerDismissed = false;
                return;
            }
            this.scraping = true;
            this.cancellingJob = false;
            this.scrapeBannerDismissed = false;
            this.scrapeStatus = '';
            try {
                const data = await Api.triggerScrape(this.buildSanitizedFilters());
                this.scrapeJob = State.createDefaultScrapeJob(data);
                this.scraping = !!data.running;
                if (typeof data.totalIndexedCount === 'number') {
                    this.totalIndexedCount = data.totalIndexedCount;
                }
                this.scrapeStatus = data.statusMessage || '';
                if (data.running) {
                    this.startFallbackPollingIfNeeded();
                } else {
                    await this.loadSuggestions();
                    await this.runRanker();
                    await this.loadLogs();
                }
            } catch (e) {
                this.scraping = false;
                this.scrapeStatus = 'Failed to start background fetch: ' + e.message;
            }
        },

        async clearDatabase() {
            if (this.scrapeJob && this.scrapeJob.running) {
                return;
            }
            if (!confirm(`Clear all ${this.totalIndexedCount} indexed properties from PostgreSQL?`)) {
                return;
            }
            this.clearingDb = true;
            this.scrapeStatus = '';
            try {
                const { ok, data } = await Api.clearDatabase();
                if (!ok) {
                    this.scrapeStatus = (data && data.status) || 'Cannot clear database right now.';
                    await this.loadScrapeStatus();
                    return;
                }
                if (this.embedPollTimer) {
                    clearTimeout(this.embedPollTimer);
                    this.embedPollTimer = null;
                }
                for (const k of Object.keys(this.commuteAbortControllers || {})) {
                    try { this.commuteAbortControllers[k].abort(); } catch (err) {}
                }
                this.commuteAbortControllers = {};
                this.totalIndexedCount = 0;
                this.results = [];
                this.mapPreviewProperty = null;
                this.commuteReports = {};
                this.semanticResults = null;
                this.semanticQuery = '';
                this.semanticQueryActive = '';
                this.selectedProperty = null;
                this.compareIds = [];
                this.compareCache = {};
                this.showCompareModal = false;
                this.embeddingInProgress = false;
                this.embeddingStats = {
                    ...this.embeddingStats,
                    totalProperties: 0,
                    embeddedProperties: 0,
                    totalChunks: 0,
                    embeddingInProgress: false,
                    batchProcessed: 0,
                    batchTotal: 0
                };
                this.scrapeJob = State.createDefaultScrapeJob({
                    targetCenter: this.filters.centerLocation,
                    targetRadiusMiles: this.filters.radiusMiles,
                    currentStep: 'Idle — database cleared',
                    statusMessage: (data && data.status) || 'Database cleared.'
                });
                this.scrapeStatus = (data && data.status) || 'Database cleared.';
                this.rankStatus = 'Database cleared — 0 properties indexed';
                this.refreshMap(false);
                await this.loadSuggestions();
                await this.loadLogs();
            } catch (e) {
                this.scrapeStatus = 'Failed to clear database: ' + (e.message || 'error');
            } finally {
                this.clearingDb = false;
            }
        },

        async cancelScrapeJob() {
            if (!confirm('Are you sure you want to stop the running background job?')) {
                return;
            }
            this.cancellingJob = true;
            try {
                await Api.cancelJob();
                this.scrapeStatus = 'Stopping background job...';
            } catch (e) {
                this.cancellingJob = false;
                console.warn('Failed to stop job', e);
                this.scrapeStatus = 'Failed to stop job: ' + (e.message || 'error');
            }
        },

        hasMustHaveRules() {
            return Array.isArray(this.filters?.dynamicCriteria)
                && this.filters.dynamicCriteria.some(c => c && c.priority === 'MUST_HAVE');
        },

        isMustHaveMissingLine(line) {
            return typeof line === 'string' && line.includes('[MUST_HAVE Missing]');
        },

        missedMustHavesCount(prop) {
            if (!prop || !Array.isArray(prop.compromisedCriteria)) return 0;
            return prop.compromisedCriteria.filter(c => this.isMustHaveMissingLine(c)).length;
        },

        scoreBadgeClass(score) {
            if (score >= 85) return 'bg-emerald-600';
            if (score >= 70) return 'bg-indigo-600';
            return 'bg-amber-500';
        },

        scrapeBannerClasses() {
            if (this.scrapeJob?.running) return 'bg-indigo-950/95 border-indigo-700/60 text-indigo-100';
            if (this.scrapeJob?.state === 'FAILED') return 'bg-rose-950/90 border-rose-700/60 text-rose-200';
            if (this.scrapeJob?.state === 'CANCELLED') return 'bg-amber-950/60 border-amber-600/50 text-amber-200';
            return 'bg-emerald-950/90 border-emerald-700/60 text-emerald-200';
        },

        scrapeSidebarClasses() {
            if (this.scrapeJob?.running) return 'bg-indigo-50 border-indigo-200 text-indigo-900';
            if (this.scrapeJob?.state === 'FAILED') return 'bg-rose-50 border-rose-200 text-rose-800';
            if (this.scrapeJob?.state === 'CANCELLED') return 'bg-amber-50 border-amber-200 text-amber-800';
            return 'bg-emerald-50 border-emerald-200 text-emerald-800';
        },

        scrapeSidebarTitle() {
            if (this.scrapeJob?.running) return '🔄 Local Refetch & Indexing Status (Live)';
            if (this.scrapeJob?.state === 'FAILED') return '⚠ Last Local Refetch Failed';
            if (this.scrapeJob?.state === 'CANCELLED') return '⏹ Last Local Refetch Cancelled';
            return '✓ Last Local Refetch Completed';
        },

        activeScrapeStepText() {
            if (this.cancellingJob || (this.scrapeJob?.statusMessage && this.scrapeJob.statusMessage.toLowerCase().includes('cancel'))) {
                return this.scrapeJob?.statusMessage || 'Cancellation requested — stopping safely...';
            }
            return this.scrapeJob?.currentStep || this.scrapeJob?.statusMessage || '';
        },

        isCustomOffersOver() {
            return Boolean(this.offersOverSelectValue && !['AUTO', '0', '5', '8', '10', '12', '15', '20'].includes(String(this.offersOverSelectValue)));
        },

        isCustomDepositPct() {
            return Number.isFinite(Number(this.filters?.depositPct)) && ![5, 10, 15, 20, 25, 35].includes(Number(this.filters.depositPct));
        }
    };
};
