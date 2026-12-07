package com.precisioncad.studio.test

import android.content.Context
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.filament.Engine
import com.precisioncad.studio.MainActivity
import com.precisioncad.studio.cad.document.CadDocument
import com.precisioncad.studio.cad.io.CadPcadPersistence
import com.precisioncad.studio.cad.io.PcadProjectDocument
import com.precisioncad.studio.cad.model.CadLayer
import com.precisioncad.studio.cad.model.CadUnit
import com.precisioncad.studio.cad.model3d.*
import com.precisioncad.studio.cad.render3d.*
import com.precisioncad.studio.ui.CadWorkspaceViewModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Must run on an Android GPU/emulator; JVM tests cannot establish shader/depth correctness. */
@RunWith(AndroidJUnit4::class)
class Cad3DGpuInstrumentedTest {

    private fun twoPlaneScene(): Model3DScene {
        val mesh = MeshAsset(
            "m",
            doubleArrayOf(-1.0, -1.0, 0.0, 1.0, -1.0, 0.0, 0.0, 1.0, 0.0),
            intArrayOf(0, 1, 2)
        )
        return Model3DScene(
            listOf(
                SceneNode3D("near", meshAssetId = "m", layerName = "red", transform = Transform3D(Vector3D(0.0, 0.0, 1.0))),
                SceneNode3D("far", meshAssetId = "m", layerName = "blue")
            ),
            listOf(mesh),
            listOf(CadLayer(name = "red", colorHex = 0xFFFF0000L), CadLayer(name = "blue", colorHex = 0xFF0000FFL))
        )
    }

    @Test
    fun rendererDrawsNearestSurfaceAndRecreatesContext() {
        val scene = twoPlaneScene()
        val renderer = CadMeshRenderer { fail(it) }.apply {
            prepared = prepareScene3D(scene)
            camera = Camera3D(azimuth = -90.0, elevation = 90.0, verticalSpan = 4.0)
        }
        repeat(2) { iteration ->
            withContext {
                renderer.onSurfaceCreated(null, null)
                renderer.onSurfaceChanged(null, 64, 64)
                renderer.onDrawFrame(null)
                val pixel = ByteBuffer.allocateDirect(4)
                GLES20.glReadPixels(32, 32, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixel)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
                assertTrue("Near red triangle must occlude the blue triangle", (pixel.get(0).toInt() and 255) > 100)
                assertTrue((pixel.get(2).toInt() and 255) < 20)
                if (iteration == 1) renderer.dispose()
            }
        }
    }

    @Test
    fun glesRendererSupportsPerspectiveAndPresentationPasses() {
        val scene = twoPlaneScene()
        val bounds = scene.worldBounds()
        val frame = CinematicChoreographer3D.computeFrame(0.55f, CameraPresetId.HERO, sceneBounds = bounds)
        val renderer = CadMeshRenderer { fail(it) }.apply {
            updateScene(prepareScene3D(scene))
            updateCamera(frame.camera.copy(target = Point3D(0.0, 0.0, 0.5), azimuth = -90.0, elevation = 85.0))
            updateSelection("near")
            updatePresentation(
                RenderPresentationState3D(
                    progress = 0.55f,
                    explodeFactor = 0.5f,
                    renderStyle = RenderStyleId.PBR,
                    atmosphere = AtmosphereId.GOLDEN,
                    frameState = frame
                )
            )
        }
        withContext {
            renderer.onSurfaceCreated(null, null)
            renderer.onSurfaceChanged(null, 64, 64)
            renderer.onDrawFrame(null)
            assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
            renderer.dispose()
        }
    }

    @Test
    fun filamentVulkanRendersNearestSurfaceAndPresentationPasses() {
        verifyFilamentBackend(Engine.Backend.VULKAN)
    }

    @Test
    fun filamentOpenGlFallbackRendersNearestSurfaceAndPresentationPasses() {
        verifyFilamentBackend(Engine.Backend.OPENGL)
    }

    private fun verifyFilamentBackend(backend: Engine.Backend) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val scene = twoPlaneScene()
        val prepared = prepareScene3D(scene)
        val pixels = ByteBuffer.allocateDirect(64 * 64 * 4).order(ByteOrder.nativeOrder())
        val done = CountDownLatch(1)

        inst.runOnMainSync {
            val renderer = FilamentCadRenderer(
                context = inst.targetContext,
                forcedBackend = backend,
                onFailure = { fail("Filament $backend failed: $it") }
            )
            try {
                val expectedKind = if (backend == Engine.Backend.VULKAN) {
                    CadRendererBackendKind.FILAMENT_VULKAN
                } else {
                    CadRendererBackendKind.FILAMENT_OPENGL
                }
                assertEquals(expectedKind, renderer.backendKind)
                renderer.createOffscreenSwapChain(64, 64)
                renderer.updateScene(prepared)
                renderer.updateCamera(
                    Camera3D(
                        target = Point3D(0.0, 0.0, 0.5),
                        azimuth = -90.0,
                        elevation = 90.0,
                        verticalSpan = 4.0,
                        projectionMode = CameraProjectionMode.ORTHOGRAPHIC
                    )
                )
                renderer.updatePresentation(
                    RenderPresentationState3D(
                        progress = 1f,
                        explodeFactor = 0f,
                        renderStyle = RenderStyleId.PBR,
                        atmosphere = AtmosphereId.GALLERY,
                        frameState = null
                    )
                )
                assertTrue(renderer.renderFrame(1_000_000L, pixels) { done.countDown() })
                renderer.engine.flushAndWait()
                assertTrue("readPixels did not complete for $backend", done.await(5, TimeUnit.SECONDS))

                val idx = (32 * 64 + 32) * 4
                val r = pixels.get(idx).toInt() and 255
                val b = pixels.get(idx + 2).toInt() and 255
                assertTrue("Near red triangle must occlude far blue triangle on $backend (r=$r, b=$b)", r > 70 && r > b)

                // Exercise perspective + transition frame + edge/ground passes + recreate offscreen swapchain
                val frame = CinematicChoreographer3D.computeFrame(0.6f, CameraPresetId.HERO, sceneBounds = prepared.bounds)
                renderer.updateCamera(frame.camera)
                renderer.updateSelection("near")
                renderer.updatePresentation(
                    RenderPresentationState3D(
                        progress = 0.6f,
                        explodeFactor = 0.5f,
                        renderStyle = RenderStyleId.BLUEPRINT,
                        atmosphere = AtmosphereId.NOCTURNE,
                        frameState = frame
                    )
                )
                renderer.createOffscreenSwapChain(96, 96)
                assertTrue(renderer.renderFrame(2_000_000L))
                renderer.engine.flushAndWait()
            } finally {
                renderer.dispose()
            }
        }
    }

    @Test
    fun filamentVulkanCrashGuardFallsBackToOpenGlAndResetsOnSuccess() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val prefs = context.getSharedPreferences("precision_cad_filament_prefs", Context.MODE_PRIVATE)
        val scene = twoPlaneScene()
        val prepared = prepareScene3D(scene)

        inst.runOnMainSync {
            prefs.edit().clear().commit()
            try {
                // 1) Normal unprobed launch uses Vulkan when hardware-eligible, then marks VERIFIED after a frame.
                val primary = FilamentCadRenderer(
                    context = context,
                    forcedBackend = null,
                    onFailure = { fail("Unexpected primary Filament failure: $it") }
                )
                try {
                    if (FilamentEngineFactory.isVulkanHardwareEligible(context)) {
                        assertEquals(CadRendererBackendKind.FILAMENT_VULKAN, primary.backendKind)
                        primary.createOffscreenSwapChain(64, 64)
                        primary.updateScene(prepared)
                        primary.updateCamera(
                            Camera3D(
                                target = Point3D(0.0, 0.0, 0.5),
                                azimuth = -90.0,
                                elevation = 90.0,
                                verticalSpan = 4.0
                            )
                        )
                        assertTrue(primary.renderFrame(1_000_000L))
                        primary.engine.flushAndWait()
                        assertEquals("VERIFIED", prefs.getString("vulkan_probe_state", null))
                    } else {
                        assertEquals(CadRendererBackendKind.FILAMENT_OPENGL, primary.backendKind)
                    }
                } finally {
                    primary.dispose()
                }

                // 2) Simulated crash while PROBING forces automatic fallback to Filament OpenGL ES on next launch.
                prefs.edit().putString("vulkan_probe_state", "PROBING").commit()
                val fallback = FilamentCadRenderer(
                    context = context,
                    forcedBackend = null,
                    onFailure = { fail("Unexpected OpenGL fallback failure: $it") }
                )
                try {
                    assertEquals(CadRendererBackendKind.FILAMENT_OPENGL, fallback.backendKind)
                } finally {
                    fallback.dispose()
                }
            } finally {
                prefs.edit().clear().commit()
            }
        }
    }

    @Test
    fun liveMainActivityMountsFilamentAndGlesAcrossPauseResumeRecreateAndBackendToggle() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val prefs = context.getSharedPreferences("precision_cad_filament_prefs", Context.MODE_PRIVATE)
        inst.runOnMainSync { prefs.edit().clear().commit() }

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val expectedVulkan = FilamentEngineFactory.isVulkanHardwareEligible(context)
                val expectedFilamentKind = if (expectedVulkan) {
                    CadRendererBackendKind.FILAMENT_VULKAN
                } else {
                    CadRendererBackendKind.FILAMENT_OPENGL
                }

                scenario.onActivity { activity ->
                    val vm = extractViewModel(activity)
                    vm.restoreCompleteDocument(mixedDocument())
                    vm.show3DViewport(true)
                }

                // Wait for Choreographer transition + Filament surface creation + layout + backend resolution.
                waitUntilOnActivity(scenario, timeoutMs = 15_000L) { activity ->
                    val vm = extractViewModel(activity)
                    val surface = findDescendant(activity.window.decorView) { it.javaClass.simpleName == "FilamentCadSurfaceView" }
                    vm.uiState.value.show3DViewport &&
                        !vm.uiState.value.isTransitioning3D &&
                        vm.uiState.value.activeBackendLabel3D == expectedFilamentKind.displayName &&
                        surface != null && surface.width > 0 && surface.height > 0
                }

                // Mutate presentation effects while rendering live on hardware.
                scenario.onActivity { activity ->
                    val vm = extractViewModel(activity)
                    vm.set3DRenderStyle(RenderStyleId.CLAY)
                    vm.set3DAtmosphere(AtmosphereId.GOLDEN)
                    vm.set3DExplodeFactor(0.65f)
                    vm.select3DCameraPreset(CameraPresetId.HERO)
                }
                Thread.sleep(250)

                // Exercise Activity pause / resume lifecycle.
                scenario.moveToState(Lifecycle.State.STARTED)
                Thread.sleep(200)
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitUntilOnActivity(scenario, timeoutMs = 10_000L) { activity ->
                    val vm = extractViewModel(activity)
                    val surface = findDescendant(activity.window.decorView) { it.javaClass.simpleName == "FilamentCadSurfaceView" }
                    vm.uiState.value.activeBackendLabel3D == expectedFilamentKind.displayName &&
                        surface != null && surface.isAttachedToWindow
                }

                // Toggle backend to GLES2 (Cad3DSurface), verify live swap, then toggle back to Filament.
                scenario.onActivity { activity -> extractViewModel(activity).set3DUseFilamentBackend(false) }
                waitUntilOnActivity(scenario, timeoutMs = 10_000L) { activity ->
                    val vm = extractViewModel(activity)
                    val glesView = findDescendant(activity.window.decorView) { it is GLSurfaceView }
                    vm.uiState.value.activeBackendLabel3D == CadRendererBackendKind.GLES2.displayName &&
                        glesView != null && glesView.width > 0 && glesView.height > 0
                }

                scenario.onActivity { activity -> extractViewModel(activity).set3DUseFilamentBackend(true) }
                waitUntilOnActivity(scenario, timeoutMs = 15_000L) { activity ->
                    val vm = extractViewModel(activity)
                    val filamentView = findDescendant(activity.window.decorView) { it.javaClass.simpleName == "FilamentCadSurfaceView" }
                    vm.uiState.value.activeBackendLabel3D == expectedFilamentKind.displayName &&
                        filamentView != null && filamentView.width > 0 && filamentView.height > 0
                }

                // Recreate Activity (simulating rotation/config change) and confirm clean Filament re-creation.
                scenario.recreate()
                waitUntilOnActivity(scenario, timeoutMs = 15_000L) { activity ->
                    val vm = extractViewModel(activity)
                    val filamentView = findDescendant(activity.window.decorView) { it.javaClass.simpleName == "FilamentCadSurfaceView" }
                    vm.uiState.value.show3DViewport &&
                        vm.uiState.value.activeBackendLabel3D == expectedFilamentKind.displayName &&
                        filamentView != null && filamentView.width > 0 && filamentView.height > 0
                }

                // Teardown cleanly back to 2D drafting viewport.
                scenario.onActivity { activity ->
                    val vm = extractViewModel(activity)
                    vm.show3DViewport(false)
                    vm.skip3DTransition()
                }
                waitUntilOnActivity(scenario, timeoutMs = 10_000L) { activity ->
                    val vm = extractViewModel(activity)
                    val anySurface = findDescendant(activity.window.decorView) { it is SurfaceView }
                    !vm.uiState.value.show3DViewport && anySurface == null
                }
            }
        } finally {
            inst.runOnMainSync { prefs.edit().clear().commit() }
        }
    }

    private fun extractViewModel(activity: MainActivity): CadWorkspaceViewModel {
        val field = MainActivity::class.java.getDeclaredField("workspaceViewModel\$delegate").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        return (field.get(activity) as Lazy<CadWorkspaceViewModel>).value
    }

    private fun mixedDocument(): CadDocument {
        val baseLayer = CadLayer(name = "0")
        val upperLayer = CadLayer(name = "UPPER")
        val mesh = MeshAsset(
            "cube",
            doubleArrayOf(
                -10.0, -10.0, 0.0, 10.0, -10.0, 0.0, 10.0, 10.0, 0.0, -10.0, 10.0, 0.0,
                -10.0, -10.0, 10.0, 10.0, -10.0, 10.0, 10.0, 10.0, 10.0, -10.0, 10.0, 10.0
            ),
            intArrayOf(
                0, 2, 1, 0, 3, 2,
                4, 5, 6, 4, 6, 7,
                0, 1, 5, 0, 5, 4,
                2, 3, 7, 2, 7, 6,
                1, 2, 6, 1, 6, 5,
                0, 4, 7, 0, 7, 3
            )
        )
        val layers = listOf(baseLayer, upperLayer)
        val drawing = PcadProjectDocument(
            projectName = "Device_GPU_Test",
            storageUnit = CadUnit.MM,
            displayUnit = CadUnit.MM,
            layers = layers
        )
        val scene = Model3DScene(
            nodes = listOf(
                SceneNode3D("base", meshAssetId = "cube", layerName = "0"),
                SceneNode3D("cap", meshAssetId = "cube", layerName = "UPPER", transform = Transform3D(Vector3D(0.0, 0.0, 15.0)))
            ),
            assets = listOf(mesh),
            layers = layers
        )
        return CadDocument(drawing, scene)
    }

    private fun waitUntilOnActivity(
        scenario: ActivityScenario<MainActivity>,
        timeoutMs: Long,
        predicate: (MainActivity) -> Boolean
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var passed = false
        while (!passed && System.nanoTime() < deadline) {
            scenario.onActivity { activity -> passed = predicate(activity) }
            if (!passed) Thread.sleep(50)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", passed)
    }

    private fun findDescendant(root: View, predicate: (View) -> Boolean): View? {
        if (predicate(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findDescendant(root.getChildAt(i), predicate)?.let { return it }
            }
        }
        return null
    }

    private fun withContext(block: () -> Unit) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 16, EGL14.EGL_NONE
        )
        assertTrue(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0))
        assertTrue("ES2 RGBA/depth config required", count[0] > 0)
        val config = requireNotNull(configs[0])
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 64, EGL14.EGL_HEIGHT, 64, EGL14.EGL_NONE), 0)
        try {
            assertTrue(EGL14.eglMakeCurrent(display, surface, surface, context))
            block()
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }
}
