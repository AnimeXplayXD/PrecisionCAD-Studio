package com.precisioncad.studio

import com.precisioncad.studio.cad.model.CadLayer
import com.precisioncad.studio.cad.model3d.*
import com.precisioncad.studio.cad.render3d.*
import org.junit.Assert.*
import org.junit.Test

class CadViewport3DTest {
    @Test fun `projection and ray agree for arbitrary orientation and large coordinates`() {
        val camera = Camera3D(Point3D(1e9, -1e9, 500.0), 23.0, 51.0, 200.0)
        val point = camera.target + camera.right * 20.0 + camera.up * -10.0
        val screen = camera.project(point, 800, 600)
        val ray = camera.ray(screen.first, screen.second, 800, 600, 300.0)
        assertEquals(0.0, ray.pointAt(300.0).distanceTo(point), 1e-6)
        assertEquals(1.0, camera.right.length, 1e-12)
        assertEquals(0.0, camera.right.dot(camera.up), 1e-12)
    }
    @Test fun `fit keeps every rotated corner in portrait and landscape`() {
        val box = BoundingBox3D(Point3D(-20.0, -100.0, -5.0), Point3D(60.0, 50.0, 40.0))
        for ((w, h) in listOf(400 to 900, 1200 to 500)) {
            val camera = Camera3D().fit(box, w.toDouble() / h)
            for (x in listOf(box.min.x, box.max.x)) for (y in listOf(box.min.y, box.max.y)) for (z in listOf(box.min.z, box.max.z)) {
                val p = camera.project(Point3D(x, y, z), w, h)
                assertTrue(p.first in 0.0..w.toDouble()); assertTrue(p.second in 0.0..h.toDouble())
            }
        }
    }
    @Test fun `orbit pan zoom and pole views remain finite and navigation is reversible`() {
        val camera = Camera3D()
        val panned = camera.navigate(20.0, -40.0, 2.0, 600)
        assertEquals(50.0, panned.verticalSpan, 0.0)
        val moved = panned.navigate(-40.0, 80.0, 0.5, 600)
        assertEquals(0.0, moved.target.distanceTo(camera.target), 1e-12)
        assertEquals(89.5, camera.orbit(10.0, 1e5).elevation, 0.0)
        for (e in listOf(-90.0, 90.0)) assertEquals(1.0, camera.copy(elevation = e).up.length, 1e-12)
        assertThrows(IllegalArgumentException::class.java) { camera.navigate(0.0, 0.0, 0.0, 600) }
    }
    @Test fun `fit respects overlay rectangle and camera units rescale reversibly`() {
        val box = BoundingBox3D(Point3D(-10.0, -10.0, -10.0), Point3D(10.0, 10.0, 10.0))
        val camera = Camera3D().fitViewport(box, 600, 1000, 30.0, 180.0, 570.0, 600.0)
        for (x in listOf(-10.0, 10.0)) for (y in listOf(-10.0, 10.0)) for (z in listOf(-10.0, 10.0)) {
            val point = camera.project(Point3D(x, y, z), 600, 1000)
            assertTrue(point.first in 30.0..570.0); assertTrue(point.second in 180.0..600.0)
        }
        val restored = camera.rescaled(1.0 / 25.4).rescaled(25.4)
        assertEquals(camera.verticalSpan, restored.verticalSpan, 1e-9)
        assertEquals(0.0, camera.target.distanceTo(restored.target), 1e-9)
    }
    @Test fun `isometric view gives equal projected lengths to all three axes`() {
        val camera = Camera3D()
        val origin = camera.project(Point3D.ORIGIN, 800, 600)
        val lengths = listOf(Vector3D.X, Vector3D.Y, Vector3D.Z).map {
            val screen = camera.project(Point3D.ORIGIN + it, 800, 600)
            kotlin.math.hypot(screen.first - origin.first, screen.second - origin.second)
        }
        assertEquals(lengths[0], lengths[1], 1e-9)
        assertEquals(lengths[0], lengths[2], 1e-9)
    }
    private fun scene(hiddenNear: Boolean = false, lockNear: Boolean = false): Model3DScene {
        val mesh = MeshAsset("triangle", doubleArrayOf(-1.0, -1.0, 0.0, 1.0, -1.0, 0.0, 0.0, 1.0, 0.0), intArrayOf(0, 1, 2))
        return Model3DScene(listOf(
            SceneNode3D("far", meshAssetId = mesh.id),
            SceneNode3D("near", meshAssetId = mesh.id, transform = Transform3D(Vector3D(0.0, 0.0, 2.0), scale = 2.0), isVisible = !hiddenNear, isLocked = lockNear)
        ), listOf(mesh))
    }
    @Test fun `picking resolves nearest transformed instance and ignores hidden geometry`() {
        val ray = Ray3D(Point3D(0.0, 0.0, 10.0), Vector3D(0.0, 0.0, -1.0))
        assertEquals("near", ScenePicking3D.pick(scene(), ray))
        assertEquals("far", ScenePicking3D.pick(scene(hiddenNear = true), ray))
        assertEquals("near", ScenePicking3D.pick(scene(lockNear = true), ray)) // Inspectable, never editable.
        assertNull(ScenePicking3D.pick(scene(), Ray3D(Point3D(10.0, 10.0, 10.0), Vector3D(0.0, 0.0, -1.0))))
        assertThrows(IllegalArgumentException::class.java) { ScenePicking3D.pick(scene(), ray, maxTriangles = 1) }
    }
    @Test fun `preparation shares instances recenters double geometry and excludes hidden objects`() {
        val prepared = prepareScene3D(scene())
        assertEquals(1, prepared.meshes.size)
        assertEquals(3, prepared.meshes.getValue("triangle").count)
        val shiftedMesh = MeshAsset("shifted", doubleArrayOf(1e9, 1e9, 0.0, 1e9 + 0.01, 1e9, 0.0, 1e9, 1e9 + 0.01, 0.0), intArrayOf(0, 1, 2))
        val data = prepareScene3D(Model3DScene(listOf(SceneNode3D("n", meshAssetId = "shifted")), listOf(shiftedMesh))).meshes.getValue("shifted").data
        assertTrue(kotlin.math.abs(data.get(0)) < 0.01f)
        assertTrue(data.get(0) != data.get(6))
        val frozen = Model3DScene(scene().nodes.values, scene().assets.values, listOf(CadLayer(name = "0", isFrozen = true)))
        assertTrue(prepareScene3D(frozen).meshes.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            prepareScene3D(Model3DScene((0..2048).map { SceneNode3D("n$it", meshAssetId = "triangle") }, scene().assets.values))
        }
    }
}
