package com.precisioncad.studio.cad.render3d

import com.precisioncad.studio.cad.model3d.BoundingBox3D
import com.precisioncad.studio.cad.model3d.Model3DScene
import com.precisioncad.studio.cad.model3d.Point3D
import com.precisioncad.studio.cad.model3d.SceneNode3D
import com.precisioncad.studio.cad.model3d.Transform3D
import com.precisioncad.studio.cad.model3d.Vector3D

data class ScenePresentationInput3D(
    val progress: Float = 1f,
    val explodeFactor: Float = 0f
)

data class RenderPresentationState3D(
    val progress: Float = 1f,
    val explodeFactor: Float = 0f,
    val renderStyle: RenderStyleId = RenderStyleId.PBR,
    val atmosphere: AtmosphereId = AtmosphereId.GALLERY,
    val frameState: CinematicFrameState3D? = null
)

data class DisplayedNodeTransform3D(
    val worldTransform: Transform3D,
    val anchorLocalZ: Double,
    val scaleZ: Double,
    val elevationDeltaZ: Double,
    val explodeOffsetZ: Double,
    val extrusion: LayerExtrusionState
) {
    /** Maps a local mesh point into its presentation-only displayed world position. */
    fun apply(localPoint: Point3D): Point3D {
        val extruded = extrudeLocal(localPoint)
        val world = worldTransform.apply(extruded)
        return Point3D(world.x, world.y, world.z + elevationDeltaZ + explodeOffsetZ)
    }

    fun extrudeLocal(localPoint: Point3D): Point3D =
        Point3D(localPoint.x, localPoint.y, anchorLocalZ + (localPoint.z - anchorLocalZ) * scaleZ)

    val worldZShift: Double get() = elevationDeltaZ + explodeOffsetZ
}

/**
 * Single deterministic source of truth for presentation-only reveal/explode transforms,
 * consumed equally by rendering, ray picking, and dimension overlay anchor placement.
 *
 * Saved [Model3DScene] geometry and transforms are never modified.
 */
object ScenePresentation3D {

    fun layerOrderMap(scene: Model3DScene): Map<String, Int> {
        val orderedNames = scene.layers.keys.toList()
        return orderedNames.withIndex().associate { (index, name) -> name to index }
    }

    fun nodeLayerStage(scene: Model3DScene, node: SceneNode3D, layerMap: Map<String, Int> = layerOrderMap(scene)): Pair<Int, Int> {
        val distinctCount = scene.layers.size.coerceAtLeast(1)
        val rawIndex = layerMap[node.layerName] ?: 0
        val maxLayer = (distinctCount - 1).coerceAtLeast(1)
        val stage = if (distinctCount <= 1) 0 else rawIndex.coerceIn(0, maxLayer)
        return stage to maxLayer
    }

    fun displayedNodeTransform(
        scene: Model3DScene,
        nodeId: String,
        input: ScenePresentationInput3D,
        sceneBounds: BoundingBox3D? = scene.worldBounds(),
        layerMap: Map<String, Int> = layerOrderMap(scene)
    ): DisplayedNodeTransform3D {
        val node = scene.nodes.getValue(nodeId)
        val worldTransform = scene.worldTransform(nodeId)
        val mesh = node.meshAssetId?.let { scene.assets[it] }
        val anchorLocalZ = mesh?.bounds?.min?.z ?: 0.0
        val p = input.progress.coerceIn(0f, 1f)
        val explode = input.explodeFactor.coerceIn(0f, 1f)

        val (stage, maxLayer) = nodeLayerStage(scene, node, layerMap)
        val extrusion = if (p >= 0.9999f) {
            LayerExtrusionState(
                localProgress = 1f,
                scaleZ = 1f,
                elevationFactor = 1f,
                edgeHighlight = 0f,
                blueprintEdgeOpacity = 0.24f,
                solidOpacity = 1f
            )
        } else {
            CinematicChoreographer3D.getLayerExtrusion(p, stage, maxLayer)
        }

        val scaleZ = extrusion.scaleZ.toDouble()
        val elevationDeltaZ = worldTransform.translation.z * (extrusion.elevationFactor.toDouble() - 1.0)
        val sceneSpanZ = sceneBounds?.let { (it.max.z - it.min.z).coerceAtLeast(1.0) } ?: 10.0
        val explodeWeight = (stage + 1) * 0.25
        val explodeOffsetZ = explode.toDouble() * explodeWeight * sceneSpanZ * 0.55 * p.toDouble()

        return DisplayedNodeTransform3D(
            worldTransform = worldTransform,
            anchorLocalZ = anchorLocalZ,
            scaleZ = scaleZ,
            elevationDeltaZ = elevationDeltaZ,
            explodeOffsetZ = explodeOffsetZ,
            extrusion = extrusion
        )
    }

    fun displayedWorldBounds(
        scene: Model3DScene,
        input: ScenePresentationInput3D,
        visibleOnly: Boolean = true
    ): BoundingBox3D? {
        val baseBounds = scene.worldBounds(visibleOnly) ?: return null
        if (input.progress >= 0.9999f && input.explodeFactor <= 0.0001f) return baseBounds
        val layerMap = layerOrderMap(scene)
        var result: BoundingBox3D? = null
        for (node in scene.nodes.values) {
            if (visibleOnly && !scene.isVisible(node.id)) continue
            val mesh = node.meshAssetId?.let { scene.assets[it] } ?: continue
            val disp = displayedNodeTransform(scene, node.id, input, baseBounds, layerMap)
            val b = mesh.bounds
            for (x in listOf(b.min.x, b.max.x)) {
                for (y in listOf(b.min.y, b.max.y)) {
                    for (z in listOf(b.min.z, b.max.z)) {
                        val pt = disp.apply(Point3D(x, y, z))
                        val box = BoundingBox3D(pt, pt)
                        result = result?.union(box) ?: box
                    }
                }
            }
        }
        return result
    }
}
