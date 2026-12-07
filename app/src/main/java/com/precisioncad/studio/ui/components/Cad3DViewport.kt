package com.precisioncad.studio.ui.components

import android.content.Context
import android.opengl.GLSurfaceView
import android.provider.Settings
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.precisioncad.studio.cad.model.CadUnit
import com.precisioncad.studio.cad.model3d.Model3DScene
import com.precisioncad.studio.cad.render3d.CadMeshRenderer
import com.precisioncad.studio.cad.render3d.CadRendererBackendKind
import com.precisioncad.studio.cad.render3d.Camera3D
import com.precisioncad.studio.cad.render3d.CinematicFrameState3D
import com.precisioncad.studio.cad.render3d.FilamentCadRenderer
import com.precisioncad.studio.cad.render3d.PreparedScene3D
import com.precisioncad.studio.cad.render3d.RenderPresentationState3D
import com.precisioncad.studio.cad.render3d.ScenePresentationInput3D
import com.precisioncad.studio.cad.render3d.TransitionPace
import com.precisioncad.studio.cad.render3d.prepareScene3D
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

object Cad3DViewportRuntime {
    /** JVM UI tests replace the native surface; real GPU tests must leave this unset. */
    var surfaceFactoryOverrideForTesting: ((Context) -> View)? = null
    /** Allows specific JVM tests to exercise choreographer progression under Robolectric. */
    var choreographerTransitionsInTesting: Boolean = false
}

@Composable
fun Cad3DViewportHost(
    scene: Model3DScene,
    prewarmedPreparedScene: PreparedScene3D?,
    camera: Camera3D,
    selectedId: String?,
    storageUnit: CadUnit,
    displayUnit: CadUnit,
    viewportWidthPx: Int,
    viewportHeightPx: Int,
    isTransitioning: Boolean,
    transitionProgress: Float,
    transitionTarget3D: Boolean,
    transitionNonce: Long,
    transitionPace: TransitionPace,
    presentation: RenderPresentationState3D,
    showDimensionGuides: Boolean,
    useFilamentBackend: Boolean,
    onBackendResolved: (CadRendererBackendKind) -> Unit,
    onOrbit: (Double, Double) -> Unit,
    onNavigate: (Double, Double, Double, Int) -> Unit,
    onPick: (Double, Double, Int, Int) -> Unit,
    onRevealDrawer: () -> Unit,
    onViewportSize: (Int, Int) -> Unit,
    onTransitionProgress: (Float) -> Unit,
    onTransitionComplete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val latestOnProgress by rememberUpdatedState(onTransitionProgress)
    val latestOnComplete by rememberUpdatedState(onTransitionComplete)

    LaunchedEffect(isTransitioning, transitionTarget3D, transitionNonce, transitionPace) {
        if (!isTransitioning) return@LaunchedEffect
        val target = if (transitionTarget3D) 1f else 0f
        if (Cad3DViewportRuntime.surfaceFactoryOverrideForTesting != null &&
            !Cad3DViewportRuntime.choreographerTransitionsInTesting
        ) {
            latestOnProgress(target)
            latestOnComplete()
            return@LaunchedEffect
        }

        val scale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        val durationSec = transitionPace.effectiveDurationSeconds(scale).coerceAtLeast(0.016f)
        val startProgress = transitionProgress.coerceIn(0f, 1f)
        var firstFrameNanos = -1L
        while (isActive) {
            val frameTimeNanos = withFrameNanos { it }
            if (firstFrameNanos < 0L) {
                firstFrameNanos = frameTimeNanos
            }
            val elapsedSec = ((frameTimeNanos - firstFrameNanos).coerceAtLeast(0L)) / 1_000_000_000f
            val t = (elapsedSec / durationSec).coerceIn(0f, 1f)
            latestOnProgress(startProgress + (target - startProgress) * t)
            if (t >= 1f) {
                latestOnComplete()
                break
            }
        }
    }

    val frameState: CinematicFrameState3D? = presentation.frameState
    val dimAlpha = if (isTransitioning) {
        (1f - presentation.progress * 3.5f).coerceIn(0f, 1f)
    } else if (showDimensionGuides) {
        1f
    } else {
        0f
    }

    Box(modifier = modifier.fillMaxSize()) {
        Cad3DViewport(
            scene = scene,
            prewarmedPreparedScene = prewarmedPreparedScene,
            camera = camera,
            selectedId = selectedId,
            presentation = presentation,
            gestureLocked = isTransitioning,
            useFilamentBackend = useFilamentBackend,
            onBackendResolved = onBackendResolved,
            onOrbit = onOrbit,
            onNavigate = onNavigate,
            onPick = onPick,
            onRevealDrawer = onRevealDrawer,
            onViewportSize = onViewportSize
        )

        CadDimensionOverlay3D(
            scene = scene,
            selectedNodeId = selectedId,
            camera = camera,
            storageUnit = storageUnit,
            displayUnit = displayUnit,
            presentation = ScenePresentationInput3D(presentation.progress, presentation.explodeFactor),
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            opacity = dimAlpha
        )

        CinematicLetterboxBars(
            letterboxFactor = frameState?.letterboxFactor ?: 0f
        )
    }
}

@Composable
fun Cad3DViewport(
    scene: Model3DScene,
    camera: Camera3D,
    selectedId: String?,
    onOrbit: (Double, Double) -> Unit,
    onNavigate: (Double, Double, Double, Int) -> Unit,
    onPick: (Double, Double, Int, Int) -> Unit,
    onRevealDrawer: () -> Unit,
    onViewportSize: (Int, Int) -> Unit,
    prewarmedPreparedScene: PreparedScene3D? = null,
    presentation: RenderPresentationState3D = RenderPresentationState3D(),
    gestureLocked: Boolean = false,
    useFilamentBackend: Boolean = false,
    onBackendResolved: (CadRendererBackendKind) -> Unit = {}
) {
    var localPrepared by remember(scene) { mutableStateOf<PreparedScene3D?>(null) }
    var failure by remember(scene) { mutableStateOf<String?>(null) }
    var filamentFailed by remember { mutableStateOf(false) }

    LaunchedEffect(scene, prewarmedPreparedScene) {
        if (prewarmedPreparedScene != null && prewarmedPreparedScene.scene === scene) {
            localPrepared = prewarmedPreparedScene
            failure = null
        } else {
            localPrepared = null
            try {
                localPrepared = withContext(Dispatchers.Default) { prepareScene3D(scene) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: "Unable to prepare 3D preview"
            }
        }
    }

    val snapshot = prewarmedPreparedScene?.takeIf { it.scene === scene } ?: localPrepared
    val activeUseFilament = useFilamentBackend && !filamentFailed && Cad3DViewportRuntime.surfaceFactoryOverrideForTesting == null
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    if (failure != null) {
        Column(Modifier.fillMaxSize().padding(80.dp).testTag("cad_3d_error")) {
            Text(failure ?: "3D preview unavailable")
            Text("Return to 2D to continue working.")
        }
    } else if (snapshot == null) {
        Box(Modifier.fillMaxSize().testTag("cad_3d_loading")) {
            Text("Preparing 3D preview…", Modifier.padding(80.dp))
        }
    } else if (activeUseFilament) {
        var filamentSurface by remember { mutableStateOf<FilamentCadSurfaceView?>(null) }
        DisposableEffect(lifecycle, filamentSurface) {
            val current = filamentSurface
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> current?.onResume()
                    Lifecycle.Event.ON_PAUSE -> current?.onPause()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) current?.onResume() else current?.onPause()
            onDispose { lifecycle.removeObserver(observer) }
        }
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { onViewportSize(it.width, it.height) }
                .testTag("cad_3d_viewport"),
            factory = { context ->
                FilamentCadSurfaceView(
                    context = context,
                    onFallbackToGles = {
                        filamentFailed = true
                    },
                    onBackendReady = onBackendResolved
                ).also { view -> filamentSurface = view }
            },
            update = { view ->
                view.touchDelegate.locked = gestureLocked
                view.touchDelegate.orbit = onOrbit
                view.touchDelegate.navigate = onNavigate
                view.touchDelegate.pick = onPick
                view.touchDelegate.revealDrawer = onRevealDrawer
                view.updateState(snapshot, camera, selectedId, presentation)
            },
            onRelease = { view ->
                view.disposeResources()
                filamentSurface = null
            }
        )
    } else {
        var glesSurface by remember { mutableStateOf<Cad3DSurface?>(null) }
        DisposableEffect(lifecycle, glesSurface) {
            val current = glesSurface
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> current?.onResume()
                    Lifecycle.Event.ON_PAUSE -> current?.onPause()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) current?.onResume() else current?.onPause()
            onDispose { lifecycle.removeObserver(observer) }
        }
        LaunchedEffect(activeUseFilament) {
            onBackendResolved(CadRendererBackendKind.GLES2)
        }
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { onViewportSize(it.width, it.height) }
                .testTag("cad_3d_viewport"),
            factory = { context ->
                Cad3DViewportRuntime.surfaceFactoryOverrideForTesting?.invoke(context)
                    ?: Cad3DSurface(context).also { view ->
                        glesSurface = view
                        view.onFailure = { message -> view.post { failure = message } }
                    }
            },
            update = { view ->
                if (view is Cad3DSurface) {
                    view.renderer.updateScene(snapshot)
                    view.renderer.updateCamera(camera)
                    view.renderer.updateSelection(selectedId)
                    view.renderer.updatePresentation(presentation)
                    view.touchDelegate.locked = gestureLocked
                    view.touchDelegate.orbit = onOrbit
                    view.touchDelegate.navigate = onNavigate
                    view.touchDelegate.pick = onPick
                    view.touchDelegate.revealDrawer = onRevealDrawer
                    view.requestRender()
                }
            },
            onRelease = { view ->
                if (view is Cad3DSurface) {
                    view.queueEvent { view.renderer.dispose() }
                    view.onPause()
                    glesSurface = null
                }
            }
        )
    }
}

private class Cad3DTouchDelegate(context: Context) {
    var locked: Boolean = false
    var orbit: (Double, Double) -> Unit = { _, _ -> }
    var navigate: (Double, Double, Double, Int) -> Unit = { _, _, _, _ -> }
    var pick: (Double, Double, Int, Int) -> Unit = { _, _, _, _ -> }
    var revealDrawer: () -> Unit = {}

    private var x = 0f
    private var y = 0f
    private var startX = 0f
    private var startY = 0f
    private var distance = 1.0
    private var suppressed = false
    private var moved = false
    private var edge = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = context.resources.displayMetrics.density

    fun onTouchEvent(event: MotionEvent, width: Int, height: Int, onPerformClick: () -> Unit): Boolean {
        if (locked) {
            suppressed = true
            moved = true
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x = event.x
                y = event.y
                startX = x
                startY = y
                suppressed = false
                moved = false
                edge = x < 36f * density
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                moved = true
                suppressed = false
                if (event.pointerCount == 2) {
                    x = (event.getX(0) + event.getX(1)) * 0.5f
                    y = (event.getY(0) + event.getY(1)) * 0.5f
                    distance = hypot((event.getX(0) - event.getX(1)).toDouble(), (event.getY(0) - event.getY(1)).toDouble())
                        .coerceAtLeast(1.0)
                } else {
                    suppressed = true
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                suppressed = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (suppressed) return true
                if (event.pointerCount == 2) {
                    val cx = (event.getX(0) + event.getX(1)) * 0.5f
                    val cy = (event.getY(0) + event.getY(1)) * 0.5f
                    val d = hypot((event.getX(0) - event.getX(1)).toDouble(), (event.getY(0) - event.getY(1)).toDouble())
                        .coerceAtLeast(1.0)
                    navigate((cx - x).toDouble(), (cy - y).toDouble(), (d / distance).coerceIn(0.5, 2.0), height.coerceAtLeast(1))
                    x = cx
                    y = cy
                    distance = d
                    moved = true
                } else if (event.pointerCount == 1) {
                    if (abs(event.x - startX) + abs(event.y - startY) > slop) moved = true
                    if (edge) {
                        if (event.x - startX > 40f * density) {
                            revealDrawer()
                            suppressed = true
                        }
                    } else if (moved) {
                        orbit((event.x - x).toDouble(), (event.y - y).toDouble())
                    }
                    x = event.x
                    y = event.y
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && !suppressed && !edge) {
                    onPerformClick()
                    pick(event.x.toDouble(), event.y.toDouble(), width, height)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                suppressed = true
                moved = true
            }
        }
        return true
    }
}

private class Cad3DSurface(context: Context) : GLSurfaceView(context) {
    var onFailure: (String) -> Unit = {}
    val renderer = CadMeshRenderer { onFailure(it) }
    val touchDelegate = Cad3DTouchDelegate(context)

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        touchDelegate.onTouchEvent(event, width, height) { performClick() }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

private class FilamentCadSurfaceView(
    context: Context,
    private val onFallbackToGles: () -> Unit,
    onBackendReady: (CadRendererBackendKind) -> Unit
) : SurfaceView(context) {

    val touchDelegate = Cad3DTouchDelegate(context)
    private val uiHelper = com.google.android.filament.android.UiHelper(
        com.google.android.filament.android.UiHelper.ContextErrorPolicy.DONT_CHECK
    )
    private val choreographer = Choreographer.getInstance()
    private var renderer: FilamentCadRenderer? = null
    private var paused = false
    private var frameScheduled = false
    private var disposed = false

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        frameScheduled = false
        if (disposed || paused || !uiHelper.isReadyToRender) return@FrameCallback
        renderer?.renderFrame(frameTimeNanos)
    }

    init {
        try {
            val r = FilamentCadRenderer(
                context = context,
                onFailure = {
                    post {
                        disposeResources()
                        onFallbackToGles()
                    }
                }
            )
            renderer = r
            onBackendReady(r.backendKind)

            uiHelper.renderCallback = object : com.google.android.filament.android.UiHelper.RendererCallback {
                override fun onNativeWindowChanged(surface: Surface) {
                    renderer?.attachSurface(surface)
                    requestRender()
                }

                override fun onDetachedFromSurface() {
                    renderer?.detachSurface()
                }

                override fun onResized(width: Int, height: Int) {
                    renderer?.resize(width, height)
                    requestRender()
                }
            }
            uiHelper.attachTo(this)
        } catch (error: Throwable) {
            android.util.Log.w("PrecisionCAD3D", "Filament surface init failed; falling back to GLES2", error)
            disposeResources()
            post { onFallbackToGles() }
        }
    }

    fun updateState(
        prepared: PreparedScene3D,
        camera: Camera3D,
        selectedId: String?,
        presentation: RenderPresentationState3D
    ) {
        val r = renderer ?: return
        r.updateScene(prepared)
        r.updateCamera(camera)
        r.updateSelection(selectedId)
        r.updatePresentation(presentation)
        requestRender()
    }

    fun requestRender() {
        if (disposed || paused || frameScheduled) return
        frameScheduled = true
        choreographer.postFrameCallback(frameCallback)
    }

    fun onResume() {
        paused = false
        requestRender()
    }

    fun onPause() {
        paused = true
        if (frameScheduled) {
            choreographer.removeFrameCallback(frameCallback)
            frameScheduled = false
        }
    }

    fun disposeResources() {
        if (disposed) return
        disposed = true
        onPause()
        uiHelper.detach()
        renderer?.dispose()
        renderer = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        touchDelegate.onTouchEvent(event, width, height) { performClick() }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
