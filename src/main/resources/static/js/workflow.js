/**
 * Buyer workflow, Home Report PDF/text analysis, and comparison table methods mixed into propertyAgentApp().
 */
(function initWorkflowMethods(global) {
    'use strict';

    const Api = global.PropertyAgentApi;

    global.PropertyAgentWorkflowMethods = {
        async toggleShortlist(prop) {
            if (!prop) return;
            const listingId = prop.listingId;
            const current = !!(prop.workflow && prop.workflow.shortlisted);
            try {
                const updated = await Api.updateWorkflow(listingId, { shortlisted: !current });
                prop.workflow = updated;
                this.syncWorkflowAcrossState(listingId, updated);
                await this.loadWorkflowSummary();
                if (this.filters.workflowFilter === 'SHORTLISTED' && !updated.shortlisted) {
                    await this.runRanker();
                } else {
                    this.refreshMap(false);
                }
            } catch (e) {
                console.warn('Shortlist update failed', e);
                this.rankStatus = 'Shortlist update failed: ' + (e.message || 'error');
            }
        },

        async toggleHideProperty(prop) {
            if (!prop) return;
            const listingId = prop.listingId;
            const current = !!(prop.workflow && prop.workflow.hidden);
            try {
                const updated = await Api.updateWorkflow(listingId, { hidden: !current });
                prop.workflow = updated;
                this.syncWorkflowAcrossState(listingId, updated);
                if (updated.hidden) {
                    const cmpIdx = this.compareIds.indexOf(listingId);
                    if (cmpIdx !== -1) this.compareIds.splice(cmpIdx, 1);
                    if (this.compareCache && this.compareCache[listingId]) {
                        delete this.compareCache[listingId];
                    }
                    if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                        this.selectedProperty = null;
                    }
                }
                await this.loadWorkflowSummary();
                await this.runRanker();
            } catch (e) {
                console.warn('Hide toggle failed', e);
                this.rankStatus = 'Hide toggle failed: ' + (e.message || 'error');
            }
        },

        isCompared(listingId) {
            return this.compareIds.includes(listingId);
        },

        toggleCompare(prop) {
            const idx = this.compareIds.indexOf(prop.listingId);
            if (idx !== -1) {
                this.compareIds.splice(idx, 1);
                if (this.compareIds.length === 0) {
                    this.showCompareModal = false;
                }
            } else {
                if (this.compareIds.length >= 4) {
                    this.compareIds.shift();
                }
                this.compareIds.push(prop.listingId);
                this.compareCache[prop.listingId] = prop;
            }
        },

        clearComparison() {
            this.compareIds = [];
            this.showCompareModal = false;
        },

        comparedProperties() {
            return this.compareIds
                .map(id => this.results.find(r => r.listingId === id) || this.compareCache[id])
                .filter(Boolean);
        },

        viewingStatusBadgeText(status) {
            switch (status) {
                case 'BOOKED': return '📅 Viewing Booked';
                case 'VISITED': return '✅ Visited';
                case 'OFFER_PLACED': return '📝 Offer Placed';
                default: return '';
            }
        },

        async saveModalWorkflow() {
            if (!this.selectedProperty) return;
            const listingId = this.selectedProperty.listingId;
            this.savingWorkflow = true;
            this.workflowSavedMsg = '';
            try {
                const updated = await Api.updateWorkflow(listingId, {
                    viewingStatus: this.modalViewingStatus,
                    viewingNotes: this.modalViewingNotes
                });
                this.syncWorkflowAcrossState(listingId, updated);
                const match = (this.results || []).find(r => r.listingId === listingId);
                if (match || (this.selectedProperty && this.selectedProperty.listingId === listingId)) {
                    this.compareCache[listingId] = match || this.selectedProperty;
                }
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.workflowSavedMsg = '✓ Saved viewing status & notes to PostgreSQL';
                }
            } catch (e) {
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.workflowSavedMsg = '⚠ Failed to save: ' + e.message;
                }
            } finally {
                this.savingWorkflow = false;
            }
        },

        async onHomeReportFileSelected(event) {
            const file = event && event.target && event.target.files && event.target.files[0];
            if (!file || !this.selectedProperty || this.hrAnalyzing) return;
            const listingId = this.selectedProperty.listingId;
            this.hrAnalyzing = true;
            this.hrStatusMsg = '';
            this.hrErrorMsg = '';
            try {
                const resp = await Api.uploadHomeReportFile(listingId, file);
                await this.applyHomeReportResponse(listingId, resp);
            } catch (e) {
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.hrErrorMsg = e.message || 'Could not parse Home Report PDF.';
                }
            } finally {
                this.hrAnalyzing = false;
                if (event && event.target) event.target.value = '';
            }
        },

        async analyzePastedHomeReport() {
            if (this.hrAnalyzing || !this.selectedProperty || !this.hrRawText.trim()) return;
            const listingId = this.selectedProperty.listingId;
            this.hrAnalyzing = true;
            this.hrStatusMsg = '';
            this.hrErrorMsg = '';
            try {
                const resp = await Api.analyzeHomeReportText(listingId, this.hrRawText);
                await this.applyHomeReportResponse(listingId, resp);
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.hrRawText = '';
                }
            } catch (e) {
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.hrErrorMsg = e.message || 'Could not analyze Home Report text.';
                }
            } finally {
                this.hrAnalyzing = false;
            }
        },

        async applyHomeReportResponse(listingId, resp) {
            if (resp.summaryCounts) {
                this.workflowSummary = resp.summaryCounts;
            } else {
                await this.loadWorkflowSummary();
            }
            await this.runRanker();
            const refreshed = (this.results || []).find(r => r.listingId === listingId);
            if (refreshed && this.selectedProperty && this.selectedProperty.listingId === listingId) {
                refreshed.rawDescription = this.selectedProperty.rawDescription;
                refreshed.llmResponseLog = this.selectedProperty.llmResponseLog;
                this.selectedProperty = refreshed;
                if (this.compareIds.includes(listingId)) {
                    this.compareCache[listingId] = refreshed;
                }
                this.hrStatusMsg = '✓ Home Report extracted & applied to Scottish Cash/LBTT & Score!';
            } else if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                try {
                    const inspected = await Api.inspectProperty(listingId, this.buildSanitizedFilters());
                    if (inspected && this.selectedProperty && this.selectedProperty.listingId === listingId) {
                        if (!inspected.rawDescription) inspected.rawDescription = this.selectedProperty.rawDescription;
                        if (!inspected.llmResponseLog) inspected.llmResponseLog = this.selectedProperty.llmResponseLog;
                        this.selectedProperty = inspected;
                        if (this.compareIds.includes(listingId)) {
                            this.compareCache[listingId] = inspected;
                        }
                        this.hrStatusMsg = '✓ Home Report extracted & applied to Scottish Cash/LBTT & Score!';
                        return;
                    }
                } catch (e) {
                    console.warn('Could not re-inspect property after Home Report update', e);
                }
                if (resp.workflow && this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.selectedProperty.workflow = resp.workflow;
                    this.hrStatusMsg = '✓ Home Report extracted & applied to Scottish Cash/LBTT & Score!';
                }
            }
        }
    };
})(window);
