package com.precisioncad.studio.cad.render3d

import androidx.compose.runtime.Immutable
import com.precisioncad.studio.cad.model.CadNumberFormatter
import com.precisioncad.studio.cad.model.CadUnit
import com.precisioncad.studio.cad.model3d.BoundingBox3D
import com.precisioncad.studio.cad.model3d.Model3DScene
import com.precisioncad.studio.cad.model3d.Point3D
import com.precisioncad.studio.cad.model3d.Vector3D
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

@Immutable
data class LineSegment3D(val start: Point3D, val end: Point3D)

@Immutable
data class DimensionGuideSet3D(
    val nodeId: String,
    val widthDisplay: Double,
    val depthDisplay: Double,
    val heightDisplay: Double,
    val elevationDisplay: Double,
    val widthLabel: String,
    val depthLabel: String,
    val heightLabel: String,
    val widthAnchor: Point3D,
    val depthAnchor: Point3D,
    val heightAnchor: Point3D,
    val witnessLines: List<LineSegment3D>,
    val dimensionLines: List<LineSegment3D>
)

/**
 * Computes Z-up XY-plane witness lines, 45° ticks, height leader, and W/D/H callout anchors.
 *
 * Placement tracks the selected node's **displayed** position (including presentation explode/reveal),
 * while displayed numeric dimensions always reflect the **true unscaled** model geometry in [displayUnit].
 */
object DimensionGuidesCalculator3D {

    fun localToWorldXY(
        centerX: Double,
        centerY: Double,
        yawRad: Double,
        lx: Double,
        ly: Double,
        zPlane: Double
    ): Point3D {
        val c = cos(yawRad)
        val s = sin(yawRad)
        return Point3D(
            x = centerX + lx * c - ly * s,
            y = centerY + lx * s + ly * c,
            z = zPlane
        )
    }

    fun compute(
        scene: Model3DScene,
        nodeId: String,
        storageUnit: CadUnit,
        displayUnit: CadUnit,
        presentation: ScenePresentationInput3D = ScenePresentationInput3D()
    ): DimensionGuideSet3D? {
        val node = scene.nodes[nodeId] ?: return null
        if (!scene.isVisible(nodeId)) return null
        val mesh = node.meshAssetId?.let { scene.assets[it] } ?: return null

        val worldTransform = scene.worldTransform(nodeId)
        val sceneBounds = scene.worldBounds()
        val displayed = ScenePresentation3D.displayedNodeTransform(scene, nodeId, presentation, sceneBounds)

        // Check whether local Z maps cleanly onto world Z (pure yaw in XY plane).
        val localXWorld = worldTransform.rotation.rotate(Vector3D.X)
        val localZWorld = worldTransform.rotation.rotate(Vector3D.Z)
        val isPlanarYaw = abs(localZWorld.z) > 0.999

        val trueWidthStorage: Double
        val trueDepthStorage: Double
        val trueHeightStorage: Double
        val trueElevationStorage: Double
        val centerX: Double
        val centerY: Double
        val yawRad: Double
        val displayedBaseZ: Double

        if (isPlanarYaw) {
            val b = mesh.bounds
            trueWidthStorage = (b.max.x - b.min.x) * worldTransform.scale
            trueDepthStorage = (b.max.y - b.min.y) * worldTransform.scale
            trueHeightStorage = (b.max.z - b.min.z) * worldTransform.scale

            val localCenter = Point3D((b.min.x + b.max.x) * 0.5, (b.min.y + b.max.y) * 0.5, b.min.z)
            val trueBase = worldTransform.apply(localCenter)
            val dispBase = displayed.apply(localCenter)
            trueElevationStorage = trueBase.z
            centerX = dispBase.x
            centerY = dispBase.y
            yawRad = kotlin.math.atan2(localXWorld.y, localXWorld.x)
            displayedBaseZ = dispBase.z
        } else {
            val trueBox = mesh.bounds.transformed(worldTransform)
            trueWidthStorage = trueBox.max.x - trueBox.min.x
            trueDepthStorage = trueBox.max.y - trueBox.min.y
            trueHeightStorage = trueBox.max.z - trueBox.min.z
            trueElevationStorage = trueBox.min.z

            val b = mesh.bounds
            var dispBox: BoundingBox3D? = null
            for (x in listOf(b.min.x, b.max.x)) {
                for (y in listOf(b.min.y, b.max.y)) {
                    for (z in listOf(b.min.z, b.max.z)) {
                        val pt = displayed.apply(Point3D(x, y, z))
                        dispBox = dispBox?.union(BoundingBox3D(pt, pt)) ?: BoundingBox3D(pt, pt)
                    }
                }
            }
            val box = requireNotNull(dispBox)
            centerX = (box.min.x + box.max.x) * 0.5
            centerY = (box.min.y + box.max.y) * 0.5
            yawRad = 0.0
            displayedBaseZ = box.min.z
        }

        val hw = max(trueWidthStorage * 0.5, 1e-4)
        val hd = max(trueDepthStorage * 0.5, 1e-4)
        val refExtent = max(hypot(trueWidthStorage, trueDepthStorage), 1e-2)
        val railOffset = refExtent * 0.14
        val gap = refExtent * 0.025
        val overshoot = refExtent * 0.04
        val tick = refExtent * 0.025
        val zPlane = displayedBaseZ + refExtent * 0.005

        val witness = mutableListOf<LineSegment3D>()
        val dims = mutableListOf<LineSegment3D>()

        // 1. Width (W) rail along +Y edge (Z-up plan plane)
        val wRailY = hd + railOffset
        witness += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, -hw, hd + gap, zPlane),
            localToWorldXY(centerX, centerY, yawRad, -hw, wRailY + overshoot, zPlane)
        )
        witness += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, hw, hd + gap, zPlane),
            localToWorldXY(centerX, centerY, yawRad, hw, wRailY + overshoot, zPlane)
        )
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, -hw, wRailY, zPlane),
            localToWorldXY(centerX, centerY, yawRad, hw, wRailY, zPlane)
        )
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, -hw - tick, wRailY - tick, zPlane),
            localToWorldXY(centerX, centerY, yawRad, -hw + tick, wRailY + tick, zPlane)
        )
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, hw - tick, wRailY - tick, zPlane),
            localToWorldXY(centerX, centerY, yawRad, hw + tick, wRailY + tick, zPlane)
        )

        // 2. Depth (D) rail along +X edge
        val dRailX = hw + railOffset
        witness += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, hw + gap, -hd, zPlane),
            localToWorldXY(centerX, centerY, yawRad, dRailX + overshoot, -hd, zPlane)
        )
        witness += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, hw + gap, hd, zPlane),
            localToWorldXY(centerX, centerY, yawRad, dRailX + overshoot, hd, zPlane)
        )
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, dRailX, -hd, zPlane),
            localToWorldXY(centerX, centerY, yawRad, dRailX, hd, zPlane)
        )
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, dRailX - tick, -hd - tick, zPlane),
            localToWorldXY(centerX, centerY, yawRad, dRailX + tick, -hd + tick, zPlane)
        )
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, dRailX - tick, hd - tick, zPlane),
            localToWorldXY(centerX, centerY, yawRad, dRailX + tick, hd + tick, zPlane)
        )

        // 3. Height (H) leader from -X, -Y corner
        val hElbowX = -hw - railOffset * 0.72
        val hElbowY = -hd - railOffset * 0.72
        val hTailX = hElbowX - railOffset * 0.65
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, -hw, -hd, zPlane),
            localToWorldXY(centerX, centerY, yawRad, hElbowX, hElbowY, zPlane)
        )
        dims += LineSegment3D(
            localToWorldXY(centerX, centerY, yawRad, hElbowX, hElbowY, zPlane),
            localToWorldXY(centerX, centerY, yawRad, hTailX, hElbowY, zPlane)
        )

        val unitFactor = storageUnit.toMillimetersFactor / displayUnit.toMillimetersFactor
        val wDisp = trueWidthStorage * unitFactor
        val dDisp = trueDepthStorage * unitFactor
        val hDisp = trueHeightStorage * unitFactor
        val elDisp = trueElevationStorage * unitFactor
        val sym = displayUnit.symbol

        val wStr = "W ${CadNumberFormatter.formatDecimal(wDisp, 2, suppressTrailingZeros = true)} $sym"
        val dStr = "D ${CadNumberFormatter.formatDecimal(dDisp, 2, suppressTrailingZeros = true)} $sym"
        val hStr = if (abs(elDisp) > 1e-3) {
            val sign = if (elDisp >= 0.0) "+" else ""
            "H ${CadNumberFormatter.formatDecimal(hDisp, 2, suppressTrailingZeros = true)} $sym · EL $sign${CadNumberFormatter.formatDecimal(elDisp, 2, suppressTrailingZeros = true)} $sym"
        } else {
            "H ${CadNumberFormatter.formatDecimal(hDisp, 2, suppressTrailingZeros = true)} $sym"
        }

        return DimensionGuideSet3D(
            nodeId = nodeId,
            widthDisplay = wDisp,
            depthDisplay = dDisp,
            heightDisplay = hDisp,
            elevationDisplay = elDisp,
            widthLabel = wStr,
            depthLabel = dStr,
            heightLabel = hStr,
            widthAnchor = localToWorldXY(centerX, centerY, yawRad, 0.0, wRailY + refExtent * 0.01, zPlane),
            depthAnchor = localToWorldXY(centerX, centerY, yawRad, dRailX + refExtent * 0.01, 0.0, zPlane),
            heightAnchor = localToWorldXY(centerX, centerY, yawRad, hTailX - refExtent * 0.02, hElbowY, zPlane),
            witnessLines = witness,
            dimensionLines = dims
        )
    }
}
