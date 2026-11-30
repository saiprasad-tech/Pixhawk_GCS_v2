package com.pixhawk.gcslab.ui.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.MapTileIndex

/** Programmatically drawn map markers (no image assets needed). */
object MapIcons {
    private val cache = HashMap<String, BitmapDrawable>()

    private fun dp(ctx: Context, v: Float) = v * ctx.resources.displayMetrics.density

    fun vehicle(ctx: Context, armed: Boolean): BitmapDrawable = cache.getOrPut("veh$armed") {
        val s = dp(ctx, 44f).toInt()
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val path = Path().apply {
            moveTo(s / 2f, s * 0.08f)
            lineTo(s * 0.82f, s * 0.88f)
            lineTo(s / 2f, s * 0.70f)
            lineTo(s * 0.18f, s * 0.88f)
            close()
        }
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (armed) Color.parseColor("#EF4444") else Color.parseColor("#F59E0B") })
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(ctx, 2f); color = Color.WHITE })
        BitmapDrawable(ctx.resources, bmp)
    }

    fun labeled(ctx: Context, text: String, fill: Int, selected: Boolean = false): BitmapDrawable =
        cache.getOrPut("lbl$text$fill$selected") {
            val s = dp(ctx, if (selected) 34f else 28f).toInt()
            val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val r = s / 2f
            c.drawCircle(r, r, r - dp(ctx, 1.5f), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill })
            c.drawCircle(r, r, r - dp(ctx, 1.5f), Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = dp(ctx, if (selected) 3f else 2f); color = Color.WHITE
            })
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; textSize = dp(ctx, if (text.length > 2) 10f else 13f)
                typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
            }
            c.drawText(text, r, r - (tp.descent() + tp.ascent()) / 2, tp)
            BitmapDrawable(ctx.resources, bmp)
        }

    /** The pilot (phone) position: blue dot with a white ring and a soft halo. */
    fun pilot(ctx: Context): Bitmap = cache.getOrPut("pilot") {
        val s = dp(ctx, 26f).toInt()
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val r = s / 2f
        c.drawCircle(r, r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 61, 139, 255) })
        c.drawCircle(r, r, r * 0.52f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        c.drawCircle(r, r, r * 0.38f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3D8BFF") })
        BitmapDrawable(ctx.resources, bmp)
    }.bitmap

    fun home(ctx: Context) = labeled(ctx, "H", Color.parseColor("#22C55E"))
    fun target(ctx: Context) = labeled(ctx, "G", Color.parseColor("#38BDF8"))
    fun vertex(ctx: Context, fill: Int) = cache.getOrPut("vtx$fill") {
        val s = dp(ctx, 18f).toInt()
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawCircle(s / 2f, s / 2f, s / 2f - 2, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill })
        c.drawCircle(s / 2f, s / 2f, s / 2f - 2, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.WHITE })
        BitmapDrawable(ctx.resources, bmp)
    }
}

object MapSources {
    /** Esri World Imagery (satellite). Attribution is shown by the copyright overlay. */
    private val esri = object : OnlineTileSourceBase(
        "EsriWorldImagery", 0, 19, 256, "",
        arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/"),
        "Imagery © Esri, Maxar, Earthstar Geographics",
    ) {
        override fun getTileURLString(index: Long): String =
            baseUrl + MapTileIndex.getZoom(index) + "/" + MapTileIndex.getY(index) + "/" + MapTileIndex.getX(index)
    }

    val all: List<Pair<String, ITileSource>> = listOf(
        "OSM" to TileSourceFactory.MAPNIK,
        "Satellite" to esri,
        "Topo" to TileSourceFactory.OpenTopo,
    )

    fun byName(name: String): ITileSource = all.firstOrNull { it.first == name }?.second ?: TileSourceFactory.MAPNIK
}
