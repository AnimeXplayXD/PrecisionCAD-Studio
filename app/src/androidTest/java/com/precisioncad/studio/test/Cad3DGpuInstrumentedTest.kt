package com.precisioncad.studio.test

import android.opengl.EGL14
import android.opengl.GLES20
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.precisioncad.studio.cad.model.CadLayer
import com.precisioncad.studio.cad.model3d.*
import com.precisioncad.studio.cad.render3d.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/** Must run on an Android GPU/emulator; JVM tests cannot establish shader/depth correctness. */
@RunWith(AndroidJUnit4::class)
class Cad3DGpuInstrumentedTest {
    @Test fun rendererDrawsNearestSurfaceAndRecreatesContext() {
        val mesh = MeshAsset("m", doubleArrayOf(-1.0, -1.0, 0.0, 1.0, -1.0, 0.0, 0.0, 1.0, 0.0), intArrayOf(0, 1, 2))
        val scene = Model3DScene(listOf(
            SceneNode3D("near", meshAssetId = "m", layerName = "red", transform = Transform3D(Vector3D(0.0, 0.0, 1.0))),
            SceneNode3D("far", meshAssetId = "m", layerName = "blue")
        ), listOf(mesh), listOf(CadLayer(name = "red", colorHex = 0xFFFF0000L), CadLayer(name = "blue", colorHex = 0xFF0000FFL)))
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
    private fun withContext(block: () -> Unit) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_DEPTH_SIZE, 16, EGL14.EGL_NONE)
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
            EGL14.eglDestroySurface(display, surface); EGL14.eglDestroyContext(display, context); EGL14.eglTerminate(display)
        }
    }
}
