package com.precisioncad.studio.ui.components

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.precisioncad.studio.cad.model3d.Model3DScene
import com.precisioncad.studio.cad.render3d.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

object Cad3DViewportRuntime {
    /** JVM UI tests replace the native surface; real GPU tests must leave this unset. */
    var surfaceFactoryOverrideForTesting: ((Context) -> View)? = null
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
    onViewportSize: (Int, Int) -> Unit
) {
    var prepared by remember { mutableStateOf<PreparedScene3D?>(null) }
    var failure by remember(scene) { mutableStateOf<String?>(null) }
    var surface by remember { mutableStateOf<Cad3DSurface?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(scene) {
        prepared = null
        try { prepared = withContext(Dispatchers.Default) { prepareScene3D(scene) } }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { failure = error.message ?: "Unable to prepare 3D preview" }
    }
    DisposableEffect(lifecycle, surface) {
        val current = surface
        val observer = LifecycleEventObserver { _, event ->
            when (event) { Lifecycle.Event.ON_RESUME -> current?.onResume(); Lifecycle.Event.ON_PAUSE -> current?.onPause(); else -> Unit }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) current?.onResume() else current?.onPause()
        onDispose { lifecycle.removeObserver(observer) }
    }
    val snapshot = prepared
    if (failure != null) {
        Column(Modifier.fillMaxSize().padding(80.dp).testTag("cad_3d_error")) { Text(failure ?: "3D preview unavailable"); Text("Return to 2D to continue working.") }
    } else if (snapshot == null) {
        Box(Modifier.fillMaxSize().testTag("cad_3d_loading")) { Text("Preparing 3D preview…", Modifier.padding(80.dp)) }
    } else {
        AndroidView(
            modifier = Modifier.fillMaxSize().onSizeChanged { onViewportSize(it.width, it.height) }.testTag("cad_3d_viewport"),
            factory = { context -> Cad3DViewportRuntime.surfaceFactoryOverrideForTesting?.invoke(context)
                ?: Cad3DSurface(context).also { view -> surface = view; view.onFailure = { message -> view.post { failure = message } } } },
            update = { view -> if (view is Cad3DSurface) {
                view.renderer.prepared = snapshot; view.renderer.camera = camera; view.renderer.selectedId = selectedId
                view.orbit = onOrbit; view.navigate = onNavigate; view.pick = onPick; view.revealDrawer = onRevealDrawer
                view.requestRender()
            } },
            onRelease = { view -> if (view is Cad3DSurface) { view.queueEvent { view.renderer.dispose() }; view.onPause(); surface = null } }
        )
    }
}

private class Cad3DSurface(context: Context) : GLSurfaceView(context) {
    var onFailure: (String) -> Unit = {}
    val renderer = CadMeshRenderer { onFailure(it) }
    var orbit: (Double, Double) -> Unit = { _, _ -> }
    var navigate: (Double, Double, Double, Int) -> Unit = { _, _, _, _ -> }
    var pick: (Double, Double, Int, Int) -> Unit = { _, _, _, _ -> }
    var revealDrawer: () -> Unit = {}
    private var x = 0f; private var y = 0f; private var startX = 0f; private var startY = 0f
    private var distance = 1.0; private var suppressed = false; private var moved = false; private var edge = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    init { setEGLContextClientVersion(2); setEGLConfigChooser(8, 8, 8, 8, 16, 0); setRenderer(renderer); renderMode = RENDERMODE_WHEN_DIRTY }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x = event.x; y = event.y; startX = x; startY = y; suppressed = false; moved = false
                edge = x < 36 * resources.displayMetrics.density
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                moved = true; suppressed = false
                if (event.pointerCount == 2) { x = (event.getX(0) + event.getX(1)) / 2; y = (event.getY(0) + event.getY(1)) / 2
                    distance = hypot((event.getX(0) - event.getX(1)).toDouble(), (event.getY(0) - event.getY(1)).toDouble()).coerceAtLeast(1.0) }
                else suppressed = true
            }
            MotionEvent.ACTION_POINTER_UP -> { suppressed = true }
            MotionEvent.ACTION_MOVE -> {
                if (suppressed) return true
                if (event.pointerCount == 2) {
                    val cx = (event.getX(0) + event.getX(1)) / 2; val cy = (event.getY(0) + event.getY(1)) / 2
                    val d = hypot((event.getX(0) - event.getX(1)).toDouble(), (event.getY(0) - event.getY(1)).toDouble()).coerceAtLeast(1.0)
                    navigate((cx - x).toDouble(), (cy - y).toDouble(), (d / distance).coerceIn(0.5, 2.0), height.coerceAtLeast(1))
                    x = cx; y = cy; distance = d; moved = true
                } else if (event.pointerCount == 1) {
                    if (abs(event.x - startX) + abs(event.y - startY) > slop) moved = true
                    if (edge) { if (event.x - startX > 40 * resources.displayMetrics.density) { revealDrawer(); suppressed = true } }
                    else if (moved) orbit((event.x - x).toDouble(), (event.y - y).toDouble())
                    x = event.x; y = event.y
                }
            }
            MotionEvent.ACTION_UP -> { if (!moved && !suppressed && !edge) { performClick(); pick(event.x.toDouble(), event.y.toDouble(), width, height) } }
            MotionEvent.ACTION_CANCEL -> { suppressed = true; moved = true }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
