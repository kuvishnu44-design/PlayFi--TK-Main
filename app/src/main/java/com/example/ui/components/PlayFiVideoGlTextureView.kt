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
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGL11
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface

/**
 * Hardware-accelerated OpenGL ES 2.0 video view backed by [TextureView] + `EGL10`.
 *
 * Unlike [PlayFiVideoGlSurfaceView] (`SurfaceView`), [PlayFiVideoGlTextureView] participates
 * directly in the standard Compose/View rendering hierarchy, so it renders seamlessly:
 *  - fullscreen behind transparent player controls,
 *  - inside a clipped, rounded, draggable, resizable in-app Floating Player card above
 *    opaque Home/Audio/Videos/Library screens (without obscuring floating controls), and
 *  - fullscreen inside Android Picture-in-Picture windows.
 *
 * Reuses [PlayFiVideoGlRenderer] for real-time GPU Brightness, Contrast, Saturation,
 * Vibrance, Smooth, and [VideoSizeMode] scaling. If EGL ES2 or external OES shader init
 * fails on constrained hardware/emulators, automatically falls back to direct
 * [SurfaceTexture] rendering with matrix scaling so real video frames still play.
 */
class PlayFiVideoGlTextureView(
    context: Context,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onSurfaceDestroyed: (Surface) -> Unit,
    private val onFirstFrameRendered: () -> Unit = {},
) : TextureView(context), TextureView.SurfaceTextureListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Object()

    private val renderer = PlayFiVideoGlRenderer(
        requestRenderCallback = { requestRender() },
        onSurfaceReady = onSurfaceReady,
        onSurfaceDestroyed = onSurfaceDestroyed,
        onFirstFrameRendered = onFirstFrameRendered,
    )

    private var lastColorAdjust: VideoColorAdjustState? = null
    private var lastSizeMode: VideoSizeMode? = null
    private var lastVideoWidth: Int = -1
    private var lastVideoHeight: Int = -1

    @Volatile
    private var renderThread: GlTextureThread? = null

    @Volatile
    private var directFallbackSurface: Surface? = null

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
        val changed = renderer.updateParams(
            uniforms = VideoColorShaderUniforms.fromState(colorAdjust),
            sizeMode = videoSizeMode,
            videoWidth = videoWidthPx,
            videoHeight = videoHeightPx,
        )
        if (usingDirectFallback) {
            applyDirectFallbackTransform()
        } else if (changed) {
            renderThread?.notifyParamsChanged()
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
        stopGlAndFallback()
        return true
    }

    override fun onDetachedFromWindow() {
        stopGlAndFallback()
        super.onDetachedFromWindow()
    }

    private fun startGlThread(outputTexture: SurfaceTexture, width: Int, height: Int) {
        stopGlAndFallback()
        usingDirectFallback = false
        directFirstFrameNotified = false
        val thread = GlTextureThread(
            outputTexture = outputTexture,
            initialWidth = width,
            initialHeight = height,
            initiallyPaused = paused,
            initiallySuppressed = renderSuppressed,
        )
        renderThread = thread
        thread.start()
    }

    private fun activateDirectFallback(outputTexture: SurfaceTexture) {
        Log.w(TAG, "Activating direct SurfaceTexture fallback (no GL shader)")
        mainHandler.post {
            if (!isAvailable || surfaceTexture !== outputTexture) return@post
            val surface = runCatching { Surface(outputTexture) }.getOrNull() ?: return@post
            if (!surface.isValid) {
                Log.w(TAG, "Direct fallback Surface invalid")
                runCatching { surface.release() }
                return@post
            }
            usingDirectFallback = true
            directFirstFrameNotified = false
            directFallbackSurface = surface
            applyDirectFallbackTransform()
            onSurfaceReady(surface)
        }
    }

    private fun applyDirectFallbackTransform() {
        val cw = activeContainerW.coerceAtLeast(1).toFloat()
        val ch = activeContainerH.coerceAtLeast(1).toFloat()
        val params = renderer.getCurrentParamsForTesting()
        val layout = computeVideoScaleLayout(
            videoWidth = params.videoWidth,
            videoHeight = params.videoHeight,
            containerWidth = cw,
            containerHeight = ch,
            mode = params.sizeMode,
        )
        val matrix = Matrix()
        matrix.setScale(layout.scaleX, layout.scaleY, cw * 0.5f, ch * 0.5f)
        setTransform(matrix)
    }

    private fun stopGlAndFallback() {
        val surfaceToNotify = renderer.detachFromWindowBegin()
        if (surfaceToNotify != null) {
            renderer.notifySurfaceDestroyed(surfaceToNotify)
        }
        val thread = renderThread
        renderThread = null
        if (thread != null) {
            thread.requestStop()
            if (Thread.currentThread() !== thread) {
                runCatching { thread.join(250L) }
            }
        }
        val fallback = directFallbackSurface
        directFallbackSurface = null
        usingDirectFallback = false
        directFirstFrameNotified = false
        if (fallback != null) {
            onSurfaceDestroyed(fallback)
            runCatching { fallback.release() }
        }
    }

    private inner class GlTextureThread(
        private val outputTexture: SurfaceTexture,
        initialWidth: Int,
        initialHeight: Int,
        initiallyPaused: Boolean,
        initiallySuppressed: Boolean,
    ) : Thread("PlayFi-GlTexture") {

        private var width = initialWidth.coerceAtLeast(1)
        private var height = initialHeight.coerceAtLeast(1)
        private var sizeDirty = true
        private var paramsDirty = false
        private var renderDirty = true
        private var hasPresentedSurface = false
        private var threadPaused = initiallyPaused
        private var threadSuppressed = initiallySuppressed
        private var shouldQuit = false

        private var egl: EGL10? = null
        private var eglDisplay: EGLDisplay = EGL10.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL10.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL10.EGL_NO_SURFACE

        init {
            // Thread.priority only accepts 1..10; native Process.THREAD_PRIORITY_DISPLAY (-4) is applied in run().
            priority = GL_THREAD_JAVA_PRIORITY
            isDaemon = true
        }

        fun requestRender() {
            synchronized(lock) {
                renderDirty = true
                lock.notifyAll()
            }
        }

        fun notifyParamsChanged() {
            synchronized(lock) {
                paramsDirty = true
                renderDirty = true
                lock.notifyAll()
            }
        }

        fun updateSize(newWidth: Int, newHeight: Int) {
            synchronized(lock) {
                val safeW = newWidth.coerceAtLeast(1)
                val safeH = newHeight.coerceAtLeast(1)
                if (safeW != width || safeH != height) {
                    width = safeW
                    height = safeH
                    sizeDirty = true
                }
                renderDirty = true
                lock.notifyAll()
            }
        }

        fun setPaused(paused: Boolean) {
            synchronized(lock) {
                threadPaused = paused
                if (!paused) {
                    paramsDirty = true
                    renderDirty = true
                }
                lock.notifyAll()
            }
        }

        fun setSuppressed(suppressed: Boolean) {
            synchronized(lock) {
                threadSuppressed = suppressed
                if (!suppressed) {
                    paramsDirty = true
                    renderDirty = true
                }
                lock.notifyAll()
            }
        }

        fun requestStop() {
            synchronized(lock) {
                shouldQuit = true
                lock.notifyAll()
            }
        }

        override fun run() {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
            var fallbackTriggered = false
            try {
                if (!initEgl()) {
                    Log.w(TAG, "initEgl failed; falling back to direct SurfaceTexture")
                    releaseGlAndEgl()
                    fallbackTriggered = true
                    activateDirectFallback(outputTexture)
                    return
                }
                renderer.onSurfaceCreated(null, null)
                if (!renderer.isProgramReady()) {
                    Log.w(TAG, "GL shader program not ready; falling back to direct SurfaceTexture")
                    releaseGlAndEgl()
                    fallbackTriggered = true
                    activateDirectFallback(outputTexture)
                    return
                }

                while (true) {
                    var doSize = false
                    var doParams = false
                    var suppressedNow = false
                    var curW = 1
                    var curH = 1
                    synchronized(lock) {
                        while (!shouldQuit && (threadPaused || (!renderDirty && !sizeDirty && !paramsDirty))) {
                            try {
                                lock.wait()
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                        if (shouldQuit) break
                        suppressedNow = threadSuppressed
                        if (!suppressedNow) {
                            doSize = sizeDirty
                            sizeDirty = false
                            doParams = paramsDirty
                            paramsDirty = false
                        }
                        curW = width
                        curH = height
                        renderDirty = false
                    }

                    val latchedNewFrame = renderer.drainPendingFrameOnly()
                    if (suppressedNow) {
                        // Drain SurfaceTexture without GL shader draws or eglSwapBuffers so MediaCodec never stalls
                        // while AudioFxScreen covers the video surface.
                        continue
                    }
                    if (!latchedNewFrame && !doSize && !doParams && hasPresentedSurface) {
                        // Avoid redundant GL draw + blocking eglSwapBuffers vsync stall when frame was already latched.
                        continue
                    }

                    if (doSize) {
                        renderer.onSurfaceChangedDirect(curW, curH)
                    }
                    renderer.drawCurrentFrame()
                    val display = eglDisplay
                    val surface = eglSurface
                    val localEgl = egl
                    if (localEgl != null &&
                        display != EGL10.EGL_NO_DISPLAY &&
                        surface != EGL10.EGL_NO_SURFACE
                    ) {
                        val swapped = localEgl.eglSwapBuffers(display, surface)
                        if (swapped) {
                            hasPresentedSurface = true
                        } else {
                            val err = localEgl.eglGetError()
                            Log.w(TAG, "eglSwapBuffers failed err=0x${err.toString(16)}")
                            if (err == EGL11.EGL_CONTEXT_LOST) {
                                Log.w(TAG, "EGL_CONTEXT_LOST during eglSwapBuffers; switching to direct SurfaceTexture fallback")
                                releaseGlAndEgl()
                                fallbackTriggered = true
                                activateDirectFallback(outputTexture)
                                return
                            }
                        }
                    }
                }
            } catch (err: Throwable) {
                Log.e(TAG, "GlTextureThread failed: ${err.message}", err)
                if (!fallbackTriggered && !shouldQuit) {
                    releaseGlAndEgl()
                    fallbackTriggered = true
                    activateDirectFallback(outputTexture)
                    return
                }
            } finally {
                if (!fallbackTriggered) {
                    releaseGlAndEgl()
                }
            }
        }

        private fun initEgl(): Boolean {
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

        private fun releaseGlAndEgl() {
            val surfaceToNotify = renderer.detachFromWindowBegin()
            if (surfaceToNotify != null) {
                mainHandler.post { renderer.notifySurfaceDestroyed(surfaceToNotify) }
            }
            renderer.releaseGlObjectsOnGlThread()
            renderer.releaseSurfaceAfterGlThreadStopped()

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
    }
}
