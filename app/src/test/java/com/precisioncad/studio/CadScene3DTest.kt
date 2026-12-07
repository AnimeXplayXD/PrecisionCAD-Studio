package com.precisioncad.studio

import com.precisioncad.studio.cad.model.CadLayer
import com.precisioncad.studio.cad.model3d.*
import org.junit.Assert.*
import org.junit.Test

class CadScene3DTest {
    private fun assertPoint(expected: Point3D, actual: Point3D, tolerance: Double = 1e-9) {
        assertEquals(expected.x, actual.x, tolerance)
        assertEquals(expected.y, actual.y, tolerance)
        assertEquals(expected.z, actual.z, tolerance)
    }
    private fun triangle() = MeshAsset("triangle", doubleArrayOf(0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 1.0, 0.0), intArrayOf(0, 1, 2))
    private fun rejects(block: () -> Unit) { assertThrows(IllegalArgumentException::class.java, block) }

    @Test fun `right handed rotations compose in parent child order and invert`() {
        val parent = Transform3D(Vector3D(10.0, 20.0, 30.0), QuaternionD.axisAngle(Vector3D.Z, 90.0), 2.0)
        val child = Transform3D(Vector3D(3.0, 0.0, 0.0), QuaternionD.axisAngle(Vector3D.X, 90.0), 0.5)
        val point = Point3D(0.0, 1.0, 0.0)
        val combined = parent.compose(child)
        assertPoint(Point3D(10.0, 26.0, 31.0), combined.apply(point))
        assertPoint(parent.apply(child.apply(point)), combined.apply(point))
        assertPoint(point, combined.inverse().apply(combined.apply(point)))
        for (angle in -180..180 step 15) {
            val transform = Transform3D(Vector3D(3.0, -7.0, 11.0), QuaternionD.axisAngle(Vector3D(1.0, 2.0, 3.0), angle.toDouble()), 2.5)
            assertPoint(point, transform.inverse().apply(transform.apply(point)))
        }
    }
    @Test fun `coordinate conversion preserves meters scale up axis and handedness`() {
        assertPoint(Point3D(1000.0, 0.0, 0.0), GltfCoordinates.toDomain(Point3D(1.0, 0.0, 0.0)))
        assertPoint(Point3D(0.0, 0.0, 1000.0), GltfCoordinates.toDomain(Point3D(0.0, 1.0, 0.0)))
        assertPoint(Point3D(0.0, -1000.0, 0.0), GltfCoordinates.toDomain(Point3D(0.0, 0.0, 1.0)))
        val point = Point3D(1.25, -2.5, 3.75)
        assertPoint(point, GltfCoordinates.fromDomain(GltfCoordinates.toDomain(point)))
    }
    @Test fun `invalid numeric inputs fail and extreme finite directions normalize`() {
        rejects { Point3D(Double.NaN, 0.0, 0.0) }
        rejects { Vector3D(0.0, Double.POSITIVE_INFINITY, 0.0) }
        rejects { Vector3D.ZERO.normalized() }
        rejects { QuaternionD.of(0.0, 0.0, 0.0, 0.0) }
        rejects { QuaternionD.axisAngle(Vector3D.Z, Double.NaN) }
        for (scale in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) rejects { Transform3D(scale = scale) }
        assertEquals(1.0, Vector3D(Double.MAX_VALUE, Double.MAX_VALUE, 0.0).normalized().length, 1e-12)
        assertEquals(1.0, Vector3D(Double.MIN_VALUE, 0.0, 0.0).normalized().length, 1e-12)
        val rotation = QuaternionD.of(0.0, 0.0, Double.MAX_VALUE, Double.MAX_VALUE)
        assertPoint(Point3D(0.0, 1.0, 0.0), Point3D.ORIGIN + rotation.rotate(Vector3D.X))
    }
    @Test fun `workplane maps local sketches and ray intersections reject parallel and rear hits`() {
        val plane = Workplane3D(Point3D(10.0, 20.0, 30.0), QuaternionD.axisAngle(Vector3D.X, 90.0))
        assertPoint(Point3D(12.0, 20.0, 33.0), plane.toWorld(2.0, 3.0))
        val local = plane.toLocal(plane.toWorld(2.0, 3.0, 4.0))
        assertPoint(Point3D(2.0, 3.0, 4.0), Point3D.ORIGIN + local)
        assertPoint(Point3D(0.0, 0.0, 0.0), requireNotNull(Workplane3D().intersect(Ray3D(Point3D(0.0, 0.0, 5.0), Vector3D(0.0, 0.0, -2.0)))))
        assertNull(Workplane3D().intersect(Ray3D(Point3D(0.0, 0.0, 5.0), Vector3D.Z)))
        assertNull(Workplane3D().intersect(Ray3D(Point3D(0.0, 0.0, 5.0), Vector3D.X)))
    }
    @Test fun `transformed bounds include every rotated corner`() {
        val box = BoundingBox3D(Point3D(0.0, 0.0, 0.0), Point3D(2.0, 1.0, 3.0))
        val transformed = box.transformed(Transform3D(Vector3D(10.0, 0.0, 0.0), QuaternionD.axisAngle(Vector3D.Z, 90.0), 2.0))
        assertPoint(Point3D(8.0, 0.0, 0.0), transformed.min)
        assertPoint(Point3D(10.0, 4.0, 6.0), transformed.max)
        rejects { BoundingBox3D(Point3D(1.0, 0.0, 0.0), Point3D.ORIGIN) }
    }
    @Test fun `mesh buffers are immutable and malformed or excessive buffers fail`() {
        val positions = doubleArrayOf(0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 1.0, 0.0)
        val indices = intArrayOf(0, 1, 2)
        val mesh = MeshAsset("m", positions, indices)
        positions[0] = 100.0; indices[0] = 99
        mesh.copyPositions()[0] = 999.0; mesh.copyIndices()[0] = 99
        assertPoint(Point3D.ORIGIN, mesh.vertex(0))
        assertArrayEquals(intArrayOf(0, 1, 2), mesh.copyIndices())
        rejects { MeshAsset("m", positions, indices) }
        rejects { MeshAsset("m", doubleArrayOf(0.0), intArrayOf(0, 0, 0)) }
        rejects { MeshAsset("m", doubleArrayOf(Double.NaN, 0.0, 0.0), intArrayOf(0, 0, 0)) }
        rejects { MeshAsset("m", mesh.copyPositions(), mesh.copyIndices(), maxVertices = 2) }
        rejects { MeshAsset("m", mesh.copyPositions(), intArrayOf(0, 1, 2, 0, 1, 2), maxTriangles = 1) }
    }
    @Test fun `scene hierarchy resolves instances and bounds without copying assets`() {
        val mesh = triangle()
        val root = SceneNode3D("root", transform = Transform3D(Vector3D(10.0, 0.0, 0.0)))
        val node = SceneNode3D("child", parentId = "root", meshAssetId = mesh.id)
        val input = mutableListOf(node, root)
        val scene = Model3DScene(input, listOf(mesh))
        input.clear()
        assertPoint(Point3D(12.0, 0.0, 0.0), scene.worldTransform("child").apply(mesh.vertex(1)))
        assertPoint(Point3D(10.0, 0.0, 0.0), requireNotNull(scene.worldBounds()).min)
        val moved = scene.withTransform("root", Transform3D(Vector3D(20.0, 0.0, 0.0)))
        assertSame(mesh, moved.assets.getValue(mesh.id))
        assertPoint(Point3D(22.0, 1.0, 0.0), requireNotNull(moved.worldBounds()).max)
        assertPoint(Point3D(12.0, 1.0, 0.0), requireNotNull(scene.worldBounds()).max)
        assertNull(Model3DScene().worldBounds())
    }
    @Test fun `scene rejects duplicate IDs cycles missing references and node budget overflow`() {
        val node = SceneNode3D("a")
        rejects { Model3DScene(listOf(node, node)) }
        rejects { Model3DScene(assets = listOf(triangle(), triangle())) }
        rejects { Model3DScene(listOf(node.copy(parentId = "missing"))) }
        rejects { Model3DScene(listOf(node.copy(parentId = "a"))) }
        rejects { Model3DScene(listOf(node.copy(parentId = "b"), SceneNode3D("b", parentId = "a"))) }
        rejects { Model3DScene(listOf(node.copy(meshAssetId = "missing"))) }
        rejects { Model3DScene(listOf(node.copy(layerName = "missing"))) }
        rejects { Model3DScene(listOf(node, SceneNode3D("b")), maxNodes = 1) }
    }
    @Test fun `visibility freeze and locks propagate through layer and parent`() {
        val mesh = triangle()
        val nodes = listOf(SceneNode3D("parent", isVisible = false), SceneNode3D("child", parentId = "parent", meshAssetId = mesh.id))
        val hidden = Model3DScene(nodes, listOf(mesh))
        assertFalse(hidden.isEditable("child")); assertNull(hidden.worldBounds())
        assertNotNull(hidden.worldBounds(visibleOnly = false))
        rejects { hidden.withTransform("child", Transform3D()) }
        val locked = Model3DScene(nodes.map { it.copy(isVisible = true) }, listOf(mesh), listOf(CadLayer(name = "0", isLocked = true)))
        assertTrue(locked.isVisible("child")); assertFalse(locked.isEditable("child"))
        val frozen = Model3DScene(nodes.map { it.copy(isVisible = true) }, listOf(mesh), listOf(CadLayer(name = "0", isFrozen = true)))
        assertFalse(frozen.isVisible("child"))
    }
    @Test fun `bounded undo redo shares immutable assets and new edits invalidate redo`() {
        val mesh = triangle()
        val first = Model3DScene(listOf(SceneNode3D("n", meshAssetId = mesh.id)), listOf(mesh))
        val history = SceneHistory3D(first, capacity = 1)
        val second = first.withTransform("n", Transform3D(Vector3D.X))
        val third = first.withTransform("n", Transform3D(Vector3D.Y))
        history.commit(second); history.commit(third)
        assertTrue(history.undo()); assertSame(second, history.current)
        assertFalse(history.undo()); assertTrue(history.redo()); assertSame(third, history.current)
        assertSame(mesh, history.current.assets.getValue(mesh.id))
        assertTrue(history.undo()); history.commit(first); assertFalse(history.canRedo)
        history.commit(first); assertTrue(history.undo()); assertSame(second, history.current)
    }
}
