package app.xvault

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val LikeRed = Color(0xFFFF4D6D)

/** A full, rounded heart drawn as a path (two lobes meeting in a soft point), filled when liked, outlined when not. */
@Composable
fun Heart(filled: Boolean, size: Dp, modifier: Modifier = Modifier, color: Color = if (filled) LikeRed else Color.White) {
    Canvas(modifier.size(size)) { drawHeart(this.size, filled, color) }
}

private fun heartPath(s: Size, inset: Float): Path {
    val w = s.width - 2 * inset
    val h = s.height - 2 * inset
    fun x(f: Float) = inset + f * w
    fun y(f: Float) = inset + f * h
    return Path().apply {
        moveTo(x(0.5f), y(0.30f))
        // left lobe
        cubicTo(x(0.38f), y(0.04f), x(0.00f), y(0.06f), x(0.02f), y(0.38f))
        cubicTo(x(0.04f), y(0.62f), x(0.30f), y(0.78f), x(0.5f), y(0.96f))
        // right lobe, mirrored
        cubicTo(x(0.70f), y(0.78f), x(0.96f), y(0.62f), x(0.98f), y(0.38f))
        cubicTo(x(1.00f), y(0.06f), x(0.62f), y(0.04f), x(0.5f), y(0.30f))
        close()
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHeart(s: Size, filled: Boolean, color: Color) {
    val stroke = s.minDimension * 0.09f
    if (filled) drawPath(heartPath(s, 0f), color, style = Fill)
    else drawPath(heartPath(s, stroke / 2), color, style = Stroke(width = stroke, join = StrokeJoin.Round))
}

