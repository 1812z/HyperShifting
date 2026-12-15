package dev.island.iosanim.miniwindow

import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import dev.island.iosanim.config.IslandPrefs
import dev.island.iosanim.hooks.SystemUiIslandRuntime
import java.util.WeakHashMap

/** Capture the same velocity Shell uses to decide whether the bottom-caption swipe closes the task. */
internal class MiniWindowReleaseVelocity private constructor() {
    private data class Release(val velocity: MiniWindowEntryMotion.Velocity, val time: Long)
    private val released = WeakHashMap<Any, Release>()

    fun consume(task: Any?): MiniWindowEntryMotion.Velocity {
        val release = synchronized(released) { released.remove(task) }
        return release?.takeIf { SystemClock.uptimeMillis() - it.time <= VALID_MS }?.velocity
            ?: MiniWindowEntryMotion.Velocity.REST
    }

    private fun install(host: SystemUiIslandRuntime.Host, taskClass: Class<*>) {
        val loader = taskClass.classLoader
        val animation = Class.forName("$SHELL.miuifreeform.MiuiFreeformModeAnimation", false, loader)
        val target = Class.forName("$SHELL.common.animation.MultiTaskingAnimTarget", false, loader)
        val monitor = Class.forName("$SHELL.common.MultiTaskingVelocityMonitor", false, loader)
        val getMonitor = monitor.getMethod("getInstance")
        val velocity = monitor.getMethod("getVelocity", Int::class.javaPrimitiveType)
        val getAction = taskClass.getMethod("getActionMode")
        val getCaptionAction = taskClass.getMethod("getBottomCaptionActionMode")
        val startGesture = animation.getDeclaredMethod("startGestureAnimation", Int::class.javaPrimitiveType, taskClass, target)
        host.api().hook(startGesture).setId("mini_window_release_velocity").intercept { chain ->
            if (chain.getArg(0) == BOTTOM_CAPTION_DRAG) {
                runCatching {
                    val task = chain.getArg(1) ?: return@runCatching
                    if (!IslandPrefs.miniWindowEnabled(host.preferences())) return@runCatching
                    when (getAction.invoke(task)) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL -> synchronized(released) {
                            released.remove(task)
                        }
                        MotionEvent.ACTION_UP -> if (getCaptionAction.invoke(task) == CLOSE_CAPTION_ACTION) {
                            val tracker = getMonitor.invoke(null)
                            val x = velocity.invoke(tracker, 0) as Float
                            val y = velocity.invoke(tracker, 1) as Float
                            if (x.isFinite() && y.isFinite()) synchronized(released) {
                                val now = SystemClock.uptimeMillis()
                                released.values.removeAll { now - it.time > VALID_MS }
                                if (task in released || released.size < MAX_TASKS) {
                                    released[task] = Release(MiniWindowEntryMotion.Velocity(x, y), now)
                                }
                            }
                        }
                    }
                    Unit
                }.onFailure { host.log(Log.WARN, "Could not read mini-window release velocity", it) }
            }
            chain.proceed()
        }
    }

    companion object {
        private const val SHELL = "com.android.wm.shell.multitasking"
        private const val BOTTOM_CAPTION_DRAG = 2
        private const val CLOSE_CAPTION_ACTION = 1
        private const val VALID_MS = 750L
        private const val MAX_TASKS = 16

        fun install(host: SystemUiIslandRuntime.Host, taskClass: Class<*>): MiniWindowReleaseVelocity? =
            runCatching { MiniWindowReleaseVelocity().also { it.install(host, taskClass) } }
                .onFailure { host.log(Log.WARN, "Mini-window release velocity is unavailable", it) }
                .getOrNull()
    }
}
