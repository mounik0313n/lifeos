package com.vaultflow.shared.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.vaultflow.shared.AppBrand

/**
 * The Saathi mark (owner 2026-12-26): two overlapping rings, "together", one solid colour, no text, no gradient.
 * The same geometry is used by the Android adaptive icons (res/drawable/ic_launcher_foreground.xml) and the Desk
 * PNG / ICO set (desk/icons), so every surface shows the same shape.
 */
object SaathiLogo {
    /** Ring centres (fraction of the mark width), radius and stroke, for the mark drawn without a tile. */
    const val LEFT_X = 0.36f
    const val RIGHT_X = 0.64f
    const val RADIUS = 0.24f
    const val STROKE = 0.10f

    /** Draws the two rings in [ring] inside a square of side [side] at [origin]. */
    fun DrawScope.drawRings(ring: Color, side: Float, origin: Offset = Offset.Zero) {
        val stroke = Stroke(width = side * STROKE)
        val cy = origin.y + side / 2
        drawCircle(ring, radius = side * RADIUS, center = Offset(origin.x + side * LEFT_X, cy), style = stroke)
        drawCircle(ring, radius = side * RADIUS, center = Offset(origin.x + side * RIGHT_X, cy), style = stroke)
    }

    /** App-icon style painter: near-black rounded tile + lime rings (Desk window and tray icon). */
    class TilePainter(private val tile: Color = VfPalette.Dark.bg, private val ring: Color = VfPalette.Dark.accent) : Painter() {
        override val intrinsicSize: Size = Size(256f, 256f)
        override fun DrawScope.onDraw() {
            val side = size.minDimension
            drawRoundRect(tile, size = Size(side, side), cornerRadius = CornerRadius(side * 0.24f))
            val inset = side * 0.14f
            drawRings(ring, side - 2 * inset, Offset(inset, inset))
        }
    }
}

/** In-app mark (sidebar header, phone top bar): the rings in the theme accent, no tile. */
@Composable
fun SaathiMark(side: Dp, modifier: Modifier = Modifier, color: Color = Vf.colors.accent) {
    Canvas(modifier.size(side).semantics { contentDescription = AppBrand.NAME }) {
        val d: DrawScope = this
        with(SaathiLogo) { d.drawRings(color, d.size.minDimension) }
    }
}
