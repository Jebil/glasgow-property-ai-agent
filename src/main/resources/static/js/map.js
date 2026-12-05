/**
 * FEAT-02: Zero-API-Key Offline Interactive Greater Glasgow Rail, SPT Subway & Property Score Map.
 * Renders equirectangular/cosine-scaled Mercator canvas at 55.86°N with Pointer pan & pinch-zoom,
 * mouse-wheel zoom, hover tooltips, ScotRail corridor lines + 143 stations, 15-stop SPT Subway loop,
 * search radius circle, Partner A & Partner B target pins, and scored 0-100 property pins.
 */
window.GlasgowTransitMap = (function () {
    const REF_LAT_RAD = (55.86 * Math.PI) / 180.0;
    const COS_LAT = Math.cos(REF_LAT_RAD); // ~0.561 at Glasgow latitude
    const MILES_PER_DEG_LAT = 69.05;
    const MILES_PER_DEG_LON = 69.05 * COS_LAT;

    // Approximate River Clyde centerline for immediate geographic orientation across Greater Glasgow
    const RIVER_CLYDE_TRACE = [
        [55.940, -4.640], [55.926, -4.540], [55.902, -4.465], [55.884, -4.405],
        [55.870, -4.355], [55.865, -4.315], [55.856, -4.275], [55.854, -4.250],
        [55.845, -4.225], [55.836, -4.185], [55.829, -4.135], [55.814, -4.095],
        [55.792, -4.045], [55.776, -3.995]
    ];

    function isValidCoord(lat, lon) {
        return typeof lat === 'number'
            && typeof lon === 'number'
            && Number.isFinite(lat)
            && Number.isFinite(lon)
            && Math.abs(lat) <= 90
            && Math.abs(lon) <= 180
            && !(lat === 0 && lon === 0);
    }

    function drawRoundedRect(ctx, x, y, w, h, r) {
        if (typeof ctx.roundRect === 'function') {
            ctx.roundRect(x, y, w, h, r);
            return;
        }
        const radius = Math.max(0, Math.min(r, w * 0.5, h * 0.5));
        ctx.moveTo(x + radius, y);
        ctx.lineTo(x + w - radius, y);
        ctx.quadraticCurveTo(x + w, y, x + w, y + radius);
        ctx.lineTo(x + w, y + h - radius);
        ctx.quadraticCurveTo(x + w, y + h, x + w - radius, y + h);
        ctx.lineTo(x + radius, y + h);
        ctx.quadraticCurveTo(x, y + h, x, y + h - radius);
        ctx.lineTo(x, y + radius);
        ctx.quadraticCurveTo(x, y, x + radius, y);
        ctx.closePath();
    }

    function createController(canvas, callbacks) {
        let state = {
            centerLat: 55.8591,
            centerLon: -4.2581,
            pixelsPerMile: 16.0,
            dragging: false,
            dragMoved: false,
            dragStartX: 0,
            dragStartY: 0,
            lastMouseX: 0,
            lastMouseY: 0,
            hoverItem: null,
            selectedListingId: null,
            layers: {
                rail: true,
                subway: true,
                schools: false,
                radius: true
            },
            mapData: {
                centerCoords: [55.8591, -4.2581],
                secondCenterCoords: null,
                scotrailStations: [],
                subwayHubs: [],
                schoolAreas: []
            },
            filters: {
                centerLocation: 'Glasgow Central',
                secondCenterLocation: '',
                radiusMiles: 15.0
            },
            properties: []
        };

        let hitTargets = [];
        const activePointers = new Map();
        let lastPinchDist = null;
        let lastPointerType = 'mouse';
        let destroyed = false;

        if (canvas && canvas.style) {
            canvas.style.touchAction = 'none';
        }

        function safeCenterCoords() {
            const c = state.mapData && state.mapData.centerCoords;
            if (Array.isArray(c) && isValidCoord(c[0], c[1])) {
                return c;
            }
            return [55.8591, -4.2581];
        }

        function project(lat, lon, width, height) {
            const dxMiles = (lon - state.centerLon) * MILES_PER_DEG_LON;
            const dyMiles = (lat - state.centerLat) * MILES_PER_DEG_LAT;
            return {
                x: width * 0.5 + dxMiles * state.pixelsPerMile,
                y: height * 0.5 - dyMiles * state.pixelsPerMile
            };
        }

        function unproject(x, y, width, height) {
            const dxMiles = (x - width * 0.5) / state.pixelsPerMile;
            const dyMiles = (height * 0.5 - y) / state.pixelsPerMile;
            return {
                lat: state.centerLat + dyMiles / MILES_PER_DEG_LAT,
                lon: state.centerLon + dxMiles / MILES_PER_DEG_LON
            };
        }

        function canvasSize() {
            const rect = canvas.getBoundingClientRect();
            return {
                width: Math.max(260, Math.floor(rect.width || 680)),
                height: Math.max(260, Math.floor(rect.height || 420))
            };
        }

        function fitBounds() {
            if (!canvas || destroyed) return;
            state.hoverItem = null;
            const size = canvasSize();
            const cCoords = safeCenterCoords();
            const pts = [[cCoords[0], cCoords[1]]];

            const sc = state.mapData && state.mapData.secondCenterCoords;
            if (Array.isArray(sc) && isValidCoord(sc[0], sc[1]) && state.filters.secondCenterLocation) {
                pts.push([sc[0], sc[1]]);
            }
            for (const p of state.properties) {
                if (p && isValidCoord(p.latitude, p.longitude)) {
                    pts.push([p.latitude, p.longitude]);
                }
            }

            if (pts.length <= 1) {
                state.centerLat = cCoords[0];
                state.centerLon = cCoords[1];
                const radius = Math.max(3.0, Number(state.filters.radiusMiles) || 15.0);
                state.pixelsPerMile = Math.max(5.5, Math.min(48.0, (Math.min(size.width, size.height) * 0.42) / radius));
                render();
                return;
            }

            let minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
            for (const [la, lo] of pts) {
                if (la < minLat) minLat = la;
                if (la > maxLat) maxLat = la;
                if (lo < minLon) minLon = lo;
                if (lo > maxLon) maxLon = lo;
            }
            state.centerLat = (minLat + maxLat) * 0.5;
            state.centerLon = (minLon + maxLon) * 0.5;

            const spanMilesX = Math.max(2.5, (maxLon - minLon) * MILES_PER_DEG_LON * 1.35);
            const spanMilesY = Math.max(2.5, (maxLat - minLat) * MILES_PER_DEG_LAT * 1.35);
            state.pixelsPerMile = Math.max(5.0, Math.min(55.0, Math.min(size.width / spanMilesX, size.height / spanMilesY)));
            render();
        }

        function panToListing(listingId) {
            if (!canvas || destroyed) return;
            const prop = state.properties.find(p => p && p.listingId === listingId);
            if (!prop || !isValidCoord(prop.latitude, prop.longitude)) return;
            const size = canvasSize();
            const pt = project(prop.latitude, prop.longitude, size.width, size.height);
            const margin = 48;
            if (pt.x < margin || pt.x > size.width - margin || pt.y < margin || pt.y > size.height - margin) {
                state.centerLat = prop.latitude;
                state.centerLon = prop.longitude;
            }
        }

        function render() {
            if (!canvas || destroyed) return;
            const rect = canvas.getBoundingClientRect();
            const width = Math.max(260, Math.floor(rect.width || 680));
            const height = Math.max(260, Math.floor(rect.height || 420));
            const dpr = window.devicePixelRatio || 1;
            if (canvas.width !== Math.floor(width * dpr) || canvas.height !== Math.floor(height * dpr)) {
                canvas.width = Math.floor(width * dpr);
                canvas.height = Math.floor(height * dpr);
            }
            const ctx = canvas.getContext('2d');
            if (!ctx) return;

            ctx.save();
            ctx.scale(dpr, dpr);
            try {
                // 1. Dark slate cartographic backdrop
                ctx.fillStyle = '#0f172a';
                ctx.fillRect(0, 0, width, height);

                // Subtle mile grid lines
                const gridStepMiles = state.pixelsPerMile >= 22 ? 1 : (state.pixelsPerMile >= 10 ? 2 : 5);
                const gridPx = gridStepMiles * state.pixelsPerMile;
                ctx.strokeStyle = 'rgba(148, 163, 184, 0.08)';
                ctx.lineWidth = 1;
                for (let x = (width * 0.5) % gridPx; x < width; x += gridPx) {
                    ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, height); ctx.stroke();
                }
                for (let y = (height * 0.5) % gridPx; y < height; y += gridPx) {
                    ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(width, y); ctx.stroke();
                }

                // 2. River Clyde geographic orientation ribbon
                ctx.beginPath();
                RIVER_CLYDE_TRACE.forEach(([la, lo], idx) => {
                    const pt = project(la, lo, width, height);
                    if (idx === 0) ctx.moveTo(pt.x, pt.y);
                    else ctx.lineTo(pt.x, pt.y);
                });
                ctx.strokeStyle = 'rgba(56, 189, 248, 0.22)';
                ctx.lineWidth = Math.max(3, Math.min(10, state.pixelsPerMile * 0.32));
                ctx.lineCap = 'round';
                ctx.lineJoin = 'round';
                ctx.stroke();

                hitTargets = [];

                // 3. Search Radius Circle around Partner A Target
                const cCoords = safeCenterCoords();
                const centerPt = project(cCoords[0], cCoords[1], width, height);
                if (state.layers.radius && (Number(state.filters.radiusMiles) || 0) > 0) {
                    const radiusPx = state.filters.radiusMiles * state.pixelsPerMile;
                    ctx.beginPath();
                    ctx.arc(centerPt.x, centerPt.y, radiusPx, 0, Math.PI * 2);
                    ctx.fillStyle = 'rgba(99, 102, 241, 0.06)';
                    ctx.fill();
                    ctx.setLineDash([6, 5]);
                    ctx.strokeStyle = 'rgba(129, 140, 248, 0.55)';
                    ctx.lineWidth = 1.5;
                    ctx.stroke();
                    ctx.setLineDash([]);
                }

                // 4. Optional School Catchment / Neighbourhood Hubs Layer
                if (state.layers.schools && Array.isArray(state.mapData.schoolAreas)) {
                    for (const area of state.mapData.schoolAreas) {
                        if (!area || !isValidCoord(area.lat, area.lon)) continue;
                        const pt = project(area.lat, area.lon, width, height);
                        if (pt.x < -60 || pt.x > width + 60 || pt.y < -60 || pt.y > height + 60) continue;
                        const radPx = Math.max(10, (area.radiusMiles || 1.5) * state.pixelsPerMile * 0.55);
                        const isTop = area.attainmentTier === 'TOP_TIER';
                        ctx.beginPath();
                        ctx.arc(pt.x, pt.y, radPx, 0, Math.PI * 2);
                        ctx.fillStyle = isTop ? 'rgba(16, 185, 129, 0.10)' : 'rgba(148, 163, 184, 0.07)';
                        ctx.fill();
                        ctx.strokeStyle = isTop ? 'rgba(52, 211, 153, 0.35)' : 'rgba(148, 163, 184, 0.22)';
                        ctx.lineWidth = 1;
                        ctx.stroke();
                        if (state.pixelsPerMile >= 11) {
                            ctx.fillStyle = isTop ? 'rgba(167, 243, 208, 0.85)' : 'rgba(203, 213, 225, 0.65)';
                            ctx.font = '600 9px ui-sans-serif, system-ui, sans-serif';
                            ctx.textAlign = 'center';
                            const label = (area.neighbourhoodName || '').split('&')[0].trim();
                            if (label) ctx.fillText(label, pt.x, pt.y + 3);
                        }
                    }
                }

                // 5. ScotRail Corridors & Stations (143 stations)
                if (state.layers.rail && Array.isArray(state.mapData.scotrailStations)) {
                    const groups = {};
                    for (const st of state.mapData.scotrailStations) {
                        if (!st || !isValidCoord(st.lat, st.lon)) continue;
                        const branchKeys = (Array.isArray(st.servedLines) && st.servedLines.length > 0)
                            ? st.servedLines
                            : [st.corridorGroup || 'OTHER'];
                        for (const rawBranch of branchKeys) {
                            const g = rawBranch || st.corridorGroup || 'OTHER';
                            if (!groups[g]) groups[g] = [];
                            groups[g].push(st);
                        }
                    }
                    const centralLat = 55.8591, centralLon = -4.2581;
                    const queenLat = 55.8624, queenLon = -4.2512;
                    const centralPt = project(centralLat, centralLon, width, height);
                    const queenStPt = project(queenLat, queenLon, width, height);

                    // Subtle radial corridor spokes connecting stations along each branch
                    ctx.lineWidth = 1.2;
                    ctx.strokeStyle = 'rgba(56, 189, 248, 0.22)';
                    Object.values(groups).forEach((list) => {
                        if (list.length === 0) return;
                        const isQueen = !!list[0].queenStPrimary;
                        const hubLat = isQueen ? queenLat : centralLat;
                        const hubLon = isQueen ? queenLon : centralLon;
                        const sorted = list.slice().sort((a, b) => {
                            const timeDiff = (a.avgMins || a.fastestMins || 0) - (b.avgMins || b.fastestMins || 0);
                            if (timeDiff !== 0) return timeDiff;
                            const distA = Math.pow((a.lat || 0) - hubLat, 2) + Math.pow((a.lon || 0) - hubLon, 2);
                            const distB = Math.pow((b.lat || 0) - hubLat, 2) + Math.pow((b.lon || 0) - hubLon, 2);
                            return distA - distB;
                        });
                        const hubPt = isQueen ? queenStPt : centralPt;
                        ctx.beginPath();
                        ctx.moveTo(hubPt.x, hubPt.y);
                        for (const s of sorted) {
                            const p = project(s.lat, s.lon, width, height);
                            ctx.lineTo(p.x, p.y);
                        }
                        ctx.stroke();
                    });

                    for (const st of state.mapData.scotrailStations) {
                        if (!st || !isValidCoord(st.lat, st.lon)) continue;
                        const pt = project(st.lat, st.lon, width, height);
                        if (pt.x < -20 || pt.x > width + 20 || pt.y < -20 || pt.y > height + 20) continue;
                        const tph = Number(st.tphPeak || 0);
                        const r = tph >= 6 ? 3.8 : (tph >= 4 ? 3.1 : 2.4);
                        ctx.beginPath();
                        ctx.arc(pt.x, pt.y, r, 0, Math.PI * 2);
                        ctx.fillStyle = st.freePr ? '#38bdf8' : '#94a3b8';
                        ctx.fill();
                        if (st.freePr && state.pixelsPerMile >= 12) {
                            ctx.strokeStyle = '#34d399';
                            ctx.lineWidth = 1;
                            ctx.stroke();
                        }
                        if (state.pixelsPerMile >= 19 && tph >= 4 && st.name) {
                            ctx.fillStyle = 'rgba(226, 232, 240, 0.78)';
                            ctx.font = '500 9px ui-sans-serif, system-ui, sans-serif';
                            ctx.textAlign = 'left';
                            ctx.fillText(st.name, pt.x + 5, pt.y + 3);
                        }
                        const spaces = Number(st.prSpaces || 0);
                        const typicalMins = st.avgMins || st.fastestMins || 0;
                        const fastestSuffix = (st.fastestMins && st.avgMins && st.fastestMins < st.avgMins)
                            ? (' (' + st.fastestMins + 'm fastest)')
                            : '';
                        hitTargets.push({
                            kind: 'station',
                            x: pt.x,
                            y: pt.y,
                            r: r + 4,
                            title: '🚆 ' + (st.name || 'Station') + ' (' + tph + '/hr peak)',
                            subtitle: typicalMins + 'm typical' + fastestSuffix + ' • '
                                + (st.freePr
                                    ? ('Free P&R (' + spaces + ' sp)')
                                    : (spaces > 0
                                        ? ('Paid P&R (' + spaces + ' sp' + (st.parkingFeeSummary ? ' • ' + st.parkingFeeSummary.split('(')[0].trim() : '') + ')')
                                        : 'No station car park'))
                                + ' • Cat ' + (st.accessCat || 'B')
                                + (st.parkingLocation ? ' • ' + st.parkingLocation.split('(')[0].trim() : '')
                        });
                    }
                }

                // 6. SPT Glasgow Subway Circle (15 stations in loop)
                if (state.layers.subway && Array.isArray(state.mapData.subwayHubs) && state.mapData.subwayHubs.length > 0) {
                    const hubs = state.mapData.subwayHubs.filter(h => h && isValidCoord(h.lat, h.lon));
                    if (hubs.length > 0) {
                        ctx.beginPath();
                        hubs.forEach((h, idx) => {
                            const pt = project(h.lat, h.lon, width, height);
                            if (idx === 0) ctx.moveTo(pt.x, pt.y);
                            else ctx.lineTo(pt.x, pt.y);
                        });
                        const firstPt = project(hubs[0].lat, hubs[0].lon, width, height);
                        ctx.lineTo(firstPt.x, firstPt.y);
                        ctx.strokeStyle = 'rgba(249, 115, 22, 0.85)';
                        ctx.lineWidth = 2.4;
                        ctx.stroke();

                        for (const h of hubs) {
                            const pt = project(h.lat, h.lon, width, height);
                            ctx.beginPath();
                            ctx.arc(pt.x, pt.y, 3.6, 0, Math.PI * 2);
                            ctx.fillStyle = '#fb923c';
                            ctx.fill();
                            ctx.strokeStyle = '#0f172a';
                            ctx.lineWidth = 1.2;
                            ctx.stroke();
                            hitTargets.push({
                                kind: 'subway',
                                x: pt.x,
                                y: pt.y,
                                r: 7,
                                title: '🚇 ' + (h.name || 'Subway'),
                                subtitle: 'SPT Subway Circle (every 4m peak)'
                                    + (h.hasParkAndRide ? (' • Subway P&R' + (h.parkingFeeSummary ? ': ' + h.parkingFeeSummary.split(';')[0].trim() : '')) : '')
                                    + (h.parkingLocation ? ' • ' + h.parkingLocation.split('(')[0].trim() : '')
                            });
                        }
                    }
                }

                // 7. Partner A & Partner B Commute Destination Hubs
                drawHubMarker(ctx, centerPt.x, centerPt.y, '#22d3ee', 'A', state.filters.centerLocation || 'Glasgow Central');
                let secondPt = null;
                const sc = state.mapData && state.mapData.secondCenterCoords;
                if (state.filters.secondCenterLocation && Array.isArray(sc) && isValidCoord(sc[0], sc[1])) {
                    secondPt = project(sc[0], sc[1], width, height);
                    drawHubMarker(ctx, secondPt.x, secondPt.y, '#c084fc', 'B', state.filters.secondCenterLocation);
                }

                // 8. Selected Property Commute Vector Lines (to Partner A & Partner B)
                const selectedProp = state.properties.find(p => p && p.listingId === state.selectedListingId);
                if (selectedProp && isValidCoord(selectedProp.latitude, selectedProp.longitude)) {
                    const sp = project(selectedProp.latitude, selectedProp.longitude, width, height);
                    ctx.save();
                    try {
                        ctx.setLineDash([5, 4]);
                        ctx.lineWidth = 2.2;
                        ctx.strokeStyle = '#34d399';
                        ctx.beginPath();
                        ctx.moveTo(sp.x, sp.y);
                        ctx.lineTo(centerPt.x, centerPt.y);
                        ctx.stroke();

                        if (secondPt) {
                            ctx.strokeStyle = '#c084fc';
                            ctx.beginPath();
                            ctx.moveTo(sp.x, sp.y);
                            ctx.lineTo(secondPt.x, secondPt.y);
                            ctx.stroke();
                        }
                    } finally {
                        ctx.restore();
                    }
                }

                // 9. Ranked Property Pins (draw lower scores first so highest scores sit cleanly on top)
                const orderedProps = state.properties.slice().reverse();
                for (const prop of orderedProps) {
                    if (!prop || !isValidCoord(prop.latitude, prop.longitude)) continue;
                    const pt = project(prop.latitude, prop.longitude, width, height);
                    if (pt.x < -30 || pt.x > width + 30 || pt.y < -30 || pt.y > height + 30) continue;

                    const score = Number(prop.overallScore || 0);
                    const isSelected = prop.listingId === state.selectedListingId;
                    const isShortlisted = !!(prop.workflow && prop.workflow.shortlisted);
                    const fill = score >= 85
                        ? '#10b981'
                        : (score >= 70 ? '#6366f1' : '#f59e0b');
                    const radius = isSelected ? 12.5 : (isShortlisted ? 10.5 : 9.0);

                    if (isSelected || isShortlisted) {
                        ctx.beginPath();
                        ctx.arc(pt.x, pt.y, radius + 4, 0, Math.PI * 2);
                        ctx.fillStyle = isSelected ? 'rgba(52, 211, 153, 0.32)' : 'rgba(251, 191, 36, 0.30)';
                        ctx.fill();
                    }

                    ctx.beginPath();
                    ctx.arc(pt.x, pt.y, radius, 0, Math.PI * 2);
                    ctx.fillStyle = fill;
                    ctx.fill();
                    ctx.lineWidth = isSelected ? 2.5 : (isShortlisted ? 2.2 : 1.5);
                    ctx.strokeStyle = isShortlisted ? '#fde047' : '#ffffff';
                    ctx.stroke();

                    ctx.fillStyle = '#ffffff';
                    ctx.font = (isSelected ? '800 10px ' : '700 9px ') + 'ui-sans-serif, system-ui, sans-serif';
                    ctx.textAlign = 'center';
                    ctx.textBaseline = 'middle';
                    ctx.fillText(String(score), pt.x, pt.y + 0.5);

                    hitTargets.push({
                        kind: 'property',
                        x: pt.x,
                        y: pt.y,
                        r: radius + 4,
                        prop: prop,
                        title: (isShortlisted ? '⭐ ' : '') + (prop.address || 'Property') + ' (' + score + '/100)',
                        subtitle: '£' + Number(prop.priceGbp || 0).toLocaleString()
                            + ' • ' + (prop.bedrooms || 0) + ' bed'
                            + ' • ' + (prop.doorToTargetMins || 0) + 'm via ' + (prop.bestTransitMode || 'Transit')
                    });
                }

                // 10. Hover Tooltip Overlay
                if (state.hoverItem) {
                    drawTooltip(ctx, state.hoverItem, width, height);
                }

                // 11. Scale bar in bottom-left
                drawScaleBar(ctx, width, height, state.pixelsPerMile);
            } finally {
                ctx.restore();
            }
        }

        function drawHubMarker(ctx, x, y, color, letter, label) {
            ctx.beginPath();
            ctx.arc(x, y, 9, 0, Math.PI * 2);
            ctx.fillStyle = color;
            ctx.fill();
            ctx.lineWidth = 2.2;
            ctx.strokeStyle = '#0f172a';
            ctx.stroke();

            ctx.fillStyle = '#0f172a';
            ctx.font = '800 10px ui-sans-serif, system-ui, sans-serif';
            ctx.textAlign = 'center';
            ctx.textBaseline = 'middle';
            ctx.fillText(letter, x, y + 0.5);

            ctx.fillStyle = '#f8fafc';
            ctx.font = '700 10px ui-sans-serif, system-ui, sans-serif';
            ctx.textAlign = 'left';
            ctx.fillText(label || '', x + 12, y + 3);
        }

        function drawTooltip(ctx, item, width, height) {
            ctx.font = '700 11px ui-sans-serif, system-ui, sans-serif';
            const w1 = ctx.measureText(item.title || '').width;
            ctx.font = '500 10px ui-sans-serif, system-ui, sans-serif';
            const w2 = ctx.measureText(item.subtitle || '').width;
            const boxW = Math.max(80, Math.min(width - 16, Math.max(w1, w2) + 20));
            const boxH = 38;
            let bx = item.x + 12;
            let by = item.y - boxH - 8;
            if (bx + boxW > width - 8) bx = item.x - boxW - 12;
            bx = Math.max(8, Math.min(width - boxW - 8, bx));
            if (by < 8) by = item.y + 12;
            by = Math.max(8, Math.min(height - boxH - 8, by));

            ctx.fillStyle = 'rgba(2, 6, 23, 0.94)';
            ctx.strokeStyle = 'rgba(148, 163, 184, 0.45)';
            ctx.lineWidth = 1;
            ctx.beginPath();
            drawRoundedRect(ctx, bx, by, boxW, boxH, 6);
            ctx.fill();
            ctx.stroke();

            const textMaxW = Math.max(40, boxW - 18);
            ctx.textBaseline = 'alphabetic';
            ctx.textAlign = 'left';
            ctx.fillStyle = '#f8fafc';
            ctx.font = '700 11px ui-sans-serif, system-ui, sans-serif';
            ctx.fillText(item.title || '', bx + 9, by + 15, textMaxW);
            ctx.fillStyle = '#94a3b8';
            ctx.font = '500 10px ui-sans-serif, system-ui, sans-serif';
            ctx.fillText(item.subtitle || '', bx + 9, by + 30, textMaxW);
        }

        function drawScaleBar(ctx, width, height, pxPerMile) {
            const miles = pxPerMile >= 25 ? 1 : (pxPerMile >= 12 ? 2 : 5);
            const barW = miles * pxPerMile;
            const x = 14;
            const y = height - 14;
            ctx.strokeStyle = '#cbd5e1';
            ctx.lineWidth = 2;
            ctx.beginPath();
            ctx.moveTo(x, y - 4);
            ctx.lineTo(x, y);
            ctx.lineTo(x + barW, y);
            ctx.lineTo(x + barW, y - 4);
            ctx.stroke();
            ctx.fillStyle = '#cbd5e1';
            ctx.font = '600 9px ui-monospace, monospace';
            ctx.textAlign = 'left';
            ctx.textBaseline = 'alphabetic';
            ctx.fillText(miles + ' mi', x + 4, y - 5);
        }

        function hitKey(h) {
            if (!h) return '';
            if (h.kind === 'property' && h.prop && h.prop.listingId) {
                return 'property:' + h.prop.listingId;
            }
            return String(h.kind || '') + ':' + String(h.title || '');
        }

        function findHit(mx, my, extraPad) {
            const pad = Number(extraPad) || 0;
            // Prioritize properties first (drawn last -> check from end of hitTargets)
            for (let i = hitTargets.length - 1; i >= 0; i--) {
                const t = hitTargets[i];
                const dx = mx - t.x;
                const dy = my - t.y;
                const r = t.r + pad;
                if (dx * dx + dy * dy <= r * r) {
                    return t;
                }
            }
            return null;
        }

        function pinchState() {
            if (activePointers.size < 2) return null;
            const pts = Array.from(activePointers.values());
            const dx = pts[1].x - pts[0].x;
            const dy = pts[1].y - pts[0].y;
            return {
                dist: Math.hypot(dx, dy),
                midX: (pts[0].x + pts[1].x) * 0.5,
                midY: (pts[0].y + pts[1].y) * 0.5
            };
        }

        function onPointerDown(e) {
            if (destroyed) return;
            lastPointerType = e.pointerType || 'mouse';
            activePointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
            try { canvas.setPointerCapture(e.pointerId); } catch (err) {}

            if (activePointers.size >= 2) {
                const ps = pinchState();
                lastPinchDist = ps ? ps.dist : null;
                state.dragging = false;
                state.dragMoved = true;
                state.hoverItem = null;
                return;
            }

            state.dragging = true;
            state.dragMoved = false;
            state.dragStartX = e.clientX;
            state.dragStartY = e.clientY;
            state.lastMouseX = e.clientX;
            state.lastMouseY = e.clientY;
            canvas.style.cursor = 'grabbing';
        }

        function onPointerUp(e) {
            activePointers.delete(e.pointerId);
            lastPinchDist = null;
            try {
                if (canvas.hasPointerCapture && canvas.hasPointerCapture(e.pointerId)) {
                    canvas.releasePointerCapture(e.pointerId);
                }
            } catch (err) {}
            if (activePointers.size < 1) {
                state.dragging = false;
                if (canvas && canvas.style) {
                    canvas.style.cursor = 'grab';
                }
            }
        }

        function onPointerMove(e) {
            if (destroyed) return;
            if (activePointers.has(e.pointerId)) {
                activePointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
            }

            if (activePointers.size >= 2) {
                const ps = pinchState();
                if (ps && lastPinchDist && lastPinchDist > 5 && ps.dist > 5) {
                    const rect = canvas.getBoundingClientRect();
                    const mx = ps.midX - rect.left;
                    const my = ps.midY - rect.top;
                    const before = unproject(mx, my, rect.width || 680, rect.height || 420);
                    state.pixelsPerMile = Math.max(4.0, Math.min(85.0, state.pixelsPerMile * (ps.dist / lastPinchDist)));
                    const after = unproject(mx, my, rect.width || 680, rect.height || 420);
                    state.centerLat += (before.lat - after.lat);
                    state.centerLon += (before.lon - after.lon);
                    state.hoverItem = null;
                    render();
                }
                lastPinchDist = ps ? ps.dist : null;
                return;
            }

            const rect = canvas.getBoundingClientRect();
            const mx = e.clientX - rect.left;
            const my = e.clientY - rect.top;

            if (state.dragging) {
                const dx = e.clientX - state.lastMouseX;
                const dy = e.clientY - state.lastMouseY;
                if (Math.hypot(e.clientX - state.dragStartX, e.clientY - state.dragStartY) > 4) {
                    state.dragMoved = true;
                }
                state.lastMouseX = e.clientX;
                state.lastMouseY = e.clientY;
                state.centerLon -= dx / (state.pixelsPerMile * MILES_PER_DEG_LON);
                state.centerLat += dy / (state.pixelsPerMile * MILES_PER_DEG_LAT);
                state.hoverItem = null;
                canvas.style.cursor = 'grabbing';
                render();
                return;
            }

            const hit = findHit(mx, my);
            canvas.style.cursor = hit && hit.kind === 'property' ? 'pointer' : 'grab';
            if (hitKey(hit) !== hitKey(state.hoverItem)) {
                state.hoverItem = hit;
                render();
            }
        }

        function onPointerLeave() {
            if (state.hoverItem) {
                state.hoverItem = null;
                render();
            }
        }

        function onClick(e) {
            if (destroyed || state.dragMoved) {
                state.dragMoved = false;
                return;
            }
            const rect = canvas.getBoundingClientRect();
            const touchPad = lastPointerType === 'touch' ? 10 : 0;
            const hit = findHit(e.clientX - rect.left, e.clientY - rect.top, touchPad);
            if (hit && hit.kind === 'property' && hit.prop) {
                state.selectedListingId = hit.prop.listingId;
                render();
                if (callbacks && typeof callbacks.onSelectProperty === 'function') {
                    callbacks.onSelectProperty(hit.prop);
                }
            } else if (hit && (hit.kind === 'station' || hit.kind === 'subway')) {
                state.hoverItem = hit;
                render();
            } else if (state.hoverItem) {
                state.hoverItem = null;
                render();
            }
        }

        function onWheel(e) {
            if (destroyed) return;
            e.preventDefault();
            const rect = canvas.getBoundingClientRect();
            const mx = e.clientX - rect.left;
            const my = e.clientY - rect.top;
            const before = unproject(mx, my, rect.width || 680, rect.height || 420);
            const factor = e.deltaY < 0 ? 1.18 : (1.0 / 1.18);
            state.pixelsPerMile = Math.max(4.0, Math.min(85.0, state.pixelsPerMile * factor));
            const after = unproject(mx, my, rect.width || 680, rect.height || 420);
            state.centerLat += (before.lat - after.lat);
            state.centerLon += (before.lon - after.lon);
            state.hoverItem = null;
            render();
        }

        canvas.addEventListener('pointerdown', onPointerDown);
        canvas.addEventListener('pointermove', onPointerMove);
        canvas.addEventListener('pointerup', onPointerUp);
        canvas.addEventListener('pointercancel', onPointerUp);
        canvas.addEventListener('pointerleave', onPointerLeave);
        canvas.addEventListener('click', onClick);
        canvas.addEventListener('wheel', onWheel, { passive: false });
        window.addEventListener('pointerup', onPointerUp);
        window.addEventListener('pointercancel', onPointerUp);

        let resizeObserver = null;
        if (typeof window.ResizeObserver === 'function') {
            resizeObserver = new window.ResizeObserver(function () {
                if (destroyed) return;
                const r = canvas.getBoundingClientRect();
                if (r.width > 0 && r.height > 0) {
                    render();
                }
            });
            resizeObserver.observe(canvas.parentElement || canvas);
        }

        return {
            updateData: function (mapData, properties, filters, autoFit) {
                state.hoverItem = null;
                if (mapData) state.mapData = mapData;
                if (Array.isArray(properties)) state.properties = properties;
                if (filters) state.filters = filters;
                if (autoFit) {
                    fitBounds();
                } else {
                    render();
                }
            },
            selectListing: function (listingId) {
                state.selectedListingId = listingId;
                state.hoverItem = null;
                panToListing(listingId);
                render();
            },
            setLayers: function (layers) {
                state.layers = Object.assign({}, state.layers, layers);
                render();
            },
            zoomBy: function (factor) {
                state.hoverItem = null;
                state.pixelsPerMile = Math.max(4.0, Math.min(85.0, state.pixelsPerMile * factor));
                render();
            },
            fitBounds: fitBounds,
            render: render,
            destroy: function () {
                if (destroyed) return;
                destroyed = true;
                activePointers.clear();
                canvas.removeEventListener('pointerdown', onPointerDown);
                canvas.removeEventListener('pointermove', onPointerMove);
                canvas.removeEventListener('pointerup', onPointerUp);
                canvas.removeEventListener('pointercancel', onPointerUp);
                canvas.removeEventListener('pointerleave', onPointerLeave);
                canvas.removeEventListener('click', onClick);
                canvas.removeEventListener('wheel', onWheel);
                window.removeEventListener('pointerup', onPointerUp);
                window.removeEventListener('pointercancel', onPointerUp);
                if (resizeObserver) {
                    resizeObserver.disconnect();
                    resizeObserver = null;
                }
            }
        };
    }

    return {
        createController: createController
    };
})();
