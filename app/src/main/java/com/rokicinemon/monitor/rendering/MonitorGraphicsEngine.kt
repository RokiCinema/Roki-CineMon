package com.rokicinemon.monitor.rendering

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * High-performance OpenGL ES 3.0 renderer implementing the cinema-monitor toolset video pipeline:
 * Input Texture -> 3D LUT -> Assist (V-FalseColor / Peaking / Zebra) -> Geometry Transform.
 */
class MonitorGraphicsEngine(context: Context) : GLSurfaceView.Renderer {

    private val appContext = context.applicationContext

    // -------------------------------------------------------------------------
    // Configuration & State
    // -------------------------------------------------------------------------

    // LUT (Task 2.2)
    @Volatile var lutEnabled: Boolean = false
    @Volatile var lutOpacity: Float = 1.0f
    @Volatile var splitWipeEnabled: Boolean = false
    @Volatile var splitWipePosition: Float = 0.5f

    // V-FalseColor exposure visualization.
    @Volatile var vFalseColorEnabled: Boolean = false

    // Focus Peaking (Task 2.4)
    @Volatile var peakingEnabled: Boolean = false
    @Volatile var peakingThreshold: Float = 3.0f
    @Volatile var peakingStrength: Float = 0.70f
    @Volatile var peakingColor: FloatArray = floatArrayOf(0.0f, 1.0f, 0.0f) // Green default
    @Volatile var monochromeAssist: Boolean = false

    // Single Zebra overlay (threshold range 70–100 IRE).
    @Volatile var zebra1Enabled: Boolean = false
    @Volatile var zebra1Threshold: Float = 95.0f

    // GL-Sharpness: GPU-only detail enhancement across the full LiveView.
    @Volatile var glSharpnessEnabled: Boolean = true
    @Volatile var unsharpMaskAmount: Float = 0.70f
    @Volatile var adaptiveSharpnessAmount: Float = 0.60f

    // Geometry & Transform (Task 2.6)
    @Volatile var anamorphicRatio: Float = 1.0f
    @Volatile var flipH: Boolean = false
    @Volatile var flipV: Boolean = false
    @Volatile var rotate180: Boolean = false
    @Volatile var zoomScale: Float = 1.0f
    @Volatile var panX: Float = 0.0f
    @Volatile var panY: Float = 0.0f

    // -------------------------------------------------------------------------
    // Internal GL Handles
    // -------------------------------------------------------------------------

    private var programId = 0
    private var inputTextureId = 0
    private var lut3DTextureId = 0

    // Vertex attributes / uniforms
    private var aPositionHandle = 0
    private var aTexCoordHandle = 0
    private var uMvpMatrixHandle = 0
    private var uTextureHandle = 0
    private var uLut3DHandle = 0
    private var uLutEnabledHandle = 0
    private var uLutOpacityHandle = 0
    private var uSplitWipeEnabledHandle = 0
    private var uSplitWipePositionHandle = 0
    private var uVFalseColorEnabledHandle = 0
    private var uPeakingEnabledHandle = 0
    private var uPeakingThresholdHandle = 0
    private var uPeakingStrengthHandle = 0
    private var uPeakingColorHandle = 0
    private var uMonochromeAssistHandle = 0
    private var uTexelSizeHandle = 0
    private var uZebra1EnabledHandle = 0
    private var uZebra1ThresholdHandle = 0
    private var uTimeHandle = 0
    private var uSharpnessEnabledHandle = 0
    private var uUnsharpAmountHandle = 0
    private var uAdaptiveSharpnessAmountHandle = 0

    private val vertexBuffer: FloatBuffer
    private val mvpMatrix = FloatArray(16)

    private var viewportWidth = 1920
    private var viewportHeight = 1080
    private var frameWidth = 640
    private var frameHeight = 480

    // Frame synchronization
    private val frameLock = Any()
    private var pendingBitmap: Bitmap? = null
    private var newFrameAvailable = false
    private var pendingLutData: ColorCubeProfile? = null

    private val startTime = SystemClock.uptimeMillis()

    init {
        // Quad vertices (X, Y, U, V)
        val quadCoords = floatArrayOf(
            -1.0f, -1.0f, 0.0f, 1.0f,
             1.0f, -1.0f, 1.0f, 1.0f,
            -1.0f,  1.0f, 0.0f, 0.0f,
             1.0f,  1.0f, 1.0f, 0.0f
        )
        vertexBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quadCoords)
                position(0)
            }
    }

    /** Submits the newest camera bitmap to the OpenGL rendering thread. */
    fun submitCameraFrame(bitmap: Bitmap) {
        synchronized(frameLock) {
            pendingBitmap = bitmap
            newFrameAvailable = true
        }
    }

    /** Selects the 3D color cube used by the preview renderer. */
    fun setActiveColorCube(lutData: ColorCubeProfile) {
        synchronized(frameLock) {
            pendingLutData = lutData
        }
    }

    // -------------------------------------------------------------------------
    // GLSurfaceView.Renderer Callbacks
    // -------------------------------------------------------------------------

    /** Creates the OpenGL resources required by the current graphics context. */
    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
        createShaderProgram()
        createSourceTexture()
        createDefaultColorCube()
    }

    /** Updates the OpenGL viewport after the surface dimensions change. */
    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        GLES30.glViewport(0, 0, width, height)
    }

    /** Renders the next monitor frame using the latest available image and settings. */
    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // Upload new camera frame if available
        var bitmapToUpload: Bitmap? = null
        var lutToUpload: ColorCubeProfile? = null
        synchronized(frameLock) {
            if (newFrameAvailable) {
                bitmapToUpload = pendingBitmap
                newFrameAvailable = false
            }
            if (pendingLutData != null) {
                lutToUpload = pendingLutData
                pendingLutData = null
            }
        }

        if (lutToUpload != null) {
            uploadColorCubeTexture(lutToUpload!!)
        }

        if (bitmapToUpload != null && !bitmapToUpload!!.isRecycled) {
            val bmp = bitmapToUpload!!
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTextureId)
            if (bmp.width != frameWidth || bmp.height != frameHeight) {
                frameWidth = bmp.width
                frameHeight = bmp.height
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            } else {
                GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bmp)
            }
        }

        GLES30.glUseProgram(programId)

        // Geometry Transform Matrix (Task 2.6)
        buildViewProjectionMatrix()
        GLES30.glUniformMatrix4fv(uMvpMatrixHandle, 1, false, mvpMatrix, 0)

        // Textures
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTextureId)
        GLES30.glUniform1i(uTextureHandle, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTextureId)
        GLES30.glUniform1i(uLut3DHandle, 1)

        // LUT uniforms (Task 2.2)
        GLES30.glUniform1i(uLutEnabledHandle, if (lutEnabled) 1 else 0)
        GLES30.glUniform1f(uLutOpacityHandle, lutOpacity)
        GLES30.glUniform1i(uSplitWipeEnabledHandle, if (splitWipeEnabled) 1 else 0)
        GLES30.glUniform1f(uSplitWipePositionHandle, splitWipePosition)

        // V-FalseColor uniform
        GLES30.glUniform1i(uVFalseColorEnabledHandle, if (vFalseColorEnabled) 1 else 0)

        // Peaking uniforms (Task 2.4)
        GLES30.glUniform1i(uPeakingEnabledHandle, if (peakingEnabled) 1 else 0)
        GLES30.glUniform1f(uPeakingThresholdHandle, peakingThreshold)
        GLES30.glUniform1f(uPeakingStrengthHandle, peakingStrength.coerceIn(0f, 1f))
        GLES30.glUniform3fv(uPeakingColorHandle, 1, peakingColor, 0)
        GLES30.glUniform1i(uMonochromeAssistHandle, if (monochromeAssist) 1 else 0)
        GLES30.glUniform2f(uTexelSizeHandle, 1.0f / frameWidth.toFloat(), 1.0f / frameHeight.toFloat())

        // Single Zebra uniform (Task 2.5)
        GLES30.glUniform1i(uZebra1EnabledHandle, if (zebra1Enabled) 1 else 0)
        GLES30.glUniform1f(uZebra1ThresholdHandle, zebra1Threshold)

        // GL-Sharpness runs in the same ES 3.0 fragment pass. No CPU bitmap copy is made.
        GLES30.glUniform1i(uSharpnessEnabledHandle, if (glSharpnessEnabled) 1 else 0)
        // Sensitivity calibration: the previous 100% output should now be
        // reached at approximately 60% on the UI sliders (1 / 0.60 = 1.667x).
        // Keep the slider range at 0..100 while increasing the effective shader gain.
        val sharpnessSensitivityGain = 1.6667f
        GLES30.glUniform1f(
            uUnsharpAmountHandle,
            unsharpMaskAmount.coerceIn(0f, 1f) * 1.35f * sharpnessSensitivityGain
        )
        GLES30.glUniform1f(
            uAdaptiveSharpnessAmountHandle,
            adaptiveSharpnessAmount.coerceIn(0f, 1f) * sharpnessSensitivityGain
        )

        val elapsedSeconds = (SystemClock.uptimeMillis() - startTime) / 1000.0f
        GLES30.glUniform1f(uTimeHandle, elapsedSeconds)

        // VBO attributes
        vertexBuffer.position(0)
        GLES30.glEnableVertexAttribArray(aPositionHandle)
        GLES30.glVertexAttribPointer(aPositionHandle, 2, GLES30.GL_FLOAT, false, 4 * 4, vertexBuffer)

        vertexBuffer.position(2)
        GLES30.glEnableVertexAttribArray(aTexCoordHandle)
        GLES30.glVertexAttribPointer(aTexCoordHandle, 2, GLES30.GL_FLOAT, false, 4 * 4, vertexBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(aPositionHandle)
        GLES30.glDisableVertexAttribArray(aTexCoordHandle)
    }

    // -------------------------------------------------------------------------
    // Geometry Matrix Calculation (Task 2.6)
    // -------------------------------------------------------------------------

    /** Builds the matrix used to apply preview scaling, rotation, and pan. */
    private fun buildViewProjectionMatrix() {
        Matrix.setIdentityM(mvpMatrix, 0)

        // 1. Pan offset (scaled by zoom)
        Matrix.translateM(mvpMatrix, 0, panX, panY, 0f)

        // 2. Pinch-to-Zoom
        Matrix.scaleM(mvpMatrix, 0, zoomScale, zoomScale, 1f)

        // 3. Aspect Ratio Fit & Anamorphic Desqueeze
        val effectiveAspect = (frameWidth.toFloat() / frameHeight.toFloat()) * anamorphicRatio
        val screenAspect = viewportWidth.toFloat() / viewportHeight.toFloat()

        var scaleX: Float
        var scaleY: Float

        if (effectiveAspect > screenAspect) {
            scaleX = 1.0f
            scaleY = screenAspect / effectiveAspect
        } else {
            scaleX = effectiveAspect / screenAspect
            scaleY = 1.0f
        }

        // 4. Orientation flips & 180 rotate
        if (flipH) scaleX = -scaleX
        if (flipV) scaleY = -scaleY
        if (rotate180) {
            scaleX = -scaleX
            scaleY = -scaleY
        }

        Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f)
    }

    // -------------------------------------------------------------------------
    // GL Setup & 3D LUT Texture
    // -------------------------------------------------------------------------

    /** Creates or updates the OpenGL texture used for the incoming camera image. */
    private fun createSourceTexture() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        inputTextureId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    /** Creates the default color-cube data used when no external LUT is selected. */
    private fun createDefaultColorCube() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        lut3DTextureId = textures[0]
        // No vendor LUT is bundled. Begin with a neutral identity cube;
        // custom .cube LUT import remains available to the user.
        uploadColorCubeTexture(createIdentityCube(33))
    }

    /** Uploads the selected 3D color cube to the graphics processor. */
    private fun uploadColorCubeTexture(lut: ColorCubeProfile) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        // .cube LUT data is tightly packed RGB (3 bytes per texel). A 33-wide
        // LUT has 99-byte rows, which are not 4-byte aligned. OpenGL defaults
        // to UNPACK_ALIGNMENT=4; that would shift subsequent rows and corrupt
        // the LUT colors (often appearing as highly saturated artifacts).
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES30.GL_RGB,
            GLES30.GL_UNSIGNED_BYTE,
            lut.buffer
        )
    }

    /** Builds a neutral identity 3D LUT so no vendor transform is bundled. */
    private fun createIdentityCube(size: Int): ColorCubeProfile {
        val buffer = ByteBuffer.allocateDirect(size * size * size * 3).order(ByteOrder.nativeOrder())
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            buffer.put((r * 255 / (size - 1)).toByte())
            buffer.put((g * 255 / (size - 1)).toByte())
            buffer.put((b * 255 / (size - 1)).toByte())
        }
        buffer.position(0)
        return ColorCubeProfile(size, buffer)
    }

    // -------------------------------------------------------------------------
    // Shaders
    // -------------------------------------------------------------------------

    /** Compiles and links the shader stages used by the monitor renderer. */
    private fun createShaderProgram() {
        val vertexShader = compileShaderStage(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER_SRC)
        val fragmentShader = compileShaderStage(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_SRC)

        programId = GLES30.glCreateProgram()
        GLES30.glAttachShader(programId, vertexShader)
        GLES30.glAttachShader(programId, fragmentShader)
        GLES30.glLinkProgram(programId)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(programId, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val error = GLES30.glGetProgramInfoLog(programId)
            GLES30.glDeleteProgram(programId)
            throw RuntimeException("GL Program link failed: $error")
        }

        aPositionHandle = GLES30.glGetAttribLocation(programId, "aPosition")
        aTexCoordHandle = GLES30.glGetAttribLocation(programId, "aTexCoord")
        uMvpMatrixHandle = GLES30.glGetUniformLocation(programId, "uMvpMatrix")
        uTextureHandle = GLES30.glGetUniformLocation(programId, "uTexture")
        uLut3DHandle = GLES30.glGetUniformLocation(programId, "uLut3D")
        uLutEnabledHandle = GLES30.glGetUniformLocation(programId, "uLutEnabled")
        uLutOpacityHandle = GLES30.glGetUniformLocation(programId, "uLutOpacity")
        uSplitWipeEnabledHandle = GLES30.glGetUniformLocation(programId, "uSplitWipeEnabled")
        uSplitWipePositionHandle = GLES30.glGetUniformLocation(programId, "uSplitWipePosition")
        uVFalseColorEnabledHandle = GLES30.glGetUniformLocation(programId, "uVFalseColorEnabled")
        uPeakingEnabledHandle = GLES30.glGetUniformLocation(programId, "uPeakingEnabled")
        uPeakingThresholdHandle = GLES30.glGetUniformLocation(programId, "uPeakingThreshold")
        uPeakingStrengthHandle = GLES30.glGetUniformLocation(programId, "uPeakingStrength")
        uPeakingColorHandle = GLES30.glGetUniformLocation(programId, "uPeakingColor")
        uMonochromeAssistHandle = GLES30.glGetUniformLocation(programId, "uMonochromeAssist")
        uTexelSizeHandle = GLES30.glGetUniformLocation(programId, "uTexelSize")
        uZebra1EnabledHandle = GLES30.glGetUniformLocation(programId, "uZebra1Enabled")
        uZebra1ThresholdHandle = GLES30.glGetUniformLocation(programId, "uZebra1Threshold")
        uTimeHandle = GLES30.glGetUniformLocation(programId, "uTime")
        uSharpnessEnabledHandle = GLES30.glGetUniformLocation(programId, "uSharpnessEnabled")
        uUnsharpAmountHandle = GLES30.glGetUniformLocation(programId, "uUnsharpAmount")
        uAdaptiveSharpnessAmountHandle = GLES30.glGetUniformLocation(programId, "uAdaptiveSharpnessAmount")
    }

    /** Compiles one shader stage and reports compilation errors. */
    private fun compileShaderStage(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw RuntimeException("Shader compilation failed: $log")
        }
        return shader
    }

    companion object {
        private const val VERTEX_SHADER_SRC = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;

uniform mat4 uMvpMatrix;
out vec2 vTexCoord;

void main() {
    vTexCoord = aTexCoord;
    gl_Position = uMvpMatrix * vec4(aPosition, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SHADER_SRC = """#version 300 es
precision highp float;
precision mediump sampler3D;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uTexture;
uniform sampler3D uLut3D;

// LUT uniforms
uniform bool uLutEnabled;
uniform float uLutOpacity;
uniform bool uSplitWipeEnabled;
uniform float uSplitWipePosition;

// V-FalseColor uniform
uniform bool uVFalseColorEnabled;

// Focus Peaking uniforms
uniform bool uPeakingEnabled;
uniform float uPeakingThreshold;
uniform float uPeakingStrength;
uniform vec3 uPeakingColor;
uniform bool uMonochromeAssist;
uniform vec2 uTexelSize;

// Single Zebra uniform
uniform bool uZebra1Enabled;
uniform float uZebra1Threshold;
uniform float uTime;

// GL-Sharpness uniforms
uniform bool uSharpnessEnabled;
uniform float uUnsharpAmount;
uniform float uAdaptiveSharpnessAmount;

// Panasonic V-Log: encoded RGB -> linear RGB
float vLogToLinear(float v) {
    v = clamp(v, 0.0, 1.0);

    if (v < 0.181) {
        return max((v - 0.125) / 5.6, 0.0);
    }

    return max(
        pow(10.0, (v - 0.598206) / 0.241514) - 0.00873,
        0.0
    );
}

vec3 getVLogFalseColor(vec3 rgb) {
    // V-Log signal -> scene-linear light -> exposure relative to 18% grey.
    // Original Roki-CineMon cool-to-warm palette with broad, readable bands.
    vec3 linearRgb = vec3(vLogToLinear(rgb.r), vLogToLinear(rgb.g), vLogToLinear(rgb.b));
    float sceneY = dot(linearRgb, vec3(0.2613, 0.6780, 0.0607));
    float stops = log2(max(sceneY, 0.000001) / 0.18);

    if (stops < -4.0) return vec3(0.035, 0.025, 0.12);
    if (stops < -3.0) return vec3(0.08, 0.16, 0.48);
    if (stops < -2.0) return vec3(0.05, 0.48, 0.72);
    if (stops < -1.0) return vec3(0.05, 0.68, 0.56);
    if (stops < -0.5) return vec3(0.32, 0.78, 0.32);
    if (stops <  0.5) return vec3(0.82, 0.82, 0.72);
    if (stops <  1.0) return vec3(0.96, 0.78, 0.20);
    if (stops <  2.0) return vec3(0.96, 0.43, 0.12);
    if (stops <  3.0) return vec3(0.88, 0.16, 0.20);
    if (stops <  4.0) return vec3(0.76, 0.20, 0.55);
    return vec3(1.0, 0.0, 0.82); // clipped highlights: saturated magenta, distinct from neutral grey
}


void main() {
    vec4 raw = texture(uTexture, vTexCoord);

    // 1. De-Log / 3D LUT Pass
    vec3 graded = raw.rgb;
    if (uLutEnabled) {
        vec3 lutSample = texture(uLut3D, raw.rgb).rgb;
        graded = mix(raw.rgb, lutSample, uLutOpacity);
    }

    // Split-Screen Wipe
    vec3 baseColor = graded;
    if (uSplitWipeEnabled) {
        if (vTexCoord.x < uSplitWipePosition) {
            baseColor = raw.rgb;
        }
        // White vertical divider line
        if (abs(vTexCoord.x - uSplitWipePosition) < uTexelSize.x * 2.0) {
            fragColor = vec4(1.0, 1.0, 1.0, 1.0);
            return;
        }
    }

    // V-FalseColor is always evaluated from the camera signal before the LUT.
    if (uVFalseColorEnabled) {
        fragColor = vec4(getVLogFalseColor(raw.rgb), 1.0);
        return;
    }

    // Luma for monochrome assist.
    float luma = dot(baseColor, vec3(0.2126, 0.7152, 0.0722));
    if (uMonochromeAssist) {
        baseColor = vec3(luma);
    }

    // GL-Sharpness: original unsharp-mask and adaptive-detail processing,
    // applied to the full preview. Kept in the original display stage so it
    // cannot alter the camera texture upload, transform, or frame geometry.
    if (uSharpnessEnabled) {
        vec3 sourceCenter = raw.rgb;
        vec3 sourceBlur = (
            texture(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb +
            texture(uTexture, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb +
            texture(uTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb +
            texture(uTexture, vTexCoord - vec2(0.0, uTexelSize.y)).rgb
        ) * 0.25;
        vec3 detail = sourceCenter - sourceBlur;
        if (uMonochromeAssist) {
            detail = vec3(dot(detail, vec3(0.2126, 0.7152, 0.0722)));
        }

        baseColor += detail * uUnsharpAmount;

        float gx = dot(texture(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb -
                       texture(uTexture, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb,
                       vec3(0.2126, 0.7152, 0.0722));
        float gy = dot(texture(uTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb -
                       texture(uTexture, vTexCoord - vec2(0.0, uTexelSize.y)).rgb,
                       vec3(0.2126, 0.7152, 0.0722));
        float localEdge = length(vec2(gx, gy));
        float edgeGate = smoothstep(0.018, 0.16, localEdge);
        baseColor += detail * (uAdaptiveSharpnessAmount * 0.85 * edgeGate);
        baseColor = clamp(baseColor, 0.0, 1.0);
    }

    // 4. GL Focus Precision 2.0.
    // Analyse the untouched camera texture: Tenengrad gradient energy,
    // multi-scale Modified-Laplacian detail, edge transition width and
    // an adaptive local noise estimate. Display strength remains independent.
    if (uPeakingEnabled) {
        const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
        vec2 px = uTexelSize;

        float c  = dot(texture(uTexture, vTexCoord).rgb, LUMA);
        float l  = dot(texture(uTexture, vTexCoord - vec2(px.x, 0.0)).rgb, LUMA);
        float r  = dot(texture(uTexture, vTexCoord + vec2(px.x, 0.0)).rgb, LUMA);
        float t  = dot(texture(uTexture, vTexCoord - vec2(0.0, px.y)).rgb, LUMA);
        float b  = dot(texture(uTexture, vTexCoord + vec2(0.0, px.y)).rgb, LUMA);
        float tl = dot(texture(uTexture, vTexCoord - px).rgb, LUMA);
        float tr = dot(texture(uTexture, vTexCoord + vec2(px.x, -px.y)).rgb, LUMA);
        float bl = dot(texture(uTexture, vTexCoord + vec2(-px.x, px.y)).rgb, LUMA);
        float br = dot(texture(uTexture, vTexCoord + px).rgb, LUMA);

        // Tenengrad: squared Sobel gradient energy (orientation independent).
        float sobelX = (tr + 2.0 * r + br) - (tl + 2.0 * l + bl);
        float sobelY = (bl + 2.0 * b + br) - (tl + 2.0 * t + tr);
        float tenengrad = sobelX * sobelX + sobelY * sobelY;
        float gradientMagnitude = sqrt(max(tenengrad, 0.0));
        vec2 edgeNormal = vec2(sobelX, sobelY) / max(gradientMagnitude, 0.00001);

        // Modified Laplacian at native and coarser scale. The native term
        // preserves fine detail; the 2-pixel term helps avoid single-pixel noise.
        float mlNative = abs((l + r - 2.0 * c)) + abs((t + b - 2.0 * c));
        vec2 px2 = px * 2.0;
        float l2 = dot(texture(uTexture, vTexCoord - vec2(px2.x, 0.0)).rgb, LUMA);
        float r2 = dot(texture(uTexture, vTexCoord + vec2(px2.x, 0.0)).rgb, LUMA);
        float t2 = dot(texture(uTexture, vTexCoord - vec2(0.0, px2.y)).rgb, LUMA);
        float b2 = dot(texture(uTexture, vTexCoord + vec2(0.0, px2.y)).rgb, LUMA);
        float mlCoarse = abs(l2 + r2 - 2.0 * c) + abs(t2 + b2 - 2.0 * c);
        float detailEnergy = mlNative * 0.72 + mlCoarse * 0.28;

        // Estimate local high-frequency noise from disagreement between
        // the center sample and a low-pass neighbourhood.
        float cardinalMean = (l + r + t + b) * 0.25;
        float diagonalMean = (tl + tr + bl + br) * 0.25;
        float localHighFreq = abs(c - (cardinalMean * 0.65 + diagonalMean * 0.35));
        float localContrast = max(max(max(l, r), max(t, b)), max(max(tl, tr), max(bl, br))) -
                              min(min(min(l, r), min(t, b)), min(min(tl, tr), min(bl, br)));
        // Noise gate adapts its floor to local contrast: dark/flat noisy areas
        // are suppressed more strongly than genuine structured detail.
        float noiseFloor = mix(0.010, 0.004, smoothstep(0.025, 0.16, localContrast));
        float noiseGate = smoothstep(noiseFloor, noiseFloor + 0.018, localHighFreq + detailEnergy * 0.12);

        // Focused edges have a concentrated transition across their normal.
        float nearP = dot(texture(uTexture, vTexCoord + edgeNormal * px).rgb, LUMA);
        float nearM = dot(texture(uTexture, vTexCoord - edgeNormal * px).rgb, LUMA);
        float farP  = dot(texture(uTexture, vTexCoord + edgeNormal * px * 2.0).rgb, LUMA);
        float farM  = dot(texture(uTexture, vTexCoord - edgeNormal * px * 2.0).rgb, LUMA);
        float nearContrast = abs(nearP - nearM);
        float farContrast = abs(farP - farM);
        float transitionConcentration = nearContrast / max(farContrast, 0.0008);

        // Require a coherent edge response on both sides, without favouring
        // horizontal, vertical or diagonal edge orientation.
        float coherenceA;
        float coherenceB;
        if (abs(sobelX) >= abs(sobelY)) {
            float topEdge = tr - tl;
            float bottomEdge = br - bl;
            coherenceA = (topEdge * sobelX > 0.0) ? abs(topEdge) : 0.0;
            coherenceB = (bottomEdge * sobelX > 0.0) ? abs(bottomEdge) : 0.0;
        } else {
            float leftEdge = bl - tl;
            float rightEdge = br - tr;
            coherenceA = (leftEdge * sobelY > 0.0) ? abs(leftEdge) : 0.0;
            coherenceB = (rightEdge * sobelY > 0.0) ? abs(rightEdge) : 0.0;
        }
        float directionalCoherence =
            min(coherenceA, coherenceB) / max(max(coherenceA, coherenceB), 0.0008);

        // Combine focus cues without making any single cue a hard veto.
        // This is important for narrow dark subjects against bright backgrounds:
        // their true silhouette can be sharp even when the local detail score
        // or the two-sided coherence estimate is modest.
        float gradientScore = smoothstep(0.055, 0.175, gradientMagnitude);
        float detailScore = smoothstep(0.008, 0.050, detailEnergy);
        float edgeWidthScore = smoothstep(0.38, 0.98, transitionConcentration);
        float coherenceScore = smoothstep(0.08, 0.48, directionalCoherence);
        float contrastGate = smoothstep(0.008, 0.060, localContrast);

        // Detail, transition width and coherence refine the score instead of
        // multiplying it down to zero. Noise rejection remains an independent gate.
        float focusConfidence =
            gradientScore *
            mix(0.78, 1.0, detailScore) *
            mix(0.58, 1.0, edgeWidthScore) *
            mix(0.68, 1.0, coherenceScore) *
            contrastGate *
            noiseGate;

        const float displayThreshold = 0.36;
        if (focusConfidence > displayThreshold &&
            gradientMagnitude > (uPeakingThreshold * 0.035)) {
            float confidenceAlpha = smoothstep(displayThreshold, 0.82, focusConfidence);
            float visibility = pow(clamp(confidenceAlpha, 0.0, 1.0), 0.42);

            // Perceptual slider response: 25/50/75/100% become visibly
            // distinct while 0% remains completely off.
            float slider = clamp(uPeakingStrength, 0.0, 1.0);
            float userIntensity = pow(slider, 0.75);
            float overlayAlpha = visibility * userIntensity;
            baseColor = mix(baseColor, uPeakingColor, clamp(overlayAlpha, 0.0, 1.0));
        }
    }

    // Convert the already calculated image luma to the 0-100 IRE scale
    // used by the single Zebra threshold. Keep this in the same signal
    // domain as the displayed image (after LUT / monochrome selection).
    float ire = luma * 100.0;

    // 5. Single Zebra overlay: highlights at or above the selected IRE threshold.
    if (uZebra1Enabled && ire >= uZebra1Threshold) {
        float stripe1 = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) / 10.0));
        vec3 zebra1Color = mix(vec3(0.02, 0.02, 0.02), vec3(1.0, 1.0, 1.0), stripe1);
        baseColor = mix(baseColor, zebra1Color, 0.82);
    }

    fragColor = vec4(baseColor, 1.0);
}
"""
    }
}
