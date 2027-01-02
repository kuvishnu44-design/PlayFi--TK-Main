package com.example.ui.components

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.view.Surface
import com.example.model.VideoColorAdjustState
import com.example.model.VideoSizeMode
import com.example.model.computeVideoScaleLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Normalized GPU uniform parameters mapped from [VideoColorAdjustState].
 * Exposed as a pure Kotlin data class so all shader math and value boundaries
 * can be verified deterministically in JVM unit tests.
 */
data class VideoColorShaderUniforms(
    val brightness: Float = 0f,   // -1f .. +1f (0f = original)
    val contrast: Float = 1f,     //  0f ..  2f (1f = original)
    val saturation: Float = 1f,   //  0f ..  2f (1f = original, 0f = grayscale)
    val vibrance: Float = 0f,     // -1f .. +1f (0f = original, selective chroma)
    val smooth: Float = 0f,       //  0f ..  1f (0f = off)
) {
    val isIdentity: Boolean
        get() = brightness == 0f &&
            contrast == 1f &&
            saturation == 1f &&
            vibrance == 0f &&
            smooth == 0f

    companion object {
        fun fromState(state: VideoColorAdjustState): VideoColorShaderUniforms {
            val brightness = if (state.brightnessEnabled) {
                (state.brightness / 100f).coerceIn(-1f, 1f)
            } else {
                0f
            }
            val contrast = if (state.contrastEnabled) {
                (state.contrast / 100f).coerceIn(0f, 2f)
            } else {
                1f
            }
            val saturation = if (state.saturationEnabled) {
                (state.saturation / 100f).coerceIn(0f, 2f)
            } else {
                1f
            }
            val vibrance = if (state.vibranceEnabled) {
                (state.vibrance / 100f).coerceIn(-1f, 1f)
            } else {
                0f
            }
            val smooth = if (state.smoothEnabled) {
                (state.smooth / 100f).coerceIn(0f, 1f)
            } else {
                0f
            }
            return VideoColorShaderUniforms(
                brightness = brightness,
                contrast = contrast,
                saturation = saturation,
                vibrance = vibrance,
                smooth = smooth,
            )
        }
    }
}

/**
 * Pure Kotlin CPU reference implementation matching the OpenGL ES fragment shader
 * pixel transform pixel-for-pixel (excluding spatial smoothing). Used by unit tests
 * to verify exact monotonicity, grayscale, contrast range, and selective vibrance.
 */
object VideoColorShaderReference {
    fun processRgb(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        uniforms: VideoColorShaderUniforms,
    ): FloatArray {
        var r = rIn.coerceIn(0f, 1f)
        var g = gIn.coerceIn(0f, 1f)
        var b = bIn.coerceIn(0f, 1f)

        // 1. Brightness (-1..+1): smooth non-clipping tonal lift/dimming, exact identity at 0
        if (uniforms.brightness > 0.0001f) {
            val br = uniforms.brightness
            val exp = 1f + br * 1.6f
            val lift = br * 0.18f
            r = 1f - (1f - r).coerceAtLeast(0.0001f).pow(exp) + lift
            g = 1f - (1f - g).coerceAtLeast(0.0001f).pow(exp) + lift
            b = 1f - (1f - b).coerceAtLeast(0.0001f).pow(exp) + lift
        } else if (uniforms.brightness < -0.0001f) {
            val br = uniforms.brightness
            val exp = 1f - br * 1.4f
            val gain = 1f + br * 0.45f
            r = r.coerceAtLeast(0.0001f).pow(exp) * gain
            g = g.coerceAtLeast(0.0001f).pow(exp) * gain
            b = b.coerceAtLeast(0.0001f).pow(exp) * gain
        }
        r = r.coerceIn(0f, 1f)
        g = g.coerceIn(0f, 1f)
        b = b.coerceIn(0f, 1f)

        // 2. Contrast (0..2 around 0.5 pivot; 0 = flat mid-gray, 1 = original, 2 = high contrast)
        val c = uniforms.contrast
        r = ((r - 0.5f) * c + 0.5f).coerceIn(0f, 1f)
        g = ((g - 0.5f) * c + 0.5f).coerceIn(0f, 1f)
        b = ((b - 0.5f) * c + 0.5f).coerceIn(0f, 1f)

        // 3. Saturation (0..2 using Rec.709 luminance; 0 = grayscale, 1 = original, 2 = max)
        val luma1 = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val sat = uniforms.saturation
        r = (luma1 + (r - luma1) * sat).coerceIn(0f, 1f)
        g = (luma1 + (g - luma1) * sat).coerceIn(0f, 1f)
        b = (luma1 + (b - luma1) * sat).coerceIn(0f, 1f)

        // 4. Vibrance (-1..+1): selective chroma boost for muted colours, selective cut for negative
        val vib = uniforms.vibrance
        if (kotlin.math.abs(vib) > 0.0001f) {
            val luma2 = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val chroma = (maxC - minC).coerceIn(0f, 1f)
            val vibScale = if (vib >= 0f) {
                val skinGuard = 1f - 0.30f * ((r - max(g, b)) * 2f).coerceIn(0f, 1f)
                1f + vib * 1.35f * (1f - chroma) * skinGuard
            } else {
                1f + vib * (0.35f + 0.65f * (1f - chroma))
            }
            r = (luma2 + (r - luma2) * vibScale).coerceIn(0f, 1f)
            g = (luma2 + (g - luma2) * vibScale).coerceIn(0f, 1f)
            b = (luma2 + (b - luma2) * vibScale).coerceIn(0f, 1f)
        }

        return floatArrayOf(r, g, b)
    }
}

/**
 * Hardware-accelerated OpenGL ES 2.0 video surface view backed by [SurfaceTexture]
 * (`GL_TEXTURE_EXTERNAL_OES`). Decoded frames from [android.media.MediaPlayer] are
 * processed directly on the GPU in real time for Brightness, Saturation, Contrast,
 * Vibrance, Smooth, and [VideoSizeMode] aspect scaling without altering audio or timing.
 */
class PlayFiVideoGlSurfaceView(
    context: Context,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: (Surface) -> Unit,
) : GLSurfaceView(context) {

    private val renderer: PlayFiVideoGlRenderer
    private var lastColorAdjust: VideoColorAdjustState? = null
    private var lastSizeMode: VideoSizeMode? = null
    private var lastVideoWidth: Int = -1
    private var lastVideoHeight: Int = -1

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        renderer = PlayFiVideoGlRenderer(
            requestRenderCallback = { requestRender() },
            onSurfaceReady = onSurfaceReady,
            onSurfaceDestroyed = onSurfaceDestroyed,
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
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
        if (changed) {
            requestRender()
        }
    }

    override fun onDetachedFromWindow() {
        val surfaceToNotify = renderer.detachFromWindowBegin()
        if (surfaceToNotify != null) {
            renderer.notifySurfaceDestroyed(surfaceToNotify)
        }
        queueEvent {
            renderer.releaseGlObjectsOnGlThread()
        }
        super.onDetachedFromWindow()
        renderer.releaseSurfaceAfterGlThreadStopped()
    }
}

internal data class GlRenderParams(
    val uniforms: VideoColorShaderUniforms = VideoColorShaderUniforms(),
    val sizeMode: VideoSizeMode = VideoSizeMode.FIT,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
)

internal class PlayFiVideoGlRenderer(
    private val requestRenderCallback: () -> Unit,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onSurfaceDestroyed: (Surface) -> Unit,
    private val onFirstFrameRendered: () -> Unit = {},
) : GLSurfaceView.Renderer {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingFrames = AtomicInteger(0)
    private val surfaceLock = Any()
    private val frameThreadLock = Any()
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null

    @Volatile
    private var renderParams = GlRenderParams()

    private var viewWidth = 0
    private var viewHeight = 0

    private var programId = 0
    private var identityProgramId = 0
    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var videoSurface: Surface? = null
    private var pendingReleaseSurface: Surface? = null
    private var pendingReleaseSt: SurfaceTexture? = null
    private var hasReceivedFrame = false
    private var notifiedFirstFrame = false

    fun isProgramReady(): Boolean = programId != 0 && oesTextureId != 0

    fun hasRenderedFirstFrame(): Boolean = hasReceivedFrame

    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uTexMatrixLoc = -1
    private var uScaleLoc = -1
    private var uTextureLoc = -1
    private var uBrightnessLoc = -1
    private var uContrastLoc = -1
    private var uSaturationLoc = -1
    private var uVibranceLoc = -1
    private var uSmoothLoc = -1
    private var uTexelStepLoc = -1

    private var idAPositionLoc = -1
    private var idATexCoordLoc = -1
    private var idUTexMatrixLoc = -1
    private var idUScaleLoc = -1
    private var idUTextureLoc = -1

    private val texMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val deleteTexScratch = IntArray(1)
    private var lastLayoutVideoW = -1
    private var lastLayoutVideoH = -1
    private var lastLayoutViewW = -1
    private var lastLayoutViewH = -1
    private var lastLayoutMode: VideoSizeMode? = null
    private var cachedScaleX = 1f
    private var cachedScaleY = 1f

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_VERTICES)
            position(0)
        }

    private val texCoordBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_TEX_COORDS)
            position(0)
        }

    private fun ensureFrameHandler(): Handler {
        synchronized(frameThreadLock) {
            val existing = frameThread
            val existingHandler = frameHandler
            if (existing != null && existing.isAlive && existingHandler != null) {
                return existingHandler
            }
            val thread = HandlerThread("PlayFi-VideoFrames", Process.THREAD_PRIORITY_DISPLAY).apply {
                isDaemon = true
                start()
            }
            val handler = Handler(thread.looper)
            frameThread = thread
            frameHandler = handler
            return handler
        }
    }

    internal fun ensureFrameHandlerForTesting(): Handler = ensureFrameHandler()

    internal fun getCurrentParamsForTesting(): GlRenderParams = renderParams

    fun updateParams(
        uniforms: VideoColorShaderUniforms,
        sizeMode: VideoSizeMode,
        videoWidth: Int,
        videoHeight: Int,
    ): Boolean {
        val current = renderParams
        if (current.uniforms == uniforms &&
            current.sizeMode == sizeMode &&
            current.videoWidth == videoWidth &&
            current.videoHeight == videoHeight
        ) {
            return false
        }
        renderParams = GlRenderParams(
            uniforms = uniforms,
            sizeMode = sizeMode,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
        )
        return true
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        releaseGlObjects(notifyDestroyed = true)
        hasReceivedFrame = false
        notifiedFirstFrame = false
        pendingFrames.set(0)
        lastLayoutViewW = -1
        Matrix.setIdentityM(texMatrix, 0)

        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)

        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (programId == 0) return

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")
        uScaleLoc = GLES20.glGetUniformLocation(programId, "uScale")
        uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture")
        uBrightnessLoc = GLES20.glGetUniformLocation(programId, "uBrightness")
        uContrastLoc = GLES20.glGetUniformLocation(programId, "uContrast")
        uSaturationLoc = GLES20.glGetUniformLocation(programId, "uSaturation")
        uVibranceLoc = GLES20.glGetUniformLocation(programId, "uVibrance")
        uSmoothLoc = GLES20.glGetUniformLocation(programId, "uSmooth")
        uTexelStepLoc = GLES20.glGetUniformLocation(programId, "uTexelStep")

        identityProgramId = createProgram(VERTEX_SHADER, IDENTITY_FRAGMENT_SHADER)
        if (identityProgramId != 0) {
            idAPositionLoc = GLES20.glGetAttribLocation(identityProgramId, "aPosition")
            idATexCoordLoc = GLES20.glGetAttribLocation(identityProgramId, "aTexCoord")
            idUTexMatrixLoc = GLES20.glGetUniformLocation(identityProgramId, "uTexMatrix")
            idUScaleLoc = GLES20.glGetUniformLocation(identityProgramId, "uScale")
            idUTextureLoc = GLES20.glGetUniformLocation(identityProgramId, "uTexture")
        }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
        )

        val callbackHandler = ensureFrameHandler()
        val st = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener({
                pendingFrames.incrementAndGet()
                requestRenderCallback()
            }, callbackHandler)
        }
        val surface = Surface(st)
        synchronized(surfaceLock) {
            surfaceTexture = st
            videoSurface = surface
        }

        mainHandler.post {
            val active = synchronized(surfaceLock) { videoSurface === surface }
            if (active && surface.isValid) {
                onSurfaceReady(surface)
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        onSurfaceChangedDirect(width, height)
        requestRenderCallback()
    }

    internal fun onSurfaceChangedDirect(width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    internal fun drainPendingFrameOnly(): Boolean {
        val st = synchronized(surfaceLock) { surfaceTexture } ?: return false
        val count = pendingFrames.getAndSet(0)
        if (count <= 0) return false
        var updated = false
        val steps = count.coerceAtMost(8)
        for (i in 0 until steps) {
            try {
                st.updateTexImage()
                updated = true
            } catch (err: Throwable) {
                android.util.Log.w("PlayFiVideo", "updateTexImage failed: ${err.message}")
                break
            }
        }
        val remaining = count - steps
        if (remaining > 0) {
            pendingFrames.addAndGet(remaining)
            requestRenderCallback()
        }
        if (updated) {
            try {
                st.getTransformMatrix(texMatrix)
            } catch (err: Throwable) {
                android.util.Log.w("PlayFiVideo", "getTransformMatrix failed: ${err.message}")
            }
            hasReceivedFrame = true
            if (!notifiedFirstFrame) {
                notifiedFirstFrame = true
                mainHandler.post { onFirstFrameRendered() }
            }
        }
        return updated
    }

    override fun onDrawFrame(gl: GL10?) {
        drainPendingFrameOnly()
        drawCurrentFrame()
    }

    internal fun drawCurrentFrame() {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (!hasReceivedFrame || programId == 0 || oesTextureId == 0) {
            return
        }

        val params = renderParams
        val currentUniforms = params.uniforms
        val currentMode = params.sizeMode
        val curVideoW = params.videoWidth
        val curVideoH = params.videoHeight

        if (curVideoW != lastLayoutVideoW ||
            curVideoH != lastLayoutVideoH ||
            viewWidth != lastLayoutViewW ||
            viewHeight != lastLayoutViewH ||
            currentMode != lastLayoutMode
        ) {
            val scaleLayout = computeVideoScaleLayout(
                videoWidth = curVideoW,
                videoHeight = curVideoH,
                containerWidth = viewWidth.toFloat(),
                containerHeight = viewHeight.toFloat(),
                mode = currentMode,
            )
            cachedScaleX = scaleLayout.scaleX
            cachedScaleY = scaleLayout.scaleY
            lastLayoutVideoW = curVideoW
            lastLayoutVideoH = curVideoH
            lastLayoutViewW = viewWidth
            lastLayoutViewH = viewHeight
            lastLayoutMode = currentMode
        }

        val useIdentityFastPath = currentUniforms.isIdentity && identityProgramId != 0
        if (useIdentityFastPath) {
            GLES20.glUseProgram(identityProgramId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glUniform1i(idUTextureLoc, 0)
            GLES20.glUniformMatrix4fv(idUTexMatrixLoc, 1, false, texMatrix, 0)
            GLES20.glUniform2f(idUScaleLoc, cachedScaleX, cachedScaleY)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(idAPositionLoc)
            GLES20.glVertexAttribPointer(idAPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

            texCoordBuffer.position(0)
            GLES20.glEnableVertexAttribArray(idATexCoordLoc)
            GLES20.glVertexAttribPointer(idATexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(idAPositionLoc)
            GLES20.glDisableVertexAttribArray(idATexCoordLoc)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        } else {
            GLES20.glUseProgram(programId)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glUniform1i(uTextureLoc, 0)

            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
            GLES20.glUniform2f(uScaleLoc, cachedScaleX, cachedScaleY)
            GLES20.glUniform1f(uBrightnessLoc, currentUniforms.brightness)
            GLES20.glUniform1f(uContrastLoc, currentUniforms.contrast)
            GLES20.glUniform1f(uSaturationLoc, currentUniforms.saturation)
            GLES20.glUniform1f(uVibranceLoc, currentUniforms.vibrance)
            GLES20.glUniform1f(uSmoothLoc, currentUniforms.smooth)

            val stepW = if (curVideoW > 0) 1f / curVideoW.toFloat() else 1f / viewWidth.coerceAtLeast(1).toFloat()
            val stepH = if (curVideoH > 0) 1f / curVideoH.toFloat() else 1f / viewHeight.coerceAtLeast(1).toFloat()
            GLES20.glUniform2f(uTexelStepLoc, stepW, stepH)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aPositionLoc)
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

            texCoordBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aTexCoordLoc)
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(aPositionLoc)
            GLES20.glDisableVertexAttribArray(aTexCoordLoc)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        }
    }

    fun detachFromWindowBegin(): Surface? {
        return synchronized(surfaceLock) {
            val s = videoSurface
            pendingReleaseSurface = s
            pendingReleaseSt = surfaceTexture
            videoSurface = null
            surfaceTexture = null
            s
        }
    }

    fun notifySurfaceDestroyed(surface: Surface) {
        onSurfaceDestroyed(surface)
    }

    fun releaseGlObjectsOnGlThread() {
        releaseGlObjects(notifyDestroyed = false)
    }

    fun releaseSurfaceAfterGlThreadStopped() {
        val (s, st) = synchronized(surfaceLock) {
            val oldS = pendingReleaseSurface
            val oldSt = pendingReleaseSt
            pendingReleaseSurface = null
            pendingReleaseSt = null
            oldS to oldSt
        }
        runCatching { st?.setOnFrameAvailableListener(null) }
        runCatching { s?.release() }
        runCatching { st?.release() }
        synchronized(frameThreadLock) {
            runCatching { frameThread?.quitSafely() }
            frameThread = null
            frameHandler = null
        }
    }

    private fun releaseGlObjects(notifyDestroyed: Boolean) {
        val (oldSurface, oldSt) = synchronized(surfaceLock) {
            val s = videoSurface
            val st = surfaceTexture
            videoSurface = null
            surfaceTexture = null
            s to st
        }
        hasReceivedFrame = false
        notifiedFirstFrame = false

        if (oldSurface != null && notifyDestroyed) {
            mainHandler.post { onSurfaceDestroyed(oldSurface) }
        }
        runCatching { oldSt?.setOnFrameAvailableListener(null) }
        runCatching { oldSurface?.release() }
        runCatching { oldSt?.release() }

        if (oesTextureId != 0) {
            deleteTexScratch[0] = oesTextureId
            runCatching { GLES20.glDeleteTextures(1, deleteTexScratch, 0) }
            oesTextureId = 0
        }
        if (programId != 0) {
            runCatching { GLES20.glDeleteProgram(programId) }
            programId = 0
        }
        if (identityProgramId != 0) {
            runCatching { GLES20.glDeleteProgram(identityProgramId) }
            identityProgramId = 0
        }
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        if (vertexShader == 0) return 0
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (fragmentShader == 0) {
            GLES20.glDeleteShader(vertexShader)
            return 0
        }
        val program = GLES20.glCreateProgram()
        if (program == 0) return 0
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        if (linkStatus[0] == 0) {
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f,
        )

        private val QUAD_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )

        internal const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            uniform vec2 uScale;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition.xy * uScale, aPosition.zw);
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        internal const val IDENTITY_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        internal const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uVibrance;
            uniform float uSmooth;
            uniform vec2 uTexelStep;

            void main() {
                vec4 texel = texture2D(uTexture, vTexCoord);
                vec3 rgb = clamp(texel.rgb, 0.0, 1.0);

                // Optional GPU smooth filter (edge-preserving 4-neighbor blend)
                if (uSmooth > 0.001) {
                    vec2 offset = uTexelStep * (1.0 + uSmooth * 2.2);
                    vec3 s1 = texture2D(uTexture, clamp(vTexCoord + vec2(offset.x, 0.0), 0.0, 1.0)).rgb;
                    vec3 s2 = texture2D(uTexture, clamp(vTexCoord - vec2(offset.x, 0.0), 0.0, 1.0)).rgb;
                    vec3 s3 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, offset.y), 0.0, 1.0)).rgb;
                    vec3 s4 = texture2D(uTexture, clamp(vTexCoord - vec2(0.0, offset.y), 0.0, 1.0)).rgb;
                    vec3 blurred = (rgb + s1 + s2 + s3 + s4) * 0.2;
                    float edge = length(rgb - blurred);
                    float edgeWeight = clamp(1.0 - edge * 4.0, 0.2, 1.0);
                    rgb = mix(rgb, blurred, uSmooth * 0.72 * edgeWeight);
                }

                // 1. Brightness (-1..+1): smooth highlight/shadow-preserving curve
                if (uBrightness > 0.0001) {
                    float expVal = 1.0 + uBrightness * 1.6;
                    float lift = uBrightness * 0.18;
                    vec3 inv = max(vec3(1.0) - rgb, vec3(0.0001));
                    rgb = vec3(1.0) - pow(inv, vec3(expVal)) + vec3(lift);
                } else if (uBrightness < -0.0001) {
                    float expVal = 1.0 - uBrightness * 1.4;
                    float gain = 1.0 + uBrightness * 0.45;
                    rgb = pow(max(rgb, vec3(0.0001)), vec3(expVal)) * gain;
                }
                rgb = clamp(rgb, 0.0, 1.0);

                // 2. Contrast (0..2 around 0.5 pivot)
                rgb = clamp((rgb - vec3(0.5)) * uContrast + vec3(0.5), 0.0, 1.0);

                // 3. Saturation (0..2 using Rec.709 luminance)
                vec3 lumaWeights = vec3(0.2126, 0.7152, 0.0722);
                float luma1 = dot(rgb, lumaWeights);
                rgb = clamp(mix(vec3(luma1), rgb, uSaturation), 0.0, 1.0);

                // 4. Vibrance (-1..+1): selective chroma boost/cut based on existing saturation
                if (abs(uVibrance) > 0.0001) {
                    float luma2 = dot(rgb, lumaWeights);
                    float maxC = max(rgb.r, max(rgb.g, rgb.b));
                    float minC = min(rgb.r, min(rgb.g, rgb.b));
                    float chroma = clamp(maxC - minC, 0.0, 1.0);
                    float vibScale;
                    if (uVibrance >= 0.0) {
                        float skinGuard = 1.0 - 0.30 * clamp((rgb.r - max(rgb.g, rgb.b)) * 2.0, 0.0, 1.0);
                        vibScale = 1.0 + uVibrance * 1.35 * (1.0 - chroma) * skinGuard;
                    } else {
                        vibScale = 1.0 + uVibrance * (0.35 + 0.65 * (1.0 - chroma));
                    }
                    rgb = clamp(mix(vec3(luma2), rgb, vibScale), 0.0, 1.0);
                }

                gl_FragColor = vec4(rgb, 1.0);
            }
        """
    }
}
