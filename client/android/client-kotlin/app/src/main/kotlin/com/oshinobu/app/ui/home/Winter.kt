package com.oshinobu.app.ui.home

import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import com.oshinobu.app.ui.theme.LocalAppColors
import com.oshinobu.core.season.WinterSeason
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

// Новогоднее оформление списка чатов: снег на нижнем краю шапки с сосульками, шапка Деда
// Мороза у статуса подключения, редкий снегопад поверх списка. Всё рисуется кодом.

/**
 * Скрытый переключатель: 5 быстрых тапов по статусу подключения включают оформление вне
 * сезона или выключают в сезон. Живёт до перезапуска; null — по расписанию.
 */
object WinterOverride {
    var enabled by mutableStateOf<Boolean?>(null)
}

/** По сезону (см. [WinterSeason]) на сегодняшнюю дату, если не переключено вручную. */
@Composable
fun rememberWinterActive(): Boolean {
    val inSeason = remember {
        val now = Calendar.getInstance()
        WinterSeason.isActive(now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH))
    }
    return WinterOverride.enabled ?: inSeason
}

private const val TOGGLE_TAPS = 5
private const val TOGGLE_WINDOW_MS = 3_000L

/** [TOGGLE_TAPS] тапов за [TOGGLE_WINDOW_MS] — оформление переключается из текущего [active]. */
fun Modifier.winterToggleTaps(active: Boolean): Modifier = pointerInput(active) {
    var count = 0
    var firstAt = 0L
    detectTapGestures {
        val now = SystemClock.uptimeMillis()
        if (count == 0 || now - firstAt > TOGGLE_WINDOW_MS) {
            count = 0
            firstAt = now
        }
        if (++count == TOGGLE_TAPS) {
            count = 0
            WinterOverride.enabled = !active
        }
    }
}

private class WinterPalette(val snow: Color, val snowShade: Color, val ice: Color, val flake: Color, val flakeAlpha: Float)

@Composable
private fun winterPalette(): WinterPalette =
    if (LocalAppColors.current.isDark) {
        WinterPalette(Color(0xFFF3F7FF), Color(0xFFC3D3E8), Color(0xFFDCEEFF), Color.White, 1f)
    } else {
        // на светлом фоне белый снег не виден — голубоватые тени и снежинки
        WinterPalette(Color.White, Color(0xFFA9C1DC), Color(0xFF9CC4EA), Color(0xFF8FB3DA), 1.25f)
    }

/**
 * Снег на нижнем краю шапки и сосульки под ним. Ставится по нижнему краю шапки и
 * свисает на верх списка; касаний не перехватывает.
 */
@Composable
fun WinterEaves(modifier: Modifier = Modifier) {
    val palette = winterPalette()
    Canvas(modifier) {
        val dp = density
        val w = size.width
        val snowBottom = 9f * dp
        fun top(x: Float) = 3.5f * dp - 2.2f * dp * sin(x / (23f * dp)) - 1.2f * dp * sin(x / (8.5f * dp) + 1f)
        fun bottom(x: Float) = snowBottom + 0.9f * dp * sin(x / (14f * dp) + 0.5f)

        // сосульки — до снега, чтобы их верх прятался под ним
        val rnd = Random(20_12)
        var x = 5f * dp + rnd.nextFloat() * 6f * dp
        while (x < w - 4f * dp) {
            val len = (4f + rnd.nextFloat() * 11f) * dp
            val half = (1.6f + rnd.nextFloat() * 1.6f) * dp
            val y0 = bottom(x) - 1.5f * dp
            val icicle = Path().apply {
                moveTo(x - half, y0)
                quadraticTo(x - half * 0.45f, y0 + len * 0.55f, x, y0 + len)
                quadraticTo(x + half * 0.45f, y0 + len * 0.55f, x + half, y0)
                close()
            }
            drawPath(
                icicle,
                Brush.verticalGradient(
                    listOf(palette.ice.copy(alpha = 0.95f), palette.ice.copy(alpha = 0.35f)),
                    startY = y0,
                    endY = y0 + len,
                ),
            )
            x += (8f + rnd.nextFloat() * 13f) * dp
        }

        val step = 2f * dp
        val snow = Path().apply {
            moveTo(0f, top(0f))
            var px = step
            while (px < w + step) {
                lineTo(px, top(px)); px += step
            }
            px = w
            while (px > -step) {
                lineTo(px, bottom(px)); px -= step
            }
            close()
        }
        drawPath(snow, palette.snow)
        // контур — иначе на светлой теме белый снег сливается с фоном
        drawPath(snow, palette.snowShade, style = Stroke(width = 0.8f * dp))
    }
}

private val FUR_EDGE = Color(0xFFC9D3E0)

/** Красная шапка с белой опушкой и помпоном, чуть набекрень. */
@Composable
fun SantaHat(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        rotate(-14f) {
            val body = Path().apply {
                moveTo(0.14f * w, 0.74f * h)
                quadraticTo(0.30f * w, 0.02f * h, 0.74f * w, 0.10f * h)
                quadraticTo(0.92f * w, 0.16f * h, 0.90f * w, 0.36f * h)
                quadraticTo(0.74f * w, 0.30f * h, 0.84f * w, 0.74f * h)
                close()
            }
            drawPath(body, Brush.linearGradient(listOf(Color(0xFFE53935), Color(0xFFB71C1C)), Offset(0f, 0f), Offset(w, h)))
            // опушка и помпон с контуром — на светлой теме белое не сливается с фоном
            val edge = Stroke(width = 0.8f * density)
            val furTopLeft = Offset(0.06f * w, 0.66f * h)
            val furSize = Size(0.88f * w, 0.26f * h)
            val furCorner = CornerRadius(0.13f * h)
            drawRoundRect(Color.White, topLeft = furTopLeft, size = furSize, cornerRadius = furCorner)
            drawRoundRect(FUR_EDGE, topLeft = furTopLeft, size = furSize, cornerRadius = furCorner, style = edge)
            val pompom = Offset(0.90f * w, 0.38f * h)
            drawCircle(Color.White, radius = 0.12f * w, center = pompom)
            drawCircle(FUR_EDGE, radius = 0.12f * w, center = pompom, style = edge)
        }
    }
}

private class Flake(rnd: Random) {
    /** 0 — далеко (мелкая, медленная, бледная), 1 — близко. */
    private val depth = rnd.nextFloat()
    val x0 = rnd.nextFloat()
    val y0 = rnd.nextFloat()
    val radius = 1.1f + depth * 2.2f
    val speed = 16f + depth * 30f
    val sway = 5f + rnd.nextFloat() * 11f
    val swayFreq = 0.35f + rnd.nextFloat() * 0.7f
    val phase = rnd.nextFloat() * 2f * PI.toFloat()
    val alpha = 0.22f + depth * 0.45f
}

private const val FLAKES = 28

/** Редкий снегопад; при выключенных в системе анимациях не идёт. */
@Composable
fun Snowfall(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val animationsOff = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    if (animationsOff) return
    val palette = winterPalette()
    val flakes = remember { Random(System.nanoTime()).let { rnd -> List(FLAKES) { Flake(rnd) } } }
    var seconds by remember { mutableFloatStateOf(0f) }
    // кадры идут только пока экран виден: в фоне часы кадров стоят
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { seconds = (it - start) / 1e9f }
    }
    Canvas(modifier) {
        val t = seconds
        val dp = density
        val margin = 8f * dp
        val travel = size.height + 2 * margin
        for (f in flakes) {
            val y = (f.y0 * travel + f.speed * dp * t) % travel - margin
            val x = f.x0 * size.width + sin(t * f.swayFreq + f.phase) * f.sway * dp
            drawCircle(
                palette.flake.copy(alpha = (f.alpha * palette.flakeAlpha).coerceAtMost(1f)),
                radius = f.radius * dp,
                center = Offset(x, y),
            )
        }
    }
}
