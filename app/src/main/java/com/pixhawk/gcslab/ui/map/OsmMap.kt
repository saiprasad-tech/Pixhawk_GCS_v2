package com.pixhawk.gcslab.ui.map

import android.content.Context
import android.graphics.Color
import android.graphics.DashPathEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pixhawk.gcslab.mission.MissionItem
import com.pixhawk.gcslab.vehicle.Cmd
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import androidx.compose.ui.draw.clipToBounds

data class VehicleMarkerState(val lat: Double, val lon: Double, val headingDeg: Float, val armed: Boolean)

/** Everything drawn on top of the base map. */
data class MapOverlays(
    val vehicle: VehicleMarkerState? = null,
    val home: Pair<Double, Double>? = null,
    val trail: List<Pair<Double, Double>> = emptyList(),
    val mission: List<MissionItem> = emptyList(),
    val currentMissionIndex: Int = -1,
    val selectedMissionIndex: Int = -1,
    val fence: List<MissionItem> = emptyList(),
    val rally: List<MissionItem> = emptyList(),
    val draftPolygon: List<Pair<Double, Double>> = emptyList(),
    val guidedTarget: Pair<Double, Double>? = null,
    val missionDraggable: Boolean = false,
)

/** Imperative holder for the osmdroid view and its overlays, so recompositions only diff. */
private class MapHolder(val map: MapView) {
    val trail = Polyline(map).apply { outlinePaint.color = Color.parseColor("#E879F9"); outlinePaint.strokeWidth = 5f }
    val missionLine = Polyline(map).apply { outlinePaint.color = Color.parseColor("#F59E0B"); outlinePaint.strokeWidth = 6f }
    val rtlLine = Polyline(map).apply {
        outlinePaint.color = Color.parseColor("#F59E0B"); outlinePaint.strokeWidth = 4f
        outlinePaint.pathEffect = DashPathEffect(floatArrayOf(20f, 14f), 0f)
    }
    val draft = Polygon(map).apply {
        fillPaint.color = Color.argb(50, 56, 189, 248); outlinePaint.color = Color.parseColor("#38BDF8"); outlinePaint.strokeWidth = 4f
    }
    val vehicle = Marker(map).apply { setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER); isFlat = true; setInfoWindow(null) }
    val home = Marker(map).apply { setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER); setInfoWindow(null) }
    val target = Marker(map).apply { setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER); setInfoWindow(null) }
    var missionMarkers: List<Marker> = emptyList()
    var fenceOverlays: List<Overlay> = emptyList()
    var rallyMarkers: List<Marker> = emptyList()
    var draftMarkers: List<Marker> = emptyList()
    var lastMission: List<MissionItem>? = null
    var lastSelected = -2
    var lastCurrent = -2
    var lastDraggable = false
    var lastFence: List<MissionItem>? = null
    var lastRally: List<MissionItem>? = null
    var lastDraft: List<Pair<Double, Double>>? = null
    var centeredOnce = false
    var lastSource = ""
    var lastCenterToken = -1
    var lastVehicle: VehicleMarkerState? = null
    var lastHome: Pair<Double, Double>? = null
    var lastTarget: Pair<Double, Double>? = null
    var lastTrailSize = -1
    var pilot: MyLocationNewOverlay? = null
}

@Composable
fun OsmMap(
    overlays: MapOverlays,
    modifier: Modifier = Modifier,
    mapSource: String = "OSM",
    followVehicle: Boolean = false,
    centerToken: Int = 0,
    centerOn: Pair<Double, Double>? = null,
    showPilot: Boolean = false,
    onTap: ((Double, Double) -> Unit)? = null,
    onLongPress: ((Double, Double) -> Unit)? = null,
    onMissionMarkerClick: ((Int) -> Unit)? = null,
    onMissionMarkerDrag: ((Int, Double, Double) -> Unit)? = null,
) {
    val context = LocalContext.current
    val tap = rememberUpdatedState(onTap)
    val longPress = rememberUpdatedState(onLongPress)
    val markerClick = rememberUpdatedState(onMissionMarkerClick)
    val markerDrag = rememberUpdatedState(onMissionMarkerDrag)

    val holder = remember {
        val mv = MapView(context).apply {
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            isTilesScaledToDpi = true
            controller.setZoom(3.0)
            minZoomLevel = 2.0
            maxZoomLevel = 21.0
        }
        MapHolder(mv).also { h ->
            mv.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
                override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                    tap.value?.invoke(p.latitude, p.longitude); return tap.value != null
                }
                override fun longPressHelper(p: GeoPoint): Boolean {
                    longPress.value?.invoke(p.latitude, p.longitude); return longPress.value != null
                }
            }))
            mv.overlays.add(h.trail)
            mv.overlays.add(h.rtlLine)
            mv.overlays.add(h.missionLine)
            mv.overlays.add(h.draft)
            mv.overlays.add(CopyrightOverlay(context).apply { setAlignRight(true); setTextColor(android.graphics.Color.argb(160, 255, 255, 255)) })
            // Start over the pilot's last known position instead of a world view.
            lastKnownLocation(context)?.let { (lat, lon) -> mv.controller.setZoom(16.0); mv.controller.setCenter(GeoPoint(lat, lon)) }
        }
    }

    DisposableEffect(showPilot) {
        if (showPilot && hasLocationPermission(context)) {
            val overlay = MyLocationNewOverlay(GpsMyLocationProvider(context), holder.map).apply {
                val icon = MapIcons.pilot(context)
                setPersonIcon(icon); setDirectionIcon(icon)
                setPersonAnchor(0.5f, 0.5f); setDirectionAnchor(0.5f, 0.5f)
                isDrawAccuracyEnabled = false
                enableMyLocation()
            }
            holder.map.overlays.add(overlay)
            holder.pilot = overlay
        }
        onDispose {
            holder.pilot?.let { it.disableMyLocation(); holder.map.overlays.remove(it) }
            holder.pilot = null
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> holder.map.onResume()
                Lifecycle.Event.ON_PAUSE -> holder.map.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        holder.map.onResume()
        onDispose { lifecycle.removeObserver(obs); holder.map.onPause() }
    }

    LaunchedEffect(centerToken) {
        if (centerToken != holder.lastCenterToken) {
            holder.lastCenterToken = centerToken
            val target = centerOn ?: overlays.vehicle?.let { it.lat to it.lon } ?: overlays.home
            target?.let {
                holder.map.controller.setZoom(maxOf(holder.map.zoomLevelDouble, 17.0))
                holder.map.controller.animateTo(GeoPoint(it.first, it.second))
            }
        }
    }

    AndroidView(
        factory = { holder.map },
        // osmdroid draws outside its bounds unless clipped, covering neighbouring UI.
        modifier = modifier.clipToBounds(),
        update = { mv -> applyOverlays(context, holder, mv, overlays, mapSource, followVehicle, markerClick.value, markerDrag.value) },
    )
}

private fun applyOverlays(
    ctx: Context, h: MapHolder, mv: MapView, o: MapOverlays, source: String, follow: Boolean,
    onMarkerClick: ((Int) -> Unit)?, onMarkerDrag: ((Int, Double, Double) -> Unit)?,
) {
    var changed = false
    if (source != h.lastSource) { h.lastSource = source; mv.setTileSource(MapSources.byName(source)); changed = true }

    // Vehicle — skip the redraw unless it moved/turned noticeably or its armed state changed.
    val v = o.vehicle
    val lv = h.lastVehicle
    if (v != null) {
        // ~0.3 m or 1.5° — below that a full-screen tile redraw is invisible but costs a frame.
        val moved = lv == null || lv.armed != v.armed || kotlin.math.abs(lv.headingDeg - v.headingDeg) > 1.5f ||
            kotlin.math.abs(lv.lat - v.lat) > 3e-6 || kotlin.math.abs(lv.lon - v.lon) > 3e-6
        if (moved) {
            h.lastVehicle = v
            h.vehicle.position = GeoPoint(v.lat, v.lon)
            h.vehicle.icon = MapIcons.vehicle(ctx, v.armed)
            h.vehicle.rotation = -v.headingDeg // osmdroid rotates counter-clockwise
            if (h.vehicle !in mv.overlays) mv.overlays.add(h.vehicle)
            if (!h.centeredOnce) {
                h.centeredOnce = true
                mv.controller.setZoom(17.0); mv.controller.setCenter(GeoPoint(v.lat, v.lon))
            } else if (follow) mv.controller.setCenter(GeoPoint(v.lat, v.lon))
            changed = true
        }
    } else if (lv != null) { h.lastVehicle = null; mv.overlays.remove(h.vehicle); changed = true }

    // Home
    val home = o.home
    if (home != h.lastHome) {
        h.lastHome = home
        if (home != null) {
            h.home.position = GeoPoint(home.first, home.second); h.home.icon = MapIcons.home(ctx)
            if (h.home !in mv.overlays) mv.overlays.add(h.home)
            if (!h.centeredOnce && v == null) { h.centeredOnce = true; mv.controller.setZoom(16.0); mv.controller.setCenter(GeoPoint(home.first, home.second)) }
        } else mv.overlays.remove(h.home)
        h.lastMission = null // mission line starts at home
        changed = true
    }

    // Guided target
    val t = o.guidedTarget
    if (t != h.lastTarget) {
        h.lastTarget = t
        if (t != null) {
            h.target.position = GeoPoint(t.first, t.second); h.target.icon = MapIcons.target(ctx)
            if (h.target !in mv.overlays) mv.overlays.add(h.target)
        } else mv.overlays.remove(h.target)
        changed = true
    }

    if (o.trail.size != h.lastTrailSize) {
        h.lastTrailSize = o.trail.size
        h.trail.setPoints(o.trail.map { GeoPoint(it.first, it.second) })
        changed = true
    }

    // Mission
    if (o.mission !== h.lastMission || o.selectedMissionIndex != h.lastSelected || o.currentMissionIndex != h.lastCurrent || o.missionDraggable != h.lastDraggable) {
        h.lastMission = o.mission; h.lastSelected = o.selectedMissionIndex; h.lastCurrent = o.currentMissionIndex; h.lastDraggable = o.missionDraggable
        mv.overlays.removeAll(h.missionMarkers.toSet())
        val markers = ArrayList<Marker>()
        val pts = ArrayList<GeoPoint>()
        home?.let { pts += GeoPoint(it.first, it.second) }
        var endsWithRtl = false
        o.mission.forEachIndexed { i, item ->
            if (item.command == Cmd.NAV_RETURN_TO_LAUNCH) endsWithRtl = true
            if (!item.hasPosition) return@forEachIndexed
            endsWithRtl = false
            val gp = GeoPoint(item.lat, item.lon)
            if (item.isNav) pts += gp
            val label = when (item.command) { Cmd.NAV_TAKEOFF, Cmd.NAV_VTOL_TAKEOFF -> "T"; Cmd.NAV_LAND, Cmd.NAV_VTOL_LAND -> "L"; Cmd.DO_SET_ROI_LOCATION -> "R"; else -> "${i + 1}" }
            val fill = when {
                i == o.currentMissionIndex -> Color.parseColor("#22C55E")
                item.isNav -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#A3A3A3")
            }
            markers += Marker(mv).apply {
                position = gp
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                icon = MapIcons.labeled(ctx, label, fill, i == o.selectedMissionIndex)
                setInfoWindow(null)
                isDraggable = o.missionDraggable
                setOnMarkerClickListener { _, _ -> onMarkerClick?.invoke(i); true }
                setOnMarkerDragListener(object : Marker.OnMarkerDragListener {
                    override fun onMarkerDrag(marker: Marker) = Unit
                    override fun onMarkerDragStart(marker: Marker) = Unit
                    override fun onMarkerDragEnd(marker: Marker) { onMarkerDrag?.invoke(i, marker.position.latitude, marker.position.longitude) }
                })
            }
        }
        h.missionLine.setPoints(pts)
        h.rtlLine.setPoints(if (endsWithRtl && home != null && pts.size > 1) listOf(pts.last(), GeoPoint(home.first, home.second)) else emptyList())
        mv.overlays.addAll(markers)
        h.missionMarkers = markers
        changed = true
    }

    // Fence
    if (o.fence !== h.lastFence) {
        h.lastFence = o.fence
        mv.overlays.removeAll(h.fenceOverlays.toSet())
        val list = ArrayList<Overlay>()
        var i = 0
        while (i < o.fence.size) {
            val f = o.fence[i]
            val inclusion = f.command == Cmd.NAV_FENCE_POLYGON_VERTEX_INCLUSION || f.command == Cmd.NAV_FENCE_CIRCLE_INCLUSION
            val poly = Polygon(mv).apply {
                outlinePaint.color = if (inclusion) Color.parseColor("#22C55E") else Color.parseColor("#EF4444")
                outlinePaint.strokeWidth = 4f
                fillPaint.color = if (inclusion) Color.argb(25, 34, 197, 94) else Color.argb(60, 239, 68, 68)
                setOnClickListener { _, _, _ -> false }
            }
            when (f.command) {
                Cmd.NAV_FENCE_CIRCLE_INCLUSION, Cmd.NAV_FENCE_CIRCLE_EXCLUSION -> {
                    poly.points = Polygon.pointsAsCircle(GeoPoint(f.lat, f.lon), f.param1.toDouble()); i++
                }
                else -> {
                    val n = f.param1.toInt().coerceAtLeast(1)
                    poly.points = o.fence.subList(i, minOf(i + n, o.fence.size)).map { GeoPoint(it.lat, it.lon) }; i += n
                }
            }
            list += poly
        }
        mv.overlays.addAll(1, list)
        h.fenceOverlays = list
        changed = true
    }

    // Rally
    if (o.rally !== h.lastRally) {
        h.lastRally = o.rally
        mv.overlays.removeAll(h.rallyMarkers.toSet())
        h.rallyMarkers = o.rally.mapIndexed { i, r ->
            Marker(mv).apply {
                position = GeoPoint(r.lat, r.lon); setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER); setInfoWindow(null)
                icon = MapIcons.labeled(ctx, "R${i + 1}", Color.parseColor("#A855F7"))
            }
        }
        mv.overlays.addAll(h.rallyMarkers)
        changed = true
    }

    // Draft polygon (survey / fence drawing)
    if (o.draftPolygon !== h.lastDraft) {
        h.lastDraft = o.draftPolygon
        h.draft.points = o.draftPolygon.map { GeoPoint(it.first, it.second) }
        mv.overlays.removeAll(h.draftMarkers.toSet())
        h.draftMarkers = o.draftPolygon.map { p ->
            Marker(mv).apply {
                position = GeoPoint(p.first, p.second); setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER); setInfoWindow(null)
                icon = MapIcons.vertex(ctx, Color.parseColor("#38BDF8"))
            }
        }
        mv.overlays.addAll(h.draftMarkers)
        changed = true
    }

    if (!changed) return
    // Keep the vehicle drawn on top.
    if (v != null && mv.overlays.lastOrNull() !== h.vehicle) { mv.overlays.remove(h.vehicle); mv.overlays.add(h.vehicle) }
    mv.invalidate()
}

private fun hasLocationPermission(ctx: Context) =
    androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
        androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

@android.annotation.SuppressLint("MissingPermission")
private fun lastKnownLocation(ctx: Context): Pair<Double, Double>? {
    if (!hasLocationPermission(ctx)) return null
    val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager ?: return null
    return runCatching {
        lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }?.let { it.latitude to it.longitude }
    }.getOrNull()
}
