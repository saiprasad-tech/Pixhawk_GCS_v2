package com.pixhawk.gcslab.util

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    const val EARTH_RADIUS = 6_371_008.8

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = Math.toRadians(lat2 - lat1)
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * EARTH_RADIUS * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Initial bearing in degrees 0..360 from point 1 to point 2. */
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Point at [distance] metres along [bearingDeg] from the origin (flat-earth, fine below a few km). */
    fun offset(lat: Double, lon: Double, northM: Double, eastM: Double): Pair<Double, Double> {
        val dLat = northM / EARTH_RADIUS
        val dLon = eastM / (EARTH_RADIUS * cos(Math.toRadians(lat)))
        return Pair(lat + Math.toDegrees(dLat), lon + Math.toDegrees(dLon))
    }

    /** Local east/north metres of a point relative to an origin (equirectangular projection). */
    fun toLocal(originLat: Double, originLon: Double, lat: Double, lon: Double): Pair<Double, Double> {
        val east = Math.toRadians(lon - originLon) * EARTH_RADIUS * cos(Math.toRadians(originLat))
        val north = Math.toRadians(lat - originLat) * EARTH_RADIUS
        return Pair(east, north)
    }

    fun fromLocal(originLat: Double, originLon: Double, east: Double, north: Double): Pair<Double, Double> =
        offset(originLat, originLon, north, east)

    fun formatDistance(m: Double): String = when {
        m.isNaN() -> "—"
        m < 1000 -> "%.0f m".format(m)
        else -> "%.2f km".format(m / 1000)
    }
}
