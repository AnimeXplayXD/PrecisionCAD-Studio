package com.precisioncad.studio

import com.precisioncad.studio.cad.document.CadDocument
import com.precisioncad.studio.cad.io.*
import com.precisioncad.studio.cad.model.*
import com.precisioncad.studio.cad.model3d.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CadProjectPackageTest {
    @get:Rule val temp = TemporaryFolder()
    private fun document(): CadDocument {
        val drawing = PcadProjectDocument(projectName = "Mixed", displayUnit = CadUnit.IN,
            entities = listOf(CadEntity.CircleEntity(id = "circle", center = Point2D(2.0, 3.0), radius = 4.0)))
        val mesh = MeshAsset("shared", doubleArrayOf(0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 1.0, 0.0), intArrayOf(0, 1, 2))
        return CadDocument(drawing, Model3DScene(listOf(
            SceneNode3D("group", transform = Transform3D(Vector3D(10.0, 0.0, 0.0))),
            SceneNode3D("first", parentId = "group", meshAssetId = mesh.id, transform = Transform3D(rotation = QuaternionD.axisAngle(Vector3D.Z, 90.0))),
            SceneNode3D("second", meshAssetId = mesh.id, isLocked = true, isVisible = false)
        ), listOf(mesh), drawing.layers))
    }
    private fun entries(file: File): MutableMap<String, ByteArray> = ZipFile(file).use { zip ->
        zip.entries().asSequence().associate { it.name to zip.getInputStream(it).use { stream -> stream.readBytes() } }.toMutableMap()
    }
    private fun archive(data: Map<String, ByteArray>): File {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { zip -> data.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        } }
        return file
    }
    private fun rejects(file: File, limits: CadProjectPackage.Limits = CadProjectPackage.Limits()) {
        assertTrue("Expected package rejection", runCatching { CadProjectPackage.load(file, limits) }.isFailure)
    }
    @Test fun `mixed project round trip retains geometry hierarchy transforms metadata and shared assets`() {
        val file = temp.newFile("mixed.pcad")
        val expected = document()
        CadProjectPackage.save(file, expected)
        val restored = CadProjectPackage.load(file)
        assertEquals(expected.drawing.entities, restored.drawing.entities)
        assertEquals(CadUnit.IN, restored.drawing.displayUnit)
        assertEquals("Mixed", restored.drawing.projectName)
        assertEquals(expected.scene.nodes.keys, restored.scene.nodes.keys)
        assertEquals(1, restored.scene.assets.size)
        val mesh = restored.scene.assets.getValue("shared")
        assertArrayEquals(expected.scene.assets.getValue("shared").copyPositions(), mesh.copyPositions(), 0.0)
        assertArrayEquals(intArrayOf(0, 1, 2), mesh.copyIndices())
        assertEquals("group", restored.scene.nodes.getValue("first").parentId)
        val point = restored.scene.worldTransform("first").apply(Point3D(2.0, 0.0, 0.0))
        assertEquals(10.0, point.x, 1e-12); assertEquals(2.0, point.y, 1e-12)
        assertFalse(restored.scene.isVisible("second")); assertTrue(restored.scene.nodes.getValue("second").isLocked)
        CadProjectPackage.save(file, restored)
        assertEquals(restored.scene.nodes.keys, CadProjectPackage.load(file).scene.nodes.keys)
        assertNull(CadPcadPersistence.deserializeFromPcadJson(file.readText()))
    }
    @Test fun `2D documents retain legacy JSON and schema one remains readable`() {
        val file = temp.newFile()
        CadProjectPackage.save(file, CadDocument(document().drawing))
        assertTrue(file.readText().startsWith("{"))
        assertEquals(document().drawing.entities, CadProjectPackage.load(file).drawing.entities)
        file.writeText("""{"format":"PrecisionCAD_Native_PCAD","schemaVersion":1,"entities":[]}""")
        assertEquals(2, CadProjectPackage.load(file).drawing.schemaVersion)
    }
    @Test fun `future versions and unsupported capabilities fail closed`() {
        val file = temp.newFile(); CadProjectPackage.save(file, document())
        val data = entries(file)
        for ((before, after) in listOf("\"schemaVersion\": 3" to "\"schemaVersion\": 4", "\"containerVersion\": 1" to "\"containerVersion\": 2", "\"mesh3d\"" to "\"solid4d\"")) {
            val changed = data.toMutableMap()
            val manifest = String(data.getValue("manifest.json"), Charsets.UTF_8)
            assertTrue(manifest.contains(before))
            changed["manifest.json"] = manifest.replace(before, after).toByteArray()
            rejects(archive(changed))
        }
    }
    @Test fun `checksum mismatch truncated geometry missing assets and extra entries are rejected`() {
        val file = temp.newFile(); CadProjectPackage.save(file, document())
        val data = entries(file)
        for (entry in listOf("drawing.json", "meshes/0.bin")) {
            val changed = data.toMutableMap()
            changed[entry] = data.getValue(entry).copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            rejects(archive(changed))
        }
        rejects(archive(data.filterKeys { it != "meshes/0.bin" }))
        rejects(archive(data + ("meshes/1.bin" to byteArrayOf(1))))
        rejects(archive(data + ("../outside.txt" to byteArrayOf(1))))
        assertFalse(File(temp.root.parentFile, "outside.txt").exists())
        file.writeBytes(file.readBytes().copyOf(32)); rejects(file)
    }
    @Test fun `node references cycles and unknown layers are validated after decoding`() {
        val file = temp.newFile(); CadProjectPackage.save(file, document())
        val data = entries(file)
        val manifest = String(data.getValue("manifest.json"), Charsets.UTF_8)
        for ((before, after) in listOf("\"parentId\": \"group\"" to "\"parentId\": \"first\"", "\"meshAssetId\": \"shared\"" to "\"meshAssetId\": \"missing\"", "\"layerName\": \"0\"" to "\"layerName\": \"missing\"")) {
            assertTrue(manifest.contains(before))
            rejects(archive(data + ("manifest.json" to manifest.replace(before, after).toByteArray())))
        }
    }
    @Test fun `resource caps bound archive entry decoded and geometry sizes`() {
        val file = temp.newFile(); CadProjectPackage.save(file, document())
        rejects(file, CadProjectPackage.Limits(archiveBytes = file.length() - 1))
        rejects(file, CadProjectPackage.Limits(decodedBytes = 32))
        rejects(file, CadProjectPackage.Limits(jsonBytes = 32))
        rejects(file, CadProjectPackage.Limits(entries = 2))
        rejects(file, CadProjectPackage.Limits(nodes = 1))
        rejects(file, CadProjectPackage.Limits(vertices = 2))
        val compressed = archive(mapOf("manifest.json" to ByteArray(100_000)))
        rejects(compressed, CadProjectPackage.Limits(compressionRatio = 2))
    }
    @Test fun `failed atomic replacement keeps previous valid project`() {
        val file = temp.newFile(); CadProjectPackage.save(file, document())
        val previous = file.readBytes()
        assertTrue(runCatching { CadProjectPackage.save(file, document(), CadProjectPackage.Limits(archiveBytes = 256)) }.isFailure)
        assertArrayEquals(previous, file.readBytes())
        assertEquals("Mixed", CadProjectPackage.load(file).drawing.projectName)
    }
    @Test fun `duplicate archive names cannot overwrite prior entries`() {
        val original = archive(mapOf("meshes/0.bin" to byteArrayOf(1), "meshes/1.bin" to byteArrayOf(2)))
        // Change local and central-directory names without changing entry lengths or payload CRCs.
        val raw = String(original.readBytes(), Charsets.ISO_8859_1)
        original.writeBytes(raw.replace("meshes/1.bin", "meshes/0.bin").toByteArray(Charsets.ISO_8859_1))
        rejects(original)
    }
}
