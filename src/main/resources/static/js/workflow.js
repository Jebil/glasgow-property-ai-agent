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
                if (typeof this.showToast === 'function') {
                    const label = prop.address || prop.title || listingId;
                    this.showToast(updated.shortlisted ? ('⭐ Shortlisted ' + label) : ('Removed from Shortlist: ' + label));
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
                if (typeof this.showToast === 'function') {
                    const label = prop.address || prop.title || listingId;
                    if (updated.hidden) {
                        this.showToast('Dismissed ' + label, {
                            actionLabel: 'Undo',
                            durationMs: 6000,
                            onAction: async () => {
                                await Api.updateWorkflow(listingId, { hidden: false });
                                await this.loadWorkflowSummary();
                                await this.runRanker();
                                this.showToast('Restored ' + label);
                            }
                        });
                    } else {
                        this.showToast('Restored ' + label);
                    }
                }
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
                if (typeof this.showToast === 'function') {
                    this.showToast('Removed from Compare (' + this.compareIds.length + '/4)');
                }
            } else {
                let replacedOldest = false;
                if (this.compareIds.length >= 4) {
                    this.compareIds.shift();
                    replacedOldest = true;
                }
                this.compareIds.push(prop.listingId);
                this.compareCache[prop.listingId] = prop;
                if (typeof this.showToast === 'function') {
                    this.showToast(replacedOldest
                        ? ('⚖️ Compare full (4/4) — replaced oldest')
                        : ('⚖️ Added to Compare (' + this.compareIds.length + '/4)'));
                }
            }
        },

        clearComparison() {
            this.compareIds = [];
            this.compareCache = {};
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

        isSavingWorkflow(listingId) {
            if (!listingId) return false;
            return !!(this.savingWorkflowByListing && this.savingWorkflowByListing[listingId]);
        },

        isHrAnalyzing(listingId) {
            if (!listingId) return false;
            return !!(this.hrAnalyzingByListing && this.hrAnalyzingByListing[listingId]);
        },

        setListingBusyFlag(mapName, listingId, busy) {
            const current = this[mapName] || {};
            const next = Object.assign({}, current);
            if (busy) {
                next[listingId] = true;
            } else {
                delete next[listingId];
            }
            this[mapName] = next;
        },

        async saveModalWorkflow() {
            if (!this.selectedProperty) return;
            const listingId = this.selectedProperty.listingId;
            if (this.isSavingWorkflow(listingId)) return;
            this.setListingBusyFlag('savingWorkflowByListing', listingId, true);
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
                this.setListingBusyFlag('savingWorkflowByListing', listingId, false);
            }
        },

        async onHomeReportFileSelected(event) {
            const file = event && event.target && event.target.files && event.target.files[0];
            if (!file || !this.selectedProperty) return;
            const listingId = this.selectedProperty.listingId;
            if (this.isHrAnalyzing(listingId)) return;
            this.setListingBusyFlag('hrAnalyzingByListing', listingId, true);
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
                this.setListingBusyFlag('hrAnalyzingByListing', listingId, false);
                if (event && event.target) event.target.value = '';
            }
        },

        async analyzePastedHomeReport() {
            if (!this.selectedProperty || !this.hrRawText.trim()) return;
            const listingId = this.selectedProperty.listingId;
            if (this.isHrAnalyzing(listingId)) return;
            this.setListingBusyFlag('hrAnalyzingByListing', listingId, true);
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
                this.setListingBusyFlag('hrAnalyzingByListing', listingId, false);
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
        },

        syncCommentsCountAcrossState(listingId, count) {
            if (!listingId) return;
            const safeCount = Math.max(0, Number(count) || 0);
            const patch = (target) => {
                if (!target) return;
                if (!target.workflow) target.workflow = {};
                target.workflow.commentsCount = safeCount;
            };
            patch((this.results || []).find(r => r.listingId === listingId));
            if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                patch(this.selectedProperty);
            }
            if (this.mapPreviewProperty && this.mapPreviewProperty.listingId === listingId) {
                patch(this.mapPreviewProperty);
            }
            if (this.compareCache && this.compareCache[listingId]) {
                patch(this.compareCache[listingId]);
            }
        },

        async loadModalComments(listingId) {
            if (!listingId) {
                this.modalComments = [];
                return;
            }
            this.modalCommentsLoading = true;
            this.commentsErrorMsg = '';
            try {
                const list = await Api.getPropertyComments(listingId);
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.modalComments = Array.isArray(list) ? list : [];
                    this.syncCommentsCountAcrossState(listingId, this.modalComments.length);
                }
            } catch (e) {
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.commentsErrorMsg = 'Failed to load notes: ' + (e.message || 'error');
                }
            } finally {
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.modalCommentsLoading = false;
                }
            }
        },

        async addModalComment() {
            if (!this.selectedProperty || this.savingComment) return;
            const listingId = this.selectedProperty.listingId;
            const body = (this.newCommentBody || '').trim();
            if (!body) return;
            this.savingComment = true;
            this.commentsErrorMsg = '';
            try {
                const created = await Api.addPropertyComment(listingId, body);
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.modalComments = [created, ...(this.modalComments || [])];
                    this.newCommentBody = '';
                    this.syncCommentsCountAcrossState(listingId, this.modalComments.length);
                }
            } catch (e) {
                this.commentsErrorMsg = 'Could not save comment: ' + (e.message || 'error');
            } finally {
                this.savingComment = false;
            }
        },

        startEditComment(comment) {
            if (!comment) return;
            this.editingCommentId = comment.id;
            this.editingCommentBody = comment.body || '';
            this.commentsErrorMsg = '';
        },

        cancelEditComment() {
            this.editingCommentId = null;
            this.editingCommentBody = '';
        },

        async saveEditComment(comment) {
            if (!this.selectedProperty || !comment || this.savingComment) return;
            const listingId = this.selectedProperty.listingId;
            const body = (this.editingCommentBody || '').trim();
            if (!body) return;
            this.savingComment = true;
            this.commentsErrorMsg = '';
            try {
                const updated = await Api.updatePropertyComment(listingId, comment.id, body);
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.modalComments = (this.modalComments || []).map(c => c.id === comment.id ? updated : c);
                    this.cancelEditComment();
                }
            } catch (e) {
                this.commentsErrorMsg = 'Could not update comment: ' + (e.message || 'error');
            } finally {
                this.savingComment = false;
            }
        },

        async deleteModalComment(comment) {
            if (!this.selectedProperty || !comment || this.savingComment) return;
            const listingId = this.selectedProperty.listingId;
            this.savingComment = true;
            this.commentsErrorMsg = '';
            try {
                await Api.deletePropertyComment(listingId, comment.id);
                if (this.selectedProperty && this.selectedProperty.listingId === listingId) {
                    this.modalComments = (this.modalComments || []).filter(c => c.id !== comment.id);
                    if (this.editingCommentId === comment.id) {
                        this.cancelEditComment();
                    }
                    this.syncCommentsCountAcrossState(listingId, this.modalComments.length);
                }
            } catch (e) {
                this.commentsErrorMsg = 'Could not delete comment: ' + (e.message || 'error');
            } finally {
                this.savingComment = false;
            }
        },

        formatCommentTime(iso) {
            if (!iso) return '';
            try {
                const d = new Date(iso);
                if (isNaN(d.getTime())) return String(iso);
                return d.toLocaleString(undefined, {
                    day: '2-digit',
                    month: 'short',
                    hour: '2-digit',
                    minute: '2-digit'
                });
            } catch (e) {
                return String(iso);
            }
        }
    };
})(window);
