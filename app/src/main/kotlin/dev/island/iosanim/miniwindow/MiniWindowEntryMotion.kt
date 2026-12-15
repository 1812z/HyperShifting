package dev.island.iosanim.miniwindow

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal object MiniWindowEntryMotion {
    // Use the desktop flight's duration, spring and contact phase.
    const val FLIGHT_MS = 333
    const val CONTACT = .88f
    const val FADE_START = .79f
    const val FADE_END = .96f
    private const val DAMPING = .489
    private const val RESPONSE_SECONDS = .560
    private val contactSpring = spring(CONTACT)

    data class Frame(val x: Float, val y: Float, val width: Float, val height: Float, val radius: Float) {
        val valid: Boolean
            get() = x.isFinite() && y.isFinite() && width > 0f && height > 0f &&
                width.isFinite() && height.isFinite() && radius.isFinite()
    }

    data class Velocity(val x: Float, val y: Float) {
        companion object { val REST = Velocity(0f, 0f) }
    }

    fun frame(start: Frame, target: Frame, phase: Float, durationMs: Float = FLIGHT_MS.toFloat(),
              release: Velocity = Velocity.REST): Frame {
        if (phase <= 0f) return start
        if (phase >= 1f) return target
        val travel = smooth(.04f, CONTACT, phase)
        val time = (phase / CONTACT).coerceAtMost(1f)
        val carry = time * (1f - time) * (1f - time)
        val secondsToContact = durationMs * CONTACT / 1000f
        val horizontalLimit = start.width * .6f
        val horizontalTangent = (release.x * secondsToContact).coerceIn(-horizontalLimit, horizontalLimit)
        val upDistance = (start.y - target.y).coerceAtLeast(0f)
        // The bounded Hermite tangent keeps ascent monotonic even for a very fast release.
        val verticalTangent = (release.y * secondsToContact).coerceIn(-2.7f * upDistance, 0f)
        // Let the window arc toward the island as it rises, with no overshoot at contact.
        val x = mix(start.x, target.x, travel + .72f * travel * (1f - travel)) + horizontalTangent * carry
        val verticalTravel = if (verticalTangent == 0f) travel else smooth(0f, 1f, time)
        val y = mix(start.y, target.y, verticalTravel) + verticalTangent * carry
        val landingScale = (minOf(target.width / start.width, target.height / start.height) * .86f)
            .coerceIn(.01f, 1f)
        val zoom = (spring(phase.coerceAtMost(CONTACT)) / contactSpring).toFloat().coerceIn(0f, 1f)
        val scale = mix(1f, landingScale, zoom)
        // Only the hidden tail converges to the system's crop and corner radius.
        val morph = smooth(FADE_END, 1f, phase)
        return Frame(
            x, y, mix(start.width * scale, target.width, morph),
            mix(start.height * scale, target.height, morph),
            mix(start.radius * scale, target.radius, morph),
        )
    }

    fun appOpacity(phase: Float): Float = 1f - smooth(FADE_START, FADE_END, phase)

    fun islandOpacity(phase: Float): Float = smooth(CONTACT, 1f, phase)

    private fun spring(phase: Float): Double {
        val time = 2.0 * Math.PI * phase * FLIGHT_MS / (1000.0 * RESPONSE_SECONDS)
        val frequency = sqrt(1.0 - DAMPING * DAMPING)
        return 1.0 - exp(-DAMPING * time) *
            (cos(frequency * time) + DAMPING * sin(frequency * time) / frequency)
    }

    private fun mix(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction

    private fun smooth(start: Float, end: Float, phase: Float): Float {
        val t = ((phase - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun blurRadius(progress: Float, intensity: Int, screenWidth: Int, surfaceScale: Float): Int {
        if (!progress.isFinite() || progress >= 1f || intensity <= 0 || !surfaceScale.isFinite() ||
            surfaceScale <= 0f || screenWidth <= 0
        ) return 0
        val phase = progress.coerceAtLeast(0f)
        val focus = 1f - phase * phase * (3f - 2f * phase)
        val displayRadius = (7.5f / 590f) * (1.73205f / .668f) * screenWidth * (intensity / 100f) * focus
        // MIUI takes self-blur in the leash's source pixels.
        return (displayRadius / surfaceScale.coerceAtLeast(.15f)).roundToInt().coerceIn(0, 150)
    }
}
