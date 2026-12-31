package com.commandhub.viewmodel

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * GPU grayscale: camera frames land in a SurfaceTexture (external OES),
 * a fragment shader converts to luminance, result renders into the
 * MediaCodec encoder input surface. No CPU pixel copying.
 * All methods must run on the same handler thread that owns EGL.
 */
class GlGrayRenderer(
    private val width: Int,
    private val height: Int,
    private val encoderSurface: Surface,
    private val handler: Handler,
    private val maxFps: Int = 0,
) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var textureId = 0
    private var program = 0
    private var posLoc = 0
    private var texLoc = 0
    private var matLoc = 0
    private var samplerLoc = 0
    private var surfaceTexture: SurfaceTexture? = null
    @Volatile private var released = false
    @Volatile var framesRendered = 0L
        private set

    val cameraSurface: Surface
        get() = Surface(surfaceTexture)

    fun init(): Boolean {
        return try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            EGL14.eglInitialize(eglDisplay, version, 0, version, 1)
            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] == 0) {
                // Retry without recordable flag
                val fallback = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE,
                )
                if (!EGL14.eglChooseConfig(eglDisplay, fallback, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] == 0) {
                    Log.e(TAG, "eglChooseConfig failed")
                    return false
                }
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                Log.e(TAG, "eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
                return false
            }
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            // Encoder surface is not a display: do not vsync-throttle.
            EGL14.eglSwapInterval(eglDisplay, 0)

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            program = buildProgram()
            if (program == 0) return false
            posLoc = GLES20.glGetAttribLocation(program, "aPosition")
            texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
            matLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
            samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")

            surfaceTexture = SurfaceTexture(textureId).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener({ drawFrame() }, handler)
            }
            Log.d(TAG, "GL gray renderer ready ${width}x${height}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "GL gray init failed", e)
            false
        }
    }

    private fun buildProgram(): Int {
        val vertex = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vec2 tc = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy; vTexCoord = vec2(1.0 - tc.y, tc.x);
            }
        """.trimIndent()
        val fragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                vec4 c = texture2D(uTexture, vTexCoord);
                float y = dot(c.rgb, vec3(0.299, 0.587, 0.114));
                gl_FragColor = vec4(y, y, y, 1.0);
            }
        """.trimIndent()
        fun compile(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e(TAG, "shader compile: ${GLES20.glGetShaderInfoLog(shader)}")
                return 0
            }
            return shader
        }
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertex)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "program link: ${GLES20.glGetProgramInfoLog(prog)}")
            return 0
        }
        return prog
    }

    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            // x, y, u, v  (triangle strip)
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f,
            ))
            position(0)
        }
    private val texMatrix = FloatArray(16)

    private var lastRenderedTs = 0L
    private fun drawFrame() {
        if (released) return
        val st = surfaceTexture ?: return
        // FPS cap: AE range may not cap (Galaxy 7-30 at 20fps).
        // Drop frames by sensor timestamp before encoder.
        if (maxFps > 0 && lastRenderedTs > 0) {
            val minIntervalNs = (1_000_000_000L / maxFps) * 9 / 10
            // peek timestamp via updateTexImage in draw below;
            // SurfaceTexture.timestamp valid after update, so
            // check there instead
        }
        try {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            st.updateTexImage()
            if (maxFps > 0) {
                val interval = 1_000_000_000L / maxFps
                if (lastRenderedTs > 0 && st.timestamp < lastRenderedTs + interval - interval / 10) return
                lastRenderedTs = if (lastRenderedTs == 0L || st.timestamp - lastRenderedTs > interval * 2) st.timestamp else lastRenderedTs + interval
            }
            st.getTransformMatrix(texMatrix)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniform1i(samplerLoc, 0)
            GLES20.glUniformMatrix4fv(matLoc, 1, false, texMatrix, 0)
            vertices.position(0)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, vertices)
            GLES20.glEnableVertexAttribArray(posLoc)
            vertices.position(2)
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, vertices)
            GLES20.glEnableVertexAttribArray(texLoc)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(posLoc)
            GLES20.glDisableVertexAttribArray(texLoc)
            val ts = st.timestamp
            if (ts > 0) {
                android.opengl.EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ts)
            }
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            framesRendered++
        } catch (e: Exception) {
            Log.w(TAG, "drawFrame failed", e)
        }
    }

    fun release() {
        released = true
        try { surfaceTexture?.release() } catch (_: Exception) {}
        surfaceTexture = null
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (_: Exception) {}
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    companion object { private const val TAG = "GlGrayRenderer" }
}
