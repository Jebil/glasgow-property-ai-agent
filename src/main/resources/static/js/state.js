/**
 * Shared frontend state factories and constants for Glasgow Property AI Agent (REF-06, SIMP-05, Phase 3).
 */
window.PropertyAgentState = (function () {
    const ALL_PROPERTY_TYPES = ['Detached', 'Semi-Detached', 'Terraced', 'Bungalow', 'Flat'];

    const ALL_TRANSPORT_MODES = [
        { id: 'Train', label: '🚆 Train' },
        { id: 'Subway', label: '🚇 Subway' },
        { id: 'Bus', label: '🚌 Bus' }
    ];

    const VIEWING_STATUS_OPTIONS = [
        { id: 'NONE', label: 'No Viewing Yet' },
        { id: 'BOOKED', label: '📅 Viewing Booked' },
        { id: 'VISITED', label: '✅ Visited' },
        { id: 'OFFER_PLACED', label: '📝 Offer Placed' }
    ];

    function createInitialCriteria() {
        return [
            { rule: 'Public transport (Train/Subway/Bus) to target <= 25 mins', priority: 'MUST_HAVE' },
            { rule: 'High frequency public transport (>= 6 services/hr)', priority: 'HIGH' },
            { rule: 'Nearest station has Free Park & Ride', priority: 'HIGH' },
            { rule: 'Dedicated off-street parking or private driveway', priority: 'HIGH' },
            { rule: 'Downstairs WC present on ground floor', priority: 'MUST_HAVE' },
            { rule: 'Master bedroom has attached en-suite', priority: 'HIGH' },
            { rule: 'Living room direct access & sightline to garden', priority: 'HIGH' },
            { rule: 'Plot allows outward rear kitchen extension into garden', priority: 'MEDIUM' }
        ];
    }

    function createResetCriteria() {
        return createInitialCriteria();
    }

    /**
     * SIMP-05: Single canonical scrapeJob factory preventing field drift between initialization and DB reset.
     */
    function createDefaultScrapeJob(overrides) {
        return Object.assign({
            running: false,
            accepted: true,
            jobType: 'IDLE',
            state: 'IDLE',
            targetCenter: 'Glasgow Central',
            targetRadiusMiles: 15.0,
            currentCorridor: '',
            corridorsCompleted: 0,
            corridorsTotal: 0,
            currentPage: 0,
            currentCorridorMaxPages: 0,
            totalPagesFetched: 0,
            currentListingId: '',
            currentListingAddress: '',
            currentStep: '',
            currentImageIndex: 0,
            currentImageTotal: 0,
            newlyIndexedCount: 0,
            skippedExistingCount: 0,
            priceChangesDetectedCount: 0,
            failedItemCount: 0,
            totalIndexedCount: 0,
            startedAt: '',
            finishedAt: '',
            elapsedSeconds: 0,
            statusMessage: '',
            lastScrapedCenter: '',
            lastScrapedRadiusMiles: 0,
            lastScrapedMaxPrice: 0,
            lastScrapedMinBedrooms: 0,
            lastScrapedPropertyTypes: []
        }, overrides || {});
    }

    function createDefaultQueueStats(overrides) {
        return Object.assign({
            queued: 0,
            inProgress: 0,
            completed: 0,
            failed: 0
        }, overrides || {});
    }

    function createDefaultCurrentUser(overrides) {
        return Object.assign({
            userId: 'local-admin',
            email: 'local-admin@localhost',
            displayName: 'Local Admin',
            role: 'ADMIN',
            authMode: 'LOCAL_DEV'
        }, overrides || {});
    }

    function createDefaultScrapeJobsSnapshot(overrides) {
        return Object.assign({
            activeJob: null,
            queuedJobs: [],
            queuedCount: 0,
            myJob: null,
            recentCompleted: []
        }, overrides || {});
    }

    function createDefaultCoverageStatus(overrides) {
        return Object.assign({
            covered: false,
            coveredAt: null,
            coveredByLabel: '',
            coveringJobId: null,
            userMaxRadiusMiles: 25.0,
            radiusExceedsUserLimit: false
        }, overrides || {});
    }

    function createInitialFilters() {
        return {
            portalProvider: 'rightmove',
            centerLocation: 'Glasgow Central',
            radiusMiles: 15.0,
            propertyTypes: ['Detached', 'Semi-Detached', 'Bungalow'],
            transportModes: ['Train', 'Subway', 'Bus'],
            minServicesPerHour: 2,
            maxPrice: 500000,
            minBedrooms: 1,
            maxDoorToCentralCommuteMins: 45,
            requireFreeStationParking: false,
            requireStepFreeCategoryA: false,
            bypassHardFilters: false,
            // FEAT-04: Partner B / Dual-Commuter Household
            secondCenterLocation: '',
            maxSecondCommuteMins: 45,
            secondTransportModes: ['Train', 'Subway', 'Bus'],
            // FEAT-01: Scottish Offers Over, Home Report LTV & LBTT Upfront Cash
            offersOverPremiumPct: null,
            depositPct: 15,
            firstTimeBuyer: false,
            additionalDwelling: false,
            maxUpfrontCashGbp: 0,
            // FEAT-05: Buyer Workflow Tab ("ALL", "SHORTLISTED", "HIDDEN")
            workflowFilter: 'ALL',
            dynamicCriteria: createInitialCriteria()
        };
    }

    let activeUserId = 'local-admin';

    function setActiveUserId(userId) {
        activeUserId = (typeof userId === 'string' && userId.trim()) ? userId.trim() : 'local-admin';
        return activeUserId;
    }

    function scopedStorageKey(baseKey) {
        return activeUserId && activeUserId !== 'local-admin'
            ? (baseKey + ':' + activeUserId)
            : baseKey;
    }

    const CHAT_MESSAGES_STORAGE_KEY = 'glasgow_property_chat_messages_v1';
    const CHAT_DETAILS_STORAGE_KEY = 'glasgow_property_chat_show_details_v1';
    const THEME_STORAGE_KEY = 'glasgow_property_theme_v1';
    const PAGE_SIZE_STORAGE_KEY = 'glasgow_property_page_size_v1';
    const ALLOWED_PAGE_SIZES = [10, 20, 50, 100];
    const FILTERS_STORAGE_KEY = 'glasgow_property_filters_v1';
    const PANES_STORAGE_KEY = 'glasgow_property_panes_v1';
    const DEFAULT_PANE_STATE = {
        sidebarCollapsed: false,
        showCriteriaPane: true,
        showSuggestedChips: false,
        showScottishFinance: false,
        showTransitSection: true,
        showScrapeSection: false,
        compactCards: false
    };
    const MAX_PERSISTED_CHAT_MESSAGES = 20;

    function loadPersistedChatMessages() {
        try {
            const raw = window.localStorage && window.localStorage.getItem(scopedStorageKey(CHAT_MESSAGES_STORAGE_KEY));
            if (!raw) return [];
            const parsed = JSON.parse(raw);
            if (!Array.isArray(parsed)) return [];
            return parsed
                .filter(m => m && typeof m === 'object'
                    && (m.role === 'user' || m.role === 'assistant')
                    && typeof m.content === 'string')
                .slice(-MAX_PERSISTED_CHAT_MESSAGES)
                .map(m => ({
                    role: m.role,
                    content: m.content,
                    tools: Array.isArray(m.tools) ? m.tools : [],
                    actions: Array.isArray(m.actions) ? m.actions : [],
                    thinking: typeof m.thinking === 'string' ? m.thinking : '',
                    showDetails: null
                }));
        } catch (e) {
            return [];
        }
    }

    function savePersistedChatMessages(messages) {
        try {
            if (!window.localStorage) return;
            const trimmed = Array.isArray(messages)
                ? messages
                    .filter(m => m && typeof m === 'object'
                        && (m.role === 'user' || m.role === 'assistant')
                        && typeof m.content === 'string')
                    .slice(-MAX_PERSISTED_CHAT_MESSAGES)
                    .map(m => ({
                        role: m.role,
                        content: m.content,
                        tools: Array.isArray(m.tools) ? m.tools : [],
                        actions: Array.isArray(m.actions) ? m.actions : [],
                        thinking: typeof m.thinking === 'string' && m.thinking.length > 2000
                            ? (m.thinking.slice(0, 2000) + '…')
                            : (typeof m.thinking === 'string' ? m.thinking : '')
                    }))
                : [];
            window.localStorage.setItem(scopedStorageKey(CHAT_MESSAGES_STORAGE_KEY), JSON.stringify(trimmed));
        } catch (e) {}
    }

    function loadPersistedChatShowDetails() {
        try {
            return window.localStorage && window.localStorage.getItem(scopedStorageKey(CHAT_DETAILS_STORAGE_KEY)) === 'true';
        } catch (e) {
            return false;
        }
    }

    function savePersistedChatShowDetails(val) {
        try {
            if (!window.localStorage) return;
            window.localStorage.setItem(scopedStorageKey(CHAT_DETAILS_STORAGE_KEY), val ? 'true' : 'false');
        } catch (e) {}
    }

    function loadPersistedTheme() {
        try {
            const saved = window.localStorage && window.localStorage.getItem(THEME_STORAGE_KEY);
            if (saved === 'dark' || saved === 'light') {
                return saved;
            }
        } catch (e) {}
        try {
            if (window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches) {
                return 'dark';
            }
        } catch (e) {}
        return 'light';
    }

    function savePersistedTheme(theme) {
        try {
            if (!window.localStorage) return;
            if (theme === 'dark' || theme === 'light') {
                window.localStorage.setItem(THEME_STORAGE_KEY, theme);
            }
        } catch (e) {}
    }

    function loadPersistedPageSize() {
        try {
            const raw = window.localStorage && window.localStorage.getItem(scopedStorageKey(PAGE_SIZE_STORAGE_KEY));
            const parsed = parseInt(raw, 10);
            if (ALLOWED_PAGE_SIZES.includes(parsed)) {
                return parsed;
            }
        } catch (e) {}
        return 20;
    }

    function savePersistedPageSize(size) {
        try {
            if (!window.localStorage) return;
            const parsed = parseInt(size, 10);
            if (ALLOWED_PAGE_SIZES.includes(parsed)) {
                window.localStorage.setItem(scopedStorageKey(PAGE_SIZE_STORAGE_KEY), String(parsed));
            }
        } catch (e) {}
    }

    function loadPersistedPaneState() {
        const result = Object.assign({}, DEFAULT_PANE_STATE);
        try {
            const raw = window.localStorage && window.localStorage.getItem(scopedStorageKey(PANES_STORAGE_KEY));
            if (!raw) return result;
            const parsed = JSON.parse(raw);
            if (parsed && typeof parsed === 'object') {
                for (const key of Object.keys(DEFAULT_PANE_STATE)) {
                    if (typeof parsed[key] === 'boolean') {
                        result[key] = parsed[key];
                    }
                }
            }
        } catch (e) {}
        return result;
    }

    function savePersistedPaneState(panes) {
        try {
            if (!window.localStorage || !panes || typeof panes !== 'object') return;
            const sanitized = {};
            for (const key of Object.keys(DEFAULT_PANE_STATE)) {
                sanitized[key] = typeof panes[key] === 'boolean' ? panes[key] : DEFAULT_PANE_STATE[key];
            }
            window.localStorage.setItem(scopedStorageKey(PANES_STORAGE_KEY), JSON.stringify(sanitized));
        } catch (e) {}
    }

    function loadPersistedFilters() {
        const defaults = createInitialFilters();
        try {
            const raw = window.localStorage && window.localStorage.getItem(scopedStorageKey(FILTERS_STORAGE_KEY));
            if (!raw) return defaults;
            const parsed = JSON.parse(raw);
            if (!parsed || typeof parsed !== 'object') return defaults;
            const merged = Object.assign({}, defaults);
            const strKeys = ['portalProvider', 'centerLocation', 'secondCenterLocation', 'workflowFilter'];
            for (const k of strKeys) {
                if (typeof parsed[k] === 'string') merged[k] = parsed[k];
            }
            if (!['rightmove', 'onthemarket', 'all'].includes(merged.portalProvider)) {
                merged.portalProvider = defaults.portalProvider;
            }
            if (!['ALL', 'SHORTLISTED', 'HIDDEN'].includes(merged.workflowFilter)) {
                merged.workflowFilter = defaults.workflowFilter;
            }
            const numBounds = {
                radiusMiles: [0.5, 50],
                minServicesPerHour: [0, 60],
                maxPrice: [0, 10000000],
                minBedrooms: [0, 15],
                maxDoorToCentralCommuteMins: [5, 240],
                maxSecondCommuteMins: [5, 240],
                depositPct: [0, 100],
                maxUpfrontCashGbp: [0, 10000000]
            };
            for (const [k, [minV, maxV]] of Object.entries(numBounds)) {
                if (typeof parsed[k] === 'number' && Number.isFinite(parsed[k])) {
                    merged[k] = Math.min(maxV, Math.max(minV, parsed[k]));
                }
            }
            if (parsed.offersOverPremiumPct === null) {
                merged.offersOverPremiumPct = null;
            } else if (typeof parsed.offersOverPremiumPct === 'number' && Number.isFinite(parsed.offersOverPremiumPct)) {
                merged.offersOverPremiumPct = Math.min(50, Math.max(-20, parsed.offersOverPremiumPct));
            }
            const boolKeys = ['requireFreeStationParking', 'requireStepFreeCategoryA', 'firstTimeBuyer', 'additionalDwelling'];
            for (const k of boolKeys) {
                if (typeof parsed[k] === 'boolean') merged[k] = parsed[k];
            }
            if (merged.additionalDwelling) merged.firstTimeBuyer = false;
            if (Array.isArray(parsed.propertyTypes)) {
                merged.propertyTypes = parsed.propertyTypes.filter(t => ALL_PROPERTY_TYPES.includes(t));
            }
            if (Array.isArray(parsed.transportModes)) {
                const validModes = ALL_TRANSPORT_MODES.map(m => m.id);
                merged.transportModes = parsed.transportModes.filter(m => validModes.includes(m));
            }
            if (Array.isArray(parsed.dynamicCriteria)) {
                merged.dynamicCriteria = parsed.dynamicCriteria
                    .filter(c => c && typeof c.rule === 'string' && c.rule.trim())
                    .map(c => ({
                        rule: c.rule.trim(),
                        priority: ['MUST_HAVE', 'HIGH', 'MEDIUM', 'NICE_TO_HAVE'].includes(c.priority) ? c.priority : 'HIGH'
                    }));
            }
            merged.bypassHardFilters = false;
            return merged;
        } catch (e) {
            return defaults;
        }
    }

    function savePersistedFilters(filters) {
        try {
            if (!window.localStorage || !filters || typeof filters !== 'object') return;
            const copy = Object.assign({}, filters, { bypassHardFilters: false });
            window.localStorage.setItem(scopedStorageKey(FILTERS_STORAGE_KEY), JSON.stringify(copy));
        } catch (e) {}
    }

    function clearPersistedFilters() {
        try {
            if (window.localStorage) {
                window.localStorage.removeItem(scopedStorageKey(FILTERS_STORAGE_KEY));
            }
        } catch (e) {}
    }

    function applyServerPreferencesToFilters(baseFilters, prefs) {
        const target = Object.assign({}, createInitialFilters(), baseFilters || {});
        if (!prefs || typeof prefs !== 'object') return target;
        if (typeof prefs.centerLocation === 'string' && prefs.centerLocation.trim()) {
            target.centerLocation = prefs.centerLocation.trim();
        }
        if (typeof prefs.radiusMiles === 'number' && Number.isFinite(prefs.radiusMiles)) {
            target.radiusMiles = Math.min(50, Math.max(0.5, prefs.radiusMiles));
        }
        if (Array.isArray(prefs.propertyTypes)) {
            target.propertyTypes = prefs.propertyTypes.filter(t => ALL_PROPERTY_TYPES.includes(t));
        }
        const validModes = ALL_TRANSPORT_MODES.map(m => m.id);
        if (Array.isArray(prefs.transportModes)) {
            target.transportModes = prefs.transportModes.filter(m => validModes.includes(m));
        }
        if (typeof prefs.minServicesPerHour === 'number' && Number.isFinite(prefs.minServicesPerHour)) {
            target.minServicesPerHour = Math.min(60, Math.max(0, prefs.minServicesPerHour));
        }
        if (typeof prefs.maxPrice === 'number' && Number.isFinite(prefs.maxPrice)) {
            target.maxPrice = Math.min(10000000, Math.max(0, prefs.maxPrice));
        }
        if (typeof prefs.minBedrooms === 'number' && Number.isFinite(prefs.minBedrooms)) {
            target.minBedrooms = Math.min(15, Math.max(0, prefs.minBedrooms));
        }
        if (typeof prefs.maxDoorToCentralCommuteMins === 'number' && Number.isFinite(prefs.maxDoorToCentralCommuteMins)) {
            target.maxDoorToCentralCommuteMins = Math.min(240, Math.max(5, prefs.maxDoorToCentralCommuteMins));
        }
        if (typeof prefs.portalProvider === 'string' && ['rightmove', 'onthemarket', 'all'].includes(prefs.portalProvider)) {
            target.portalProvider = prefs.portalProvider;
        }
        if (typeof prefs.requireFreeStationParking === 'boolean') {
            target.requireFreeStationParking = prefs.requireFreeStationParking;
        }
        if (typeof prefs.requireStepFreeCategoryA === 'boolean') {
            target.requireStepFreeCategoryA = prefs.requireStepFreeCategoryA;
        }
        if (typeof prefs.secondCenterLocation === 'string') {
            target.secondCenterLocation = prefs.secondCenterLocation;
        }
        if (typeof prefs.maxSecondCommuteMins === 'number' && Number.isFinite(prefs.maxSecondCommuteMins)) {
            target.maxSecondCommuteMins = Math.min(240, Math.max(5, prefs.maxSecondCommuteMins));
        }
        if (Array.isArray(prefs.secondTransportModes)) {
            target.secondTransportModes = prefs.secondTransportModes.filter(m => validModes.includes(m));
        }
        if (prefs.offersOverPremiumPct === null || typeof prefs.offersOverPremiumPct === 'number') {
            target.offersOverPremiumPct = prefs.offersOverPremiumPct;
        }
        if (typeof prefs.depositPct === 'number' && Number.isFinite(prefs.depositPct)) {
            target.depositPct = Math.min(100, Math.max(0, prefs.depositPct));
        }
        if (typeof prefs.firstTimeBuyer === 'boolean') {
            target.firstTimeBuyer = prefs.firstTimeBuyer;
        }
        if (typeof prefs.additionalDwelling === 'boolean') {
            target.additionalDwelling = prefs.additionalDwelling;
        }
        if (target.additionalDwelling) {
            target.firstTimeBuyer = false;
        }
        if (typeof prefs.maxUpfrontCashGbp === 'number' && Number.isFinite(prefs.maxUpfrontCashGbp)) {
            target.maxUpfrontCashGbp = Math.min(10000000, Math.max(0, prefs.maxUpfrontCashGbp));
        }
        if (Array.isArray(prefs.dynamicCriteria)) {
            target.dynamicCriteria = prefs.dynamicCriteria
                .filter(c => c && typeof c.rule === 'string' && c.rule.trim())
                .map(c => ({
                    rule: c.rule.trim(),
                    priority: ['MUST_HAVE', 'HIGH', 'MEDIUM', 'NICE_TO_HAVE'].includes(c.priority) ? c.priority : 'HIGH'
                }));
        }
        target.bypassHardFilters = false;
        return target;
    }

    return {
        ALL_PROPERTY_TYPES: ALL_PROPERTY_TYPES,
        ALL_TRANSPORT_MODES: ALL_TRANSPORT_MODES,
        VIEWING_STATUS_OPTIONS: VIEWING_STATUS_OPTIONS,
        ALLOWED_PAGE_SIZES: ALLOWED_PAGE_SIZES,
        setActiveUserId: setActiveUserId,
        createInitialCriteria: createInitialCriteria,
        createResetCriteria: createResetCriteria,
        createDefaultScrapeJob: createDefaultScrapeJob,
        createDefaultQueueStats: createDefaultQueueStats,
        createDefaultCurrentUser: createDefaultCurrentUser,
        createDefaultScrapeJobsSnapshot: createDefaultScrapeJobsSnapshot,
        createDefaultCoverageStatus: createDefaultCoverageStatus,
        createInitialFilters: createInitialFilters,
        applyServerPreferencesToFilters: applyServerPreferencesToFilters,
        loadPersistedChatMessages: loadPersistedChatMessages,
        savePersistedChatMessages: savePersistedChatMessages,
        loadPersistedChatShowDetails: loadPersistedChatShowDetails,
        savePersistedChatShowDetails: savePersistedChatShowDetails,
        loadPersistedTheme: loadPersistedTheme,
        savePersistedTheme: savePersistedTheme,
        loadPersistedPageSize: loadPersistedPageSize,
        savePersistedPageSize: savePersistedPageSize,
        loadPersistedPaneState: loadPersistedPaneState,
        savePersistedPaneState: savePersistedPaneState,
        loadPersistedFilters: loadPersistedFilters,
        savePersistedFilters: savePersistedFilters,
        clearPersistedFilters: clearPersistedFilters
    };
})();
