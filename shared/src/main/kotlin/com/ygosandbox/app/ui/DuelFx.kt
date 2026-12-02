package com.ygosandbox.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.ygosandbox.app.AppViewModel
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** The board's animation speed (DuelSetup.animSpeed): every duration is multiplied by it. */
internal object DuelAnim {
    @Volatile var scale = 1f

    /** Fast: the slower effects (the big card of an activation) are left out. */
    val fast: Boolean get() = scale < 0.75f
}

// ---------------- A card landing on the field ----------------

/** How a card arrived in a Monster Zone: Summoned from the hand, Special Summoned, or Set. */
internal enum class LandKind { SUMMON, SPECIAL, SET }

internal class LandFx(val id: Long, val spot: Rect, val kind: LandKind, val color: Color, val delayMs: Long)

internal val LAND_MS: Int get() = (700 * DuelAnim.scale).toInt()

/**
 * A Summon: a ring of light spreading from the zone. A Special Summon adds a column of light and a
 * second ring; a Set only a short dark pulse (it is face-down, nothing to show).
 */
@Composable
internal fun LandEffect(fx: LandFx, origin: Offset, onDone: () -> Unit) {
    val t = remember { Animatable(0f) }
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(fx.id) {
        delay(fx.delayMs)
        started = true
        t.animateTo(1f, tween(LAND_MS, easing = LinearEasing))
        onDone()
    }
    if (!started) return
    val p = t.value
    Canvas(Modifier.fillMaxSize()) {
        val c = fx.spot.center - origin
        val base = maxOf(fx.spot.width, fx.spot.height) / 2f
        when (fx.kind) {
            LandKind.SET -> drawCircle(
                Color(0xFF263238).copy(alpha = (1f - p) * 0.7f), radius = base * (0.8f + 0.4f * p), center = c,
                style = Stroke(4.dp.toPx()),
            )
            else -> {
                val light = if (fx.kind == LandKind.SPECIAL) fx.color else Color(0xFFFFE082)
                // the column of light of a Special Summon, fading from the top
                if (fx.kind == LandKind.SPECIAL) {
                    val h = base * 6f * (1f - (p - 0.5f).coerceAtLeast(0f) * 2f)
                    drawRect(
                        Brush.verticalGradient(listOf(Color.Transparent, light.copy(alpha = 0.55f * (1f - p)), Color.White.copy(alpha = 0.6f * (1f - p))),
                            startY = c.y - h, endY = c.y),
                        topLeft = Offset(c.x - base * 0.6f, c.y - h), size = Size(base * 1.2f, h),
                    )
                }
                drawCircle(light.copy(alpha = (1f - p) * 0.9f), radius = base * (0.6f + 1.4f * p), center = c, style = Stroke((6f * (1f - p) + 1f).dp.toPx()))
                if (fx.kind == LandKind.SPECIAL) {
                    val q = ((p - 0.2f) / 0.8f).coerceIn(0f, 1f)
                    drawCircle(Color.White.copy(alpha = (1f - q) * 0.8f), radius = base * (0.4f + 1.8f * q), center = c, style = Stroke(3.dp.toPx()))
                }
                // a soft flash on the card at the start
                drawCircle(Color.White.copy(alpha = (0.5f - p).coerceAtLeast(0f)), radius = base * 0.9f, center = c)
            }
        }
    }
}

// ---------------- A card destroyed or sent away from the field ----------------

internal class BreakFx(val id: Long, val spot: Rect, val delayMs: Long)

internal val BREAK_MS: Int get() = (520 * DuelAnim.scale).toInt()

/** A card leaving the field for the GY or banishment: a red flash and shards flying apart. */
@Composable
internal fun BreakEffect(fx: BreakFx, origin: Offset, onDone: () -> Unit) {
    val t = remember { Animatable(0f) }
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(fx.id) {
        delay(fx.delayMs)
        started = true
        t.animateTo(1f, tween(BREAK_MS, easing = FastOutSlowInEasing))
        onDone()
    }
    if (!started) return
    val p = t.value
    Canvas(Modifier.fillMaxSize()) {
        val c = fx.spot.center - origin
        val r = maxOf(fx.spot.width, fx.spot.height) / 2f
        drawRect(
            Color(0xFFE53935).copy(alpha = (1f - p) * 0.45f),
            topLeft = Offset(c.x - fx.spot.width / 2f, c.y - fx.spot.height / 2f), size = fx.spot.size,
        )
        for (k in 0 until 8) {
            val a = (k * PI / 4 + 0.4).toFloat()
            val d = r * (0.3f + 1.3f * p)
            val from = Offset(c.x + cos(a) * d, c.y + sin(a) * d)
            val to = Offset(c.x + cos(a) * (d + r * 0.35f), c.y + sin(a) * (d + r * 0.35f))
            drawLine(Color(0xFFFFCDD2).copy(alpha = 1f - p), from, to, strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

// ---------------- An attack ----------------

internal class AttackFx(
    val id: Long,
    val code: Long,
    val from: Rect,
    /** The target's spot, or for a direct attack the defending player's side. */
    val to: Rect,
    val direct: Boolean,
    val color: Color,
    val delayMs: Long,
    val upsideDown: Boolean,
)

internal val ATTACK_MS: Int get() = (900 * DuelAnim.scale).toInt()

/**
 * An attack: the attacking monster leans back, lunges at its target (or at the player, for a
 * direct attack) and returns; a slash and a flash where it hits.
 */
@Composable
internal fun AttackEffect(fx: AttackFx, origin: Offset, width: Dp, vm: AppViewModel, onDone: () -> Unit) {
    val t = remember { Animatable(0f) }
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(fx.id) {
        delay(fx.delayMs)
        started = true
        t.animateTo(1f, tween(ATTACK_MS, easing = LinearEasing))
        onDone()
    }
    if (!started) return
    val p = t.value
    // out (0..0.45), hit (0.45..0.6), back (0.6..1)
    val reach = when {
        p < 0.15f -> -0.08f * (p / 0.15f)
        p < 0.45f -> -0.08f + 0.83f * FastOutSlowInEasing.transform((p - 0.15f) / 0.3f)
        p < 0.6f -> 0.75f
        else -> 0.75f * (1f - FastOutSlowInEasing.transform((p - 0.6f) / 0.4f))
    }
    val a = fx.from.center
    val b = fx.to.center
    val at = Offset(a.x + (b.x - a.x) * reach, a.y + (b.y - a.y) * reach) - origin
    val height = width / 0.686f
    // the hit: a slash and a flash on the target
    if (p in 0.42f..0.8f) {
        val q = (p - 0.42f) / 0.38f
        Canvas(Modifier.fillMaxSize()) {
            val c = b - origin
            val r = maxOf(fx.to.width, fx.to.height) / 2f
            drawCircle(Color.White.copy(alpha = (1f - q) * 0.6f), radius = r * (0.5f + 0.8f * q), center = c)
            drawLine(
                Color(0xFFFFF59D).copy(alpha = 1f - q), Offset(c.x - r, c.y - r), Offset(c.x + r, c.y + r),
                strokeWidth = (8f * (1f - q) + 2f).dp.toPx(), cap = StrokeCap.Round,
            )
        }
    }
    Box(
        Modifier
            .offset {
                IntOffset((at.x - width.toPx() / 2).roundToInt(), (at.y - height.toPx() / 2).roundToInt())
            }
            .size(width, height)
            .graphicsLayer {
                val lift = 1f + 0.25f * sin(PI * p).toFloat()
                scaleX = lift
                scaleY = lift
                rotationZ = if (fx.upsideDown) 180f else 0f
                shadowElevation = 20f
            }
            .border(2.dp, fx.color, RoundedCornerShape(3.dp))
            .clip(RoundedCornerShape(3.dp)),
    ) {
        AsyncImage(
            model = vm.db.find(fx.code)?.imageUrl(small = true) ?: "https://images.ygoprodeck.com/images/cards_small/${fx.code}.jpg",
            contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
        )
    }
}
