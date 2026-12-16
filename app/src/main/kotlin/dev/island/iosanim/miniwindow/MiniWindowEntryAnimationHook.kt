package dev.island.iosanim.miniwindow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceControl
import dev.island.iosanim.anim.RateCurve
import dev.island.iosanim.config.IslandPrefs
import dev.island.iosanim.hooks.SystemUiIslandRuntime
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.WeakHashMap

/** Retimes the two native small-window return paths and blurs their application leash. */
internal class MiniWindowEntryAnimationHook private constructor(
    private val host: SystemUiIslandRuntime.Host,
    loader: ClassLoader,
) {
    private val controller = loader.loadClass(WINDOW_CONTROLLER)
    private val animator = controller.field("dynamicWindowAnimator")
    private val closeEvent = controller.getDeclaredMethod(
        "sendWindowAnimStatusToPlugin\$default", controller, String::class.java,
        Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java,
        String::class.java, Boolean::class.javaObjectType, Int::class.javaPrimitiveType,
    ).apply { isAccessible = true }
    private val state = controller.field("mAnimState")
    private val freeformTask = controller.field("miuiFreeformModeTaskInfo")
    private val pullToIsland = state.type.field("FREEFORM_PULL_TO_ISLAND").get(null)
    private val interruptToIsland = state.type.field("FREEFORM_INTERRUPT_TO_ISLAND").get(null)
    private val landing = controller.field("fakeIslandRect")
    private val listener = loader.loadClass("$WINDOW_CONTROLLER\$mWindowAnimConfig\$1")
    private val listenerOwner = listener.field("this\$0")
    private val windowConfig = controller.field("mWindowAnimConfig")
    private val config = windowConfig.type
    private val listeners = config.field("listeners")
    private val special = loader.loadClass("miuix.animation.base.AnimSpecialConfig")
    private val easeStyle = config.field("ease").type
    // The ROM strips enclosing-class metadata from this nested Folme type.
    private val easeFactory = loader.loadClass("miuix.animation.utils.EaseManager").getDeclaredMethod(
        "getStyle", Int::class.javaPrimitiveType, DoubleArray::class.java,
    )
    private val newConfig = config.getConstructor(config)
    private val getObserver = config.getMethod("getObserverLooper")
    private val setObserver = config.getMethod("setObserverLooper", Looper::class.java)
    private val newSpecial = special.getConstructor()
    private val setEase = config.getMethod("setEase", easeStyle)
    private val setSpecial = config.getMethod(
        "setSpecial", loader.loadClass("miuix.animation.property.FloatProperty"), special,
    )
    private val centerX = Track("ANIM_CENTER_X", "animCenterX")
    private val centerY = Track("ANIM_CENTER_Y", "animCenterY")
    private val width = Track("ANIM_WIDTH", "animWidth")
    private val height = Track("ANIM_HEIGHT", "animHeight")
    private val radius = Track("ANIM_RADIUS", "animRadius")
    private val islandAlpha = Track("ANIM_ALPHA", "animAlpha")
    private val appAlpha = Track("ANIM_ALPHA_FREEFORM", "animAlphaFreeform")
    private val shadowAlpha = Track("ANIM_SHADOW_ALPHA", "animShadowAlpha")
    private val shape = listOf(centerX, centerY, width, height, radius)
    private val islandBlur = property("ANIM_BLUR")
    private val appBlurClock = property("ANIM_BLUR_FREEFORM")
    private val updateInfo = loader.loadClass("miuix.animation.listener.UpdateInfo")
    private val findUpdate = updateInfo.getMethod("findBy", Collection::class.java, setSpecial.parameterTypes[0])
    private val animationInfo = updateInfo.field("animInfo")
    private val progress = animationInfo.type.field("progress")
    private val startValue = animationInfo.type.field("startValue")
    private val handler = Handler(Looper.getMainLooper())
    private val flights = WeakHashMap<Any, Flight>()
    private val deferredCloses = WeakHashMap<Any, DeferredClose>()
    private val replayingClose = ThreadLocal<Boolean>()
    private val genieOverlay = MiniWindowGenieOverlay(host)
    private var gestures: MiniWindowReleaseVelocity? = null
    private val blurApi = runCatching { BlurApi(controller, animator) }.onFailure {
        host.log(Log.WARN, "Mini-window content blur is unavailable", it)
    }.getOrNull()

    val isIdle: Boolean get() = synchronized(flights) {
        flights.isEmpty() && deferredCloses.isEmpty()
    }

    private fun install(loader: ClassLoader) {
        val to = loader.loadClass("miuix.animation.controller.FolmeState")
            .getDeclaredMethod("to", Array<Any>::class.java)
        val update = listener.getDeclaredMethod("onUpdate", Any::class.java, Collection::class.java)
        val reset = controller.getDeclaredMethod("resetFreeformStatus")
        val release = controller.getDeclaredMethod("takeOverFreeformStatusReleased")
        val hooks = mutableListOf<XposedInterface.HookHandle>()
        try {
            for (method in listOf(reset, release)) {
                hooks += host.api().hook(method).setId("mini_window_${method.name}").intercept { chain ->
                    chain.thisObject?.let(::finish)
                    chain.proceed()
                }
            }
            hooks += host.api().hook(update).setId("mini_window_update").intercept { chain ->
                val contact = runCatching { updateFlight(chain.thisObject, chain.getArg(1) as? Collection<*>) }
                    .onFailure { host.log(Log.WARN, "Could not render mini-window return", it) }
                    .getOrNull()
                val result = chain.proceed()
                if (contact != null) synchronized(flights) {
                    // Let the system submit the contact frame before its island starts to move.
                    if (isReturning(contact)) releaseClose(contact)
                }
                result
            }
            hooks += host.api().hook(to).setId("mini_window_start").intercept(::startFlight)
            hooks += host.api().hook(closeEvent).setId("mini_window_close_event").intercept(::onCloseEvent)
            gestures = MiniWindowReleaseVelocity.install(host, freeformTask.type)
            host.log(Log.DEBUG, "Mini-window return hooks installed", null)
        } catch (error: Throwable) {
            hooks.forEach { handle ->
                runCatching { handle.unhook() }.onFailure { host.log(Log.WARN, "Mini-window hook rollback failed", it) }
            }
            throw error
        }
    }

    private fun startFlight(chain: XposedInterface.Chain): Any? {
        val values = chain.getArg(0) as? Array<*> ?: return chain.proceed()
        if (values.firstOrNull() !== islandAlpha.property) return chain.proceed()
        val original = values.lastOrNull()?.takeIf(config::isInstance) ?: return chain.proceed()
        val preferences = host.preferences() ?: return chain.proceed()
        val destinationAlpha = values.destination(islandAlpha.property) ?: return chain.proceed()
        if (values.destination(appBlurClock) == null || destinationAlpha <= 0f ||
            values.destination(appAlpha.property) != 0f || !IslandPrefs.miniWindowEnabled(preferences)
        ) return chain.proceed()
        val prepared = runCatching {
            val windowListener = (listeners.get(original) as? Collection<*>)?.firstOrNull(listener::isInstance)
                ?: return@runCatching null
            val owner = listenerOwner.get(windowListener) ?: return@runCatching null
            if (windowConfig.get(owner) !== original || !isReturning(owner) ||
                (landing.get(owner) as? Rect)?.isEmpty != false
            ) return@runCatching null
            val target = geometry { track -> values.destination(track.property) ?: Float.NaN }
            if (!target.valid) return@runCatching null
            val duration = MiniWindowEntryMotion.FLIGHT_MS * IslandPrefs.readDurationScale(preferences, IslandPrefs.KEY_DESKTOP_DURATION_SCALE)
            val tuned = newConfig.newInstance(original)
            setObserver.invoke(tuned, getObserver.invoke(original))
            val clock = easeFactory.invoke(null, LINEAR, doubleArrayOf(duration.toDouble()))
            // Folme still owns completion, but a single clock drives the entire rendered window.
            for (track in shape + listOf(islandAlpha, shadowAlpha)) setTrack(tuned, track.property, clock)
            setTrack(tuned, islandBlur, clock)
            setTrack(tuned, appBlurClock, clock)
            val nativeAlpha = IslandPrefs.nativeAlpha(preferences)
            if (!nativeAlpha) setTrack(tuned, appAlpha.property, clock)
            val cardTilt = preferences.getBoolean(IslandPrefs.KEY_CARD_TILT, IslandPrefs.DEFAULT_CARD_TILT)
            val rateCurve = RateCurve.fromPreferences(preferences)
            Prepared(owner, tuned, target, destinationAlpha, nativeAlpha, duration, cardTilt, rateCurve)
        }.onFailure { host.log(Log.WARN, "Could not configure mini-window return", it) }.getOrNull()
            ?: return chain.proceed()

        val (owner, tuned, target, targetAlpha, nativeAlpha, duration, cardTilt, rateCurve) = prepared
        val shot = synchronized(flights) {
            if (owner !in flights && flights.size >= MAX_FLIGHTS) return@synchronized null
            flights.remove(owner)?.stop()
            val velocity = gestures?.consume(freeformTask.get(owner)) ?: MiniWindowEntryMotion.Velocity.REST
            Flight(owner, target, targetAlpha, nativeAlpha, IslandPrefs.readInitialBlur(preferences),
                duration, velocity, cardTilt, rateCurve).also {
                flights[owner] = it
                handler.postDelayed(it, IDLE_TIMEOUT_MS)
            }
        } ?: return chain.proceed()
        host.log(Log.DEBUG, "Mini-window entry configured, releaseY=${shot.velocity.y} px/s, initial blur=${shot.intensity}%", null)
        val replacement = Array<Any?>(values.size) { values[it] }.apply { this[lastIndex] = tuned }
        return try {
            chain.proceed(arrayOf(replacement))
        } catch (error: Throwable) {
            synchronized(flights) { releaseClose(owner) }
            finish(owner, shot)
            throw error
        }
    }

    private fun onCloseEvent(chain: XposedInterface.Chain): Any? {
        val owner = chain.getArg(0) ?: return chain.proceed()
        if (replayingClose.get() == true || chain.getArg(2) != true) return chain.proceed()
        when (chain.getArg(1)) {
            "close_app_start" -> synchronized(flights) {
                if (!IslandPrefs.miniWindowEnabled(host.preferences()) || !isReturning(owner) ||
                    (landing.get(owner) as? Rect)?.isEmpty != false ||
                    (owner !in deferredCloses && deferredCloses.size >= MAX_FLIGHTS)
                ) return@synchronized
                cancelClose(owner)
                val pending = DeferredClose(owner, Array(7) { index -> chain.getArg(index + 1) })
                if (handler.postDelayed(pending, ARM_TIMEOUT_MS)) {
                    deferredCloses[owner] = pending
                    return null
                }
            }
            "close_app_end" -> synchronized(flights) { releaseClose(owner) }
            "close_to_expanded", "request_open_position", "open_app_start" -> finish(owner)
        }
        return chain.proceed()
    }

    private fun updateFlight(windowListener: Any?, updates: Collection<*>?): Any? {
        if (windowListener == null || updates.isNullOrEmpty()) return null
        synchronized(flights) {
            if (flights.isEmpty()) return null
            val owner = listenerOwner.get(windowListener) ?: return null
            val flight = flights[owner] ?: return null
            if (!isReturning(owner)) {
                finish(owner, flight)
                return null
            }
            flight.lastFrameMs = SystemClock.uptimeMillis()
            val clock = findUpdate.invoke(null, updates, appBlurClock) ?: return null
            val phase = progress.getDouble(animationInfo.get(clock)).toFloat()
            if (!phase.isFinite()) return null
            val window = animator.get(owner) ?: return null
            val start = flight.start ?: geometry { it.initial(updates, window) }.also {
                flight.start = it
                flight.startAlpha = appAlpha.initial(updates, window).coerceIn(0f, 1f)
            }
            if (start.valid) {
                val ctx = blurApi?.readContext(owner)
                val screenWidth = ctx?.resources?.displayMetrics?.widthPixels?.toFloat() ?: start.width.coerceAtLeast(1080f)
                val suction = MiniWindowEntryMotion.suctionFrame(
                    start, flight.target, phase, screenWidth, flight.duration,
                    flight.velocity, flight.cardTilt, flight.rateCurve,
                )
                val frame = suction.frame
                centerX.field.setFloat(window, frame.x)
                centerY.field.setFloat(window, frame.y)
                width.field.setFloat(window, frame.width)
                height.field.setFloat(window, frame.height)
                radius.field.setFloat(window, frame.radius)
                islandAlpha.field.setFloat(window, suction.islandAlpha * flight.targetAlpha)
                shadowAlpha.field.setFloat(window, minOf(shadowAlpha.field.getFloat(window), suction.islandAlpha))

                if (flight.cardTilt && !flight.captureAttempted) {
                    flight.captureAttempted = true
                    val leash = blurApi?.resolveLeash(owner)?.first
                    if (leash != null) {
                        flight.capturedBitmap = genieOverlay.captureLeash(leash)
                    }
                }
                val bmp = flight.capturedBitmap
                val usingGenie = ctx != null && bmp != null && suction.genie.active && suction.genie.alpha > 0f
                if (usingGenie) {
                    appAlpha.field.setFloat(window, 0f)
                    flight.clearBlur()
                    val blurPx = if (flight.intensity > 0) ((1f - phase.coerceIn(0f, 1f)) * 12f * (flight.intensity / 100f)) else 0f
                    genieOverlay.showFrame(ctx!!, bmp!!, suction.genie, blurPx)
                } else {
                    if (bmp != null) genieOverlay.hide()
                    val alpha = if (flight.nativeAlpha) minOf(appAlpha.field.getFloat(window), suction.appAlpha)
                        else flight.startAlpha * suction.appAlpha
                    appAlpha.field.setFloat(window, alpha)
                    val blur = blurApi
                    if (blur != null && flight.intensity > 0 && !flight.blurFailed) {
                        runCatching { blur.update(owner, flight, phase) }.onFailure {
                            flight.blurFailed = true
                            flight.clearBlur()
                            host.log(Log.WARN, "Mini-window self-blur stopped", it)
                        }
                    }
                }
            }
            return owner.takeIf {
                it in deferredCloses && (phase >= MiniWindowEntryMotion.CONTACT || !start.valid)
            }
        }
    }

    private fun finish(owner: Any, expected: Flight? = null) = synchronized(flights) {
        val current = flights[owner]
        if (expected != null && current !== expected) return@synchronized
        cancelClose(owner)
        flights.remove(owner)?.stop()
    }

    private fun cancelClose(owner: Any) {
        deferredCloses.remove(owner)?.let(handler::removeCallbacks)
    }

    private fun releaseClose(owner: Any) {
        val pending = deferredCloses.remove(owner) ?: return
        handler.removeCallbacks(pending)
        replayingClose.set(true)
        try {
            closeEvent.invoke(null, owner, *pending.args)
            host.log(Log.DEBUG, "Mini-window island handoff dispatched", null)
        } catch (error: ReflectiveOperationException) {
            host.log(Log.WARN, "Mini-window island handoff failed", error)
        } finally {
            replayingClose.remove()
        }
    }

    private fun isReturning(owner: Any): Boolean {
        val current = state.get(owner)
        return current === pullToIsland || current === interruptToIsland
    }

    private fun Array<*>.destination(property: Any): Float? {
        for (index in 0 until lastIndex step 2) {
            if (this[index] === property) return (this[index + 1] as? Number)?.toFloat()
        }
        return null
    }

    private fun property(name: String) = requireNotNull(animator.type.field(name).get(null))

    private inline fun geometry(value: (Track) -> Float) =
        MiniWindowEntryMotion.Frame(value(centerX), value(centerY), value(width), value(height), value(radius))

    private fun setTrack(config: Any, property: Any, ease: Any?) {
        val track = newSpecial.newInstance()
        setEase.invoke(track, ease)
        setSpecial.invoke(config, property, track)
    }

    private inner class Track(propertyName: String, fieldName: String) {
        val property: Any = property(propertyName)
        val field = animator.type.field(fieldName)

        fun initial(updates: Collection<*>, window: Any): Float {
            val update = findUpdate.invoke(null, updates, property)
            val value = update?.let { startValue.getDouble(animationInfo.get(it)).toFloat() }
            return value?.takeIf { it.isFinite() && it in -100_000f..100_000f } ?: field.getFloat(window)
        }
    }

    private data class Prepared(
        val owner: Any, val config: Any, val target: MiniWindowEntryMotion.Frame,
        val targetAlpha: Float, val nativeAlpha: Boolean, val duration: Float,
        val cardTilt: Boolean, val rateCurve: RateCurve,
    )

    private inner class DeferredClose(owner: Any, val args: Array<Any?>) : Runnable {
        private val owner = WeakReference(owner)

        override fun run() = synchronized(flights) {
            val controller = owner.get() ?: return@synchronized
            if (deferredCloses[controller] !== this) return@synchronized
            if (!isReturning(controller)) cancelClose(controller)
            else if (controller !in flights) releaseClose(controller)
        }
    }

    private inner class Flight(
        owner: Any, val target: MiniWindowEntryMotion.Frame, val targetAlpha: Float,
        val nativeAlpha: Boolean, val intensity: Int, val duration: Float,
        val velocity: MiniWindowEntryMotion.Velocity, val cardTilt: Boolean, val rateCurve: RateCurve,
    ) : Runnable {
        private val owner = WeakReference(owner)
        var start: MiniWindowEntryMotion.Frame? = null
        var startAlpha = 1f
        var lastFrameMs = SystemClock.uptimeMillis()
        var leash: WeakReference<SurfaceControl>? = null
        var radius = 0
        var blurFailed = false
        var captureAttempted = false
        var capturedBitmap: Bitmap? = null

        fun clearBlur() {
            val surface = leash?.get()
            leash = null
            radius = 0
            if (surface?.isValid == true) {
                runCatching { blurApi?.apply(surface, 0, updateInheritance = true) }
                    .onFailure { host.log(Log.WARN, "Could not clear mini-window self-blur", it) }
            }
        }

        fun stop() {
            handler.removeCallbacks(this)
            clearBlur()
            if (capturedBitmap != null) {
                capturedBitmap = null
                genieOverlay.hide()
            }
        }

        override fun run() = synchronized(flights) {
            val controller = owner.get()
            if (controller != null && flights[controller] === this) {
                val remaining = IDLE_TIMEOUT_MS - (SystemClock.uptimeMillis() - lastFrameMs)
                if (remaining > 0L && isReturning(controller) && handler.postDelayed(this, remaining)) {
                    return@synchronized
                }
                if (isReturning(controller)) releaseClose(controller)
                finish(controller, this)
            } else {
                stop()
            }
        }
    }

    private class BlurApi(controller: Class<*>, private val animator: Field) {
        private val context = controller.field("context")
        private val takeOver = controller.field("mTakeOverFreeFormAnimRunning")
        private val released = controller.field("takeOverFreeFormAnimReleased")
        private val task = controller.field("miuiFreeformModeTaskInfo")
        private val getLeash = task.type.getMethod("getLeash")
        private val getBounds = task.type.getMethod("getBounds")
        private val runner = controller.field("dynamicIslandFreeformAnimationRunner")
        private val remoteTarget = runner.type.field("openingTarget")
        private val remoteLeash = remoteTarget.type.field("leash")
        private val remoteBounds = runner.type.field("openingTargetBounds")
        private val remoteScale = runner.type.field("freeFormScale")
        private val animatedWidth = animator.type.field("animWidth")
        private val setRadius = SurfaceControl.Transaction::class.java.getMethod(
            "setSelfBlurRadius", SurfaceControl::class.java, Int::class.javaPrimitiveType,
        )
        private val setInheritance = SurfaceControl.Transaction::class.java.getMethod(
            "setUseParentSelfBlurExc", SurfaceControl::class.java, Boolean::class.javaPrimitiveType, Array<String>::class.java,
        )

        fun readContext(owner: Any): Context? = runCatching { context.get(owner) as? Context }.getOrNull()

        fun resolveLeash(owner: Any): Pair<SurfaceControl, Float>? {
            val width = animatedWidth.getFloat(animator.get(owner))
            val leash: SurfaceControl?
            val scale: Float
            if (takeOver.getBoolean(owner)) {
                if (released.getBoolean(owner)) return null
                val info = task.get(owner) ?: return null
                leash = getLeash.invoke(info) as? SurfaceControl
                scale = width / (getBounds.invoke(info) as Rect).width()
            } else {
                val remote = runner.get(owner) ?: return null
                val target = remoteTarget.get(remote) ?: return null
                leash = remoteLeash.get(target) as? SurfaceControl
                scale = width / (remoteBounds.get(remote) as Rect).width() * remoteScale.getFloat(remote)
            }
            if (leash?.isValid != true || !scale.isFinite() || scale <= 0f) return null
            return leash to scale
        }

        fun update(owner: Any, flight: Flight, progress: Float) {
            val resolved = resolveLeash(owner)
            if (resolved == null) {
                if (takeOver.getBoolean(owner) && released.getBoolean(owner)) {
                    flight.clearBlur()
                }
                return
            }
            val (leash, scale) = resolved
            val screenWidth = (context.get(owner) as Context).resources.displayMetrics.widthPixels
            // Clear the effect before handoff even if stock opacity has already reached zero.
            val radius = MiniWindowEntryMotion.blurRadius(progress, flight.intensity, screenWidth, scale)
            if (flight.leash?.get() !== leash) {
                flight.clearBlur()
                if (radius > 0) flight.leash = WeakReference(leash)
            }
            if (radius == flight.radius) return
            apply(leash, radius, updateInheritance = flight.radius == 0 || radius == 0)
            flight.radius = radius
            if (radius == 0) flight.leash = null
        }

        fun apply(leash: SurfaceControl, radius: Int, updateInheritance: Boolean) {
            SurfaceControl.Transaction().use { transaction ->
                if (updateInheritance) {
                    setInheritance.invoke(transaction, leash, radius > 0, BLUR_EXCLUSIONS)
                }
                setRadius.invoke(transaction, leash, radius)
                transaction.apply()
            }
        }
    }

    companion object {
        private const val WINDOW_CONTROLLER = "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController"
        private const val LINEAR = 1
        private const val MAX_FLIGHTS = 8
        private const val ARM_TIMEOUT_MS = 100L
        private const val IDLE_TIMEOUT_MS = 1500L
        private val BLUR_EXCLUSIONS = arrayOf("Miui Bottom Caption of Task", "StatusBar1", "Dim Layer for - Task", "IME-snapshot", "InputMethod")

        @JvmStatic
        fun install(host: SystemUiIslandRuntime.Host, loader: ClassLoader): MiniWindowEntryAnimationHook? =
            runCatching { MiniWindowEntryAnimationHook(host, loader).also { it.install(loader) } }
                .onFailure { host.log(Log.WARN, "Mini-window return hooks are unavailable", it) }
                .getOrNull()

        private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }
    }
}
