package dev.noema.app

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.graphics.RuntimeShader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.noema.design.NoemaColors
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

@Composable
internal fun rememberStardustFrameTime(): LongState? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val motionEnabled = rememberSystemAnimationEnabled(lifecycle)
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val animate = windowFocused && motionEnabled && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val time = remember { mutableLongStateOf(0L) }
    LaunchedEffect(lifecycle, animate, view) {
        time.longValue = 0L
        if (!animate) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var start: Long? = null
            while (isActive && view.isShown && ValueAnimator.areAnimatorsEnabled()) {
                withInfiniteAnimationFrameNanos { frame ->
                    val origin = start ?: frame.also { start = it }
                    time.longValue = frame - origin
                }
            }
            time.longValue = 0L
        }
    }
    return time.takeIf { animate }
}

@Composable
private fun rememberSystemAnimationEnabled(lifecycle: Lifecycle): Boolean {
    val resolver = LocalContext.current.contentResolver
    var enabled by remember(resolver) { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    DisposableEffect(resolver, lifecycle) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = ValueAnimator.areAnimatorsEnabled()
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                enabled = ValueAnimator.areAnimatorsEnabled()
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            resolver.unregisterContentObserver(observer)
        }
    }
    return enabled
}

@Composable
internal fun StardustTrack(progress: () -> Float, frameTime: LongState?, height: Dp) {
    val rail = Modifier.fillMaxWidth().height(height).testTag("StardustTrack")
    if (frameTime == null) {
        Box(rail.background(NoemaColors.Focus.copy(alpha = .15f), CircleShape)) {
            Box(Modifier.fillMaxWidth(progress().coerceIn(0f, 1f)).fillMaxHeight().background(NoemaColors.Focus, CircleShape))
        }
        return
    }
    val view = LocalView.current
    val stars = remember { createStars() }
    val colors = NoemaColors
    Box(
        rail.drawWithCache {
            val radius = CornerRadius(size.height / 2f)
            val railOutline = Path().apply {
                addRoundRect(RoundRect(0f, 0f, size.width, size.height, radius))
            }
            val gradient = Brush.horizontalGradient(
                0f to colors.EffortStart,
                .5f to colors.EffortMid,
                1f to colors.EffortEnd,
                endX = size.width,
            )
            val shader = if (
                Build.VERSION.SDK_INT >= 33 && view.isHardwareAccelerated &&
                size.width > 0f && size.height > 0f
            ) {
                AgslTrack.tryCreate(size.width, size.height, density, stars, colors)
            } else {
                null
            }
            onDrawBehind {
                val value = progress()
                val seconds = (frameTime.longValue % 600_000_000_000L) / 1_000_000_000f
                val direction = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
                scale(scaleX = direction, scaleY = 1f) {
                    if (shader?.draw(this, value, seconds, radius) != true) {
                        drawCanvasTrack(gradient, radius, railOutline, stars, value, seconds)
                    }
                }
            }
        },
    )
}

private data class Star(val x: Float, val y: Float, val radiusDp: Float, val phase: Float)

private const val STAR_SEED = 1346
private const val STAR_COUNT = 24

private fun createStars(): List<Star> {
    val random = Random(STAR_SEED)
    return List(STAR_COUNT) {
        Star(
            x = random.nextFloat(),
            y = 0.2f + random.nextFloat() * 0.6f,
            radiusDp = 0.3f + random.nextFloat() * 0.65f,
            phase = random.nextFloat() * 6.28318f,
        )
    }
}

private fun DrawScope.drawCanvasTrack(
    gradient: Brush,
    radius: CornerRadius,
    railOutline: Path,
    stars: List<Star>,
    progress: Float,
    seconds: Float,
) {
    drawRoundRect(gradient, cornerRadius = radius)
    if (progress < 1f) {
        clipRect(left = size.width * progress) {
            drawRoundRect(Color.Black.copy(alpha = .23f), cornerRadius = radius)
        }
    }
    clipPath(railOutline) {
        for (star in stars) {
            val x = (star.x + seconds * .012f) % 1f
            val edge = minOf(x, 1f - x) * size.width / density
            val intensity = (0.25f + 0.75f * (1f - abs(x - progress).coerceAtMost(1f))) *
                (0.54f + 0.3f * sin(star.phase + seconds * 1.5f)) * (edge / 6f).coerceIn(0f, 1f)
            val center = Offset(x * size.width, star.y * size.height)
            drawCircle(Color.White, radius = star.radiusDp * density, center = center, alpha = intensity)
        }
    }
}

private interface TrackShader {
    fun draw(scope: DrawScope, progress: Float, seconds: Float, radius: CornerRadius): Boolean
}

@RequiresApi(33)
private class AgslTrack private constructor(private val shader: RuntimeShader) : TrackShader {
    private val brush = ShaderBrush(shader)
    private var failed = false

    override fun draw(scope: DrawScope, progress: Float, seconds: Float, radius: CornerRadius): Boolean {
        if (failed || !scope.drawContext.canvas.nativeCanvas.isHardwareAccelerated) return false
        return try {
            shader.setFloatUniform("uProgress", progress)
            shader.setFloatUniform("uSeconds", seconds)
            scope.drawRoundRect(brush, cornerRadius = radius)
            true
        } catch (_: RuntimeException) {
            failed = true
            false
        }
    }

    companion object {
        fun tryCreate(width: Float, height: Float, density: Float, stars: List<Star>, colors: dev.noema.design.NoemaPalette): TrackShader? {
            return try {
                val shader = RuntimeShader(STARDUST_AGSL)
                shader.setFloatUniform("uSize", width, height)
                shader.setFloatUniform("uDensity", density)
                shader.setFloatUniform("uSeed", STAR_SEED.toFloat())
                shader.setColorUniform("uBlue", colors.EffortStart.toArgb())
                shader.setColorUniform("uMid", colors.EffortMid.toArgb())
                shader.setColorUniform("uViolet", colors.EffortEnd.toArgb())
                val particles = FloatArray(STAR_COUNT * 4)
                stars.forEachIndexed { index, star ->
                    particles[index * 4] = star.x
                    particles[index * 4 + 1] = star.y
                    particles[index * 4 + 2] = star.radiusDp
                    particles[index * 4 + 3] = star.phase
                }
                shader.setFloatUniform("uStars", particles)
                AgslTrack(shader)
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}

private const val STARDUST_AGSL = """
    uniform float2 uSize;
    uniform float uSeconds, uProgress, uDensity, uSeed;
    layout(color) uniform half4 uBlue, uMid, uViolet;
    uniform float4 uStars[24];

    half4 main(float2 pixel) {
        float2 uv = pixel / uSize;
        half3 rail = mix(uBlue.rgb, uMid.rgb, half(clamp(uv.x * 2.0, 0.0, 1.0)));
        rail = mix(rail, uViolet.rgb, half(clamp(uv.x * 2.0 - 1.0, 0.0, 1.0)));
        rail *= half(uv.x <= uProgress ? 1.0 : 0.77);
        float shine = 0.0;
        for (int i = 0; i < 24; ++i) {
            float4 star = uStars[i];
            float x = fract(star.x + uSeconds * 0.012);
            float edge = min(x, 1.0 - x) * uSize.x / uDensity;
            float distanceDp = length((uv - float2(x, star.y)) * uSize / uDensity);
            float glow = 1.0 - smoothstep(0.0, star.z + 0.45, distanceDp);
            float intensity = (0.25 + 0.75 * (1.0 - min(abs(x - uProgress), 1.0)))
                * (0.54 + 0.30 * sin(star.w + uSeconds * 1.5 + uSeed * 0.00001))
                * clamp(edge / 6.0, 0.0, 1.0);
            shine = max(shine, glow * intensity);
        }
        return half4(mix(rail, half3(1.0), half(shine)), 1.0);
    }
"""
