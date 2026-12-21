package org.ninelym.togai.ui.avatar

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.StrokeCap
import kotlinx.coroutines.delay
import org.ninelym.layla.character.Expression
import kotlin.random.Random

/** Colours and features of one character's drawn avatar. */
data class AvatarLook(
    /** Hair colour. */
    val hair: Color,
    /** Skin colour. */
    val skin: Color,
    /** Iris colour. */
    val eyes: Color,
    /** Clothing colour. */
    val outfit: Color,
    /** Twin hair buns (Toga). */
    val buns: Boolean = false,
    /** Glasses (Marcus). */
    val glasses: Boolean = false,
    /** Small fangs (Toga). */
    val fangs: Boolean = false,
    /** Long hair falling to the shoulders. */
    val longHair: Boolean = true
) {
    companion object {
        /** The look of the character with [characterId]. */
        fun of(characterId: String): AvatarLook = when (characterId) {
            "creative" -> AvatarLook(Color(0xFFE57399), Color(0xFFFFE0CC), Color(0xFF4A90D9), Color(0xFF8E44AD))
            "analyst" -> AvatarLook(Color(0xFF2C3E50), Color(0xFFEBC8A8), Color(0xFF3B5B7A), Color(0xFF34495E), glasses = true, longHair = false)
            "friendly" -> AvatarLook(Color(0xFFD35400), Color(0xFFFFDCC2), Color(0xFF27AE60), Color(0xFFE74C3C))
            "professional" -> AvatarLook(Color(0xFF7F8C8D), Color(0xFFE8C39E), Color(0xFF5D4037), Color(0xFF1F3A5F), longHair = false)
            "toga" -> AvatarLook(Color(0xFFF2D16B), Color(0xFFFFE6D5), Color(0xFFE5B800), Color(0xFF3B4A6B), buns = true, fangs = true)
            else -> AvatarLook(Color(0xFF6A4C93), Color(0xFFFFE3CF), Color(0xFF7B5EA7), Color(0xFF4C6EF5))
        }
    }
}

/**
 * The app's own animated avatar, drawn with Compose: a face per character ([AvatarLook]) showing
 * one of the seven [Expression]s, blinking at random intervals, breathing, and opening its mouth by
 * [mouthOpen] (0-1, from the TTS playback loudness or text-timed lip sync). Expression changes are
 * animated.
 */
@Composable
fun AvatarFace(characterId: String, expression: Expression, mouthOpen: Float, modifier: Modifier = Modifier) {
    val look = remember(characterId) { AvatarLook.of(characterId) }
    val features = expression.features()
    val browTilt by animateFloatAsState(features.browTilt, tween(300), label = "brow")
    val browLift by animateFloatAsState(features.browLift, tween(300), label = "lift")
    val smile by animateFloatAsState(features.smile, tween(300), label = "smile")
    val eyeOpen by animateFloatAsState(features.eyeOpen, tween(250), label = "eyes")
    val mouth by animateFloatAsState(mouthOpen.coerceIn(0f, 1f), tween(60, easing = LinearEasing), label = "mouth")
    val gazeY by animateFloatAsState(features.gazeY, tween(400), label = "gaze")
    val blink = remember { Animatable(0f) }
    LaunchedEffect(characterId) {
        while (true) {
            delay(Random.nextLong(2200, 5200))
            blink.animateTo(1f, tween(70))
            blink.animateTo(0f, tween(110))
        }
    }
    val breath by rememberInfiniteTransition(label = "breath").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breath"
    )

    Canvas(modifier) {
        val s = size.minDimension
        val cx = size.width / 2
        val cy = size.height / 2 + s * 0.02f * breath
        // Body and neck
        drawOval(look.outfit, Offset(cx - s * 0.36f, cy + s * 0.28f), Size(s * 0.72f, s * 0.5f))
        drawRect(look.skin, Offset(cx - s * 0.07f, cy + s * 0.16f), Size(s * 0.14f, s * 0.16f))
        // Hair behind the head
        if (look.longHair) drawOval(look.hair, Offset(cx - s * 0.3f, cy - s * 0.34f), Size(s * 0.6f, s * 0.72f))
        if (look.buns) {
            drawCircle(look.hair, s * 0.1f, Offset(cx - s * 0.25f, cy - s * 0.3f))
            drawCircle(look.hair, s * 0.1f, Offset(cx + s * 0.25f, cy - s * 0.3f))
        }
        // Head
        drawOval(look.skin, Offset(cx - s * 0.24f, cy - s * 0.3f), Size(s * 0.48f, s * 0.54f))
        // Fringe
        val fringe = Path().apply {
            moveTo(cx - s * 0.26f, cy - s * 0.06f)
            cubicTo(cx - s * 0.28f, cy - s * 0.42f, cx + s * 0.28f, cy - s * 0.42f, cx + s * 0.26f, cy - s * 0.06f)
            lineTo(cx + s * 0.18f, cy - s * 0.16f)
            lineTo(cx + s * 0.08f, cy - s * 0.1f)
            lineTo(cx, cy - s * 0.17f)
            lineTo(cx - s * 0.1f, cy - s * 0.1f)
            lineTo(cx - s * 0.18f, cy - s * 0.16f)
            close()
        }
        drawPath(fringe, look.hair)
        // Cheeks when happy
        if (smile > 0.4f) {
            val blush = Color(0x55FF6F91)
            drawOval(blush, Offset(cx - s * 0.2f, cy + s * 0.04f), Size(s * 0.08f, s * 0.04f))
            drawOval(blush, Offset(cx + s * 0.12f, cy + s * 0.04f), Size(s * 0.08f, s * 0.04f))
        }
        val eyeY = cy - s * 0.02f
        val open = (eyeOpen * (1f - blink.value)).coerceIn(0f, 1.2f)
        drawEye(Offset(cx - s * 0.095f, eyeY), s, open, look, gazeY, happy = features.happyEyes)
        drawEye(Offset(cx + s * 0.095f, eyeY), s, open, look, gazeY, happy = features.happyEyes)
        drawBrow(Offset(cx - s * 0.095f, eyeY - s * (0.07f + 0.03f * browLift)), s, browTilt + features.browAsymmetry, left = true)
        drawBrow(Offset(cx + s * 0.095f, eyeY - s * (0.07f + 0.03f * browLift)), s, browTilt - features.browAsymmetry, left = false)
        if (look.glasses) {
            val frame = Stroke(width = s * 0.008f)
            drawCircle(Color(0xFF222222), s * 0.06f, Offset(cx - s * 0.095f, eyeY), style = frame)
            drawCircle(Color(0xFF222222), s * 0.06f, Offset(cx + s * 0.095f, eyeY), style = frame)
            drawLine(Color(0xFF222222), Offset(cx - s * 0.035f, eyeY), Offset(cx + s * 0.035f, eyeY), s * 0.008f)
        }
        drawMouth(Offset(cx, cy + s * 0.12f), s, smile, mouth, features.wavyMouth, look.fangs)
    }
}

private data class Features(
    val browTilt: Float,
    val browLift: Float,
    val smile: Float,
    val eyeOpen: Float,
    val gazeY: Float = 0f,
    val happyEyes: Boolean = false,
    val wavyMouth: Boolean = false,
    val browAsymmetry: Float = 0f
)

private fun Expression.features(): Features = when (this) {
    Expression.NEUTRAL -> Features(browTilt = 0f, browLift = 0f, smile = 0.15f, eyeOpen = 1f)
    Expression.HAPPY -> Features(browTilt = 0f, browLift = 0.4f, smile = 1f, eyeOpen = 1f, happyEyes = true)
    Expression.SAD -> Features(browTilt = -15f, browLift = 0.3f, smile = -0.8f, eyeOpen = 0.7f, gazeY = 0.4f)
    Expression.SURPRISED -> Features(browTilt = 0f, browLift = 1f, smile = 0f, eyeOpen = 1.25f)
    Expression.ANGRY -> Features(browTilt = 20f, browLift = -0.4f, smile = -0.6f, eyeOpen = 0.8f)
    Expression.THINKING -> Features(browTilt = 0f, browLift = 0.3f, smile = 0f, eyeOpen = 0.9f, gazeY = -0.6f, browAsymmetry = 12f)
    Expression.CONFUSED -> Features(browTilt = -6f, browLift = 0.2f, smile = -0.1f, eyeOpen = 1f, wavyMouth = true, browAsymmetry = -14f)
}

private fun DrawScope.drawEye(center: Offset, s: Float, open: Float, look: AvatarLook, gazeY: Float, happy: Boolean) {
    val w = s * 0.085f
    val h = s * 0.09f * open
    if (happy || h < s * 0.012f) {
        // Closed or smiling eyes: an arc
        val arc = Path().apply {
            moveTo(center.x - w / 2, center.y)
            quadraticBezierTo(center.x, center.y + (if (happy) -1 else 1) * s * 0.035f, center.x + w / 2, center.y)
        }
        drawPath(arc, Color(0xFF2B2B2B), style = Stroke(width = s * 0.012f, cap = StrokeCap.Round))
        return
    }
    drawOval(Color.White, Offset(center.x - w / 2, center.y - h / 2), Size(w, h))
    val iris = s * 0.032f * open.coerceAtMost(1f)
    val irisCenter = Offset(center.x, center.y + gazeY * h * 0.2f)
    drawCircle(look.eyes, iris, irisCenter)
    drawCircle(Color(0xFF1A1A1A), iris * 0.5f, irisCenter)
    drawCircle(Color.White, iris * 0.28f, irisCenter + Offset(-iris * 0.35f, -iris * 0.35f))
    drawOval(Color(0xFF2B2B2B), Offset(center.x - w / 2, center.y - h / 2), Size(w, h), style = Stroke(width = s * 0.006f))
}

private fun DrawScope.drawBrow(center: Offset, s: Float, tiltDegrees: Float, left: Boolean) {
    // Positive tilt lowers the inner ends (angry), negative raises them (sad)
    rotate(if (left) tiltDegrees else -tiltDegrees, center) {
        drawLine(Color(0xFF3A2A20), center - Offset(s * 0.045f, 0f), center + Offset(s * 0.045f, 0f), s * 0.014f, StrokeCap.Round)
    }
}

private fun DrawScope.drawMouth(center: Offset, s: Float, smile: Float, open: Float, wavy: Boolean, fangs: Boolean) {
    val w = s * 0.11f
    val lipColor = Color(0xFF8B3A3A)
    if (open > 0.05f) {
        // Speaking: an open mouth whose height follows the audio, curved by the expression
        val h = s * 0.075f * open
        val path = Path().apply {
            moveTo(center.x - w / 2, center.y - smile * s * 0.01f)
            quadraticBezierTo(center.x, center.y - h * 0.3f + smile * s * 0.01f, center.x + w / 2, center.y - smile * s * 0.01f)
            quadraticBezierTo(center.x, center.y + h + smile * s * 0.02f, center.x - w / 2, center.y - smile * s * 0.01f)
            close()
        }
        drawPath(path, Color(0xFF5A1E1E))
        if (fangs) drawFangs(center, s)
        return
    }
    val path = Path().apply {
        moveTo(center.x - w / 2, center.y)
        if (wavy) {
            cubicTo(center.x - w / 4, center.y - s * 0.02f, center.x + w / 4, center.y + s * 0.02f, center.x + w / 2, center.y)
        } else {
            quadraticBezierTo(center.x, center.y + smile * s * 0.05f, center.x + w / 2, center.y)
        }
    }
    drawPath(path, lipColor, style = Stroke(width = s * 0.012f, cap = StrokeCap.Round))
    if (fangs && smile > 0.3f) drawFangs(center, s)
}

private fun DrawScope.drawFangs(center: Offset, s: Float) {
    listOf(-1f, 1f).forEach { side ->
        val x = center.x + side * s * 0.03f
        val fang = Path().apply {
            moveTo(x - s * 0.008f, center.y)
            lineTo(x + s * 0.008f, center.y)
            lineTo(x, center.y + s * 0.02f)
            close()
        }
        drawPath(fang, Color.White)
    }
}
