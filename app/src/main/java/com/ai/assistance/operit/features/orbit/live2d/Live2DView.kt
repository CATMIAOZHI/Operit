package com.ai.assistance.operit.features.orbit.live2d

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.EGLSurface
import android.opengl.GLES20.*
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.MotionEvent
import android.view.TextureView
import android.view.ViewConfiguration
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import java.io.File

/** Transparent Compose-compatible avatar. Setters and callbacks run on the UI thread. */
class Live2DView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {
    var onHit: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onModelInfo: ((String) -> Unit)? = null
    /** True once a frame of the model is on screen, false when it goes: hidden, stopped or failed. */
    var onShowing: ((Boolean) -> Unit)? = null

    private data class Layout(val width: Int = 0, val height: Int = 0, val scale: Float = 1f,
                              val x: Float = 0f, val y: Float = 0f)
    private var model: File? = null
    private var active: Session? = null
    private var visible = false
    private var surface: SurfaceTexture? = null
    private val store = NativeModuleStore.get(context)
    @Volatile private var viewport = Layout()
    @Volatile private var state = Live2DAvatarState.IDLE
    @Volatile private var mapping = emptyMap<Live2DAvatarState, String>()
    @Volatile private var mouth = -1f
    @Volatile private var gazeX = 0f
    @Volatile private var gazeY = 0f
    @Volatile private var fps = 30

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    fun setModel(modelJson: File?) {
        if (model == modelJson) return
        model = modelJson
        stop()
        start()
    }

    fun setState(state: Live2DAvatarState) { this.state = state }
    fun setStateMapping(mapping: Map<Live2DAvatarState, String>) { this.mapping = mapping.toMap() }
    fun setMouth(value: Float) { mouth = value.coerceIn(0f, 1f) }
    fun setFps(value: Int) { fps = value.coerceIn(1, 60) }
    fun setGaze(x: Float, y: Float) {
        gazeX = x.coerceIn(-1f, 1f)
        gazeY = y.coerceIn(-1f, 1f)
    }

    /** Translation is a fraction of the view size. Positive values move right and down. */
    fun setTransform(scale: Float, offsetX: Float, offsetY: Float) {
        if (scale.isFinite() && offsetX.isFinite() && offsetY.isFinite()) {
            viewport = viewport.copy(scale = scale.coerceIn(0.05f, 10f), x = offsetX, y = offsetY)
        }
    }

    fun playMotion(group: String, index: Int) { active?.command { playback.play(group, index) } }
    fun setExpression(name: String) { active?.command { playback.setExpression(name) } }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (active == null || !isEnabled) return false
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
            }
            MotionEvent.ACTION_UP -> {
                setGaze(0f, 0f)
                if (kotlin.math.hypot(x - downX, y - downY) <= slop) {
                    performClick()
                    active?.command {
                        files.hits.getOrNull(Live2DNative.hit(handle, x, y))?.second?.let { area ->
                            callback { onHit?.invoke(area) }
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                setGaze(0f, 0f)
                return true
            }
        }
        setGaze(2f * x / width - 1, 1 - 2f * y / height)
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (visible) start() else stop()
    }

    override fun onDetachedFromWindow() {
        visible = false
        stop()
        super.onDetachedFromWindow()
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface = texture
        onSurfaceTextureSizeChanged(texture, width, height)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        viewport = viewport.copy(width = width, height = height)
        if (width > 0 && height > 0) start() else stop()
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        surface = null
        stop()
        // Return ownership to the render thread until any pending swap and destroy have completed.
        Render.worker.post { texture.release() }
        return false
    }

    private fun start() {
        val file = model ?: return
        val texture = surface ?: return
        if (!visible || active != null || viewport.width <= 0 || viewport.height <= 0) return
        val session = Session(file, texture)
        active = session
        Render.worker.post(session)
    }

    private fun stop() {
        val session = active ?: return
        active = null
        alpha = 0f
        onShowing?.invoke(false)
        session.cancelled = true
        Render.worker.removeCallbacks(session)
        Render.worker.post { session.close() }
    }

    private inner class Session(val file: File, val texture: SurfaceTexture) : Runnable {
        @Volatile var cancelled = false
        private var window: EGLSurface? = null
        private var textures = IntArray(0)
        lateinit var files: ModelFiles
        lateinit var playback: Live2DPlayback
        var handle = 0L
        private var lastTime = 0L
        private var lastLayout: Layout? = null
        private var lastState: Live2DAvatarState? = null
        private var lastMapping: Map<Live2DAvatarState, String>? = null
        private var revision = store.changes.value

        fun callback(block: () -> Unit) {
            post { if (active === this) block() }
        }

        fun command(block: Session.() -> Unit) {
            Render.worker.post {
                if (!cancelled && handle != 0L) {
                    runCatching { block() }.onFailure(::fail)
                }
            }
        }

        private fun open(layout: Layout) {
            val moduleId = NativeModuleTrust.LIVE2D
            check(store.isUsable(moduleId)) { OrbitModuleText.get(R.string.orbit_live2d_msg_need_module) }
            val loaded = store.load(moduleId)
            if (loaded is NativeModuleStore.LoadResult.Failed) error(loaded.reason)
            val dir = (loaded as NativeModuleStore.LoadResult.Loaded).dir
            check(dir.isDirectory) { OrbitModuleText.get(R.string.orbit_live2d_msg_module_updated) }
            files = ModelFiles(file)
            if (cancelled) return
            window = Render.acquire(texture, dir)
            val canvas = FloatArray(2)
            handle = Live2DNative.load(files, canvas)
            textures = IntArray(files.textures.size)
            glGenTextures(textures.size, textures, 0)
            var pixels = 0L
            files.textures.forEachIndexed { i, source ->
                if (cancelled) return
                pixels += upload(source, textures[i], pixels)
            }
            Live2DNative.renderer(handle, layout.width, layout.height, textures)
            playback = Live2DPlayback(files, handle)
            val info = files.info(canvas)
            callback { onModelInfo?.invoke(info) }
        }

        override fun run() {
            if (cancelled) return
            val start = SystemClock.uptimeMillis()
            try {
                val layout = viewport
                if (window == null) open(layout)
                if (cancelled) return
                val target = checkNotNull(window)
                Render.current(target)
                if (revision != store.changes.value) {
                    revision = store.changes.value
                    check(store.isUsable(NativeModuleTrust.LIVE2D)) { OrbitModuleText.get(R.string.orbit_live2d_msg_module_off) }
                }
                if (lastLayout != layout) {
                    Live2DNative.resize(handle, layout.width, layout.height, layout.scale, layout.x, layout.y)
                    lastLayout = layout
                }
                val currentState = state
                val overrides = mapping
                if (lastState != currentState || lastMapping != overrides) {
                    playback.applyState(currentState, overrides)
                    lastState = currentState
                    lastMapping = overrides
                }
                val now = SystemClock.elapsedRealtimeNanos()
                val dt = if (lastTime == 0L) 1f / fps else (now - lastTime) / 1e9f
                val done = Live2DNative.draw(handle, dt.coerceIn(0.001f, 0.1f), mouth, gazeX, gazeY)
                check(eglSwapBuffers(Render.display, target)) { OrbitModuleText.get(R.string.orbit_live2d_msg_swap_failed) }
                if (lastTime == 0L) callback {
                    alpha = 1f
                    onShowing?.invoke(true)
                }
                lastTime = now
                if (done) playback.next()
                if (!cancelled) Render.worker.postAtTime(this, start + 1000L / fps)
            } catch (e: Throwable) {
                fail(e)
            }
        }

        private fun fail(error: Throwable) {
            if (cancelled) return
            cancelled = true
            close()
            callback {
                alpha = 0f
                onShowing?.invoke(false)
                onError?.invoke(error.message ?: OrbitModuleText.get(R.string.orbit_live2d_msg_load_failed))
            }
        }

        fun close() {
            val target = window ?: return
            window = null
            eglMakeCurrent(Render.display, target, target, Render.context)
            if (handle != 0L) Live2DNative.release(handle)
            handle = 0L
            if (textures.isNotEmpty()) glDeleteTextures(textures.size, textures, 0)
            Render.release(target)
        }
    }
}

private fun upload(file: File, id: Int, used: Long): Long {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    val limit = IntArray(1)
    glGetIntegerv(GL_MAX_TEXTURE_SIZE, limit, 0)
    val pixels = options.outWidth.toLong() * options.outHeight
    require(options.outWidth in 1..limit[0] && options.outHeight in 1..limit[0] &&
        pixels + used <= 32L * 1024 * 1024) { OrbitModuleText.get(R.string.orbit_live2d_msg_texture_size, file.name) }
    val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path)) { OrbitModuleText.get(R.string.orbit_live2d_msg_texture_read, file.name) }
    try {
        glBindTexture(GL_TEXTURE_2D, id)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        // Cubism's SetupTexture sets GL_LINEAR_MIPMAP_LINEAR on every draw.
        glGenerateMipmap(GL_TEXTURE_2D)
        check(glGetError() == GL_NO_ERROR) { OrbitModuleText.get(R.string.orbit_live2d_msg_texture_load, file.name) }
    } finally {
        bitmap.recycle()
    }
    return pixels
}

// Cubism's shader and offscreen caches are process-wide. Use one context and switch surfaces.
private object Render {
    val worker = Handler(HandlerThread("OrbitLive2D").apply { start() }.looper)
    var display = EGL_NO_DISPLAY
    var context = EGL_NO_CONTEXT
    private lateinit var config: EGLConfig
    private var users = 0

    fun acquire(texture: SurfaceTexture, directory: File): EGLSurface {
        var target = EGL_NO_SURFACE
        try {
            if (users == 0) {
                display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
                check(eglInitialize(display, null, 0, null, 0))
                val attrs = intArrayOf(EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
                    EGL_ALPHA_SIZE, 8, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                    EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_NONE)
                val configs = arrayOfNulls<EGLConfig>(1)
                check(eglChooseConfig(display, attrs, 0, configs, 0, 1, IntArray(1), 0))
                config = checkNotNull(configs[0])
                context = eglCreateContext(display, config, EGL_NO_CONTEXT,
                    intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE), 0)
                check(context != EGL_NO_CONTEXT)
            }
            target = eglCreateWindowSurface(display, config, texture, intArrayOf(EGL_NONE), 0)
            check(target != EGL_NO_SURFACE)
            current(target)
            if (users == 0) check(Live2DNative.init(directory.absolutePath)) { OrbitModuleText.get(R.string.orbit_live2d_msg_init_module) }
            users++
            return target
        } catch (e: Throwable) {
            destroy(target)
            throw e
        }
    }

    fun current(target: EGLSurface) {
        check(eglMakeCurrent(display, target, target, context)) { OrbitModuleText.get(R.string.orbit_live2d_msg_init_surface) }
    }

    fun release(target: EGLSurface) {
        if (--users == 0) Live2DNative.dispose()
        destroy(target)
    }

    private fun destroy(target: EGLSurface) {
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
        if (target != EGL_NO_SURFACE) eglDestroySurface(display, target)
        if (users == 0) {
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
            eglTerminate(display)
            eglReleaseThread()
            context = EGL_NO_CONTEXT
            display = EGL_NO_DISPLAY
        }
    }
}
