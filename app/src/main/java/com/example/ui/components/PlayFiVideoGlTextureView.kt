package com.example.ui.components

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import android.view.TextureView
import com.example.model.VideoColorAdjustState
import com.example.model.VideoSizeMode
import com.example.model.computeVideoScaleLayout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGL11
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface

/**
 * Hardware-accelerated OpenGL ES 2.0 video view backed by [TextureView] + `EGL10`.
 *
 * Lifecycle & thread-safety guarantees:
 *  - Every [GlTextureThread] session owns its own isolated [PlayFiVideoGlRenderer], monitor lock,
 *    and generation [sessionId]. A slow/stalled outgoing GL thread can NEVER corrupt or wipe out
 *    a newly started GL thread's shaders, OES texture, `SurfaceTexture`, `Surface`, or `HandlerThread`.
 *  - [onSurfaceTextureDestroyed] transfers ownership of the outgoing [SurfaceTexture] to the GL
 *    thread (returning `false`) so Android never destroys the native window while `eglSwapBuffers`
 *    is active. The UI thread never blocks on `Thread.join()`.
 *  - Before the GL thread releases the decoder [Surface], the main thread notifies
 *    [onSurfaceDestroyed] so ExoPlayer clears the video surface cleanly while the GL thread briefly
 *    drains trailing buffers so `MediaCodec` cannot deadlock.
 *  - Non-recoverable EGL errors (`EGL_CONTEXT_LOST`, `EGL_BAD_SURFACE`, `EGL_BAD_NATIVE_WINDOW`,
 *    `EGL_BAD_ALLOC`) or repeated swap failures cleanly release EGL and switch to the direct
 *    [SurfaceTexture] fallback instead of spinning or freezing.
 */
class PlayFiVideoGlTextureView(
    context: Context,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onSurfaceDestroyed: (Surface) -> Unit,
    private val onFirstFrameRendered: () -> Unit = {},
) : TextureView(context), TextureView.SurfaceTextureListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionSeq = AtomicLong(0L)

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var lastColorAdjust: VideoColorAdjustState = VideoColorAdjustState()

    @Volatile
    private var lastSizeMode: VideoSizeMode = VideoSizeMode.FIT

    @Volatile
    private var lastVideoWidth: Int = 0

    @Volatile
    private var lastVideoHeight: Int = 0

    @Volatile
    private var renderThread: GlTextureThread? = null

    @Volatile
    private var directFallbackSurface: Surface? = null

    @Volatile
    private var directFallbackSessionId: Long = 0L

    @Volatile
    private var usingDirectFallback: Boolean = false

    @Volatile
    private var directFirstFrameNotified: Boolean = false

    @Volatile
    private var paused: Boolean = false

    @Volatile
    private var renderSuppressed: Boolean = false

    private var activeContainerW: Int = 0
    private var activeContainerH: Int = 0

    init {
        // Keep isOpaque consistently false to match EGL_ALPHA_SIZE=8 config across
        // FULLSCREEN <-> FLOATING <-> PIP transitions without mid-stream layer reconfig stalls.
        isOpaque = false
        surfaceTextureListener = this
    }

    fun updateRenderParams(
        colorAdjust: VideoColorAdjustState,
        videoSizeMode: VideoSizeMode,
        videoWidthPx: Int,
        videoHeightPx: Int,
    ) {
        if (lastColorAdjust == colorAdjust &&
            lastSizeMode == videoSizeMode &&
            lastVideoWidth == videoWidthPx &&
            lastVideoHeight == videoHeightPx
        ) {
            return
        }
        lastColorAdjust = colorAdjust
        lastSizeMode = videoSizeMode
        lastVideoWidth = videoWidthPx
        lastVideoHeight = videoHeightPx
        if (usingDirectFallback) {
            applyDirectFallbackTransform()
        } else {
            renderThread?.updateParams(
                uniforms = VideoColorShaderUniforms.fromState(colorAdjust),
                sizeMode = videoSizeMode,
                videoWidth = videoWidthPx,
                videoHeight = videoHeightPx,
            )
        }
    }

    fun requestRender() {
        renderThread?.requestRender()
    }

    fun onPause() {
        paused = true
        renderThread?.setPaused(true)
    }

    fun setRenderSuppressed(suppressed: Boolean) {
        if (renderSuppressed == suppressed) return
        renderSuppressed = suppressed
        renderThread?.setSuppressed(suppressed)
        if (!suppressed) {
            requestRender()
        }
    }

    fun onResume() {
        paused = false
        renderThread?.setPaused(false)
        if (!renderSuppressed) {
            requestRender()
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        activeContainerW = width.coerceAtLeast(1)
        activeContainerH = height.coerceAtLeast(1)
        startGlThread(surface, activeContainerW, activeContainerH)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        activeContainerW = width.coerceAtLeast(1)
        activeContainerH = height.coerceAtLeast(1)
        if (usingDirectFallback) {
            applyDirectFallbackTransform()
        } else {
            renderThread?.updateSize(activeContainerW, activeContainerH)
        }
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (usingDirectFallback && !directFirstFrameNotified) {
            directFirstFrameNotified = true
            onFirstFrameRendered()
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        val handedOffToGlThread = stopGlAndFallback(transferOutputTexture = true, destroyingTexture = surface)
        // Return false when the GL thread owns `surface` so Android never destroys the native
        // window while eglSwapBuffers is active; the GL thread calls surface.release() after EGL teardown.
        return !handedOffToGlThread
    }

    override fun onDetachedFromWindow() {
        stopGlAndFallback(transferOutputTexture = false, destroyingTexture = null)
        super.onDetachedFromWindow()
    }

    private fun startGlThread(outputTexture: SurfaceTexture, width: Int, height: Int) {
        stopGlAndFallback(transferOutputTexture = false, destroyingTexture = null)
        val sessionId = sessionSeq.incrementAndGet()
        activeSessionId = sessionId
        usingDirectFallback = false
        directFirstFrameNotified = false

        val thread = GlTextureThread(
            sessionId = sessionId,
            outputTexture = outputTexture,
            initialWidth = width,
            initialHeight = height,
            initiallyPaused = paused,
            initiallySuppressed = renderSuppressed,
            initialUniforms = VideoColorShaderUniforms.fromState(lastColorAdjust),
            initialSizeMode = lastSizeMode,
            initialVideoWidth = lastVideoWidth,
            initialVideoHeight = lastVideoHeight,
        )
        renderThread = thread
        thread.start()
    }

    private fun activateDirectFallback(outputTexture: SurfaceTexture, sessionId: Long) {
        Log.w(TAG, "Activating direct SurfaceTexture fallback (session=$sessionId)")
        mainHandler.post {
            if (sessionId != activeSessionId) return@post
            if (!isAvailable || surfaceTexture !== outputTexture) return@post
            val surface = runCatching { Surface(outputTexture) }.getOrNull() ?: return@post
            if (!surface.isValid) {
                Log.w(TAG, "Direct fallback Surface invalid")
                runCatching { surface.release() }
                return@post
            }
            if (directFallbackSurface != null) {
                val old = directFallbackSurface
                directFallbackSurface = null
                if (old != null) {
                    onSurfaceDestroyed(old)
                    runCatching { old.release() }
                }
            }
            usingDirectFallback = true
            directFirstFrameNotified = false
            directFallbackSessionId = sessionId
            directFallbackSurface = surface
            applyDirectFallbackTransform()
            onSurfaceReady(surface)
        }
    }

    private fun applyDirectFallbackTransform() {
        val cw = activeContainerW.coerceAtLeast(1).toFloat()
        val ch = activeContainerH.coerceAtLeast(1).toFloat()
        val layout = computeVideoScaleLayout(
            videoWidth = lastVideoWidth,
            videoHeight = lastVideoHeight,
            containerWidth = cw,
            containerHeight = ch,
            mode = lastSizeMode,
        )
        val matrix = Matrix()
        matrix.setScale(layout.scaleX, layout.scaleY, cw * 0.5f, ch * 0.5f)
        setTransform(matrix)
    }

    /**
     * Stops the current session cleanly without blocking the UI thread on `Thread.join()`.
     *
     * @return `true` if ownership of [destroyingTexture] was handed off to the outgoing GL thread
     * (caller must return `false` from [onSurfaceTextureDestroyed] so Android does not release it early).
     */
    private fun stopGlAndFallback(
        transferOutputTexture: Boolean,
        destroyingTexture: SurfaceTexture?,
    ): Boolean {
        activeSessionId = sessionSeq.incrementAndGet()

        val thread = renderThread
        renderThread = null
        var handedOff = false
        if (thread != null) {
            val shouldTransfer = transferOutputTexture && destroyingTexture != null && thread.ownsTexture(destroyingTexture)
            if (shouldTransfer) {
                handedOff = thread.claimOutputTextureRelease()
            }
            thread.requestStop()
            val surfaceToNotify = thread.detachSurfaceForMainThread()
            if (surfaceToNotify != null && thread.markSurfaceDestroyedNotified()) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    onSurfaceDestroyed(surfaceToNotify)
                } else {
                    mainHandler.post { onSurfaceDestroyed(surfaceToNotify) }
                }
            }
            // Mark decoder detached after ExoPlayer has had clearVideoSurface called synchronously
            // on the main thread (or immediately if queued).
            thread.markDecoderDetached()
        }

        val fallback = directFallbackSurface
        directFallbackSurface = null
        directFallbackSessionId = 0L
        usingDirectFallback = false
        directFirstFrameNotified = false
        if (fallback != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onSurfaceDestroyed(fallback)
                runCatching { fallback.release() }
            } else {
                mainHandler.post {
                    onSurfaceDestroyed(fallback)
                    runCatching { fallback.release() }
                }
            }
        }
        return handedOff
    }

    private inner class GlTextureThread(
        private val sessionId: Long,
        private val outputTexture: SurfaceTexture,
        initialWidth: Int,
        initialHeight: Int,
        initiallyPaused: Boolean,
        initiallySuppressed: Boolean,
        initialUniforms: VideoColorShaderUniforms,
        initialSizeMode: VideoSizeMode,
        initialVideoWidth: Int,
        initialVideoHeight: Int,
    ) : Thread("PlayFi-GlTex-$sessionId") {

        private val sessionLock = Object()
        private val destroyNotified = AtomicBoolean(false)
        private val releaseOutputTextureOnExit = AtomicBoolean(false)

        private val sessionRenderer = PlayFiVideoGlRenderer(
            requestRenderCallback = { requestRender() },
            onSurfaceReady = { surface ->
                if (sessionId == activeSessionId && !shouldQuit && surface.isValid) {
                    onSurfaceReady(surface)
                } else {
                    Log.d(TAG, "Ignoring stale onSurfaceReady (session=$sessionId active=$activeSessionId)")
                }
            },
            onSurfaceDestroyed = { surface ->
                if (destroyNotified.compareAndSet(false, true)) {
                    onSurfaceDestroyed(surface)
                }
            },
            onFirstFrameRendered = {
                if (sessionId == activeSessionId && !shouldQuit) {
                    onFirstFrameRendered()
                }
            },
        )

        private var width = initialWidth.coerceAtLeast(1)
        private var height = initialHeight.coerceAtLeast(1)
        private var sizeDirty = true
        private var paramsDirty = false
        private var renderDirty = true
        private var hasPresentedSurface = false
        private var threadPaused = initiallyPaused
        private var threadSuppressed = initiallySuppressed
        @Volatile
        private var shouldQuit = false
        private var decoderDetached = false
        private var consecutiveSwapFailures = 0

        @Volatile
        private var eglSessionActive = false
        private var eglSession: EglSession? = null

        init {
            sessionRenderer.updateParams(
                uniforms = initialUniforms,
                sizeMode = initialSizeMode,
                videoWidth = initialVideoWidth,
                videoHeight = initialVideoHeight,
            )
            priority = GL_THREAD_JAVA_PRIORITY
            isDaemon = true
        }

        fun ownsTexture(candidate: SurfaceTexture): Boolean = candidate === outputTexture

        fun claimOutputTextureRelease(): Boolean {
            synchronized(sessionLock) {
                if (!isAlive && !eglSessionActive) {
                    return false
                }
                releaseOutputTextureOnExit.set(true)
                return true
            }
        }

        fun detachSurfaceForMainThread(): Surface? = sessionRenderer.detachFromWindowBegin()

        fun markSurfaceDestroyedNotified(): Boolean = destroyNotified.compareAndSet(false, true)

        fun markDecoderDetached() {
            synchronized(sessionLock) {
                decoderDetached = true
                sessionLock.notifyAll()
            }
        }

        fun requestRender() {
            synchronized(sessionLock) {
                if (shouldQuit) return
                renderDirty = true
                sessionLock.notifyAll()
            }
        }

        fun updateParams(
            uniforms: VideoColorShaderUniforms,
            sizeMode: VideoSizeMode,
            videoWidth: Int,
            videoHeight: Int,
        ) {
            val changed = sessionRenderer.updateParams(uniforms, sizeMode, videoWidth, videoHeight)
            if (!changed) return
            synchronized(sessionLock) {
                if (shouldQuit) return
                paramsDirty = true
                renderDirty = true
                sessionLock.notifyAll()
            }
        }

        fun updateSize(newWidth: Int, newHeight: Int) {
            synchronized(sessionLock) {
                if (shouldQuit) return
                val safeW = newWidth.coerceAtLeast(1)
                val safeH = newHeight.coerceAtLeast(1)
                if (safeW != width || safeH != height) {
                    width = safeW
                    height = safeH
                    sizeDirty = true
                }
                renderDirty = true
                sessionLock.notifyAll()
            }
        }

        fun setPaused(paused: Boolean) {
            synchronized(sessionLock) {
                threadPaused = paused
                if (!paused) {
                    paramsDirty = true
                    renderDirty = true
                }
                sessionLock.notifyAll()
            }
        }

        fun setSuppressed(suppressed: Boolean) {
            synchronized(sessionLock) {
                threadSuppressed = suppressed
                if (!suppressed) {
                    paramsDirty = true
                    renderDirty = true
                }
                sessionLock.notifyAll()
            }
        }

        fun requestStop() {
            synchronized(sessionLock) {
                shouldQuit = true
                sessionLock.notifyAll()
            }
        }

        override fun run() {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
            var fallbackTriggered = false
            try {
                if (shouldQuit || sessionId != activeSessionId) {
                    return
                }
                val session = try {
                    EglSession()
                } catch (err: Throwable) {
                    Log.w(TAG, "EGL unavailable (session=$sessionId): ${err.message}")
                    null
                }
                eglSession = session
                eglSessionActive = session != null
                if (session == null || !session.init(outputTexture)) {
                    Log.w(TAG, "initEgl failed (session=$sessionId); falling back to direct SurfaceTexture")
                    releaseGlAndEgl(keepOutputTextureAlive = true)
                    if (!shouldQuit && sessionId == activeSessionId) {
                        fallbackTriggered = true
                        activateDirectFallback(outputTexture, sessionId)
                    }
                    return
                }
                sessionRenderer.onSurfaceCreated(null, null)
                if (!sessionRenderer.isProgramReady()) {
                    Log.w(TAG, "GL shader program not ready (session=$sessionId); falling back to direct SurfaceTexture")
                    releaseGlAndEgl(keepOutputTextureAlive = true)
                    if (!shouldQuit && sessionId == activeSessionId) {
                        fallbackTriggered = true
                        activateDirectFallback(outputTexture, sessionId)
                    }
                    return
                }

                while (true) {
                    var doSize = false
                    var doParams = false
                    var suppressedNow = false
                    var pausedNow = false
                    var curW = 1
                    var curH = 1
                    synchronized(sessionLock) {
                        while (!shouldQuit &&
                            !renderDirty &&
                            !sizeDirty &&
                            !paramsDirty
                        ) {
                            try {
                                sessionLock.wait()
                            } catch (_: InterruptedException) {
                                if (shouldQuit) break
                            }
                        }
                        if (shouldQuit) break
                        pausedNow = threadPaused
                        suppressedNow = threadSuppressed
                        if (!pausedNow && !suppressedNow) {
                            doSize = sizeDirty
                            sizeDirty = false
                            doParams = paramsDirty
                            paramsDirty = false
                        }
                        curW = width
                        curH = height
                        renderDirty = false
                    }

                    // Always drain pending SurfaceTexture buffers (even while suppressed or paused)
                    // so MediaCodec's BufferQueue never stalls mid-stream or on resume.
                    val latchedNewFrame = sessionRenderer.drainPendingFrameOnly()
                    if (pausedNow || suppressedNow) {
                        continue
                    }
                    if (!latchedNewFrame && !doSize && !doParams && hasPresentedSurface) {
                        continue
                    }

                    if (doSize) {
                        sessionRenderer.onSurfaceChangedDirect(curW, curH)
                    }
                    sessionRenderer.drawCurrentFrame()
                    val swapResult = session.swapBuffers()
                    if (swapResult == SwapResult.OK) {
                        hasPresentedSurface = true
                        consecutiveSwapFailures = 0
                    } else if (swapResult != SwapResult.SKIPPED) {
                        consecutiveSwapFailures++
                        Log.w(TAG, "eglSwapBuffers failed result=$swapResult streak=$consecutiveSwapFailures session=$sessionId")
                        if (swapResult == SwapResult.FATAL || consecutiveSwapFailures >= MAX_CONSECUTIVE_SWAP_FAILURES) {
                            Log.w(TAG, "Unrecoverable EGL error; switching to direct SurfaceTexture fallback (session=$sessionId)")
                            releaseGlAndEgl(keepOutputTextureAlive = true)
                            if (!shouldQuit && sessionId == activeSessionId) {
                                fallbackTriggered = true
                                activateDirectFallback(outputTexture, sessionId)
                            }
                            return
                        }
                    }
                }
            } catch (err: Throwable) {
                Log.e(TAG, "GlTextureThread failed (session=$sessionId): ${err.message}", err)
                if (!fallbackTriggered && !shouldQuit && sessionId == activeSessionId) {
                    releaseGlAndEgl(keepOutputTextureAlive = true)
                    fallbackTriggered = true
                    activateDirectFallback(outputTexture, sessionId)
                    return
                }
            } finally {
                // Ensure trailing frames cannot deadlock ExoPlayer.clearVideoSurface() before EGL teardown.
                if (!fallbackTriggered) {
                    waitBrieflyForDecoderDetach()
                    releaseGlAndEgl(keepOutputTextureAlive = false)
                } else if (releaseOutputTextureOnExit.get()) {
                    // Fallback was triggered but surface texture is now owned by us due to destruction during startup.
                    runCatching { outputTexture.release() }
                }
            }
        }

        private fun waitBrieflyForDecoderDetach() {
            val deadlineNs = System.nanoTime() + DECODER_DETACH_WAIT_NS
            while (true) {
                val detachedNow = synchronized(sessionLock) {
                    if (decoderDetached) return@synchronized true
                    val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) return@synchronized true
                    try {
                        sessionLock.wait(remainingMs.coerceAtMost(16L))
                    } catch (_: InterruptedException) {
                        return@synchronized true
                    }
                    decoderDetached
                }
                if (detachedNow) break
                sessionRenderer.drainPendingFrameOnly()
            }
        }

        private fun releaseGlAndEgl(keepOutputTextureAlive: Boolean) {
            val surfaceToNotify = sessionRenderer.detachFromWindowBegin()
            if (surfaceToNotify != null && destroyNotified.compareAndSet(false, true)) {
                mainHandler.post { onSurfaceDestroyed(surfaceToNotify) }
            }
            sessionRenderer.releaseGlObjectsOnGlThread()
            sessionRenderer.releaseSurfaceAfterGlThreadStopped()

            eglSession?.release()
            eglSession = null
            eglSessionActive = false

            if (!keepOutputTextureAlive && releaseOutputTextureOnExit.compareAndSet(true, false)) {
                runCatching { outputTexture.release() }
            }
        }
    }

    private enum class SwapResult { OK, SKIPPED, TRANSIENT_ERROR, FATAL }

    private class EglSession {
        private var egl: EGL10? = null
        private var eglDisplay: EGLDisplay = EGL10.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL10.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL10.EGL_NO_SURFACE

        fun init(outputTexture: SurfaceTexture): Boolean {
            val localEgl = EGLContext.getEGL() as? EGL10 ?: return false
            egl = localEgl

            val display = localEgl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
            if (display == null || display == EGL10.EGL_NO_DISPLAY) return false
            eglDisplay = display

            val version = IntArray(2)
            if (!localEgl.eglInitialize(display, version)) return false

            val configAttribs = intArrayOf(
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 0,
                EGL10.EGL_STENCIL_SIZE, 0,
                EGL10.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!localEgl.eglChooseConfig(display, configAttribs, configs, 1, numConfigs) ||
                numConfigs[0] <= 0
            ) {
                return false
            }
            val eglConfig = configs[0] ?: return false

            val contextAttribs = intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE)
            val context = localEgl.eglCreateContext(display, eglConfig, EGL10.EGL_NO_CONTEXT, contextAttribs)
            if (context == null || context == EGL10.EGL_NO_CONTEXT) return false
            eglContext = context

            val surface = localEgl.eglCreateWindowSurface(display, eglConfig, outputTexture, null)
            if (surface == null || surface == EGL10.EGL_NO_SURFACE) return false
            eglSurface = surface

            return localEgl.eglMakeCurrent(display, surface, surface, context)
        }

        fun swapBuffers(): SwapResult {
            val localEgl = egl ?: return SwapResult.SKIPPED
            val display = eglDisplay
            val surface = eglSurface
            if (display == EGL10.EGL_NO_DISPLAY || surface == EGL10.EGL_NO_SURFACE) {
                return SwapResult.SKIPPED
            }
            return if (localEgl.eglSwapBuffers(display, surface)) {
                SwapResult.OK
            } else {
                val err = localEgl.eglGetError()
                Log.w(TAG, "eglSwapBuffers error=0x${err.toString(16)}")
                val fatal = err == EGL11.EGL_CONTEXT_LOST ||
                    err == EGL10.EGL_BAD_SURFACE ||
                    err == EGL10.EGL_BAD_NATIVE_WINDOW ||
                    err == EGL10.EGL_BAD_ALLOC
                if (fatal) SwapResult.FATAL else SwapResult.TRANSIENT_ERROR
            }
        }

        fun release() {
            val localEgl = egl
            val display = eglDisplay
            if (localEgl != null && display != EGL10.EGL_NO_DISPLAY) {
                runCatching {
                    localEgl.eglMakeCurrent(
                        display,
                        EGL10.EGL_NO_SURFACE,
                        EGL10.EGL_NO_SURFACE,
                        EGL10.EGL_NO_CONTEXT,
                    )
                }
                if (eglSurface != EGL10.EGL_NO_SURFACE) {
                    runCatching { localEgl.eglDestroySurface(display, eglSurface) }
                }
                if (eglContext != EGL10.EGL_NO_CONTEXT) {
                    runCatching { localEgl.eglDestroyContext(display, eglContext) }
                }
                // Do NOT call eglTerminate on EGL_DEFAULT_DISPLAY: it is shared process-wide with HWUI/Compose.
            }
            eglSurface = EGL10.EGL_NO_SURFACE
            eglContext = EGL10.EGL_NO_CONTEXT
            eglDisplay = EGL10.EGL_NO_DISPLAY
            egl = null
        }
    }

    companion object {
        private const val TAG = "PlayFiVideo"
        internal const val GL_THREAD_JAVA_PRIORITY = Thread.NORM_PRIORITY + 2
        private const val EGL_CONTEXT_CLIENT_VERSION = 0x3098
        private const val EGL_OPENGL_ES2_BIT = 4
        private const val MAX_CONSECUTIVE_SWAP_FAILURES = 3
        private const val DECODER_DETACH_WAIT_NS = 350_000_000L
    }
}
