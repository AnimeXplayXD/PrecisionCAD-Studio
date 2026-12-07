package com.precisioncad.studio.cad.model3d

import com.precisioncad.studio.cad.model.CadLayer
import java.util.Collections

/** Immutable packed triangle geometry. Arrays are copied on input and never exposed by reference. */
class MeshAsset(
    val id: String,
    positions: DoubleArray,
    indices: IntArray,
    maxVertices: Int = 1_000_000,
    maxTriangles: Int = 1_000_000
) {
    private val positions: DoubleArray
    private val indices: IntArray
    val vertexCount: Int
    val triangleCount: Int
    val bounds: BoundingBox3D
    init {
        require(id.isNotBlank())
        require(maxVertices > 0 && maxTriangles > 0)
        require(positions.isNotEmpty() && positions.size % 3 == 0)
        require(indices.isNotEmpty() && indices.size % 3 == 0)
        vertexCount = positions.size / 3
        triangleCount = indices.size / 3
        require(vertexCount <= maxVertices && triangleCount <= maxTriangles) { "Mesh budget exceeded" }
        require(positions.all { it.isFinite() }) { "Non-finite mesh position" }
        require(indices.all { it in 0 until vertexCount }) { "Invalid vertex index" }
        this.positions = positions.copyOf()
        this.indices = indices.copyOf()
        var box = BoundingBox3D(vertex(0), vertex(0))
        for (i in 1 until vertexCount) { val p = vertex(i); box = box.union(BoundingBox3D(p, p)) }
        bounds = box
    }
    fun vertex(index: Int): Point3D {
        require(index in 0 until vertexCount)
        return Point3D(positions[index * 3], positions[index * 3 + 1], positions[index * 3 + 2])
    }
    fun copyPositions() = positions.copyOf()
    fun copyIndices() = indices.copyOf()
}

data class SceneNode3D(
    val id: String,
    val name: String = id,
    val parentId: String? = null,
    val meshAssetId: String? = null,
    val transform: Transform3D = Transform3D(),
    val layerName: String = "0",
    val isVisible: Boolean = true,
    val isLocked: Boolean = false
) { init { require(id.isNotBlank()) } }

/** Validated immutable scene. Mesh instances share assets, including between edit/history states. */
class Model3DScene(
    nodes: Collection<SceneNode3D> = emptyList(),
    assets: Collection<MeshAsset> = emptyList(),
    layers: Collection<CadLayer> = CadLayer.defaultLayers(),
    maxNodes: Int = 100_000
) {
    val nodes: Map<String, SceneNode3D>
    val assets: Map<String, MeshAsset>
    val layers: Map<String, CadLayer>
    private val worldTransforms: Map<String, Transform3D>
    private val visible: Map<String, Boolean>
    private val locked: Map<String, Boolean>
    init {
        require(maxNodes > 0 && nodes.size <= maxNodes) { "Scene budget exceeded" }
        require(nodes.map { it.id }.toSet().size == nodes.size) { "Duplicate node ID" }
        require(assets.map { it.id }.toSet().size == assets.size) { "Duplicate asset ID" }
        require(layers.map { it.name }.toSet().size == layers.size) { "Duplicate layer name" }
        this.nodes = Collections.unmodifiableMap(nodes.associateBy { it.id })
        this.assets = Collections.unmodifiableMap(assets.associateBy { it.id })
        this.layers = Collections.unmodifiableMap(layers.associateBy { it.name })
        val children = HashMap<String?, MutableList<SceneNode3D>>()
        for (node in nodes) {
            require(node.parentId == null || node.parentId in this.nodes) { "Missing parent" }
            require(node.meshAssetId == null || node.meshAssetId in this.assets) { "Missing asset" }
            require(node.layerName in this.layers) { "Missing layer" }
            children.getOrPut(node.parentId) { mutableListOf() }.add(node)
        }
        val transforms = HashMap<String, Transform3D>()
        val visibility = HashMap<String, Boolean>()
        val locks = HashMap<String, Boolean>()
        val queue = ArrayDeque<SceneNode3D>()
        queue.addAll(children[null].orEmpty())
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val layer = this.layers.getValue(node.layerName)
            transforms[node.id] = node.parentId?.let { transforms.getValue(it).compose(node.transform) } ?: node.transform
            visibility[node.id] = node.isVisible && layer.isVisible && !layer.isFrozen &&
                (node.parentId?.let { visibility.getValue(it) } ?: true)
            locks[node.id] = node.isLocked || layer.isLocked || (node.parentId?.let { locks.getValue(it) } ?: false)
            queue.addAll(children[node.id].orEmpty())
        }
        require(transforms.size == nodes.size) { "Scene hierarchy contains a cycle" }
        worldTransforms = transforms
        visible = visibility
        locked = locks
    }
    fun worldTransform(nodeId: String) = worldTransforms.getValue(nodeId)
    fun isVisible(nodeId: String) = visible.getValue(nodeId)
    fun isEditable(nodeId: String) = isVisible(nodeId) && !locked.getValue(nodeId)
    fun worldBounds(visibleOnly: Boolean = true): BoundingBox3D? {
        var result: BoundingBox3D? = null
        for (node in nodes.values) {
            if (visibleOnly && !isVisible(node.id)) continue
            val mesh = node.meshAssetId?.let { assets.getValue(it) } ?: continue
            val bounds = mesh.bounds.transformed(worldTransform(node.id))
            result = result?.union(bounds) ?: bounds
        }
        return result
    }
    fun withTransform(nodeId: String, transform: Transform3D): Model3DScene {
        require(isEditable(nodeId)) { "Node is hidden, frozen or locked" }
        return Model3DScene(nodes.values.map { if (it.id == nodeId) it.copy(transform = transform) else it }, assets.values, layers.values)
    }
}

/** One completed edit per entry; previews stay outside history and asset buffers stay shared. */
class SceneHistory3D(initial: Model3DScene = Model3DScene(), private val capacity: Int = 80) {
    init { require(capacity > 0) }
    var current: Model3DScene = initial
        private set
    private val undo = ArrayDeque<Model3DScene>()
    private val redo = ArrayDeque<Model3DScene>()
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()
    fun commit(scene: Model3DScene) {
        if (scene === current) return
        undo.addLast(current)
        if (undo.size > capacity) undo.removeFirst()
        current = scene
        redo.clear()
    }
    fun undo(): Boolean {
        if (undo.isEmpty()) return false
        redo.addLast(current); current = undo.removeLast(); return true
    }
    fun redo(): Boolean {
        if (redo.isEmpty()) return false
        undo.addLast(current); current = redo.removeLast(); return true
    }
}
