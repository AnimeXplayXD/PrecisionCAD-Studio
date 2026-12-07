package com.precisioncad.studio.cad.io

import android.util.AtomicFile
import com.precisioncad.studio.cad.document.CadDocument
import com.precisioncad.studio.cad.model3d.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Portable schema 3 package codec. It is not enabled in the 2D workspace/import router yet. */
object CadProjectPackage {
    data class Limits(
        val archiveBytes: Long = 64L * 1024 * 1024,
        val decodedBytes: Long = 128L * 1024 * 1024,
        val jsonBytes: Int = 4 * 1024 * 1024,
        val entries: Int = 1024,
        val nodes: Int = 100_000,
        val vertices: Int = 2_000_000,
        val triangles: Int = 2_000_000,
        val compressionRatio: Long = 1024
    ) {
        init { require(archiveBytes > 0 && decodedBytes > 0 && jsonBytes > 0 && entries > 0 && nodes > 0 && vertices > 0 && triangles > 0 && compressionRatio > 0) }
    }
    private const val MAGIC = 0x50434D31 // PCM1; big-endian XYZ doubles followed by int32 indices.
    private val safePath = Regex("(?:manifest\\.json|drawing\\.json|meshes/[0-9]+\\.bin)")

    /** Caller runs on an IO worker and coordinates readers/writers for this file. */
    fun save(file: File, document: CadDocument, limits: Limits = Limits()) {
        val drawing = CadPcadPersistence.serializeToPcadJson(document.drawing).toByteArray(Charsets.UTF_8)
        val scene = document.scene
        require(scene.nodes.size <= limits.nodes)
        require(!document.has3DContent || scene.assets.size + 2L <= limits.entries)
        require(scene.assets.values.all { it.vertexCount <= 1_000_000 && it.triangleCount <= 1_000_000 })
        require(scene.assets.values.sumOf { it.vertexCount.toLong() } <= limits.vertices)
        require(scene.assets.values.sumOf { it.triangleCount.toLong() } <= limits.triangles)
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            val counted = LimitedOutput(stream, limits.archiveBytes)
            if (!document.has3DContent) {
                require(drawing.size <= limits.decodedBytes)
                counted.write(drawing)
            } else {
                require(drawing.size <= limits.jsonBytes)
                // Stored entries avoid compression-ratio surprises for sparse/degenerate geometry.
                val zip = ZipOutputStream(object : FilterOutputStream(counted) {
                    override fun close() { flush() }
                })
                zip.use {
                    var decoded = drawing.size.toLong()
                    fun entry(path: String, bytes: ByteArray): String {
                        val crc = CRC32().apply { update(bytes) }
                        zip.putNextEntry(ZipEntry(path).apply {
                            method = ZipEntry.STORED; size = bytes.size.toLong(); compressedSize = size; this.crc = crc.value
                        })
                        zip.write(bytes); zip.closeEntry()
                        return digest(bytes)
                    }
                    val drawingHash = entry("drawing.json", drawing)
                    val assets = scene.assets.values.mapIndexed { index, mesh ->
                        val length = 12L + mesh.vertexCount * 24L + mesh.triangleCount * 12L
                        decoded += length
                        require(decoded <= limits.decodedBytes && length <= Int.MAX_VALUE) { "Decoded geometry budget exceeded" }
                        val bytes = ByteArrayOutputStream(length.toInt()).apply {
                            DataOutputStream(this).apply {
                                writeInt(MAGIC); writeInt(mesh.vertexCount); writeInt(mesh.triangleCount)
                                mesh.copyPositions().forEach { writeDouble(it) }
                                mesh.copyIndices().forEach { writeInt(it) }
                                flush()
                            }
                        }.toByteArray()
                        val path = "meshes/$index.bin"
                        mapOf("id" to mesh.id, "path" to path, "sha256" to entry(path, bytes),
                            "vertices" to mesh.vertexCount, "triangles" to mesh.triangleCount)
                    }
                    val manifest = JSONObject().apply {
                        put("format", "PrecisionCAD_Project_Package")
                        put("containerVersion", 1); put("schemaVersion", 3)
                        put("requiredCapabilities", listOf("mesh3d"))
                        put("drawingSha256", drawingHash)
                        put("assets", assets)
                        put("nodes", scene.nodes.values.map { n -> mapOf(
                            "id" to n.id, "name" to n.name, "parentId" to n.parentId, "meshAssetId" to n.meshAssetId,
                            "layerName" to n.layerName, "visible" to n.isVisible, "locked" to n.isLocked,
                            "translation" to listOf(n.transform.translation.x, n.transform.translation.y, n.transform.translation.z),
                            "rotation" to listOf(n.transform.rotation.x, n.transform.rotation.y, n.transform.rotation.z, n.transform.rotation.w),
                            "scale" to n.transform.scale
                        ) })
                    }.toString().toByteArray(Charsets.UTF_8)
                    require(manifest.size <= limits.jsonBytes && decoded + manifest.size <= limits.decodedBytes)
                    entry("manifest.json", manifest)
                    zip.finish(); zip.flush()
                }
            }
            atomic.finishWrite(stream)
        } catch (error: Throwable) {
            atomic.failWrite(stream)
            throw error
        }
    }

    /** Legacy JSON stays schema 1/2. Packages are recognized by ZIP signature, never by extension. */
    fun load(file: File, limits: Limits = Limits()): CadDocument {
        val signature = AtomicFile(file).openRead().use { it.readNBytesCompat(4) }
        require(file.length() <= limits.archiveBytes) { "Archive budget exceeded" }
        if (!signature.contentEquals(byteArrayOf(0x50, 0x4b, 3, 4))) {
            val bytes = FileInputStream(file).use { bounded(it, limits.decodedBytes) }
            return CadDocument(requireNotNull(CadPcadPersistence.deserializeFromPcadJson(utf8(bytes))) { "Unsupported native document" })
        }
        ZipFile(file).use { zip ->
            val entries = linkedMapOf<String, ZipEntry>()
            var total = 0L
            val iterator = zip.entries()
            while (iterator.hasMoreElements()) {
                val e = iterator.nextElement()
                require(entries.size < limits.entries && safePath.matches(e.name) && !e.isDirectory) { "Invalid package entry" }
                require(entries.put(e.name, e) == null) { "Duplicate package entry" }
                require(e.size >= 0 && e.compressedSize >= 0 && e.size <= limits.decodedBytes)
                require(e.size == 0L || (e.compressedSize > 0 && e.size.toDouble() / e.compressedSize <= limits.compressionRatio)) { "Compression ratio exceeded" }
                total += e.size
                require(total <= limits.decodedBytes) { "Decoded package budget exceeded" }
            }
            fun read(path: String, cap: Long): ByteArray {
                val e = requireNotNull(entries[path]) { "Missing package entry" }
                require(e.size <= cap)
                val bytes = zip.getInputStream(e).use { bounded(it, minOf(cap, e.size)) }
                require(bytes.size.toLong() == e.size && CRC32().apply { update(bytes) }.value == e.crc) { "Corrupt package entry" }
                return bytes
            }
            val root = JSONObject(utf8(read("manifest.json", limits.jsonBytes.toLong())))
            require(root.string("format") == "PrecisionCAD_Project_Package")
            require(root.integer("containerVersion") == 1 && root.integer("schemaVersion") == 3) { "Unsupported package version" }
            require(root.array("requiredCapabilities") == listOf("mesh3d")) { "Unsupported required capability" }
            val drawingBytes = read("drawing.json", limits.jsonBytes.toLong())
            require(digest(drawingBytes) == root.string("drawingSha256")) { "Drawing checksum mismatch" }
            val drawing = requireNotNull(CadPcadPersistence.deserializeFromPcadJson(utf8(drawingBytes))) { "Unsupported drawing data" }
            val used = mutableSetOf("manifest.json", "drawing.json")
            var vertices = 0L
            var triangles = 0L
            val assetValues = root.array("assets")
            require(assetValues.size + 2L <= limits.entries)
            val assets = assetValues.map { value ->
                val obj = objectValue(value)
                val path = obj.string("path")
                require(path.startsWith("meshes/") && used.add(path)) { "Duplicate or invalid asset path" }
                val vc = obj.integer("vertices"); val tc = obj.integer("triangles")
                require(vc in 1..1_000_000 && tc in 1..1_000_000)
                vertices += vc; triangles += tc
                require(vertices <= limits.vertices && triangles <= limits.triangles) { "Geometry budget exceeded" }
                val length = 12L + vc * 24L + tc * 12L
                val bytes = read(path, length)
                require(bytes.size.toLong() == length && digest(bytes) == obj.string("sha256")) { "Mesh checksum or length mismatch" }
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    require(input.readInt() == MAGIC && input.readInt() == vc && input.readInt() == tc)
                    MeshAsset(obj.string("id"), DoubleArray(vc * 3) { input.readDouble() }, IntArray(tc * 3) { input.readInt() })
                }
            }
            require(used == entries.keys) { "Unreferenced package entries" }
            val nodeValues = root.array("nodes")
            require(nodeValues.size <= limits.nodes)
            val nodes = nodeValues.map { value ->
                val obj = objectValue(value)
                val t = obj.numbers("translation", 3); val r = obj.numbers("rotation", 4)
                SceneNode3D(obj.string("id"), obj.string("name"), obj.nullableString("parentId"), obj.nullableString("meshAssetId"),
                    Transform3D(Vector3D(t[0], t[1], t[2]), QuaternionD.of(r[0], r[1], r[2], r[3]), obj.number("scale")),
                    obj.string("layerName"), obj.boolean("visible"), obj.boolean("locked"))
            }
            return CadDocument(drawing, Model3DScene(nodes, assets, drawing.layers, limits.nodes))
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }
    private fun utf8(bytes: ByteArray) = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    private fun bounded(input: InputStream, cap: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var count = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            count += n; require(count <= cap) { "Entry byte budget exceeded" }
            output.write(buffer, 0, n)
        }
        return output.toByteArray()
    }
    private fun InputStream.readNBytesCompat(count: Int): ByteArray {
        val bytes = ByteArray(count); var offset = 0
        while (offset < count) { val n = read(bytes, offset, count - offset); if (n < 0) break; offset += n }
        return bytes.copyOf(offset)
    }
    private class LimitedOutput(private val target: OutputStream, private val cap: Long) : OutputStream() {
        private var count = 0L
        override fun write(b: Int) { require(++count <= cap); target.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { count += len; require(count <= cap); target.write(b, off, len) }
        override fun flush() = target.flush()
    }
    @Suppress("UNCHECKED_CAST")
    private fun objectValue(value: Any?) = JSONObject((value as? Map<String, Any?>)?.toMutableMap() ?: error("Expected object"))
    private fun JSONObject.string(key: String) = map[key] as? String ?: error("Expected string: $key")
    private fun JSONObject.nullableString(key: String): String? = if (map[key] == null) null else string(key)
    private fun JSONObject.boolean(key: String) = map[key] as? Boolean ?: error("Expected boolean: $key")
    private fun JSONObject.number(key: String) = (map[key] as? Number)?.toDouble()?.also { require(it.isFinite()) } ?: error("Expected number: $key")
    private fun JSONObject.integer(key: String): Int { val n = number(key); require(n % 1.0 == 0.0 && n in 0.0..Int.MAX_VALUE.toDouble()); return n.toInt() }
    private fun JSONObject.array(key: String) = map[key] as? List<*> ?: error("Expected array: $key")
    private fun JSONObject.numbers(key: String, count: Int): List<Double> {
        val values = array(key); require(values.size == count)
        return values.map { (it as? Number)?.toDouble()?.also { n -> require(n.isFinite()) } ?: error("Expected numeric component") }
    }
}
