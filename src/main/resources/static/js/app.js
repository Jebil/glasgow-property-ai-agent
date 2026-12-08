/**
 * Alpine.js root controller for Glasgow Commuter & Family Layout AI Property Ranker (REF-05, REF-06, SIMP-05 & Phase 3).
 */
window.propertyAgentApp = function propertyAgentApp() {
    const State = window.PropertyAgentState;
    const Api = window.PropertyAgentApi;
    const MapEngine = window.GlasgowTransitMap;
    const initialPanes = State.loadPersistedPaneState();
    const initialFilters = State.loadPersistedFilters();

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
        queueStats: State.createDefaultQueueStats(),
        scrapeJobs: State.createDefaultScrapeJobsSnapshot(),
        coverageStatus: State.createDefaultCoverageStatus(),
        trackedMyJobId: null,
        cancellingQueueJob: false,
        coverageAbortController: null,
        myScrapeSchedule: null,
        savingSchedule: false,
        scheduleStatusMsg: '',
        authRequired: false,
        loginUsername: 'admin',
        loginPassword: '',
        loginError: '',
        loggingIn: false,
        currentUser: State.createDefaultCurrentUser(),
        resumingQueue: false,
        showAdminPage: false,
        adminRailStatus: null,
        adminRailLoading: false,
        adminRailError: '',
        adminRailSuccess: '',
        adminRailForm: {
            username: '',
            password: '',
            feedType: 'CIF_HA_TOC_FULL_DAILY',
            refreshPropertyCommutes: true
        },
        adminRailPollTimer: null,
        adminActionBusy: false,
        adminActionStatus: '',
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
        filters: initialFilters,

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
        darkMode: State.loadPersistedTheme() === 'dark',
        mobileFiltersOpen: false,
        mobileToolsOpen: false,
        sidebarCollapsed: initialPanes.sidebarCollapsed,
        showCriteriaPane: initialPanes.showCriteriaPane,
        showSuggestedChips: initialPanes.showSuggestedChips,
        compactCards: initialPanes.compactCards,
        expandedCards: {},
        quickSearch: '',
        sortBy: 'score',
        onlyPriceDrops: false,
        onlyVerifiedHr: false,
        toasts: [],
        nextToastId: 1,
        pageSizeOptions: State.ALLOWED_PAGE_SIZES,
        pageSize: State.loadPersistedPageSize(),
        currentPage: 1,
        lastRankFilterKey: '',
        showSecondCommuter: Boolean(initialFilters.secondCenterLocation && String(initialFilters.secondCenterLocation).trim()),
        showScottishFinance: initialPanes.showScottishFinance,
        showTransitSection: initialPanes.showTransitSection,
        showScrapeSection: initialPanes.showScrapeSection,
        offersOverSelectValue: (initialFilters.offersOverPremiumPct !== null && initialFilters.offersOverPremiumPct !== undefined)
            ? String(initialFilters.offersOverPremiumPct)
            : 'AUTO',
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
        showModalVisionLog: false,
        showModalDescription: true,
        hasRankedOnce: false,
        modalViewingStatus: 'NONE',
        modalViewingNotes: '',
        savingWorkflow: false,
        savingWorkflowByListing: {},
        workflowSavedMsg: '',
        hrRawText: '',
        hrAnalyzing: false,
        hrAnalyzingByListing: {},
        hrStatusMsg: '',
        hrErrorMsg: '',
        savedStations: [],
        showSaveStationForm: false,
        newStationLabel: '',
        newStationIsDefault: true,
        savingStation: false,
        preferencesLoaded: false,
        skipNextPrefSave: false,
        prefSaveTimer: null,
        modalComments: [],
        modalCommentsLoading: false,
        newCommentBody: '',
        savingComment: false,
        editingCommentId: null,
        editingCommentBody: '',
        commentsErrorMsg: '',
        suggestionDebounceTimer: null,
        pageshowBound: false,
        modalWatchersBound: false,
        _modalPreviousFocus: null,
        _bodyOverflowBeforeModal: null,
        _filteredSortCache: null,
        _modalPhotosCache: null,
        _activeFilterChipsCache: null,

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
            if (this.showAdminPage) {
                this.closeAdminPage();
            } else if (this.showCompareModal) {
                this.showCompareModal = false;
            } else if (this.selectedProperty !== null) {
                this.selectedProperty = null;
            } else if (this.chatOpen) {
                this.chatOpen = false;
            }
        },

        cleanupResources() {
            if (this.adminRailPollTimer) {
                clearTimeout(this.adminRailPollTimer);
                this.adminRailPollTimer = null;
            }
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
            if (this.suggestionDebounceTimer) {
                clearTimeout(this.suggestionDebounceTimer);
                this.suggestionDebounceTimer = null;
            }
            if (this.prefSaveTimer) {
                clearTimeout(this.prefSaveTimer);
                this.prefSaveTimer = null;
            }
            if (this.sseReconnectTimer) {
                clearTimeout(this.sseReconnectTimer);
                this.sseReconnectTimer = null;
            }
            if (this._bodyOverflowBeforeModal !== null && document.body) {
                document.body.style.overflow = this._bodyOverflowBeforeModal;
                this._bodyOverflowBeforeModal = null;
            }
            this._modalPreviousFocus = null;
            if (this.scrapeEventSource) {
                try { this.scrapeEventSource.close(); } catch (e) {}
                this.scrapeEventSource = null;
            }
            this.sseConnected = false;
            for (const ctrl of [this.rankAbortController, this.transitAbortController, this.semanticAbortController, this.chatAbortController, this.coverageAbortController]) {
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
            this.applyTheme(this.darkMode);
            if (!this.pagehideBound) {
                this.pagehideBound = true;
                window.addEventListener('pagehide', () => this.cleanupResources());
            }
            if (!this.pageshowBound) {
                this.pageshowBound = true;
                window.addEventListener('pageshow', (e) => {
                    if (e && e.persisted) {
                        this.loadScrapeStatus(true);
                        this.initSse();
                        this.refreshMap(false);
                    }
                });
            }
            if (!this.modalWatchersBound && typeof this.$watch === 'function') {
                this.modalWatchersBound = true;
                const syncModalUiState = (isOpen, wasOpen) => {
                    if (isOpen && !wasOpen) {
                        if (!this._modalPreviousFocus && document.activeElement) {
                            this._modalPreviousFocus = document.activeElement;
                        }
                        if (this._bodyOverflowBeforeModal === null && document.body) {
                            this._bodyOverflowBeforeModal = document.body.style.overflow || '';
                            document.body.style.overflow = 'hidden';
                        }
                    } else if (!isOpen && !this.selectedProperty && !this.showCompareModal && !this.showAdminPage) {
                        if (this._bodyOverflowBeforeModal !== null && document.body) {
                            document.body.style.overflow = this._bodyOverflowBeforeModal;
                            this._bodyOverflowBeforeModal = null;
                        }
                        const prev = this._modalPreviousFocus;
                        this._modalPreviousFocus = null;
                        if (prev && typeof prev.focus === 'function' && document.contains(prev)) {
                            this.$nextTick(() => { try { prev.focus(); } catch (err) {} });
                        }
                    }
                };
                this.$watch('selectedProperty', (val, oldVal) => syncModalUiState(!!val, !!oldVal));
                this.$watch('showCompareModal', (val, oldVal) => syncModalUiState(!!val, !!oldVal));
                this.$watch('showAdminPage', (val, oldVal) => syncModalUiState(!!val, !!oldVal));
            }
            try {
                const authStatus = await Api.getAuthStatus();
                if (authStatus && authStatus.authRequired && !authStatus.authenticated) {
                    this.authRequired = true;
                    return;
                }
            } catch (e) {}
            this.authRequired = false;
            await this.bootstrapAuthenticatedApp();
        },

        async bootstrapAuthenticatedApp() {
            await this.loadCurrentUser();
            State.setActiveUserId(this.currentUser && this.currentUser.userId);
            const userPanes = State.loadPersistedPaneState();
            this.sidebarCollapsed = userPanes.sidebarCollapsed;
            this.showCriteriaPane = userPanes.showCriteriaPane;
            this.showSuggestedChips = userPanes.showSuggestedChips;
            this.compactCards = userPanes.compactCards;
            this.showScottishFinance = userPanes.showScottishFinance;
            this.showTransitSection = userPanes.showTransitSection;
            this.showScrapeSection = userPanes.showScrapeSection;
            this.filters = State.loadPersistedFilters();
            this.pageSize = State.loadPersistedPageSize();
            this.chatMessages = State.loadPersistedChatMessages();
            this.chatShowDetails = State.loadPersistedChatShowDetails();
            await this.loadScrapeStatus(true);
            this.initSse();
            await Promise.all([
                this.loadPreferences(),
                this.loadSavedStations(),
                this.loadLlmStatus(),
                this.loadStations(),
                this.loadSuggestions(),
                this.fetchEmbeddingStats(),
                this.loadWorkflowSummary(),
                this.loadQueueStats(),
                this.loadScrapeJobs(),
                this.loadMyScrapeSchedule()
            ]);
            if (this.embeddingInProgress) {
                this.startEmbeddingPoll();
            }
            this.skipNextPrefSave = true;
            await this.runRanker();
            await this.loadLogs();
            try {
                const params = new URLSearchParams(window.location.search || '');
                if (params.get('view') === 'admin' && this.isAdmin()) {
                    await this.openAdminPage();
                }
            } catch (ignored) {}
        },

        async submitLocalLogin() {
            if (this.loggingIn) return;
            this.loggingIn = true;
            this.loginError = '';
            try {
                const user = await Api.localLogin((this.loginUsername || '').trim(), this.loginPassword || '');
                if (user && user.userId) {
                    this.currentUser = State.createDefaultCurrentUser(user);
                }
                this.loginPassword = '';
                this.authRequired = false;
                await this.bootstrapAuthenticatedApp();
            } catch (e) {
                this.loginError = (e && e.message) ? e.message : 'Invalid username or password.';
            } finally {
                this.loggingIn = false;
            }
        },

        async logoutLocal() {
            try {
                await Api.localLogout();
            } catch (e) {}
            this.cleanupResources();
            this.loginPassword = '';
            this.loginError = '';
            this.authRequired = true;
        },

        isAdmin() {
            return Boolean(this.currentUser && String(this.currentUser.role || '').toUpperCase() === 'ADMIN');
        },

        async loadCurrentUser() {
            try {
                const me = await Api.getCurrentUser();
                if (me && me.userId) {
                    this.currentUser = State.createDefaultCurrentUser(me);
                }
            } catch (e) {}
        },

        async loadPreferences() {
            try {
                const prefs = await Api.getPreferences();
                if (prefs && (prefs.customized || prefs.centerLocation)) {
                    const shouldApply = Boolean(prefs.customized) || !window.localStorage || !window.localStorage.getItem('glasgow_property_filters_v1');
                    if (shouldApply) {
                        this.filters = State.applyServerPreferencesToFilters(this.filters, prefs);
                        this.offersOverSelectValue = (this.filters.offersOverPremiumPct !== null && this.filters.offersOverPremiumPct !== undefined)
                            ? String(this.filters.offersOverPremiumPct)
                            : 'AUTO';
                        this.showSecondCommuter = Boolean(this.filters.secondCenterLocation && String(this.filters.secondCenterLocation).trim());
                    }
                    if (prefs.customized && (prefs.theme === 'dark' || prefs.theme === 'light')) {
                        this.darkMode = prefs.theme === 'dark';
                        this.applyTheme(this.darkMode);
                        State.savePersistedTheme(prefs.theme);
                    }
                }
            } catch (e) {
            } finally {
                this.preferencesLoaded = true;
            }
        },

        buildPreferencesPayload() {
            const f = this.buildSanitizedFilters();
            return {
                centerLocation: f.centerLocation,
                radiusMiles: f.radiusMiles,
                maxDoorToCentralCommuteMins: f.maxDoorToCentralCommuteMins,
                transportModes: f.transportModes,
                minServicesPerHour: f.minServicesPerHour,
                secondCenterLocation: f.secondCenterLocation || '',
                maxSecondCommuteMins: f.maxSecondCommuteMins,
                secondTransportModes: f.secondTransportModes,
                maxPrice: f.maxPrice,
                minBedrooms: f.minBedrooms,
                propertyTypes: f.propertyTypes,
                portalProvider: f.portalProvider,
                requireFreeStationParking: !!f.requireFreeStationParking,
                requireStepFreeCategoryA: !!f.requireStepFreeCategoryA,
                offersOverPremiumPct: f.offersOverPremiumPct,
                depositPct: f.depositPct,
                firstTimeBuyer: !!f.firstTimeBuyer,
                additionalDwelling: !!f.additionalDwelling,
                maxUpfrontCashGbp: f.maxUpfrontCashGbp,
                dynamicCriteria: Array.isArray(f.dynamicCriteria) ? f.dynamicCriteria : [],
                theme: this.darkMode ? 'dark' : 'light'
            };
        },

        schedulePreferencesSave(delayMs = 1000) {
            if (!this.preferencesLoaded) return;
            if (this.prefSaveTimer) {
                clearTimeout(this.prefSaveTimer);
            }
            this.prefSaveTimer = setTimeout(async () => {
                this.prefSaveTimer = null;
                try {
                    await Api.savePreferences(this.buildPreferencesPayload());
                } catch (e) {}
            }, delayMs);
        },

        async loadSavedStations() {
            try {
                const list = await Api.getSavedStations();
                this.savedStations = Array.isArray(list) ? list : [];
            } catch (e) {
                this.savedStations = [];
            }
        },

        isActiveSavedStation(station) {
            if (!station || !this.filters) return false;
            return String(this.filters.centerLocation || '').trim().toLowerCase() === String(station.stationName || '').trim().toLowerCase();
        },

        async applySavedStation(station) {
            if (!station || (this.scrapeJob && this.scrapeJob.running)) return;
            this.filters.centerLocation = station.stationName;
            if (Array.isArray(station.transportModes) && station.transportModes.length > 0) {
                this.filters.transportModes = [...station.transportModes];
            }
            if (Number.isFinite(Number(station.maxCommuteMins))) {
                this.filters.maxDoorToCentralCommuteMins = Number(station.maxCommuteMins);
            }
            this.filters.bypassHardFilters = false;
            await this.runRanker();
            if (typeof this.showToast === 'function') {
                this.showToast('🚆 Target switched to ' + station.label + ' (' + station.stationName + ')');
            }
        },

        openSaveStationForm() {
            this.showSaveStationForm = !this.showSaveStationForm;
            if (this.showSaveStationForm) {
                this.newStationLabel = (this.filters.centerLocation || '').trim();
                this.newStationIsDefault = (this.savedStations || []).length === 0;
            }
        },

        async saveCurrentStation() {
            if (this.savingStation) return;
            const stationName = (this.filters.centerLocation || '').trim();
            const label = (this.newStationLabel || '').trim() || stationName;
            if (!stationName || !label) return;
            this.savingStation = true;
            try {
                const existing = (this.savedStations || []).find(
                    s => String(s.label || '').trim().toLowerCase() === label.toLowerCase()
                );
                const payload = {
                    label: label,
                    stationName: stationName,
                    transportModes: Array.isArray(this.filters.transportModes) && this.filters.transportModes.length > 0
                        ? [...this.filters.transportModes]
                        : ['Train', 'Subway', 'Bus'],
                    maxCommuteMins: Number(this.filters.maxDoorToCentralCommuteMins) || 45,
                    isDefault: !!this.newStationIsDefault
                };
                if (existing) {
                    await Api.updateSavedStation(existing.id, payload);
                } else {
                    await Api.createSavedStation(payload);
                }
                this.showSaveStationForm = false;
                this.newStationLabel = '';
                await this.loadSavedStations();
                if (payload.isDefault) {
                    this.schedulePreferencesSave(150);
                }
                if (typeof this.showToast === 'function') {
                    this.showToast('💾 Saved station preset "' + label + '"');
                }
            } catch (e) {
                if (typeof this.showToast === 'function') {
                    this.showToast('Could not save station: ' + (e.message || 'error'));
                }
            } finally {
                this.savingStation = false;
            }
        },

        async setDefaultSavedStation(station) {
            if (!station || this.savingStation) return;
            this.savingStation = true;
            try {
                await Api.updateSavedStation(station.id, {
                    label: station.label,
                    stationName: station.stationName,
                    transportModes: station.transportModes,
                    maxCommuteMins: station.maxCommuteMins,
                    isDefault: true
                });
                await this.loadSavedStations();
                await this.applySavedStation(station);
            } catch (e) {
                if (typeof this.showToast === 'function') {
                    this.showToast('Could not update default station: ' + (e.message || 'error'));
                }
            } finally {
                this.savingStation = false;
            }
        },

        async deleteSavedStation(station) {
            if (!station || this.savingStation) return;
            this.savingStation = true;
            try {
                await Api.deleteSavedStation(station.id);
                await this.loadSavedStations();
                if (typeof this.showToast === 'function') {
                    this.showToast('Removed saved station "' + station.label + '"');
                }
            } catch (e) {
                if (typeof this.showToast === 'function') {
                    this.showToast('Could not delete station: ' + (e.message || 'error'));
                }
            } finally {
                this.savingStation = false;
            }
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
            this.mapController.updateData(this.transitMapData, this.filteredAndSortedResults(), this.filters, !!autoFit);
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
            this.currentPage = 1;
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
            if (!this.isAdmin()) return;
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

        abortSemanticSearchState(removeDynamicRule = false) {
            if (this.semanticAbortController) {
                try { this.semanticAbortController.abort(); } catch (e) {}
                this.semanticAbortController = null;
            }
            this.semanticSequenceId++;
            this.searchingSemantic = false;
            const q = (this.semanticQueryActive || '').trim().toLowerCase();
            this.semanticResults = null;
            this.semanticQuery = '';
            this.semanticQueryActive = '';
            if (removeDynamicRule && q) {
                const idx = this.filters.dynamicCriteria.findIndex(c => c.rule.toLowerCase() === q);
                if (idx !== -1) {
                    this.filters.dynamicCriteria.splice(idx, 1);
                    return true;
                }
            }
            return false;
        },

        clearSemanticSearch() {
            const removed = this.abortSemanticSearchState(true);
            if (removed) {
                this.runRanker();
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

        scheduleLoadSuggestions(delayMs = 1500) {
            if (this.suggestionDebounceTimer) return;
            this.suggestionDebounceTimer = setTimeout(() => {
                this.suggestionDebounceTimer = null;
                void this.loadSuggestions();
            }, delayMs);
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
                            this.scheduleLoadSuggestions(1500);
                            this.triggerRanker(150);
                        }
                        await this.loadScrapeJobs();
                        if (wasRunning && !data.running) {
                            this.scrapeStatus = data.statusMessage || '';
                            await this.loadLlmStatus();
                            await this.loadSuggestions();
                            await this.fetchEmbeddingStats();
                            await this.loadWorkflowSummary();
                            await this.loadQueueStats();
                            await this.checkScrapeCoverage();
                            await this.runRanker();
                            if (this.showLogs) await this.loadLogs();
                        }
                    } catch (err) {}
                });
                es.addEventListener('queue', async (e) => {
                    this.sseConnected = true;
                    try {
                        const snap = JSON.parse(e.data);
                        await this.applyScrapeJobsSnapshot(snap);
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
                        await this.loadQueueStats();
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
            this.modalComments = [];
            this.newCommentBody = '';
            this.editingCommentId = null;
            this.editingCommentBody = '';
            this.commentsErrorMsg = '';
            this.modalDetailLoading = false;
            this.modalDetailError = '';
            this.showModalVisionLog = false;
            void this.loadModalComments(listingId);
            const validPhotos = Array.isArray(prop.allImageUrls)
                ? prop.allImageUrls.filter(u => this.isRealMediaUrl(u))
                : [];
            this.activeModalPhoto = validPhotos.length > 0
                ? validPhotos[0]
                : (this.isRealMediaUrl(prop.thumbnailUrl) ? prop.thumbnailUrl : this.placeholderImageUrl);
            if (!prop._detailLoaded && (!prop.rawDescription || !prop.llmResponseLog)) {
                this.modalDetailLoading = true;
                try {
                    const detail = await Api.getPropertyDetail(listingId);
                    prop.rawDescription = detail.rawDescription || '';
                    prop.llmResponseLog = detail.llmResponseLog || '';
                    prop._detailLoaded = true;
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
            if (typeof url !== 'string') return false;
            const trimmed = url.trim();
            return trimmed !== ''
                && trimmed !== this.placeholderImageUrl
                && !trimmed.endsWith('/img/placeholder.svg')
                && !trimmed.endsWith('/placeholder.jpg');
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
            if (this.isCommuteLoading(listingId)) return 'Generating Commute...';
            if (this.hasCommuteReport(listingId)) return 'Refresh Commute AI';
            return 'Commute AI';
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
            if (!this.isAdmin()) return;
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
            if (!this.isAdmin()) {
                return;
            }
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
            const rule = this.newRuleText.trim();
            if (!rule) return;
            const existing = this.filters.dynamicCriteria.find(
                c => c && c.rule && c.rule.toLowerCase() === rule.toLowerCase()
            );
            if (existing) {
                existing.priority = this.newRulePriority;
                this.newRuleText = '';
                this.runRanker();
                return;
            }
            this.filters.dynamicCriteria.push({
                rule: rule,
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
                this.abortSemanticSearchState(false);
            }
            this.runRanker();
        },

        clearAllCriteria() {
            this.filters.dynamicCriteria = [];
            this.abortSemanticSearchState(false);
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
            void this.checkScrapeCoverage();
            try {
                const payload = this.buildSanitizedFilters();
                State.savePersistedFilters(payload);
                if (this.skipNextPrefSave) {
                    this.skipNextPrefSave = false;
                } else {
                    this.schedulePreferencesSave(1000);
                }
                const filterKey = JSON.stringify(payload);
                const data = await Api.rankProperties(payload, signal);
                if (seq === this.rankSequenceId) {
                    this.results = data;
                    if (filterKey !== this.lastRankFilterKey) {
                        this.lastRankFilterKey = filterKey;
                        this.currentPage = 1;
                    } else {
                        this.currentPage = Math.min(Math.max(1, this.currentPage), this.totalPages());
                    }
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
                    this.hasRankedOnce = true;
                }
            }
        },

        async syncRightmove(force = false) {
            if (!force && (this.isMyJobRunning() || this.isMyJobQueued())) {
                this.scrapeBannerDismissed = false;
                return;
            }
            if (this.radiusExceedsUserCap()) {
                this.scrapeStatus = 'Radius exceeds the 25 mi limit for standard users.';
                return;
            }
            this.scraping = true;
            this.cancellingJob = false;
            this.scrapeBannerDismissed = false;
            this.scrapeStatus = '';
            try {
                const data = await Api.triggerScrape(this.buildSanitizedFilters(), !!force);
                if (data && data.queueSnapshot) {
                    await this.applyScrapeJobsSnapshot(data.queueSnapshot);
                }
                if (data && data.alreadyCovered) {
                    this.scraping = false;
                    this.scrapeStatus = data.statusMessage || 'Area already covered by recent portal data.';
                    await this.checkScrapeCoverage();
                    if (typeof this.showToast === 'function') {
                        this.showToast('✓ Search area already covered — using local DB');
                    }
                    await this.runRanker();
                    return;
                }
                if (data && data.jobId) {
                    this.trackedMyJobId = data.jobId;
                }
                this.scrapeJob = State.createDefaultScrapeJob(data);
                this.scraping = !!data.running;
                if (typeof data.totalIndexedCount === 'number') {
                    this.totalIndexedCount = data.totalIndexedCount;
                }
                this.scrapeStatus = data.statusMessage || '';
                if (data.queuePosition > 0 && typeof this.showToast === 'function') {
                    this.showToast(`⏳ Added to scrape queue (#${data.queuePosition} in line)`);
                }
                if (data.running || data.jobId) {
                    this.startFallbackPollingIfNeeded();
                    await this.checkScrapeCoverage();
                    await this.loadMyScrapeSchedule();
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
            if (!this.isAdmin()) return;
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
                if (this.rankDebounceTimer) {
                    clearTimeout(this.rankDebounceTimer);
                    this.rankDebounceTimer = null;
                }
                if (this.rankAbortController) {
                    try { this.rankAbortController.abort(); } catch (err) {}
                    this.rankAbortController = null;
                }
                if (this.embedPollTimer) {
                    clearTimeout(this.embedPollTimer);
                    this.embedPollTimer = null;
                }
                if (this.suggestionDebounceTimer) {
                    clearTimeout(this.suggestionDebounceTimer);
                    this.suggestionDebounceTimer = null;
                }
                for (const k of Object.keys(this.commuteAbortControllers || {})) {
                    try { this.commuteAbortControllers[k].abort(); } catch (err) {}
                }
                this.commuteAbortControllers = {};
                this.abortSemanticSearchState(false);
                this.totalIndexedCount = 0;
                this.results = [];
                this.currentPage = 1;
                this.mapPreviewProperty = null;
                this.commuteReports = {};
                this.workflowSummary = { shortlistedCount: 0, hiddenCount: 0, homeReportsCount: 0 };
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
                this.queueStats = State.createDefaultQueueStats();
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

        async loadQueueStats() {
            try {
                const stats = await Api.getScrapeQueueStats();
                this.queueStats = State.createDefaultQueueStats(stats);
            } catch (e) {}
        },

        async loadScrapeJobs() {
            try {
                const snap = await Api.getScrapeJobs();
                await this.applyScrapeJobsSnapshot(snap);
            } catch (e) {}
        },

        async applyScrapeJobsSnapshot(snap) {
            if (!snap || typeof snap !== 'object') return;
            const prevTracked = this.trackedMyJobId;
            this.scrapeJobs = State.createDefaultScrapeJobsSnapshot(snap);
            if (this.scrapeJobs.myJob && this.scrapeJobs.myJob.jobId) {
                this.trackedMyJobId = this.scrapeJobs.myJob.jobId;
            } else if (prevTracked) {
                const doneJob = (this.scrapeJobs.recentCompleted || []).find(j => j && j.jobId === prevTracked);
                if (doneJob) {
                    this.trackedMyJobId = null;
                    if (doneJob.status === 'COMPLETED') {
                        if (typeof this.showToast === 'function') {
                            this.showToast(`✓ Your queued scrape for ${doneJob.centerLocation} finished (+${doneJob.newlyIndexedCount || 0} new homes)`);
                        }
                        await this.loadSuggestions();
                        await this.loadWorkflowSummary();
                        await this.checkScrapeCoverage();
                        await this.runRanker();
                    }
                }
            }
        },

        async checkScrapeCoverage() {
            if (this.coverageAbortController) {
                try { this.coverageAbortController.abort(); } catch (e) {}
            }
            this.coverageAbortController = new AbortController();
            try {
                const res = await Api.checkScrapeCoverage(this.buildSanitizedFilters(), this.coverageAbortController.signal);
                this.coverageStatus = State.createDefaultCoverageStatus(res);
            } catch (e) {
                if (e && e.name === 'AbortError') return;
            }
        },

        isMyJobQueued() {
            return Boolean(this.scrapeJobs && this.scrapeJobs.myJob && this.scrapeJobs.myJob.status === 'QUEUED');
        },

        isMyJobRunning() {
            if (this.scrapeJobs && this.scrapeJobs.myJob && this.scrapeJobs.myJob.status === 'RUNNING') {
                return true;
            }
            if (this.scrapeJob && this.scrapeJob.running) {
                return !this.scrapeJobs || !this.scrapeJobs.activeJob || Boolean(this.scrapeJobs.activeJob.isMine);
            }
            return false;
        },

        canStopActiveBannerJob() {
            return Boolean(this.isAdmin() || this.isMyJobRunning());
        },

        radiusExceedsUserCap() {
            return Boolean(!this.isAdmin() && Number((this.filters && this.filters.radiusMiles) || 15) > 25);
        },

        canSubmitScrape() {
            if (this.clearingDb || this.isMyJobQueued() || this.isMyJobRunning() || this.radiusExceedsUserCap()) {
                return false;
            }
            if (!this.isAdmin() && this.coverageStatus && this.coverageStatus.covered && this.totalIndexedCount > 0) {
                return false;
            }
            return true;
        },

        scrapeButtonLabel() {
            if (this.isMyJobQueued()) {
                return `⏳ Your Scrape Queued (#${this.scrapeJobs.myJob.queuePosition || 1})`;
            }
            if (this.isMyJobRunning()) {
                return `🔄 Your Scrape Running (+${this.scrapeJob?.newlyIndexedCount || 0} • ${this.scrapeJob?.elapsedSeconds || 0}s)`;
            }
            if (this.radiusExceedsUserCap()) {
                return '⚠ Radius > 25 mi (User Cap)';
            }
            if (!this.isAdmin() && this.coverageStatus && this.coverageStatus.covered && this.totalIndexedCount > 0) {
                return '✓ Area Covered (Synced)';
            }
            if ((this.scrapeJob && this.scrapeJob.running) || (this.scrapeJobs && this.scrapeJobs.activeJob)) {
                return `➕ Queue Widened Scrape (#${(this.scrapeJobs?.queuedCount || 0) + 1} in line)`;
            }
            return '🔄 Fetch New Listings (Background)';
        },

        async cancelMyQueuedJob(jobId) {
            if (!jobId || this.cancellingQueueJob) return;
            this.cancellingQueueJob = true;
            try {
                await Api.cancelScrapeQueueJob(jobId);
                if (this.trackedMyJobId === jobId) {
                    this.trackedMyJobId = null;
                }
                await this.loadScrapeJobs();
                await this.loadScrapeStatus();
                await this.checkScrapeCoverage();
                if (typeof this.showToast === 'function') {
                    this.showToast(`Cancelled scrape job #${jobId}`);
                }
            } catch (e) {
                this.scrapeStatus = 'Failed to cancel queued scrape: ' + (e.message || 'error');
            } finally {
                this.cancellingQueueJob = false;
            }
        },

        async loadMyScrapeSchedule() {
            try {
                this.myScrapeSchedule = await Api.getMyScrapeSchedule();
            } catch (e) {}
        },

        async syncCurrentFiltersToDailySchedule() {
            if (this.savingSchedule || this.radiusExceedsUserCap()) return;
            this.savingSchedule = true;
            this.scheduleStatusMsg = '';
            try {
                const f = this.buildSanitizedFilters();
                this.myScrapeSchedule = await Api.saveMyScrapeSchedule({
                    enabled: true,
                    runHourUk: 4,
                    centerLocation: f.centerLocation,
                    radiusMiles: f.radiusMiles,
                    portalProvider: f.portalProvider,
                    propertyTypes: f.propertyTypes,
                    maxPrice: f.maxPrice,
                    minBedrooms: f.minBedrooms
                });
                this.scheduleStatusMsg = '✓ Daily 4:00 AM sweep synced to current scope';
            } catch (e) {
                this.scheduleStatusMsg = '⚠ ' + (e.message || 'Failed to save schedule');
            } finally {
                this.savingSchedule = false;
            }
        },

        async toggleMyDailySchedule() {
            if (this.savingSchedule || !this.myScrapeSchedule) return;
            this.savingSchedule = true;
            this.scheduleStatusMsg = '';
            try {
                const cur = this.myScrapeSchedule;
                this.myScrapeSchedule = await Api.saveMyScrapeSchedule({
                    enabled: !cur.enabled,
                    runHourUk: cur.runHourUk || 4,
                    centerLocation: cur.centerLocation || (this.filters && this.filters.centerLocation) || 'Glasgow Central',
                    radiusMiles: cur.radiusMiles || 15.0,
                    portalProvider: cur.portalProvider || 'all',
                    propertyTypes: Array.isArray(cur.propertyTypes) ? cur.propertyTypes : ['Detached', 'Semi-Detached', 'Bungalow'],
                    maxPrice: cur.maxPrice || 0,
                    minBedrooms: cur.minBedrooms || 0
                });
                this.scheduleStatusMsg = this.myScrapeSchedule.enabled
                    ? '✓ Daily 4:00 AM schedule resumed'
                    : 'Paused personal daily schedule';
            } catch (e) {
                this.scheduleStatusMsg = '⚠ ' + (e.message || 'Failed to update schedule');
            } finally {
                this.savingSchedule = false;
            }
        },

        async resumeQueue(includeFailed = false) {
            if (!this.isAdmin()) return;
            if ((this.scrapeJob && this.scrapeJob.running) || this.resumingQueue) {
                this.scrapeBannerDismissed = false;
                return;
            }
            this.resumingQueue = true;
            this.cancellingJob = false;
            this.scrapeBannerDismissed = false;
            this.scrapeStatus = '';
            try {
                const data = await Api.resumeScrapeQueue(includeFailed);
                this.scrapeJob = State.createDefaultScrapeJob(data);
                this.scraping = !!data.running;
                if (typeof data.totalIndexedCount === 'number') {
                    this.totalIndexedCount = data.totalIndexedCount;
                }
                this.scrapeStatus = data.statusMessage || '';
                if (data.running) {
                    this.startFallbackPollingIfNeeded();
                } else {
                    await this.loadQueueStats();
                    await this.loadSuggestions();
                    await this.runRanker();
                }
            } catch (e) {
                this.scrapeStatus = 'Failed to resume scrape queue: ' + (e.message || 'error');
            } finally {
                this.resumingQueue = false;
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
        },

        mobileFilterSummary() {
            const center = (this.filters && this.filters.centerLocation) || 'Glasgow Central';
            const radius = (this.filters && this.filters.radiusMiles) || 15;
            const maxPrice = Number(this.filters && this.filters.maxPrice);
            const priceStr = (Number.isFinite(maxPrice) && maxPrice > 0)
                ? ('≤£' + (maxPrice >= 1000 ? Math.round(maxPrice / 1000) + 'k' : maxPrice))
                : 'Any £';
            const beds = Number(this.filters && this.filters.minBedrooms) || 1;
            return `${center} • ${radius} mi • ${priceStr} • ${beds}+ beds`;
        },

        applyTheme(isDark) {
            if (typeof document !== 'undefined' && document.documentElement) {
                document.documentElement.classList.toggle('dark', !!isDark);
                const themeMeta = document.querySelector('meta[name="theme-color"]');
                if (themeMeta) {
                    themeMeta.setAttribute('content', isDark ? '#020617' : '#0f172a');
                }
            }
        },

        toggleDarkMode() {
            this.darkMode = !this.darkMode;
            this.applyTheme(this.darkMode);
            State.savePersistedTheme(this.darkMode ? 'dark' : 'light');
            this.schedulePreferencesSave(400);
        },

        totalPages() {
            const total = this.filteredAndSortedResults().length;
            const size = Math.max(1, Number(this.pageSize) || 20);
            return Math.max(1, Math.ceil(total / size));
        },

        pageStartIndex() {
            const size = Math.max(1, Number(this.pageSize) || 20);
            const page = Math.min(Math.max(1, Number(this.currentPage) || 1), this.totalPages());
            return (page - 1) * size;
        },

        pageEndIndex() {
            const total = this.filteredAndSortedResults().length;
            const size = Math.max(1, Number(this.pageSize) || 20);
            return Math.min(total, this.pageStartIndex() + size);
        },

        paginatedResults() {
            const list = this.filteredAndSortedResults();
            if (list.length === 0) return [];
            return list.slice(this.pageStartIndex(), this.pageEndIndex());
        },

        visiblePageNumbers() {
            const total = this.totalPages();
            if (total <= 7) {
                const all = [];
                for (let i = 1; i <= total; i++) {
                    all.push({ key: 'p-' + i, isEllipsis: false, num: i });
                }
                return all;
            }
            const cur = Math.min(Math.max(1, Number(this.currentPage) || 1), total);
            const raw = new Set([1, total, cur - 1, cur, cur + 1]);
            const sorted = Array.from(raw)
                .filter(n => n >= 1 && n <= total)
                .sort((a, b) => a - b);
            const items = [];
            let prev = null;
            for (const p of sorted) {
                if (prev !== null) {
                    if (p - prev === 2) {
                        items.push({ key: 'p-' + (prev + 1), isEllipsis: false, num: prev + 1 });
                    } else if (p - prev > 2) {
                        items.push({ key: 'el-' + prev, isEllipsis: true });
                    }
                }
                items.push({ key: 'p-' + p, isEllipsis: false, num: p });
                prev = p;
            }
            return items;
        },

        goToPage(page, scrollToTop = false) {
            const target = Math.min(Math.max(1, Number(page) || 1), this.totalPages());
            this.currentPage = target;
            if (scrollToTop && this.$refs && this.$refs.resultsTop && typeof this.$refs.resultsTop.scrollIntoView === 'function') {
                this.$nextTick(() => {
                    this.$refs.resultsTop.scrollIntoView({ behavior: 'smooth', block: 'start' });
                });
            }
        },

        onPageSizeChange() {
            const allowed = Array.isArray(this.pageSizeOptions) ? this.pageSizeOptions : [10, 20, 50, 100];
            const parsed = parseInt(this.pageSize, 10);
            this.pageSize = allowed.includes(parsed) ? parsed : 20;
            State.savePersistedPageSize(this.pageSize);
            this.currentPage = 1;
        },

        persistPaneState() {
            State.savePersistedPaneState({
                sidebarCollapsed: !!this.sidebarCollapsed,
                showCriteriaPane: !!this.showCriteriaPane,
                showSuggestedChips: !!this.showSuggestedChips,
                showScottishFinance: !!this.showScottishFinance,
                showTransitSection: !!this.showTransitSection,
                showScrapeSection: !!this.showScrapeSection,
                compactCards: !!this.compactCards
            });
        },

        togglePane(key) {
            if (!key || typeof this[key] !== 'boolean') return;
            this[key] = !this[key];
            this.persistPaneState();
            if (key === 'sidebarCollapsed') {
                this.$nextTick(() => this.refreshMap(false));
            }
        },

        scottishFinanceSummary() {
            const uplift = (this.offersOverSelectValue && this.offersOverSelectValue !== 'AUTO')
                ? ((Number(this.offersOverSelectValue) >= 0 ? '+' : '') + this.offersOverSelectValue + '%')
                : 'Auto uplift';
            const dep = (this.filters && this.filters.depositPct !== undefined) ? (this.filters.depositPct + '% dep') : '15% dep';
            const parts = [uplift, dep];
            if (this.filters && this.filters.additionalDwelling) parts.push('+8% ADS');
            else if (this.filters && this.filters.firstTimeBuyer) parts.push('FTB');
            const maxCash = Number(this.filters && this.filters.maxUpfrontCashGbp);
            if (Number.isFinite(maxCash) && maxCash > 0) {
                parts.push('Cash ≤£' + (maxCash >= 1000 ? Math.round(maxCash / 1000) + 'k' : maxCash));
            }
            return parts.join(' • ');
        },

        transitSummary() {
            const maxMins = (this.filters && this.filters.maxDoorToCentralCommuteMins) || 45;
            const modes = Array.isArray(this.filters && this.filters.transportModes) && this.filters.transportModes.length > 0
                ? this.filters.transportModes.join(', ')
                : 'Any mode';
            let summary = `≤${maxMins}m • ${modes}`;
            if (this.showSecondCommuter && this.filters && this.filters.secondCenterLocation) {
                summary += ' • 2nd commuter';
            }
            return summary;
        },

        scrapeSectionSummary() {
            if (this.scrapeJob && this.scrapeJob.running) {
                return 'Job running (' + (this.scrapeJob.elapsedSeconds || 0) + 's)...';
            }
            const provider = (this.filters && this.filters.portalProvider) || 'rightmove';
            const label = provider === 'all' ? 'All Portals' : (provider === 'onthemarket' ? 'OnTheMarket' : 'Rightmove');
            return `${label} • ${this.totalIndexedCount || 0} in DB`;
        },

        filteredAndSortedResults() {
            const raw = Array.isArray(this.results) ? this.results : [];
            const q = (this.quickSearch || '').trim().toLowerCase();
            const sortBy = this.sortBy || 'score';
            const drops = !!this.onlyPriceDrops;
            const hr = !!this.onlyVerifiedHr;
            const c = this._filteredSortCache;
            if (c && c.raw === raw && c.q === q && c.sortBy === sortBy && c.drops === drops && c.hr === hr) {
                return c.value;
            }
            let list = raw.filter(p => {
                if (!p) return false;
                if (drops && !(Number(p.priceDropGbp || 0) > 0)) return false;
                if (hr && !(p.costBreakdown && p.costBreakdown.homeReportVerified)) return false;
                if (q) {
                    const haystack = [
                        p.title,
                        p.address,
                        p.nearestStationName,
                        p.propertyType,
                        p.schoolAndArea && p.schoolAndArea.nonDenomSecondary,
                        p.schoolAndArea && p.schoolAndArea.neighbourhoodName
                    ].filter(Boolean).join(' ').toLowerCase();
                    if (!haystack.includes(q)) return false;
                }
                return true;
            });

            if (sortBy !== 'score') {
                list = list.slice().sort((a, b) => {
                    switch (sortBy) {
                        case 'price_asc':
                            return (a.priceGbp || 0) - (b.priceGbp || 0);
                        case 'cash_asc': {
                            const ca = a.costBreakdown ? a.costBreakdown.totalUpfrontCashGbp : Number.MAX_SAFE_INTEGER;
                            const cb = b.costBreakdown ? b.costBreakdown.totalUpfrontCashGbp : Number.MAX_SAFE_INTEGER;
                            return ca - cb;
                        }
                        case 'commute_asc':
                            return (a.doorToTargetMins || 999) - (b.doorToTargetMins || 999);
                        case 'value_asc': {
                            const va = (a.costBreakdown && a.costBreakdown.pricePerSqmGbp) ? a.costBreakdown.pricePerSqmGbp : Number.MAX_SAFE_INTEGER;
                            const vb = (b.costBreakdown && b.costBreakdown.pricePerSqmGbp) ? b.costBreakdown.pricePerSqmGbp : Number.MAX_SAFE_INTEGER;
                            return va - vb;
                        }
                        case 'drop_desc':
                            return (b.priceDropGbp || 0) - (a.priceDropGbp || 0);
                        case 'beds_desc':
                            return (b.bedrooms || 0) - (a.bedrooms || 0);
                        default:
                            return (b.overallScore || 0) - (a.overallScore || 0);
                    }
                });
            }
            this._filteredSortCache = { raw, q, sortBy, drops, hr, value: list };
            return list;
        },

        clearQuickFilters() {
            this.quickSearch = '';
            this.sortBy = 'score';
            this.onlyPriceDrops = false;
            this.onlyVerifiedHr = false;
            this.currentPage = 1;
            this.refreshMap(false);
        },

        resetAllFilters() {
            if (this.scrapeJob && this.scrapeJob.running) {
                this.showToast('Cannot reset scope while background scrape is running.');
                return;
            }
            this.filters = State.createInitialFilters();
            this.offersOverSelectValue = 'AUTO';
            this.showSecondCommuter = false;
            this.abortSemanticSearchState(false);
            this.clearQuickFilters();
            State.clearPersistedFilters();
            this.runRanker();
            this.showToast('Filters reset to defaults');
        },

        isCardExpanded(listingId) {
            return !this.compactCards || !!(this.expandedCards && this.expandedCards[listingId]);
        },

        toggleCardExpanded(listingId) {
            if (!listingId) return;
            this.expandedCards = {
                ...this.expandedCards,
                [listingId]: !this.expandedCards[listingId]
            };
        },

        showToast(message, options = {}) {
            if (!message) return;
            const id = this.nextToastId++;
            const durationMs = Number(options.durationMs) || 4500;
            const toast = {
                id,
                message,
                actionLabel: options.actionLabel || '',
                onAction: typeof options.onAction === 'function' ? options.onAction : null,
                timer: null
            };
            toast.timer = setTimeout(() => this.dismissToast(id), durationMs);
            const next = [...(this.toasts || []), toast];
            while (next.length > 3) {
                const dropped = next.shift();
                if (dropped && dropped.timer) clearTimeout(dropped.timer);
            }
            this.toasts = next;
        },

        dismissToast(id) {
            const list = this.toasts || [];
            const found = list.find(t => t.id === id);
            if (found && found.timer) clearTimeout(found.timer);
            this.toasts = list.filter(t => t.id !== id);
        },

        async triggerToastAction(toast) {
            if (!toast) return;
            const fn = toast.onAction;
            this.dismissToast(toast.id);
            if (typeof fn === 'function') {
                try {
                    await fn();
                } catch (e) {
                    this.showToast('Action failed: ' + (e.message || 'error'));
                }
            }
        },

        modalPhotos() {
            const prop = this.selectedProperty;
            if (!prop) return [];
            const imgs = prop.allImageUrls;
            const thumb = prop.thumbnailUrl;
            const c = this._modalPhotosCache;
            if (c && c.prop === prop && c.imgs === imgs && c.thumb === thumb) {
                return c.value;
            }
            const arr = Array.isArray(imgs)
                ? imgs.filter(u => this.isRealMediaUrl(u))
                : [];
            const value = arr.length > 0
                ? arr
                : (this.isRealMediaUrl(thumb) ? [thumb] : []);
            this._modalPhotosCache = { prop, imgs, thumb, value };
            return value;
        },

        activeModalPhotoIndex() {
            const photos = this.modalPhotos();
            if (photos.length === 0) return -1;
            const idx = photos.indexOf(this.activeModalPhoto);
            return idx >= 0 ? idx : 0;
        },

        stepModalPhoto(delta) {
            const photos = this.modalPhotos();
            if (photos.length <= 1) return;
            const cur = this.activeModalPhotoIndex();
            const next = ((cur < 0 ? 0 : cur) + delta + photos.length) % photos.length;
            this.activeModalPhoto = photos[next];
        },

        handleModalKeydown(event) {
            if (!this.selectedProperty) return;
            if (event && (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey)) return;
            const tag = event && event.target && event.target.tagName ? event.target.tagName.toUpperCase() : '';
            if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
            if (event.key === 'ArrowLeft') {
                event.preventDefault();
                this.stepModalPhoto(-1);
            } else if (event.key === 'ArrowRight') {
                event.preventDefault();
                this.stepModalPhoto(1);
            }
        },

        activeFilterChips() {
            const f = this.filters || {};
            const propTypesKey = Array.isArray(f.propertyTypes)
                ? f.propertyTypes.map(t => String(t)).sort().join(',')
                : '';
            const chipKey = JSON.stringify([
                !!f.bypassHardFilters,
                Number(f.maxPrice || 0),
                propTypesKey,
                Number(f.minBedrooms || 0),
                Number(f.maxUpfrontCashGbp || 0),
                !!f.requireFreeStationParking,
                !!f.requireStepFreeCategoryA,
                !!this.showSecondCommuter,
                String(f.secondCenterLocation || '').trim(),
                Number(f.maxSecondCommuteMins || 45),
                !!this.onlyPriceDrops,
                !!this.onlyVerifiedHr,
                String(this.quickSearch || '').trim(),
                this.sortBy || 'score'
            ]);
            if (this._activeFilterChipsCache && this._activeFilterChipsCache.key === chipKey) {
                return this._activeFilterChipsCache.value;
            }
            const chips = [];
            if (f.bypassHardFilters) {
                chips.push({
                    id: 'bypass',
                    label: '🔓 Cutoff Bypass Active',
                    clear: () => { this.filters.bypassHardFilters = false; this.runRanker(); }
                });
            }
            if (Number(f.maxPrice || 0) > 0 && Number(f.maxPrice) !== 500000) {
                chips.push({
                    id: 'maxprice',
                    label: 'Max £' + Number(f.maxPrice).toLocaleString(),
                    clear: () => { this.filters.maxPrice = 500000; this.runRanker(); }
                });
            }
            const normalizedTypes = Array.isArray(f.propertyTypes)
                ? f.propertyTypes.map(t => String(t).toLowerCase()).sort().join(',')
                : '';
            if (Array.isArray(f.propertyTypes) && f.propertyTypes.length > 0
                    && normalizedTypes !== 'bungalow,detached,semi-detached') {
                chips.push({
                    id: 'proptypes',
                    label: 'Types: ' + f.propertyTypes.join(', '),
                    clear: () => { this.filters.propertyTypes = ['Detached', 'Semi-Detached', 'Bungalow']; this.runRanker(); }
                });
            }
            if (Number(f.minBedrooms || 0) > 1) {
                chips.push({
                    id: 'minbeds',
                    label: '≥' + Number(f.minBedrooms) + ' Beds',
                    clear: () => { this.filters.minBedrooms = 1; this.runRanker(); }
                });
            }
            if (Number(f.maxUpfrontCashGbp || 0) > 0) {
                chips.push({
                    id: 'cash',
                    label: 'Cash ≤£' + Number(f.maxUpfrontCashGbp).toLocaleString(),
                    clear: () => { this.filters.maxUpfrontCashGbp = 0; this.runRanker(); }
                });
            }
            if (f.requireFreeStationParking) {
                chips.push({
                    id: 'pr',
                    label: '🅿️ Free P&R Only',
                    clear: () => { this.filters.requireFreeStationParking = false; this.runRanker(); }
                });
            }
            if (f.requireStepFreeCategoryA) {
                chips.push({
                    id: 'cata',
                    label: '♿ Cat A Step-Free',
                    clear: () => { this.filters.requireStepFreeCategoryA = false; this.runRanker(); }
                });
            }
            if (this.showSecondCommuter && f.secondCenterLocation && String(f.secondCenterLocation).trim()) {
                chips.push({
                    id: 'partnerb',
                    label: '👥 Partner B: ' + String(f.secondCenterLocation).trim() + ' (≤' + (f.maxSecondCommuteMins || 45) + 'm)',
                    clear: () => { this.filters.secondCenterLocation = ''; this.showSecondCommuter = false; this.runRanker(); }
                });
            }
            if (this.onlyPriceDrops) {
                chips.push({
                    id: 'drops',
                    label: '📉 Price Drops Only',
                    clear: () => { this.onlyPriceDrops = false; this.currentPage = 1; this.refreshMap(false); }
                });
            }
            if (this.onlyVerifiedHr) {
                chips.push({
                    id: 'hr',
                    label: '📑 Verified HR Only',
                    clear: () => { this.onlyVerifiedHr = false; this.currentPage = 1; this.refreshMap(false); }
                });
            }
            if (this.quickSearch && this.quickSearch.trim()) {
                chips.push({
                    id: 'qsearch',
                    label: 'Search: "' + this.quickSearch.trim() + '"',
                    clear: () => { this.quickSearch = ''; this.currentPage = 1; this.refreshMap(false); }
                });
            }
            if (this.sortBy && this.sortBy !== 'score') {
                const sortNames = {
                    price_asc: 'Sort: Lowest Asking',
                    cash_asc: 'Sort: Lowest Cash',
                    commute_asc: 'Sort: Fastest Commute',
                    value_asc: 'Sort: Best £/m²',
                    drop_desc: 'Sort: Biggest Drop',
                    beds_desc: 'Sort: Most Beds'
                };
                chips.push({
                    id: 'sort',
                    label: sortNames[this.sortBy] || ('Sort: ' + this.sortBy),
                    clear: () => { this.sortBy = 'score'; this.currentPage = 1; }
                });
            }
            this._activeFilterChipsCache = { key: chipKey, value: chips };
            return chips;
        },

        async openAdminPage() {
            if (!this.isAdmin()) return;
            this.showAdminPage = true;
            this.mobileToolsOpen = false;
            this.adminRailError = '';
            this.adminRailSuccess = '';
            this.adminActionStatus = '';
            await this.loadAdminRailStatus();
        },

        closeAdminPage() {
            this.showAdminPage = false;
            if (this.adminRailForm) {
                this.adminRailForm.password = '';
            }
            if (this.adminRailPollTimer) {
                clearTimeout(this.adminRailPollTimer);
                this.adminRailPollTimer = null;
            }
        },

        async loadAdminRailStatus() {
            if (!this.isAdmin()) return;
            try {
                const prevRunning = Boolean(this.adminRailStatus && this.adminRailStatus.running);
                const status = await Api.getAdminRailScheduleStatus();
                this.adminRailStatus = status;
                if (status && status.running) {
                    if (this.adminRailPollTimer) clearTimeout(this.adminRailPollTimer);
                    this.adminRailPollTimer = setTimeout(() => this.loadAdminRailStatus(), 2000);
                } else {
                    if (this.adminRailPollTimer) {
                        clearTimeout(this.adminRailPollTimer);
                        this.adminRailPollTimer = null;
                    }
                    if (status && status.state === 'FAILED' && prevRunning) {
                        this.adminRailError = status.statusMessage || 'Network Rail schedule sync failed.';
                    } else if (status && status.state === 'COMPLETED' && prevRunning) {
                        this.adminRailSuccess = status.statusMessage || 'ScotRail schedule compiled and reloaded.';
                        await this.loadStations();
                        await this.runRanker();
                    }
                }
            } catch (e) {
                this.adminRailError = (e && e.message) ? e.message : 'Failed loading Network Rail status.';
            }
        },

        async submitNetworkRailSync() {
            if (!this.isAdmin() || this.adminRailLoading) return;
            const user = (this.adminRailForm.username || '').trim();
            const pass = this.adminRailForm.password || '';
            if (!user || !pass.trim()) {
                this.adminRailError = 'Network Rail username/email and password are required.';
                return;
            }
            this.adminRailLoading = true;
            this.adminRailError = '';
            this.adminRailSuccess = '';
            try {
                const res = await Api.syncAdminRailSchedule({
                    username: user,
                    password: pass,
                    feedType: this.adminRailForm.feedType || 'CIF_HA_TOC_FULL_DAILY',
                    refreshPropertyCommutes: Boolean(this.adminRailForm.refreshPropertyCommutes)
                });
                this.adminRailForm.password = '';
                this.adminRailStatus = res && res.status ? res.status : res;
                if (res && res._httpStatus === 409) {
                    this.adminRailError = res.message || 'A Network Rail schedule sync is already running.';
                } else {
                    this.adminRailSuccess = 'Download & compile started in background...';
                }
                if (this.adminRailPollTimer) clearTimeout(this.adminRailPollTimer);
                this.adminRailPollTimer = setTimeout(() => this.loadAdminRailStatus(), 1500);
            } catch (e) {
                this.adminRailForm.password = '';
                this.adminRailError = (e && e.message) ? e.message : 'Failed starting Network Rail feed sync.';
            } finally {
                this.adminRailLoading = false;
            }
        },

        async recompileLocalRailFeed() {
            if (!this.isAdmin() || this.adminRailLoading) return;
            this.adminRailLoading = true;
            this.adminRailError = '';
            this.adminRailSuccess = '';
            try {
                const res = await Api.recompileAdminRailSchedule(Boolean(this.adminRailForm.refreshPropertyCommutes));
                this.adminRailStatus = res && res.status ? res.status : res;
                this.adminRailSuccess = 'Recompiling local NTROD toc-full.gz in background...';
                if (this.adminRailPollTimer) clearTimeout(this.adminRailPollTimer);
                this.adminRailPollTimer = setTimeout(() => this.loadAdminRailStatus(), 1500);
            } catch (e) {
                this.adminRailError = (e && e.message) ? e.message : 'Failed compiling local toc-full.gz.';
            } finally {
                this.adminRailLoading = false;
            }
        },

        async recalculateRailCommutesNow() {
            if (!this.isAdmin() || this.adminActionBusy) return;
            this.adminActionBusy = true;
            this.adminRailError = '';
            this.adminRailSuccess = '';
            try {
                const res = await Api.recalculateAdminRailCommutes();
                this.adminRailSuccess = (res && res.message) ? res.message : 'Recalculated stored commutes.';
                await this.loadAdminRailStatus();
                await this.runRanker();
            } catch (e) {
                this.adminRailError = (e && e.message) ? e.message : 'Failed recalculating stored commutes.';
            } finally {
                this.adminActionBusy = false;
            }
        },

        async reconcileMetadataNow() {
            if (!this.isAdmin() || this.adminActionBusy) return;
            this.adminActionBusy = true;
            this.adminActionStatus = '';
            try {
                const res = await Api.reconcileMetadata();
                this.adminActionStatus = (res && res.message) ? res.message : 'Metadata reconciled.';
                await this.runRanker();
            } catch (e) {
                this.adminActionStatus = 'Reconcile error: ' + ((e && e.message) ? e.message : 'failed');
            } finally {
                this.adminActionBusy = false;
            }
        },

        async triggerDailyScheduleNow() {
            if (!this.isAdmin() || this.adminActionBusy) return;
            this.adminActionBusy = true;
            this.adminActionStatus = '';
            try {
                const res = await Api.triggerDailyScheduleNow();
                this.adminActionStatus = (res && (res.statusMessage || res.message)) || 'Daily consolidated scrape triggered.';
                await this.loadScrapeStatus(true);
            } catch (e) {
                this.adminActionStatus = 'Daily schedule error: ' + ((e && e.message) ? e.message : 'failed');
            } finally {
                this.adminActionBusy = false;
            }
        }
    };
};
