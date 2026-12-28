package com.efira.app.anatel

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.Choreographer
import androidx.core.content.ContextCompat
import com.efira.app.R
import com.efira.app.map.MapGlyphs
import com.efira.app.map.Sectors
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.layers.TransitionOptions
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Point
import java.util.Locale
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** Tap hit result from [AnatelMapLayer.handleTap]. */
sealed interface AnatelTapResult {
    data class Cluster(val lat: Double, val lon: Double, val zoom: Double) : AnatelTapResult
    data class Site(
        val stationId: Long,
        val lat: Double,
        val lon: Double,
        val nearbyStationIds: List<Long> = emptyList(),
    ) : AnatelTapResult
}

/**
 * Self-contained MapLibre overlay for Anatel Licenciamento sites, unified in-memory clustering,
 * 120 Hz Choreographer-synced cluster split/merge animations, atomic composite operator pins
 * (dot + border + full-size white cell tower glyph rendered as one image so overlapping pins
 * occlude cleanly), per-technology sector petals, TA distance ring, and estimated serving tower link.
 */
class AnatelMapLayer {
    private var currentJson: String = EMPTY
    private var sectorsJson: String = EMPTY
    private var taRingJson: String = EMPTY
    private var estLinkJson: String = EMPTY
    private var estSectorJson: String = EMPTY
    private var estUnknownJson: String = EMPTY
    private var selectedJson: String = EMPTY
    private var darkMode: Boolean = false
    private val registeredPinImages = HashSet<String>()

    private data class RenderNode(
        val lat: Double,
        val lon: Double,
        val radius: Float,
        val color: String,
        val opacity: Float,
        val stationId: Long?, // non-null for individual site dots/pins
        val label: String?,   // non-null for multi-site clusters
        val useIconPin: Boolean,
        val iconScale: Float,
        val textOpacity: Float,
        val isSei: Boolean = false,
    )

    private var prevNodes: List<RenderNode> = emptyList()
    private var prevWasClustered: Boolean = false
    private var animCallback: Choreographer.FrameCallback? = null
    private var zoomingOutFadeActive: Boolean = false
    private var currentZoom: Double = 14.0

    // Cached focus/estimation inputs so sector petals stay above minimum screen size when zooming out
    private var lastSelectedSite: AnatelSite? = null
    private var lastSelectedTech: AnatelTech? = null
    private var lastConnectedSite: AnatelSite? = null
    private var lastConnectedTech: AnatelTech? = null
    private var lastEstResult: TowerEstimationResult? = null
    private var lastShowTaRing: Boolean = true
    private var lastShowLowAccuracy: Boolean = false

    fun add(context: Context, style: Style, aboveLayer: String, dark: Boolean) {
        darkMode = dark
        val strokeColor = if (dark) "#0F172A" else "#FFFFFF"
        val strokeInt = Color.parseColor(strokeColor)

        // Pre-render crisp atomic pin bitmaps (colored circle + border + white tower icon)
        // for every operator color (both licensed and SEI pending variants) so overlapping pins occlude cleanly.
        registeredPinImages.clear()
        for (hex in ALL_PIN_COLORS) {
            val pinId = pinImageId(hex, isSei = false)
            val pinBmp = renderCompositePinBitmap(context, hex, strokeInt, PIN_BMP_PX, isSei = false)
            if (pinBmp != null) {
                style.addImage(pinId, pinBmp)
                registeredPinImages.add(pinId)
            }
            val seiPinId = pinImageId(hex, isSei = true)
            val seiPinBmp = renderCompositePinBitmap(context, hex, strokeInt, PIN_BMP_PX, isSei = true)
            if (seiPinBmp != null) {
                style.addImage(seiPinId, seiPinBmp)
                registeredPinImages.add(seiPinId)
            }
        }
        style.addImage(IMG_UNKNOWN_TOWER, renderUnknownTowerPinBitmap(strokeInt, PIN_BMP_PX))

        // 1. Focused per-technology sector petals (only for connected + highlighted site)
        style.addSource(GeoJsonSource(SRC_SECTORS, sectorsJson, GeoJsonOptions().withSynchronousUpdate(true)))
        style.addLayerBelow(
            FillLayer(LYR_SECTORS_FILL, SRC_SECTORS).withProperties(
                PropertyFactory.fillColor(Expression.get("c")),
                PropertyFactory.fillOpacity(0.18f),
                PropertyFactory.fillAntialias(false),
            ),
            aboveLayer,
        )
        style.addLayerBelow(
            LineLayer(LYR_SECTORS_LINE, SRC_SECTORS).withProperties(
                PropertyFactory.lineColor(Expression.get("c")),
                PropertyFactory.lineWidth(1.1f),
                PropertyFactory.lineOpacity(0.6f),
            ),
            aboveLayer,
        )

        // 2. TA distance ring around phone
        style.addSource(GeoJsonSource(SRC_TA_RING, taRingJson))
        style.addLayerBelow(
            FillLayer(LYR_TA_FILL, SRC_TA_RING).withProperties(
                PropertyFactory.fillColor("#0EA5E9"),
                PropertyFactory.fillOpacity(0.06f),
                PropertyFactory.fillAntialias(false),
            ),
            aboveLayer,
        )
        style.addLayerBelow(
            LineLayer(LYR_TA_LINE, SRC_TA_RING).withProperties(
                PropertyFactory.lineColor("#0EA5E9"),
                PropertyFactory.lineWidth(1.6f),
                PropertyFactory.lineOpacity(0.75f),
                PropertyFactory.lineDasharray(arrayOf(4f, 3f)),
            ),
            aboveLayer,
        )

        // 3. Estimated serving sector highlight + dashed link line
        style.addSource(GeoJsonSource(SRC_EST_SECTOR, estSectorJson, GeoJsonOptions().withSynchronousUpdate(true)))
        style.addLayerBelow(
            FillLayer(LYR_EST_SECTOR_FILL, SRC_EST_SECTOR).withProperties(
                PropertyFactory.fillColor(Expression.get("c")),
                PropertyFactory.fillOpacity(0.38f),
                PropertyFactory.fillAntialias(false),
            ),
            aboveLayer,
        )
        style.addLayerBelow(
            LineLayer(LYR_EST_SECTOR_LINE, SRC_EST_SECTOR).withProperties(
                PropertyFactory.lineColor(Expression.get("c")),
                PropertyFactory.lineWidth(2.0f),
                PropertyFactory.lineOpacity(0.9f),
            ),
            aboveLayer,
        )

        style.addSource(GeoJsonSource(SRC_EST_LINK, estLinkJson))
        style.addLayerBelow(
            LineLayer(LYR_EST_LINK_CASING, SRC_EST_LINK).withProperties(
                PropertyFactory.lineColor(if (dark) "#0F172A" else "#FFFFFF"),
                PropertyFactory.lineWidth(4.0f),
                PropertyFactory.lineOpacity(0.75f),
            ),
            aboveLayer,
        )
        style.addLayerBelow(
            LineLayer(LYR_EST_LINK, SRC_EST_LINK).withProperties(
                PropertyFactory.lineColor("#F59E0B"),
                PropertyFactory.lineWidth(2.2f),
                PropertyFactory.lineDasharray(arrayOf(3f, 2f)),
                PropertyFactory.lineOpacity(0.95f),
            ),
            aboveLayer,
        )

        // 3b. High-confidence trilaterated unknown tower ("?" marker when not in Anatel DB)
        style.addSource(GeoJsonSource(SRC_EST_UNKNOWN, estUnknownJson))
        style.addLayerBelow(
            SymbolLayer(LYR_EST_UNKNOWN, SRC_EST_UNKNOWN).withProperties(
                PropertyFactory.iconImage(IMG_UNKNOWN_TOWER),
                PropertyFactory.iconSize(0.68f),
                PropertyFactory.iconOpacity(1.0f),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
            aboveLayer,
        )

        // 4. Single unified synchronous source for BOTH clusters and individual sites
        style.addSource(GeoJsonSource(SRC_SITES, currentJson, GeoJsonOptions().withSynchronousUpdate(true)))

        // 4a. Small plain colored dots (used when zoomed out where icons would be too small/cluttered)
        style.addLayerBelow(
            CircleLayer(LYR_POINTS, SRC_SITES)
                .withFilter(Expression.all(Expression.has("id"), Expression.not(Expression.has("img"))))
                .withProperties(
                    PropertyFactory.circleColor(Expression.get("c")),
                    PropertyFactory.circleRadius(Expression.get("r")),
                    PropertyFactory.circleOpacity(Expression.get("o")),
                    PropertyFactory.circleStrokeWidth(1.5f),
                    PropertyFactory.circleStrokeColor(Expression.get("sc")),
                ),
            aboveLayer,
        )

        // 4b. Atomic composite site pins (colored dot + border + white cell tower icon)
        style.addLayerBelow(
            SymbolLayer(LYR_POINT_PINS, SRC_SITES)
                .withFilter(Expression.has("img"))
                .withProperties(
                    PropertyFactory.iconImage(Expression.get("img")),
                    PropertyFactory.iconSize(Expression.get("is")),
                    PropertyFactory.iconOpacity(Expression.get("o")),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                ),
            aboveLayer,
        )

        // 4c. Clusters
        style.addLayerBelow(
            CircleLayer(LYR_CLUSTERS, SRC_SITES)
                .withFilter(Expression.has("t"))
                .withProperties(
                    PropertyFactory.circleColor(Expression.get("c")),
                    PropertyFactory.circleRadius(Expression.get("r")),
                    PropertyFactory.circleOpacity(0.9f),
                    PropertyFactory.circleStrokeWidth(1.8f),
                    PropertyFactory.circleStrokeColor(strokeColor),
                ),
            aboveLayer,
        )

        style.addLayerBelow(
            SymbolLayer(LYR_CLUSTER_COUNT, SRC_SITES)
                .withFilter(Expression.has("t"))
                .withProperties(
                    PropertyFactory.textField(Expression.get("t")),
                    PropertyFactory.textFont(arrayOf(MapGlyphs.NAME)),
                    PropertyFactory.textSize(11f),
                    PropertyFactory.textColor("#FFFFFF"),
                    PropertyFactory.textOpacity(if (zoomingOutFadeActive) 0f else 1f),
                    PropertyFactory.textIgnorePlacement(true),
                    PropertyFactory.textAllowOverlap(true),
                ).also {
                    it.setTextOpacityTransition(TransitionOptions(70L, 0L))
                },
            aboveLayer,
        )

        // 5. Selected site (enlarged atomic operator pin — capped so it stays neat at all zooms)
        style.addSource(GeoJsonSource(SRC_SELECTED, selectedJson))
        style.addLayerBelow(
            SymbolLayer(LYR_SELECTED, SRC_SELECTED).withProperties(
                PropertyFactory.iconImage(Expression.get("img")),
                PropertyFactory.iconSize(0.78f),
                PropertyFactory.iconOpacity(1.0f),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
            aboveLayer,
        )
    }

    /**
     * Updates the unified sites/clusters layer from [AnatelPinCache.ViewportData].
     *
     * - NEVER animates Pins -> Pins (real towers stay anchored at their GPS coordinates).
     * - Animates Clusters <-> Clusters, Clusters -> Pins, and Pins -> Clusters at native VSync (60/90/120 Hz).
     * - Uses plain dots during zoom-out / small zooms, and atomic composite tower pins when large enough.
     */
    fun setViewportData(
        style: Style?,
        data: AnatelPinCache.ViewportData,
        zoom: Double,
        visBounds: DoubleArray?,
        zoomChanged: Boolean,
        zoomingOut: Boolean,
    ) {
        stopAnimation()
        val zoomShifted = kotlin.math.abs(zoom - currentZoom) >= 0.2
        currentZoom = zoom
        if (zoomShifted && style != null) {
            if (lastSelectedSite != null || lastConnectedSite != null) {
                setFocusSectors(style, lastSelectedSite, lastSelectedTech, lastConnectedSite, lastConnectedTech)
            }
            if (lastEstResult != null) {
                setEstimation(style, lastEstResult, lastShowTaRing, lastShowLowAccuracy)
            }
        }
        val dotRadius = dotRadiusForZoom(zoom)
        val useIconSteady = dotRadius >= ICON_MIN_RADIUS
        val steadyIconScale = pinScaleForRadius(dotRadius)
        val nowClustered = data is AnatelPinCache.ViewportData.Clusters

        val nextNodes = when (data) {
            is AnatelPinCache.ViewportData.Clusters -> data.items.map { c ->
                if (c.count == 1 && c.singleStationId != null && c.singleEntity != null) {
                    RenderNode(
                        lat = c.lat,
                        lon = c.lon,
                        radius = dotRadius,
                        color = entityColorHex(c.singleEntity),
                        opacity = if (c.singleActive) 0.96f else 0.42f,
                        stationId = c.singleStationId,
                        label = null,
                        useIconPin = useIconSteady,
                        iconScale = steadyIconScale,
                        textOpacity = 0f,
                        isSei = c.singleIsSei,
                    )
                } else {
                    RenderNode(
                        lat = c.lat,
                        lon = c.lon,
                        radius = clusterRadius(c.count),
                        color = clusterColor(c.count),
                        opacity = 0.9f,
                        stationId = null,
                        label = abbreviateCount(c.count),
                        useIconPin = false,
                        iconScale = 0f,
                        textOpacity = 1f,
                    )
                }
            }
            is AnatelPinCache.ViewportData.Pins -> data.items.map { p ->
                RenderNode(
                    lat = p.lat,
                    lon = p.lon,
                    radius = dotRadius,
                    color = entityColorHex(p.entity),
                    opacity = if (p.active) 0.96f else 0.42f,
                    stationId = p.stationId,
                    label = null,
                    useIconPin = useIconSteady,
                    iconScale = steadyIconScale,
                    textOpacity = 0f,
                    isSei = p.isSei,
                )
            }
        }

        val before = prevNodes
        val wasClustered = prevWasClustered
        prevNodes = nextNodes
        prevWasClustered = nowClustered

        val finalJson = buildNodesGeoJson(nextNodes)
        currentJson = finalJson

        val src = style?.getSource(SRC_SITES) as? GeoJsonSource ?: return

        val involvesClusters = wasClustered || nowClustered
        if (!zoomChanged || !involvesClusters || before.isEmpty() || nextNodes.isEmpty()) {
            src.setGeoJson(finalJson)
            setZoomingOutFade(style, false)
            return
        }

        val animNodes = if (visBounds != null && nextNodes.size > MAX_ANIM_NODES) {
            nextNodes.filter { it.lat in visBounds[1]..visBounds[3] && it.lon in visBounds[0]..visBounds[2] }
        } else {
            nextNodes
        }
        if (animNodes.isEmpty() || animNodes.size > MAX_ANIM_NODES) {
            src.setGeoJson(finalJson)
            setZoomingOutFade(style, false)
            return
        }

        val maxGlideDeg = (360.0 / (2.0.pow(zoom.coerceAtMost(12.0)) * 2.4)).coerceIn(0.03, 9.0)
        val maxGlideD2 = maxGlideDeg * maxGlideDeg

        val starts = Array(animNodes.size) { i -> nearestNode(animNodes[i], before, maxGlideD2) }
        val startMs = SystemClock.uptimeMillis()
        val choreographer = Choreographer.getInstance()
        if (zoomingOut) setZoomingOutFade(style, true)

        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val elapsed = (SystemClock.uptimeMillis() - startMs).toFloat()
                val rawT = (elapsed / ANIM_DURATION_MS).coerceIn(0f, 1f)
                val inv = 1f - rawT
                val eased = 1f - inv * inv * inv

                if (rawT >= 1f) {
                    animCallback = null
                    src.setGeoJson(finalJson)
                    setZoomingOutFade(style, false)
                } else {
                    if (zoomingOut && rawT > 0.72f) {
                        setZoomingOutFade(style, false)
                    }
                    src.setGeoJson(buildInterpolatedGeoJson(animNodes, starts, eased, 1f, allowIcons = true))
                    choreographer.postFrameCallback(this)
                }
            }
        }
        animCallback = callback
        choreographer.postFrameCallback(callback)
    }

    /**
     * Keeps focused & estimated sector petals smoothly above their minimum on-screen size
     * on every frame during pinch/zoom (no growing giant or snapping after zoom finishes).
     */
    fun onCameraZoom(style: Style?, zoom: Double) {
        if (kotlin.math.abs(zoom - currentZoom) < 0.03) return
        currentZoom = zoom
        style ?: return
        if (lastSelectedSite != null && lastSelectedTech != null) {
            sectorsJson = buildFocusedSectorsGeoJson(lastSelectedSite, lastSelectedTech, null, null, zoom)
            (style.getSource(SRC_SECTORS) as? GeoJsonSource)?.setGeoJson(sectorsJson)
        }
    }
    fun setZoomingOutFade(style: Style?, active: Boolean) {
        if (zoomingOutFadeActive == active) return
        zoomingOutFadeActive = active
        style ?: return
        (style.getLayer(LYR_CLUSTER_COUNT) as? SymbolLayer)?.let { layer ->
            layer.setTextOpacityTransition(TransitionOptions(if (active) 65L else 140L, 0L))
            layer.setProperties(PropertyFactory.textOpacity(if (active) 0f else 1f))
        }
    }

    private fun stopAnimation() {
        animCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        animCallback = null
    }

    private fun nearestNode(target: RenderNode, prev: List<RenderNode>, maxD2: Double): RenderNode {
        var best: RenderNode? = null
        var bestD2 = Double.MAX_VALUE
        for (p in prev) {
            val dLat = p.lat - target.lat
            val dLon = p.lon - target.lon
            val d2 = dLat * dLat + dLon * dLon
            if (d2 < bestD2) {
                bestD2 = d2
                best = p
            }
        }
        return if (best != null && bestD2 <= maxD2) best else target
    }

    private fun buildNodesGeoJson(nodes: List<RenderNode>): String {
        if (nodes.isEmpty()) return EMPTY
        val sb = StringBuilder(nodes.size * 140 + 64)
        sb.append("""{"type":"FeatureCollection","features":[""")
        for (i in nodes.indices) {
            val n = nodes[i]
            if (i > 0) sb.append(',')
            appendNodeFeature(
                sb, n.lat, n.lon, n.radius, n.color, n.opacity,
                n.stationId, n.label, n.useIconPin, n.iconScale, n.textOpacity, n.isSei,
            )
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun buildInterpolatedGeoJson(
        nodes: List<RenderNode>,
        starts: Array<RenderNode>,
        t: Float,
        textAlphaScale: Float,
        allowIcons: Boolean,
    ): String {
        val sb = StringBuilder(nodes.size * 140 + 64)
        sb.append("""{"type":"FeatureCollection","features":[""")
        for (i in nodes.indices) {
            val n = nodes[i]
            val s = starts[i]
            val lat = s.lat + (n.lat - s.lat) * t
            val lon = s.lon + (n.lon - s.lon) * t
            val r = s.radius + (n.radius - s.radius) * t
            val useIcon = allowIcons && n.useIconPin && r >= ICON_MIN_RADIUS
            val to = n.textOpacity * textAlphaScale
            if (i > 0) sb.append(',')
            appendNodeFeature(
                sb, lat, lon, r, n.color, n.opacity,
                n.stationId, n.label, useIcon, pinScaleForRadius(r), to, n.isSei,
            )
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendNodeFeature(
        sb: StringBuilder,
        lat: Double,
        lon: Double,
        r: Float,
        color: String,
        opacity: Float,
        stationId: Long?,
        label: String?,
        useIconPin: Boolean,
        iconScale: Float,
        textOpacity: Float,
        isSei: Boolean,
    ) {
        val defaultStroke = if (darkMode) "#0F172A" else "#FFFFFF"
        val strokeHex = if (isSei) SEI_ACCENT_HEX else defaultStroke
        sb.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""")
        sb.append(lon).append(',').append(lat)
        sb.append("""]},"properties":{"c":"""").append(color)
        sb.append("""","sc":"""").append(strokeHex)
        sb.append("""","r":""").append(r)
        sb.append(""","o":""").append(opacity)
        if (stationId != null) {
            sb.append(""","id":""").append(stationId)
            if (useIconPin) {
                sb.append(""","img":"""").append(pinImageId(color, isSei))
                sb.append("""","is":""").append(iconScale)
            }
        }
        if (label != null) {
            sb.append(""","t":"""").append(label)
            sb.append("""","to":""").append(textOpacity)
        }
        sb.append("}}")
    }

    /** Draws sector petals ONLY for the user-highlighted site (using its active card tech) and the connected tower (using serving RAT). */
    fun setFocusSectors(
        style: Style?,
        selectedSite: AnatelSite?,
        selectedTech: AnatelTech?,
        connectedSite: AnatelSite?,
        connectedTech: AnatelTech?,
    ) {
        lastSelectedSite = selectedSite
        lastSelectedTech = selectedTech
        lastConnectedSite = connectedSite
        lastConnectedTech = connectedTech
        sectorsJson = buildFocusedSectorsGeoJson(selectedSite, selectedTech, connectedSite, connectedTech, currentZoom)
        style ?: return
        (style.getSource(SRC_SECTORS) as? GeoJsonSource)?.setGeoJson(sectorsJson)
    }

    fun setSelected(style: Style?, site: AnatelSite?) {
        selectedJson = if (site == null) {
            EMPTY
        } else {
            val img = pinImageId(entityColorHex(site.entity), site.isSei)
            """{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[${site.lon},${site.lat}]},"properties":{"img":"$img"}}]}"""
        }
        style ?: return
        (style.getSource(SRC_SELECTED) as? GeoJsonSource)?.setGeoJson(selectedJson)
    }

    fun setEstimation(style: Style?, result: TowerEstimationResult?, showTaRing: Boolean, showLowAccuracy: Boolean = false) {
        lastEstResult = result
        lastShowTaRing = showTaRing
        lastShowLowAccuracy = showLowAccuracy
        if (result == null) {
            taRingJson = EMPTY
            estLinkJson = EMPTY
            estSectorJson = EMPTY
            estUnknownJson = EMPTY
        } else {
            val taDist = result.taDistanceM
            taRingJson = if (showTaRing && taDist != null && taDist > 20.0) {
                buildCircleGeoJson(result.phoneLat, result.phoneLon, taDist)
            } else {
                EMPTY
            }
            val toDisplay: List<TowerCandidate> = when {
                result.confidentBest != null -> listOf(result.confidentBest!!)
                showLowAccuracy -> result.plausibleCandidates
                else -> emptyList()
            }
            val unknown = if (toDisplay.isEmpty()) result.unknownTowerGuess else null
            if (toDisplay.isNotEmpty()) {
                val linkSb = StringBuilder(256 * toDisplay.size)
                linkSb.append("""{"type":"FeatureCollection","features":[""")
                toDisplay.forEachIndexed { idx, cand ->
                    if (idx > 0) linkSb.append(',')
                    linkSb.append("""{"type":"Feature","geometry":{"type":"LineString","coordinates":[[""")
                    linkSb.append(result.phoneLon).append(',').append(result.phoneLat).append("],[")
                    linkSb.append(cand.site.lon).append(',').append(cand.site.lat)
                    linkSb.append("""]]},"properties":{}}""")
                }
                linkSb.append("]}")
                estLinkJson = linkSb.toString()
                estSectorJson = EMPTY
                estUnknownJson = EMPTY
            } else if (unknown != null) {
                estLinkJson = """{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"LineString","coordinates":[[${result.phoneLon},${result.phoneLat}],[${unknown.lon},${unknown.lat}]]},"properties":{}}]}"""
                estSectorJson = EMPTY
                estUnknownJson = """{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[${unknown.lon},${unknown.lat}]},"properties":{}}]}"""
            } else {
                estLinkJson = EMPTY
                estSectorJson = EMPTY
                estUnknownJson = EMPTY
            }
        }
        style ?: return
        (style.getSource(SRC_TA_RING) as? GeoJsonSource)?.setGeoJson(taRingJson)
        (style.getSource(SRC_EST_LINK) as? GeoJsonSource)?.setGeoJson(estLinkJson)
        (style.getSource(SRC_EST_SECTOR) as? GeoJsonSource)?.setGeoJson(estSectorJson)
        (style.getSource(SRC_EST_UNKNOWN) as? GeoJsonSource)?.setGeoJson(estUnknownJson)
    }

    fun clear(style: Style?) {
        stopAnimation()
        setZoomingOutFade(style, false)
        prevNodes = emptyList()
        prevWasClustered = false
        currentJson = EMPTY
        sectorsJson = EMPTY
        taRingJson = EMPTY
        estLinkJson = EMPTY
        estSectorJson = EMPTY
        estUnknownJson = EMPTY
        selectedJson = EMPTY
        style ?: return
        (style.getSource(SRC_SITES) as? GeoJsonSource)?.setGeoJson(EMPTY)
        (style.getSource(SRC_SECTORS) as? GeoJsonSource)?.setGeoJson(EMPTY)
        (style.getSource(SRC_TA_RING) as? GeoJsonSource)?.setGeoJson(EMPTY)
        (style.getSource(SRC_EST_LINK) as? GeoJsonSource)?.setGeoJson(EMPTY)
        (style.getSource(SRC_EST_SECTOR) as? GeoJsonSource)?.setGeoJson(EMPTY)
        (style.getSource(SRC_EST_UNKNOWN) as? GeoJsonSource)?.setGeoJson(EMPTY)
        (style.getSource(SRC_SELECTED) as? GeoJsonSource)?.setGeoJson(EMPTY)
    }

    /** Checks if a map tap hit an Anatel cluster or individual site pin(s). */
    fun handleTap(map: MapLibreMap, box: RectF): AnatelTapResult? {
        val style = map.style ?: return null
        if (style.getLayer(LYR_POINTS) == null) return null

        val hits = map.queryRenderedFeatures(box, LYR_POINT_PINS, LYR_POINTS)
        if (hits.isNotEmpty()) {
            val cx = box.centerX()
            val cy = box.centerY()
            data class HitSite(val id: Long, val lat: Double, val lon: Double, val distSq: Float)
            val parsed = ArrayList<HitSite>(hits.size)
            val seen = HashSet<Long>(hits.size)
            for (f in hits) {
                val id = f.getNumberProperty("id")?.toLong() ?: continue
                if (!seen.add(id)) continue
                val geom = f.geometry() as? Point ?: continue
                val screenPt = map.projection.toScreenLocation(
                    org.maplibre.android.geometry.LatLng(geom.latitude(), geom.longitude())
                )
                val dx = screenPt.x - cx
                val dy = screenPt.y - cy
                parsed.add(HitSite(id, geom.latitude(), geom.longitude(), dx * dx + dy * dy))
            }
            if (parsed.isNotEmpty()) {
                parsed.sortBy { it.distSq }
                val closest = parsed.first()
                return AnatelTapResult.Site(
                    stationId = closest.id,
                    lat = closest.lat,
                    lon = closest.lon,
                    nearbyStationIds = parsed.map { it.id },
                )
            }
        }

        val clusterHit = map.queryRenderedFeatures(box, LYR_CLUSTERS).firstOrNull()
        if (clusterHit != null) {
            val geom = clusterHit.geometry() as? Point
            if (geom != null) {
                val targetZoom = (map.cameraPosition.zoom + 2.4).coerceAtMost(14.5)
                return AnatelTapResult.Cluster(geom.latitude(), geom.longitude(), targetZoom)
            }
        }
        return null
    }

    /**
     * Draws one atomic pin bitmap: filled operator-colored circle + crisp stroke +
     * generously-sized white cell tower vector glyph filling ~62% of the circle.
     * SEI (pending licensing) pins feature a dashed amber ring and corner badge dot.
     */
    private fun renderCompositePinBitmap(
        context: Context,
        fillHex: String,
        strokeColor: Int,
        sizePx: Int,
        isSei: Boolean = false,
    ): Bitmap? {
        val drawable = ContextCompat.getDrawable(context, R.drawable.ic_anatel_tower_glyph) ?: return null
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = sizePx / 2f
        val cy = sizePx / 2f
        val strokeW = sizePx * (if (isSei) 0.10f else 0.08f)
        val r = (sizePx / 2f) - strokeW / 2f - 1f

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor(fillHex)
        }
        canvas.drawCircle(cx, cy, r, fillPaint)

        if (isSei) {
            // Base contrast ring + dashed amber pending-licensing border
            val baseStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                color = strokeColor
            }
            canvas.drawCircle(cx, cy, r, baseStroke)
            val dashLen = (2.0 * Math.PI * r / 16.0).toFloat()
            val seiStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW * 0.92f
                color = Color.parseColor(SEI_ACCENT_HEX)
                pathEffect = DashPathEffect(floatArrayOf(dashLen, dashLen * 0.65f), 0f)
            }
            canvas.drawCircle(cx, cy, r, seiStroke)
        } else {
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                color = strokeColor
            }
            canvas.drawCircle(cx, cy, r, strokePaint)
        }

        // Balanced margin inside the dot (~62% of circle diameter)
        val pad = (sizePx * 0.19f).toInt()
        drawable.setBounds(pad, pad, sizePx - pad, sizePx - pad)
        drawable.draw(canvas)

        if (isSei) {
            // Crisp amber indicator dot in the upper-right corner
            val badgeR = sizePx * 0.15f
            val bx = sizePx - badgeR - sizePx * 0.03f
            val by = badgeR + sizePx * 0.03f
            val badgeBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = strokeColor
            }
            val badgeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor(SEI_ACCENT_HEX)
            }
            canvas.drawCircle(bx, by, badgeR, badgeBorder)
            canvas.drawCircle(bx, by, badgeR * 0.72f, badgeFill)
        }
        return bmp
    }

    /** Draws an amber circular pin with a bold white "?" for high-confidence unmapped tower guesses. */
    private fun renderUnknownTowerPinBitmap(strokeColor: Int, sizePx: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = sizePx / 2f
        val cy = sizePx / 2f
        val strokeW = sizePx * 0.08f
        val r = (sizePx / 2f) - strokeW / 2f - 1f

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#F59E0B")
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeW
            color = strokeColor
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = sizePx * 0.62f
            isFakeBoldText = true
        }
        canvas.drawCircle(cx, cy, r, fillPaint)
        canvas.drawCircle(cx, cy, r, strokePaint)
        val fm = textPaint.fontMetrics
        val textY = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText("?", cx, textY, textPaint)
        return bmp
    }

    private fun pinScaleForRadius(radiusDp: Float): Float {
        // PIN_BMP_PX = 96; cap maximum pin scale so tower dots never look oversized at high zoom.
        return (radiusDp / 14.5f).coerceIn(0.45f, 0.62f)
    }

    private fun pinImageId(hex: String, isSei: Boolean = false): String {
        val clean = hex.removePrefix("#").lowercase(Locale.ROOT)
        return if (isSei) "anatel-pin-sei-$clean" else "anatel-pin-$clean"
    }

    private fun dotRadiusForZoom(zoom: Double): Float = when {
        zoom < 10.5 -> 4.0f
        zoom < 12.0 -> 5.0f
        zoom < 13.5 -> 6.5f
        zoom < 15.0 -> 8.0f
        else -> 8.5f
    }

    private fun clusterColor(count: Int): String = when {
        count >= 500 -> "#DB2777"
        count >= 100 -> "#7C3AED"
        count >= 25 -> "#2563EB"
        else -> "#0284C7"
    }

    private fun clusterRadius(count: Int): Float = when {
        count >= 2000 -> 26f
        count >= 500 -> 22f
        count >= 100 -> 18f
        count >= 25 -> 15f
        else -> 12f
    }

    private fun abbreviateCount(n: Int): String = when {
        n >= 10_000 -> "${n / 1000}K"
        n >= 1000 -> String.format(Locale.ROOT, "%.1fK", n / 1000.0)
        else -> n.toString()
    }

    private fun buildFocusedSectorsGeoJson(
        selectedSite: AnatelSite?,
        selectedTech: AnatelTech?,
        connectedSite: AnatelSite?,
        connectedTech: AnatelTech?,
        zoom: Double,
    ): String {
        val pairs = ArrayList<Pair<AnatelSite, AnatelTech>>(2)
        if (selectedSite != null && selectedTech != null) {
            pairs.add(selectedSite to selectedTech)
        }
        if (connectedSite != null && connectedTech != null && connectedSite.stationId != selectedSite?.stationId) {
            pairs.add(connectedSite to connectedTech)
        }
        if (pairs.isEmpty()) return EMPTY
        val sb = StringBuilder(2048)
        sb.append("""{"type":"FeatureCollection","features":[""")
        var count = 0
        for ((site, tech) in pairs) {
            val sectors = site.techInfo(tech)?.sectors.orEmpty()
            if (sectors.isEmpty()) continue
            val color = entityColorHex(site.entity)
            val cosLat = cos(Math.toRadians(site.lat)).coerceAtLeast(0.2)
            for (sec in sectors) {
                if (count > 0) sb.append(',')
                count++
                appendSectorPolygon(sb, site.lat, site.lon, cosLat, color, sec, radiusScale = 1.0, zoom = zoom)
            }
        }
        if (count == 0) return EMPTY
        sb.append("]}")
        return sb.toString()
    }

    private fun appendSectorPolygon(
        sb: StringBuilder,
        lat: Double,
        lon: Double,
        cosLat: Double,
        colorHex: String,
        sec: AnatelSector,
        radiusScale: Double,
        zoom: Double,
    ) {
        val half = ((sec.beamwidthDeg ?: 60.0) / 2.0).coerceIn(10.0, 65.0)
        val baseM = sectorRadiusM(sec.bands) * radiusScale
        // Clamp petal radius on both ends: on-screen [38 dp, 95 dp] and world-space <= 1.5 km
        val metersPerDp = 78_271.52 * cosLat / 2.0.pow(zoom.coerceIn(2.0, 20.0))
        val minScreenM = (MIN_SECTOR_DP * radiusScale) * metersPerDp
        val maxScreenM = (MAX_SECTOR_DP * radiusScale) * metersPerDp
        val radiusM = baseM.coerceIn(minScreenM, maxScreenM).coerceAtMost(MAX_SECTOR_METERS * radiusScale)
        sb.append("""{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[""")
        fun appendOffset(east: Double, south: Double) {
            sb.append('[').append(lon + east / (METRES_PER_DEGREE * cosLat)).append(',')
            sb.append(lat - south / METRES_PER_DEGREE).append("],")
        }
        appendOffset(0.0, 0.0)
        val steps = maxOf(2, (half * 2 / Sectors.STEP).toInt())
        for (step in 0..steps) {
            val angle = Math.toRadians(sec.azimuthDeg.toDouble() - half + half * 2 * step / steps)
            appendOffset(sin(angle) * radiusM, -cos(angle) * radiusM)
        }
        sb.append('[').append(lon).append(',').append(lat).append(']')
        sb.append("""]]},"properties":{"c":"""").append(colorHex).append("""","az":""").append(sec.azimuthDeg).append("}}")
    }

    private fun buildCircleGeoJson(lat: Double, lon: Double, radiusM: Double): String {
        val tall = radiusM / METRES_PER_DEGREE
        val wide = tall / cos(Math.toRadians(lat)).coerceAtLeast(0.2)
        val sb = StringBuilder(2048)
        sb.append("""{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[""")
        for (i in 0..CIRCLE_STEPS) {
            if (i > 0) sb.append(',')
            val angle = 2.0 * Math.PI * (i % CIRCLE_STEPS) / CIRCLE_STEPS
            sb.append('[').append(lon + wide * sin(angle)).append(',').append(lat + tall * cos(angle)).append(']')
        }
        sb.append("""]]},"properties":{}}]}""")
        return sb.toString()
    }

    private fun sectorRadiusM(bands: List<String>): Double {
        val lowest = bands.mapNotNull { bandApproxMhz(it) }.minOrNull() ?: 1800
        return when {
            lowest < 800 -> 145.0
            lowest < 1000 -> 125.0
            lowest < 2000 -> 110.0
            lowest < 2300 -> 95.0
            lowest < 3000 -> 80.0
            lowest < 7000 -> 60.0
            else -> 42.0
        }
    }

    private fun bandApproxMhz(band: String): Int? = when (band) {
        "31" -> 450
        "28" -> 700
        "5", "BC0" -> 850
        "8" -> 900
        "3" -> 1800
        "1", "BC1" -> 2100
        "40" -> 2300
        "7", "7P", "38" -> 2600
        "78" -> 3500
        "258" -> 26000
        else -> null
    }

    companion object {
        private const val EMPTY = """{"type":"FeatureCollection","features":[]}"""
        private const val METRES_PER_DEGREE = 111_195.0
        private const val CIRCLE_STEPS = 72
        private const val ANIM_DURATION_MS = 230f
        private const val MAX_ANIM_NODES = 450
        private const val ICON_MIN_RADIUS = 7.5f
        private const val PIN_BMP_PX = 96
        private const val MIN_SECTOR_DP = 38.0
        private const val MAX_SECTOR_DP = 95.0
        private const val MAX_SECTOR_METERS = 1_500.0

        private const val SRC_SITES = "anatel-sites"
        private const val SRC_SECTORS = "anatel-sectors"
        private const val SRC_TA_RING = "anatel-ta-ring"
        private const val SRC_EST_LINK = "anatel-est-link"
        private const val SRC_EST_SECTOR = "anatel-est-sector"
        private const val SRC_EST_UNKNOWN = "anatel-est-unknown"
        private const val SRC_SELECTED = "anatel-selected"

        private const val LYR_SECTORS_FILL = "anatel-sectors-fill"
        private const val LYR_SECTORS_LINE = "anatel-sectors-line"
        private const val LYR_TA_FILL = "anatel-ta-fill"
        private const val LYR_TA_LINE = "anatel-ta-line"
        private const val LYR_EST_SECTOR_FILL = "anatel-est-sector-fill"
        private const val LYR_EST_SECTOR_LINE = "anatel-est-sector-line"
        private const val LYR_EST_LINK_CASING = "anatel-est-link-casing"
        private const val LYR_EST_LINK = "anatel-est-link"
        private const val LYR_EST_UNKNOWN = "anatel-est-unknown"
        private const val IMG_UNKNOWN_TOWER = "anatel-unknown-pin"
        private const val SEI_ACCENT_HEX = "#F59E0B"
        private const val LYR_POINTS = "anatel-points"
        private const val LYR_POINT_PINS = "anatel-point-pins"
        private const val LYR_CLUSTERS = "anatel-clusters"
        private const val LYR_CLUSTER_COUNT = "anatel-cluster-count"
        private const val LYR_SELECTED = "anatel-selected-pin"

        private val ALL_PIN_COLORS = listOf(
            "#7B2CBF", "#E11D48", "#0066CC", "#16A34A", "#EA580C",
            "#0891B2", "#D97706", "#C026D3", "#4F46E5", "#CA8A04",
            "#0F766E", "#0D9488",
        )

        fun entityColorHex(entity: String): String = when (entity) {
            "Vivo" -> "#7B2CBF"
            "Claro" -> "#E11D48"
            "TIM" -> "#0066CC"
            "Algar" -> "#16A34A"
            "Brisanet" -> "#EA580C"
            "Unifique" -> "#0891B2"
            "Sercomtel" -> "#D97706"
            "Iez! Telecom" -> "#C026D3"
            "Ligga" -> "#4F46E5"
            "Oi" -> "#CA8A04"
            "Globo" -> "#0F766E"
            else -> "#0D9488"
        }
    }
}
