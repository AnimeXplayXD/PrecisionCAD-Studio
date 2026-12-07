package com.precisioncad.studio

import androidx.compose.ui.geometry.Offset
import com.precisioncad.studio.cad.kernel.ViewportTransform
import com.precisioncad.studio.cad.model.CadLayer
import com.precisioncad.studio.cad.model.CadUnit
import com.precisioncad.studio.cad.model.Point2D
import com.precisioncad.studio.cad.model3d.*
import com.precisioncad.studio.cad.render3d.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class CadCinematicChoreographerTest {

    @Test
    fun `cameraFromPlanarViewport matches 2D ViewportTransform pixel projection 1 to 1`() {
        val vp = ViewportTransform(panScreenX = 317.5f, panScreenY = 642.25f, pixelsPerModelUnit = 4.75f)
        val width = 1080
        val height = 1920
        val cam = CinematicChoreographer3D.cameraFromPlanarViewport(vp, width, height)
        assertEquals(-90.0, cam.azimuth, 1e-9)
        assertEquals(90.0, cam.elevation, 1e-9)
        assertEquals(CameraProjectionMode.ORTHOGRAPHIC, cam.projectionMode)

        for (pt2d in listOf(Point2D(0.0, 0.0), Point2D(42.5, -18.25), Point2D(-120.0, 85.0))) {
            val s2d: Offset = vp.modelToScreen(pt2d)
            val s3d = cam.project(Point3D(pt2d.x, pt2d.y, 0.0), width, height)
            assertEquals(s2d.x.toDouble(), s3d.first, 1e-3)
            assertEquals(s2d.y.toDouble(), s3d.second, 1e-3)
        }
    }

    @Test
    fun `computeFrame starts aligned overhead and settles into preset projection modes`() {
        val bounds = BoundingBox3D(Point3D(-10.0, -5.0, 0.0), Point3D(10.0, 5.0, 8.0))
        val f0 = CinematicChoreographer3D.computeFrame(0f, CameraPresetId.ISO, sceneBounds = bounds)
        assertEquals(-90.0, f0.camera.azimuth, 1e-9)
        assertEquals(90.0, f0.camera.elevation, 1e-9)
        assertEquals(CameraProjectionMode.ORTHOGRAPHIC, f0.camera.projectionMode)
        assertEquals(0f, f0.letterboxFactor, 1e-6f)

        val fMid = CinematicChoreographer3D.computeFrame(0.5f, CameraPresetId.HERO, sceneBounds = bounds)
        assertEquals(CameraProjectionMode.PERSPECTIVE, fMid.camera.projectionMode)
        assertTrue(fMid.letterboxFactor > 0.9f)
        assertTrue(fMid.scanRingOpacity > 0f)

        val fIso = CinematicChoreographer3D.computeFrame(1f, CameraPresetId.ISO, sceneBounds = bounds)
        assertEquals(CameraProjectionMode.ORTHOGRAPHIC, fIso.camera.projectionMode)
        assertEquals(45.0, fIso.camera.azimuth, 1e-6)
        assertEquals(Camera3D.ISOMETRIC_ELEVATION, fIso.camera.elevation, 1e-6)
        assertEquals(0f, fIso.letterboxFactor, 1e-5f)

        val fTop = CinematicChoreographer3D.computeFrame(1f, CameraPresetId.TOP, sceneBounds = bounds)
        assertEquals(CameraProjectionMode.ORTHOGRAPHIC, fTop.camera.projectionMode)
        assertEquals(-90.0, fTop.camera.azimuth, 1e-6)
        assertEquals(90.0, fTop.camera.elevation, 1e-6)

        for (preset in listOf(CameraPresetId.HERO, CameraPresetId.LOW, CameraPresetId.ORBIT)) {
            val settled = CinematicChoreographer3D.computeFrame(1f, preset, sceneBounds = bounds)
            assertEquals(CameraProjectionMode.PERSPECTIVE, settled.camera.projectionMode)
        }
    }

    @Test
    fun `dolly zoom maintains smooth effective vertical span without discontinuities`() {
        var prevSpan = CinematicChoreographer3D.computeFrame(
            0f, CameraPresetId.HERO, startVerticalSpan = 100.0, heroVerticalSpan = 60.0
        ).camera.effectiveVerticalSpan()

        for (step in 1..20) {
            val p = step / 20f
            val span = CinematicChoreographer3D.computeFrame(
                p, CameraPresetId.HERO, startVerticalSpan = 100.0, heroVerticalSpan = 60.0
            ).camera.effectiveVerticalSpan()
            assertTrue("Span jump too large at p=$p: $prevSpan -> $span", kotlin.math.abs(span - prevSpan) < 10.0)
            prevSpan = span
        }
        assertEquals(60.0, prevSpan, 1e-4)
    }

    @Test
    fun `staggered layer extrusion builds layer 0 before top layers and honors reduced motion`() {
        val early0 = CinematicChoreographer3D.getLayerExtrusion(0.22f, layer = 0, maxLayer = 4)
        val early4 = CinematicChoreographer3D.getLayerExtrusion(0.22f, layer = 4, maxLayer = 4)
        assertTrue(early0.scaleZ > early4.scaleZ)
        assertEquals(0.008f, early4.scaleZ, 1e-6f)

        val done0 = CinematicChoreographer3D.getLayerExtrusion(1f, layer = 0, maxLayer = 4)
        val done4 = CinematicChoreographer3D.getLayerExtrusion(1f, layer = 4, maxLayer = 4)
        assertEquals(1f, done0.scaleZ, 1e-6f)
        assertEquals(1f, done4.scaleZ, 1e-6f)
        assertEquals(1f, done4.solidOpacity, 1e-6f)

        assertEquals(0.15f, TransitionPace.CRISP.effectiveDurationSeconds(0f), 1e-6f)
        assertEquals(0.15f, TransitionPace.DRAMATIC.effectiveDurationSeconds(0f), 1e-6f)
        assertEquals(1.25f, TransitionPace.CRISP.effectiveDurationSeconds(1f), 1e-6f)
        assertEquals(2.20f, TransitionPace.DRAMATIC.effectiveDurationSeconds(1f), 1e-6f)
    }

    @Test
    fun `dimension guides track displayed explode position while preserving true unscaled model measurements`() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val mesh = MeshAsset(
                "block",
                doubleArrayOf(
                    0.0, 0.0, 0.0,
                    50.8, 0.0, 0.0,
                    50.8, 25.4, 0.0,
                    0.0, 25.4, 0.0,
                    0.0, 0.0, 12.7,
                    50.8, 0.0, 12.7,
                    50.8, 25.4, 12.7,
                    0.0, 25.4, 12.7
                ),
                intArrayOf(0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7)
            )
            val layers = listOf(CadLayer(name = "0"), CadLayer(name = "UPPER"))
            val scene = Model3DScene(
                nodes = listOf(
                    SceneNode3D("n1", meshAssetId = "block", layerName = "UPPER", transform = Transform3D(Vector3D(0.0, 0.0, 25.4)))
                ),
                assets = listOf(mesh),
                layers = layers
            )

            val staticGuides = requireNotNull(
                DimensionGuidesCalculator3D.compute(
                    scene, "n1", CadUnit.MM, CadUnit.IN, ScenePresentationInput3D(progress = 1f, explodeFactor = 0f)
                )
            )
            val explodedGuides = requireNotNull(
                DimensionGuidesCalculator3D.compute(
                    scene, "n1", CadUnit.MM, CadUnit.IN, ScenePresentationInput3D(progress = 0.5f, explodeFactor = 1f)
                )
            )

            // True unscaled values remain exact in inches with Locale.ROOT decimal '.'
            assertEquals(2.0, explodedGuides.widthDisplay, 1e-6)
            assertEquals(1.0, explodedGuides.depthDisplay, 1e-6)
            assertEquals(0.5, explodedGuides.heightDisplay, 1e-6)
            assertEquals(1.0, explodedGuides.elevationDisplay, 1e-6)
            assertEquals("W 2 in", explodedGuides.widthLabel)
            assertEquals("D 1 in", explodedGuides.depthLabel)
            assertEquals("H 0.5 in · EL +1 in", explodedGuides.heightLabel)

            // Witness anchor Z moves with displayed presentation offset when exploded vs static
            assertNotEquals(staticGuides.widthAnchor.z, explodedGuides.widthAnchor.z, 1e-3)
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun `picking accounts for displayed explode transform in both orthographic and perspective modes`() {
        val box = MeshAsset(
            "cube",
            doubleArrayOf(
                -5.0, -5.0, 0.0, 5.0, -5.0, 0.0, 5.0, 5.0, 0.0, -5.0, 5.0, 0.0,
                -5.0, -5.0, 4.0, 5.0, -5.0, 4.0, 5.0, 5.0, 4.0, -5.0, 5.0, 4.0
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
        val layers = listOf(CadLayer(name = "BASE"), CadLayer(name = "TOP_CAP"))
        val scene = Model3DScene(
            nodes = listOf(
                SceneNode3D("base", meshAssetId = "cube", layerName = "BASE"),
                SceneNode3D("cap", meshAssetId = "cube", layerName = "TOP_CAP", transform = Transform3D(Vector3D(0.0, 0.0, 10.0)))
            ),
            assets = listOf(box),
            layers = layers
        )

        val pres = ScenePresentationInput3D(progress = 1f, explodeFactor = 1f)
        val dispCap = ScenePresentation3D.displayedNodeTransform(scene, "cap", pres)
        val displayedCenter = dispCap.apply(Point3D(0.0, 0.0, 2.0))
        val unexplodedCenter = Point3D(0.0, 0.0, 12.0)
        assertTrue(displayedCenter.z > unexplodedCenter.z + 2.0)

        for (mode in listOf(CameraProjectionMode.ORTHOGRAPHIC, CameraProjectionMode.PERSPECTIVE)) {
            val cam = Camera3D(
                target = Point3D(0.0, 0.0, 10.0),
                azimuth = 0.0,
                elevation = 0.0,
                verticalSpan = 40.0,
                projectionMode = mode,
                fovDegrees = 35.0
            )
            val width = 800
            val height = 800
            val depth = cam.depth(ScenePresentation3D.displayedWorldBounds(scene, pres))
            val explodedScreen = cam.project(displayedCenter, width, height)
            val hitExploded = ScenePicking3D.pick(
                scene = scene,
                ray = cam.ray(explodedScreen.first, explodedScreen.second, width, height, depth),
                presentation = pres
            )
            assertEquals("cap", hitExploded)

            val staticHitAtExplodedScreen = ScenePicking3D.pick(
                scene = scene,
                ray = cam.ray(explodedScreen.first, explodedScreen.second, width, height, depth),
                presentation = ScenePresentationInput3D(progress = 1f, explodeFactor = 0f)
            )
            assertNotEquals("Exploded screen ray should not hit static cap position ($mode)", "cap", staticHitAtExplodedScreen)
        }
    }
}
