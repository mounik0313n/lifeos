package com.vaultflow.shared.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Small line-icon set drawn in code (24-unit grid, 1.7 stroke). No icon fonts, no downloaded assets.
 * Tint is applied by `Icon(..., tint = ...)`.
 */
object VfIcons {
    private fun icon(name: String, stroke: Float = 1.7f, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .apply {
                path(
                    fill = null,
                    stroke = SolidColor(Color.Black),
                    strokeLineWidth = stroke,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                    pathBuilder = block,
                )
            }.build()

    private fun filled(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .apply { path(fill = SolidColor(Color.Black), pathBuilder = block) }.build()

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcToRelative(r, r, 0f, true, true, 2 * r, 0f)
        arcToRelative(r, r, 0f, true, true, -2 * r, 0f)
        close()
    }

    private fun PathBuilder.roundRect(l: Float, t: Float, r: Float, b: Float, rad: Float) {
        moveTo(l + rad, t)
        lineTo(r - rad, t)
        arcTo(rad, rad, 0f, false, true, r, t + rad)
        lineTo(r, b - rad)
        arcTo(rad, rad, 0f, false, true, r - rad, b)
        lineTo(l + rad, b)
        arcTo(rad, rad, 0f, false, true, l, b - rad)
        lineTo(l, t + rad)
        arcTo(rad, rad, 0f, false, true, l + rad, t)
        close()
    }

    val Now: ImageVector = icon("now") {
        moveTo(13f, 3f); lineTo(5f, 13.5f); lineTo(11f, 13.5f); lineTo(10f, 21f); lineTo(18f, 10.5f); lineTo(12f, 10.5f); close()
    }
    val Plan: ImageVector = icon("plan") {
        roundRect(4f, 5f, 20f, 20f, 2.5f)
        moveTo(4f, 10f); lineTo(20f, 10f)
        moveTo(8.5f, 3f); lineTo(8.5f, 6.5f)
        moveTo(15.5f, 3f); lineTo(15.5f, 6.5f)
    }
    val Inbox: ImageVector = icon("inbox") {
        moveTo(4f, 13f); lineTo(6.5f, 5f); lineTo(17.5f, 5f); lineTo(20f, 13f); lineTo(20f, 19f); lineTo(4f, 19f); close()
        moveTo(4f, 13f); lineTo(8.5f, 13f); lineTo(9.5f, 15.5f); lineTo(14.5f, 15.5f); lineTo(15.5f, 13f); lineTo(20f, 13f)
    }
    val Sparkle: ImageVector = icon("sparkle") {
        moveTo(11f, 3f); lineTo(12.8f, 8.2f); lineTo(18f, 10f); lineTo(12.8f, 11.8f); lineTo(11f, 17f)
        lineTo(9.2f, 11.8f); lineTo(4f, 10f); lineTo(9.2f, 8.2f); close()
        moveTo(18f, 15f); lineTo(18.8f, 17.2f); lineTo(21f, 18f); lineTo(18.8f, 18.8f); lineTo(18f, 21f)
        lineTo(17.2f, 18.8f); lineTo(15f, 18f); lineTo(17.2f, 17.2f); close()
    }
    val Target: ImageVector = icon("target") {
        circle(12f, 12f, 8.5f)
        circle(12f, 12f, 4.5f)
        circle(12f, 12f, 0.8f)
    }
    val Vault: ImageVector = icon("vault") {
        roundRect(3.5f, 4f, 20.5f, 8.5f, 1.5f)
        moveTo(5f, 8.5f); lineTo(5f, 18.5f); arcTo(1.5f, 1.5f, 0f, false, false, 6.5f, 20f)
        lineTo(17.5f, 20f); arcTo(1.5f, 1.5f, 0f, false, false, 19f, 18.5f); lineTo(19f, 8.5f)
        moveTo(10f, 12.5f); lineTo(14f, 12.5f)
    }
    val Moon: ImageVector = icon("moon") {
        moveTo(19.5f, 14.5f)
        arcTo(8f, 8f, 0f, true, true, 9.5f, 4.5f)
        arcTo(6.5f, 6.5f, 0f, false, false, 19.5f, 14.5f)
        close()
    }
    val Sun: ImageVector = icon("sun") {
        circle(12f, 12f, 4f)
        moveTo(12f, 2.5f); lineTo(12f, 4.5f); moveTo(12f, 19.5f); lineTo(12f, 21.5f)
        moveTo(2.5f, 12f); lineTo(4.5f, 12f); moveTo(19.5f, 12f); lineTo(21.5f, 12f)
        moveTo(5.3f, 5.3f); lineTo(6.7f, 6.7f); moveTo(17.3f, 17.3f); lineTo(18.7f, 18.7f)
        moveTo(5.3f, 18.7f); lineTo(6.7f, 17.3f); moveTo(17.3f, 6.7f); lineTo(18.7f, 5.3f)
    }
    val Settings: ImageVector = icon("settings") {
        moveTo(4f, 7f); lineTo(20f, 7f); moveTo(4f, 17f); lineTo(20f, 17f)
        circle(9f, 7f, 2.2f)
        circle(15f, 17f, 2.2f)
    }
    /** System / Guardian screen: a monitor with a pulse line (first-week fix: "Health" is the user's body). */
    val System: ImageVector = icon("system") {
        roundRect(3f, 4f, 21f, 16f, 2f)
        moveTo(9f, 20f); lineTo(15f, 20f); moveTo(12f, 16f); lineTo(12f, 20f)
        moveTo(6f, 10f); lineTo(9f, 10f); lineTo(11f, 7f); lineTo(13f, 13f); lineTo(15f, 10f); lineTo(18f, 10f)
    }
    val Activity: ImageVector = icon("activity") {
        moveTo(3f, 12f); lineTo(7f, 12f); lineTo(10f, 5f); lineTo(14f, 19f); lineTo(17f, 12f); lineTo(21f, 12f)
    }
    val Mic: ImageVector = icon("mic") {
        roundRect(9f, 3f, 15f, 14f, 3f)
        moveTo(5.5f, 11f); arcTo(6.5f, 6.5f, 0f, false, false, 18.5f, 11f)
        moveTo(12f, 17.5f); lineTo(12f, 21f)
    }
    val Search: ImageVector = icon("search") {
        circle(11f, 11f, 6.5f)
        moveTo(16f, 16f); lineTo(20f, 20f)
    }
    val Plus: ImageVector = icon("plus", 1.9f) {
        moveTo(12f, 5f); lineTo(12f, 19f); moveTo(5f, 12f); lineTo(19f, 12f)
    }
    val Check: ImageVector = icon("check", 2.1f) {
        moveTo(5f, 12.5f); lineTo(9.5f, 17f); lineTo(19f, 7.5f)
    }
    val Lock: ImageVector = icon("lock") {
        roundRect(5f, 10.5f, 19f, 20f, 2f)
        moveTo(8f, 10.5f); lineTo(8f, 7.5f); arcTo(4f, 4f, 0f, false, true, 16f, 7.5f); lineTo(16f, 10.5f)
    }
    val Unlock: ImageVector = icon("unlock") {
        roundRect(5f, 10.5f, 19f, 20f, 2f)
        moveTo(8f, 10.5f); lineTo(8f, 7.5f); arcTo(4f, 4f, 0f, false, true, 15.6f, 6f)
    }
    val Clock: ImageVector = icon("clock") {
        circle(12f, 12f, 8.5f)
        moveTo(12f, 7.5f); lineTo(12f, 12f); lineTo(15f, 14f)
    }
    val ChevronRight: ImageVector = icon("chevron-right") { moveTo(9.5f, 6f); lineTo(15.5f, 12f); lineTo(9.5f, 18f) }
    val ChevronDown: ImageVector = icon("chevron-down") { moveTo(6f, 9.5f); lineTo(12f, 15.5f); lineTo(18f, 9.5f) }
    val Close: ImageVector = icon("close") { moveTo(6f, 6f); lineTo(18f, 18f); moveTo(18f, 6f); lineTo(6f, 18f) }
    val Undo: ImageVector = icon("undo") {
        moveTo(9f, 14f); lineTo(4f, 9f); lineTo(9f, 4f)
        moveTo(4f, 9f); lineTo(14.5f, 9f); arcTo(5.5f, 5.5f, 0f, false, true, 14.5f, 20f); lineTo(11f, 20f)
    }
    val Bell: ImageVector = icon("bell") {
        moveTo(6f, 16f); lineTo(6f, 11f); arcTo(6f, 6f, 0f, false, true, 18f, 11f); lineTo(18f, 16f); lineTo(19.5f, 18f); lineTo(4.5f, 18f); close()
        moveTo(10f, 21f); lineTo(14f, 21f)
    }
    val Flag: ImageVector = icon("flag") {
        moveTo(6f, 21f); lineTo(6f, 4f); lineTo(17f, 4f); lineTo(15f, 8f); lineTo(17f, 12f); lineTo(6f, 12f)
    }
    val Shield: ImageVector = icon("shield") {
        moveTo(12f, 3f); lineTo(19f, 6f); lineTo(19f, 11f)
        curveTo(19f, 15.5f, 16f, 19f, 12f, 21f)
        curveTo(8f, 19f, 5f, 15.5f, 5f, 11f)
        lineTo(5f, 6f); close()
    }
    val Play: ImageVector = icon("play") { moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close() }
    val Skip: ImageVector = icon("skip") { moveTo(6f, 6f); lineTo(14f, 12f); lineTo(6f, 18f); close(); moveTo(17.5f, 6f); lineTo(17.5f, 18f) }
    val Refresh: ImageVector = icon("refresh") {
        moveTo(19.5f, 12f); arcTo(7.5f, 7.5f, 0f, true, true, 17.3f, 6.7f)
        moveTo(19.5f, 3.5f); lineTo(19.5f, 8f); lineTo(15f, 8f)
    }
    val Command: ImageVector = icon("command") {
        roundRect(3.5f, 5f, 20.5f, 19f, 3f)
        moveTo(7.5f, 10f); lineTo(10f, 12f); lineTo(7.5f, 14f)
        moveTo(12f, 14.5f); lineTo(16f, 14.5f)
    }
    val Link: ImageVector = icon("link") {
        moveTo(10f, 14f); lineTo(14f, 10f)
        moveTo(8.5f, 11.5f); lineTo(6.5f, 13.5f); arcTo(3.2f, 3.2f, 0f, false, false, 10.5f, 17.5f); lineTo(12.5f, 15.5f)
        moveTo(11.5f, 8.5f); lineTo(13.5f, 6.5f); arcTo(3.2f, 3.2f, 0f, false, true, 17.5f, 10.5f); lineTo(15.5f, 12.5f)
    }
    val Edit: ImageVector = icon("edit") {
        moveTo(4f, 20f); lineTo(8f, 19f); lineTo(19f, 8f); lineTo(16f, 5f); lineTo(5f, 16f); close()
        moveTo(14f, 7f); lineTo(17f, 10f)
    }
    val Archive: ImageVector = icon("archive") {
        roundRect(4f, 4.5f, 20f, 8.5f, 1.2f)
        moveTo(5.5f, 8.5f); lineTo(5.5f, 19.5f); lineTo(18.5f, 19.5f); lineTo(18.5f, 8.5f)
        moveTo(10f, 12.5f); lineTo(14f, 12.5f)
    }
    val Database: ImageVector = icon("database") {
        moveTo(5f, 6.5f); arcTo(7f, 2.5f, 0f, true, true, 19f, 6.5f); arcTo(7f, 2.5f, 0f, true, true, 5f, 6.5f)
        moveTo(5f, 6.5f); lineTo(5f, 17.5f); arcTo(7f, 2.5f, 0f, false, false, 19f, 17.5f); lineTo(19f, 6.5f)
        moveTo(5f, 12f); arcTo(7f, 2.5f, 0f, false, false, 19f, 12f)
    }
    val Warning: ImageVector = icon("warning") {
        moveTo(12f, 4f); lineTo(21f, 19.5f); lineTo(3f, 19.5f); close()
        moveTo(12f, 10f); lineTo(12f, 14f); moveTo(12f, 17f); lineTo(12f, 17.1f)
    }
    val Dot: ImageVector = filled("dot") { moveTo(8f, 12f); arcToRelative(4f, 4f, 0f, true, true, 8f, 0f); arcToRelative(4f, 4f, 0f, true, true, -8f, 0f); close() }

    // Visual revamp (2026-12-26): bento + vault type icons.
    val Heart: ImageVector = icon("heart") {
        moveTo(12f, 19.5f); lineTo(5f, 12.5f); arcTo(4f, 4f, 0f, false, true, 12f, 7f); arcTo(4f, 4f, 0f, false, true, 19f, 12.5f); close()
    }
    val Drop: ImageVector = icon("drop") {
        moveTo(12f, 3.5f); lineTo(17.2f, 11.5f); arcTo(6f, 6f, 0f, true, true, 6.8f, 11.5f); close()
    }
    val Book: ImageVector = icon("book") {
        moveTo(12f, 6.5f); arcTo(8f, 3f, 0f, false, false, 4f, 5.5f); lineTo(4f, 18.5f); arcTo(8f, 3f, 0f, false, true, 12f, 19.5f)
        arcTo(8f, 3f, 0f, false, true, 20f, 18.5f); lineTo(20f, 5.5f); arcTo(8f, 3f, 0f, false, false, 12f, 6.5f); lineTo(12f, 19.5f)
    }
    val Note: ImageVector = icon("note") {
        roundRect(5f, 3.5f, 19f, 20.5f, 2.5f)
        moveTo(8.5f, 9f); lineTo(15.5f, 9f); moveTo(8.5f, 12.5f); lineTo(15.5f, 12.5f); moveTo(8.5f, 16f); lineTo(12.5f, 16f)
    }
    val User: ImageVector = icon("user") {
        circle(12f, 8.5f, 3.5f)
        moveTo(5f, 20f); arcTo(7f, 6f, 0f, false, true, 19f, 20f)
    }
    val Folder: ImageVector = icon("folder") {
        moveTo(3.5f, 7f); lineTo(3.5f, 18.5f); lineTo(20.5f, 18.5f); lineTo(20.5f, 8.5f); lineTo(12f, 8.5f); lineTo(10f, 5.5f); lineTo(3.5f, 5.5f); close()
    }
    val Flame: ImageVector = icon("flame") {
        moveTo(12f, 21f); arcTo(6f, 6f, 0f, false, true, 6f, 15f); curveTo(6f, 11f, 10f, 9f, 10f, 4f); curveTo(13f, 6f, 15f, 8.5f, 15f, 11f)
        curveTo(16f, 10.5f, 16.5f, 9.5f, 16.5f, 8.5f); curveTo(17.5f, 10f, 18f, 12.5f, 18f, 15f); arcTo(6f, 6f, 0f, false, true, 12f, 21f)
    }
    val Briefcase: ImageVector = icon("briefcase") {
        roundRect(3.5f, 7.5f, 20.5f, 19.5f, 2.5f)
        moveTo(9f, 7.5f); lineTo(9f, 5f); lineTo(15f, 5f); lineTo(15f, 7.5f); moveTo(3.5f, 12.5f); lineTo(20.5f, 12.5f)
    }
    val More: ImageVector = filled("more") {
        circle(6f, 12f, 1.6f); circle(12f, 12f, 1.6f); circle(18f, 12f, 1.6f)
    }
    val Grid: ImageVector = icon("grid") {
        roundRect(4f, 4f, 10.5f, 10.5f, 2f); roundRect(13.5f, 4f, 20f, 10.5f, 2f); roundRect(4f, 13.5f, 10.5f, 20f, 2f); roundRect(13.5f, 13.5f, 20f, 20f, 2f)
    }
}
