package dev.petercast.receiver

import android.animation.Animator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator

/**
 * Animazioni della grafica "Pop": le tre onde tra telefono e TV pulsano una dopo l'altra e i tratti di energia
 * vibrano leggermente. Girano solo mentre il disegno e' visibile (stop() quando parte il video).
 */
class PopAnim(private val waves: List<View>, private val rays: View?) {
    private val running = ArrayList<Animator>()

    fun start() {
        if (running.isNotEmpty()) return
        waves.forEachIndexed { i, v ->
            running += ObjectAnimator.ofFloat(v, View.ALPHA, 0.2f, 1f, 0.2f).apply {
                duration = 1500
                startDelay = i * 250L
                repeatCount = ValueAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        }
        rays?.let { v ->
            running += ObjectAnimator.ofFloat(v, View.ROTATION, -1.5f, 1.5f).apply {
                duration = 450
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        }
    }

    fun stop() {
        running.forEach { it.cancel() }
        running.clear()
        waves.forEach { it.alpha = 1f }
        rays?.rotation = 0f
    }
}
