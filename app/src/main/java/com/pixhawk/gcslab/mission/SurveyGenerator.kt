package com.pixhawk.gcslab.mission

import com.pixhawk.gcslab.util.Geo
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class SurveySettings(
    val altitude: Float = 40f,
    /** Distance between flight lines in metres (derive from camera footprint × (1 − sidelap)). */
    val lineSpacing: Float = 20f,
    /** Grid angle in degrees from north. */
    val angleDeg: Float = 0f,
    /** Camera trigger distance in metres; 0 disables camera triggering. */
    val triggerDistance: Float = 0f,
    /** Extra distance flown past each edge so the camera is level when it crosses the boundary. */
    val turnaround: Float = 5f,
    val speed: Float = 0f,
)

/**
 * Lawn-mower survey over a polygon (like QGC's Survey / Mission Planner's Survey Grid).
 * Works in a local flat projection, which is accurate for areas up to a few kilometres.
 */
object SurveyGenerator {

    fun generate(polygon: List<Pair<Double, Double>>, s: SurveySettings): List<MissionItem> {
        if (polygon.size < 3 || s.lineSpacing <= 0.5f) return emptyList()
        val origin = polygon.first()
        val pts = polygon.map { Geo.toLocal(origin.first, origin.second, it.first, it.second) }
        // Rotate so flight lines run along the local x axis.
        val a = Math.toRadians(s.angleDeg.toDouble() - 90.0)
        fun rot(p: Pair<Double, Double>, ang: Double) =
            Pair(p.first * cos(ang) - p.second * sin(ang), p.first * sin(ang) + p.second * cos(ang))
        val r = pts.map { rot(it, -a) }
        val minY = r.minOf { it.second }
        val maxY = r.maxOf { it.second }

        val lines = ArrayList<Pair<Pair<Double, Double>, Pair<Double, Double>>>()
        var y = minY + s.lineSpacing / 2.0
        var flip = false
        while (y < maxY) {
            val xs = intersections(r, y)
            if (xs.size >= 2) {
                val x0 = xs.first() - s.turnaround
                val x1 = xs.last() + s.turnaround
                val seg = if (flip) Pair(Pair(x1, y), Pair(x0, y)) else Pair(Pair(x0, y), Pair(x1, y))
                lines += seg
                flip = !flip
            }
            y += s.lineSpacing
        }

        val items = ArrayList<MissionItem>()
        if (s.speed > 0) items += MissionItem.changeSpeed(s.speed)
        for ((start, end) in lines) {
            val g0 = rot(start, a).let { Geo.fromLocal(origin.first, origin.second, it.first, it.second) }
            val g1 = rot(end, a).let { Geo.fromLocal(origin.first, origin.second, it.first, it.second) }
            items += MissionItem.waypoint(g0.first, g0.second, s.altitude)
            if (s.triggerDistance > 0) items += MissionItem.camTriggerDistance(s.triggerDistance)
            items += MissionItem.waypoint(g1.first, g1.second, s.altitude)
            if (s.triggerDistance > 0) items += MissionItem.camTriggerDistance(0f)
        }
        return items
    }

    /** Sorted x coordinates where the horizontal line y crosses the polygon edges. */
    private fun intersections(poly: List<Pair<Double, Double>>, y: Double): List<Double> {
        val xs = ArrayList<Double>()
        for (i in poly.indices) {
            val p = poly[i]
            val q = poly[(i + 1) % poly.size]
            if ((y >= min(p.second, q.second)) && (y < max(p.second, q.second))) {
                val t = (y - p.second) / (q.second - p.second)
                xs += p.first + t * (q.first - p.first)
            }
        }
        return xs.sorted()
    }

    /** Line spacing from camera geometry: footprint width × (1 − sidelap). */
    fun lineSpacingFor(altitude: Float, sensorWidthMm: Float, focalMm: Float, sidelapPct: Float): Float {
        val footprint = altitude * sensorWidthMm / focalMm
        return footprint * (1f - sidelapPct / 100f)
    }

    fun polygonAreaM2(polygon: List<Pair<Double, Double>>): Double {
        if (polygon.size < 3) return 0.0
        val o = polygon.first()
        val p = polygon.map { Geo.toLocal(o.first, o.second, it.first, it.second) }
        var sum = 0.0
        for (i in p.indices) {
            val a = p[i]; val b = p[(i + 1) % p.size]
            sum += a.first * b.second - b.first * a.second
        }
        return kotlin.math.abs(sum) / 2.0
    }
}
