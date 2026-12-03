package dev.noema.cua

import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Dedicated, non-sticky foreground capture. One consent activates a single virtual display. */
class CuaProjectionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var capture: Capture? = null
    private var stopListener: AutoCloseable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val claimed = ProjectionInbox.claim(intent?.getStringExtra(ProjectionTicketExtra))
        if (claimed == null) {
            if (capture == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val ticket = claimed.ticket
        if (capture != null || !ticket.owner.eligible(ticket.binding) || !projectionNotificationsAvailable(this)) {
            ProjectionInbox.finish(ticket, CuaProjectionState.Unavailable(CuaProjectionFailure.StaleScope))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val notification = Notification.Builder(this, ProjectionChannel)
                .setSmallIcon(ticket.owner.notificationIcon)
                .setContentTitle(ticket.owner.label(R.string.cua_projection_title))
                .setContentText(ticket.owner.label(R.string.cua_projection_body))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(Notification.Action.Builder(null, ticket.owner.label(R.string.cua_overlay_stop),
                    CuaRuntime.stopPendingIntent(this, ticket.binding.sessionId)).build())
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NotificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NotificationId, notification)
            }
            val active = Capture(ticket, startId)
            capture = active
            stopListener = CuaRuntime.addStopListener { sessionId, _ ->
                if (sessionId == ticket.binding.sessionId) ticket.owner.stop(sessionId, ticket.binding.epoch)
            }
            active.start(claimed.result)
        } catch (_: RuntimeException) {
            ProjectionInbox.finish(ticket, CuaProjectionState.Unavailable(CuaProjectionFailure.Unavailable))
            capture?.cancel()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopListener?.close()
        stopListener = null
        capture?.cancel()
        capture = null
        super.onDestroy()
    }

    private inner class Capture(private val ticket: ProjectionTicket, private val startId: Int) {
        private val worker = HandlerThread("noema-single-frame").apply { start() }
        private val handler = Handler(worker.looper)
        private val closed = AtomicBoolean(false)
        private var projection: MediaProjection? = null
        private var display: VirtualDisplay? = null
        private var reader: ImageReader? = null
        private var nativeSize: Point? = null
        private var lastSampleAt: Long? = null
        private var seenOwnedWindow = false
        private var contentVisible: Boolean? = null
        private var checkingFrame = false

        private val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                fail(CuaProjectionFailure.Revoked, systemStopped = true)
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (!live() || width <= 0 || height <= 0) return
                val old = nativeSize
                nativeSize = Point(width, height)
                val output = projectionSize(width, height)
                val liveDisplay = display ?: return
                if (old == nativeSize && reader?.let { it.width == output.width && it.height == output.height } == true) return
                try {
                    val replacement = newReader(output)
                    val oldReader = reader
                    reader = replacement
                    try {
                        liveDisplay.resize(output.width, output.height, densityDpi())
                        liveDisplay.surface = replacement.surface
                    } finally {
                        oldReader?.close()
                    }
                } catch (_: RuntimeException) {
                    fail(CuaProjectionFailure.Unavailable)
                }
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                val wasVisible = contentVisible
                contentVisible = isVisible
                if (wasVisible == true && !isVisible) fail(CuaProjectionFailure.Revoked)
            }
        }

        fun start(consent: Intent) {
            handler.post {
                if (!live()) {
                    fail(CuaProjectionFailure.StaleScope)
                    return@post
                }
                try {
                    val physical = initialDisplaySize(ticket.binding.displayId)
                    val size = projectionSize(physical.x, physical.y)
                    if (Build.VERSION.SDK_INT < 34) nativeSize = physical
                    val manager = getSystemService(MediaProjectionManager::class.java) ?: error("Projection manager unavailable")
                    val media = manager.getMediaProjection(Activity.RESULT_OK, consent) ?: error("Projection unavailable")
                    projection = media
                    media.registerCallback(callback, handler)
                    if (!live()) {
                        fail(CuaProjectionFailure.StaleScope)
                        return@post
                    }
                    val images = newReader(size)
                    reader = images
                    display = ProjectionInbox.allocate(ticket) {
                        if (closed.get() || !ticket.owner.supportsTarget(ticket.binding.packageName)) null
                        else media.createVirtualDisplay("Noema single frame", size.width, size.height, densityDpi(),
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, images.surface, null, null)
                    } ?: error("Display unavailable")
                    handler.postDelayed({
                        fail(if (seenOwnedWindow) CuaProjectionFailure.Timeout else CuaProjectionFailure.NoWindow)
                    }, RequestTimeLimit)
                } catch (_: RuntimeException) {
                    fail(CuaProjectionFailure.Unavailable)
                }
            }
        }

        fun cancel() { fail(CuaProjectionFailure.Revoked) }

        private fun live(): Boolean = !closed.get() &&
            ProjectionInbox.current() === ticket &&
            ticket.owner.eligible(ticket.binding) &&
            projectionNotificationsAvailable(this@CuaProjectionService)

        private fun newReader(size: ProjectionSize): ImageReader =
            ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 2).also {
                it.setOnImageAvailableListener(::receive, handler)
            }

        private fun receive(source: ImageReader) {
            if (source !== reader || closed.get()) {
                source.latest()?.close()
                return
            }
            if (!live()) {
                fail(CuaProjectionFailure.StaleScope)
                return
            }
            if (checkingFrame) return
            val now = SystemClock.elapsedRealtime()
            if (nativeSize == null || contentVisible == false ||
                lastSampleAt?.let { now - it < 1000L } == true
            ) {
                source.latest()?.close()
                return
            }
            lastSampleAt = now
            checkingFrame = true
            main.post {
                val proof = if (!closed.get()) ticket.owner.window(ticket.binding) else null
                handler.post {
                    if (proof == null) {
                        source.latest()?.close()
                        checkingFrame = false
                    } else inspect(source, proof)
                }
            }
        }

        private fun inspect(source: ImageReader, proof: CuaProjectionWindowProof) {
            val image = source.latest()
            if (image == null) {
                checkingFrame = false
                return
            }
            image.use {
                if (source !== reader || closed.get() || contentVisible == false) {
                    checkingFrame = false
                    return
                }
                if (!live()) {
                    fail(CuaProjectionFailure.StaleScope)
                    return
                }
                val native = nativeSize ?: run {
                    checkingFrame = false
                    return
                }
                seenOwnedWindow = true
                if (!matchesGeometry(proof, native) || !ticket.owner.supportsTarget(ticket.binding.packageName)) {
                    fail(CuaProjectionFailure.UnsafeFrame)
                    return
                }
                val size = projectionSize(native.x, native.y)
                val plane = image.planes.singleOrNull()?.let {
                    if (image.width == size.width && image.height == size.height) {
                        RgbaProjectionPlane.validate(size, it.rowStride, it.pixelStride, it.buffer)
                    } else null
                }
                val masked = plane?.let(ProjectionFixtureTemplate::mask)
                if (masked == null) {
                    fail(CuaProjectionFailure.UnsafeFrame)
                    return
                }
                val png = try { encodeMaskedImage(masked, size) } catch (_: RuntimeException) { null }
                masked.fill(MaskedPixel)
                if (png == null) {
                    fail(CuaProjectionFailure.UnsafeFrame)
                    return
                }
                publishWithFreshProof(source, proof, size, png)
            }
        }

        private fun publishWithFreshProof(
            source: ImageReader, proof: CuaProjectionWindowProof, size: ProjectionSize, png: ByteArray,
        ) {
            main.post {
                val confirmed = !closed.get() && ticket.owner.window(ticket.binding) == proof
                if (!handler.post {
                    if (!confirmed || source !== reader || contentVisible == false || !live()) {
                        png.fill(0)
                        fail(CuaProjectionFailure.StaleScope)
                    } else {
                        if (!ProjectionInbox.publish(ticket, size.width, size.height, png)) png.fill(0)
                        if (closed.compareAndSet(false, true)) cleanup()
                    }
                }) png.fill(0)
            }
        }

        private fun ImageReader.latest() = try { acquireLatestImage() } catch (_: IllegalStateException) { null }

        private fun fail(reason: CuaProjectionFailure, systemStopped: Boolean = false) {
            if (!closed.compareAndSet(false, true)) return
            val cleared = ProjectionInbox.finish(ticket, CuaProjectionState.Unavailable(reason))
            if (cleared && reason == CuaProjectionFailure.Revoked) {
                main.post { ticket.owner.notifyRevoked(ticket.binding) }
            }
            handler.post { cleanup(systemStopped) }
        }

        private fun cleanup(systemStopped: Boolean = false) {
            handler.removeCallbacksAndMessages(null)
            runCatching { reader?.setOnImageAvailableListener(null, null) }
            runCatching { display?.release() }
            display = null
            runCatching { reader?.close() }
            reader = null
            projection?.let {
                runCatching { it.unregisterCallback(callback) }
                if (!systemStopped) runCatching { it.stop() }
            }
            projection = null
            worker.quitSafely()
            main.post {
                if (capture === this) {
                    capture = null
                    stopListener?.close()
                    stopListener = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
            }
        }
    }

    private fun matchesGeometry(proof: CuaProjectionWindowProof, native: Point): Boolean {
        if (proof.bounds.width != native.x || proof.bounds.height != native.y) return false
        return Build.VERSION.SDK_INT >= 34 || (proof.bounds.left == 0 && proof.bounds.top == 0)
    }

    private fun densityDpi(): Int = resources.configuration.densityDpi.coerceAtLeast(1)

    @Suppress("DEPRECATION") // Only Android 26 through 29 lack WindowMetrics.
    private fun initialDisplaySize(displayId: Int): Point {
        val screen = getSystemService(DisplayManager::class.java)?.getDisplay(displayId) ?: error("Target display unavailable")
        if (Build.VERSION.SDK_INT >= 30) {
            val context = createDisplayContext(screen).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
            val metrics = context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics ?: error("Window metrics unavailable")
            return Point(metrics.bounds.width(), metrics.bounds.height())
        }
        return Point().also(screen::getRealSize)
    }

    private fun encodeMaskedImage(pixels: IntArray, size: ProjectionSize): ByteArray? {
        val bitmap = Bitmap.createBitmap(pixels, size.width, size.height, Bitmap.Config.ARGB_8888)
        return try {
            val output = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) && output.size() <= MaxProjectionPng) {
                output.toByteArray()
            } else null
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val NotificationId = 5703
        const val RequestTimeLimit = 8_000L
    }
}
