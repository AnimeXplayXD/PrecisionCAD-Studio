package com.precisioncad.studio.cad.render3d

import com.precisioncad.studio.cad.model3d.*
import kotlin.math.*

/**
 * Double-precision 3D camera session state, supporting both Orthographic (CAD engineering default)
 * and Perspective (dolly-zoom transitions & optional inspection), independent of document revisions.
 */
data class Camera3D(
    val target: Point3D = Point3D.ORIGIN,
    val azimuth: Double = 45.0,
    val elevation: Double = ISOMETRIC_ELEVATION,
    val verticalSpan: Double = 100.0,
    val projectionMode: CameraProjectionMode = CameraProjectionMode.ORTHOGRAPHIC,
    val fovDegrees: Double = 38.0,
    val orbitDistance: Double? = null
) {
    init {
        require(
            azimuth.isFinite() &&
                elevation.isFinite() && elevation in -90.0..90.0 &&
                verticalSpan.isFinite() && verticalSpan in 1e-8..1e16 &&
                fovDegrees.isFinite() && fovDegrees in 5.0..120.0 &&
                (orbitDistance == null || (orbitDistance.isFinite() && orbitDistance > 0.0))
        )
    }

    val backward: Vector3D
        get() {
            val a = Math.toRadians(azimuth % 360)
            val e = Math.toRadians(elevation)
            return Vector3D(cos(a) * cos(e), sin(a) * cos(e), sin(e))
        }

    val right: Vector3D get() = Math.toRadians(azimuth % 360).let { Vector3D(-sin(it), cos(it), 0.0) }

    val up: Vector3D get() = backward.cross(right).normalized()

    fun effectiveDistance(): Double =
        orbitDistance ?: (verticalSpan * 0.5 / tan(Math.toRadians(fovDegrees * 0.5)))

    fun effectiveVerticalSpan(): Double =
        if (projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            verticalSpan
        } else {
            (2.0 * effectiveDistance() * tan(Math.toRadians(fovDegrees * 0.5))).coerceIn(1e-8, 1e16)
        }

    fun eyePosition(): Point3D = target + backward * effectiveDistance()

    fun withProjectionMode(mode: CameraProjectionMode): Camera3D {
        if (mode == projectionMode) return this
        return if (mode == CameraProjectionMode.PERSPECTIVE) {
            val dist = (verticalSpan * 0.5 / tan(Math.toRadians(fovDegrees * 0.5))).coerceIn(1e-8, 1e16)
            copy(projectionMode = mode, orbitDistance = dist)
        } else {
            val span = effectiveVerticalSpan()
            copy(projectionMode = mode, verticalSpan = span, orbitDistance = null)
        }
    }

    fun orbit(dx: Double, dy: Double) =
        copy(azimuth = (azimuth - dx * 0.35) % 360, elevation = (elevation + dy * 0.35).coerceIn(-89.5, 89.5))

    fun navigate(dx: Double, dy: Double, zoom: Double, height: Int): Camera3D {
        require(dx.isFinite() && dy.isFinite() && zoom.isFinite() && zoom > 0 && height > 0)
        val span = effectiveVerticalSpan()
        val unit = span / height
        val nextSpan = (span / zoom).coerceIn(1e-8, 1e16)
        val nextDist = orbitDistance?.let { (it / zoom).coerceIn(1e-8, 1e16) }
        return copy(
            target = target + right * (-dx * unit) + up * (dy * unit),
            verticalSpan = nextSpan,
            orbitDistance = nextDist
        )
    }

    fun rescaled(factor: Double): Camera3D {
        require(factor.isFinite() && factor > 0)
        return copy(
            target = Point3D.ORIGIN + (target - Point3D.ORIGIN) * factor,
            verticalSpan = (verticalSpan * factor).coerceIn(1e-8, 1e16),
            orbitDistance = orbitDistance?.let { (it * factor).coerceIn(1e-8, 1e16) }
        )
    }

    fun fitViewport(
        bounds: BoundingBox3D?,
        width: Int,
        height: Int,
        left: Double,
        top: Double,
        right: Double,
        bottom: Double
    ): Camera3D {
        require(width > 0 && height > 0 && left >= 0 && top >= 0 && right <= width && bottom <= height && right > left && bottom > top)
        val fitted = fit(bounds, (right - left) / (bottom - top))
        val ratio = height.toDouble() / (bottom - top)
        val span = (fitted.verticalSpan * ratio).coerceIn(1e-8, 1e16)
        val dist = fitted.orbitDistance?.let { (it * ratio).coerceIn(1e-8, 1e16) }
        return fitted.copy(verticalSpan = span, orbitDistance = dist)
            .navigate((left + right - width) * 0.5, (top + bottom - height) * 0.5, 1.0, height)
    }

    fun projectOrNull(point: Point3D, width: Int, height: Int): Pair<Double, Double>? {
        require(width > 0 && height > 0)
        if (projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            val delta = point - target
            return width * 0.5 + delta.dot(right) * height / verticalSpan to
                height * 0.5 - delta.dot(up) * height / verticalSpan
        }
        val eye = eyePosition()
        val toPoint = point - eye
        val zDepth = -toPoint.dot(backward)
        if (zDepth <= 1e-6) return null
        val halfH = zDepth * tan(Math.toRadians(fovDegrees * 0.5))
        return width * 0.5 + toPoint.dot(right) * (height * 0.5) / halfH to
            height * 0.5 - toPoint.dot(up) * (height * 0.5) / halfH
    }

    fun project(point: Point3D, width: Int, height: Int): Pair<Double, Double> {
        require(width > 0 && height > 0)
        if (projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            val delta = point - target
            return width * 0.5 + delta.dot(right) * height / verticalSpan to
                height * 0.5 - delta.dot(up) * height / verticalSpan
        }
        val eye = eyePosition()
        val toPoint = point - eye
        val zDepth = max(-toPoint.dot(backward), 1e-6)
        val halfH = zDepth * tan(Math.toRadians(fovDegrees * 0.5))
        return width * 0.5 + toPoint.dot(right) * (height * 0.5) / halfH to
            height * 0.5 - toPoint.dot(up) * (height * 0.5) / halfH
    }

    fun ray(x: Double, y: Double, width: Int, height: Int, depth: Double): Ray3D {
        require(x.isFinite() && y.isFinite() && width > 0 && height > 0 && depth.isFinite() && depth > 0)
        if (projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            return Ray3D(
                target + right * ((x - width * 0.5) * verticalSpan / height) +
                    up * ((height * 0.5 - y) * verticalSpan / height) + backward * depth,
                backward * -1.0
            )
        }
        val eye = eyePosition()
        val halfH = tan(Math.toRadians(fovDegrees * 0.5))
        val nx = (x - width * 0.5) / (height * 0.5)
        val ny = (height * 0.5 - y) / (height * 0.5)
        val direction = (right * (nx * halfH) + up * (ny * halfH) - backward).normalized()
        return Ray3D(eye, direction)
    }

    fun depth(bounds: BoundingBox3D?): Double {
        if (bounds == null) return effectiveVerticalSpan()
        val center = midpoint(bounds)
        return maxOf((bounds.max - bounds.min).length, effectiveVerticalSpan(), 1e-6) + center.distanceTo(target)
    }

    fun nearPlane(bounds: BoundingBox3D?): Double {
        if (projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            return -depth(bounds)
        }
        val dist = effectiveDistance()
        val radius = bounds?.let { (it.max - it.min).length * 0.55 } ?: (dist * 0.5)
        return max(dist - radius - max(dist * 0.1, 1.0), max(dist * 0.005, 1e-3))
    }

    fun farPlane(bounds: BoundingBox3D?): Double {
        if (projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            return depth(bounds)
        }
        val dist = effectiveDistance()
        val radius = bounds?.let { (it.max - it.min).length * 0.65 + midpoint(it).distanceTo(target) } ?: (dist * 2.0)
        return max(dist + radius + max(dist * 0.5, 10.0), nearPlane(bounds) * 10.0)
    }

    fun fit(bounds: BoundingBox3D?, aspect: Double): Camera3D {
        require(aspect.isFinite() && aspect > 0)
        if (bounds == null) return this
        val center = midpoint(bounds)
        var halfWidth = 0.0
        var halfHeight = 0.0
        var maxForward = 0.0
        for (x in listOf(bounds.min.x, bounds.max.x)) {
            for (y in listOf(bounds.min.y, bounds.max.y)) {
                for (z in listOf(bounds.min.z, bounds.max.z)) {
                    val delta = Point3D(x, y, z) - center
                    halfWidth = max(halfWidth, abs(delta.dot(right)))
                    halfHeight = max(halfHeight, abs(delta.dot(up)))
                    maxForward = max(maxForward, delta.dot(backward))
                }
            }
        }
        val span = (max(halfHeight, halfWidth / aspect) * 2.4).coerceIn(1e-8, 1e16)
        val dist = if (projectionMode == CameraProjectionMode.PERSPECTIVE) {
            (span * 0.5 / tan(Math.toRadians(fovDegrees * 0.5)) + maxForward).coerceIn(1e-8, 1e16)
        } else {
            null
        }
        return copy(target = center, verticalSpan = span, orbitDistance = dist)
    }

    companion object {
        const val ISOMETRIC_ELEVATION = 35.264389682754654
        fun midpoint(box: BoundingBox3D) =
            Point3D(box.min.x * 0.5 + box.max.x * 0.5, box.min.y * 0.5 + box.max.y * 0.5, box.min.z * 0.5 + box.max.z * 0.5)
    }
}

/** Bounded picking supporting both static and presentation-transformed (exploded/revealed) scenes. */
object ScenePicking3D {
    fun pick(
        scene: Model3DScene,
        ray: Ray3D,
        maxTriangles: Long = 250_000,
        presentation: ScenePresentationInput3D = ScenePresentationInput3D()
    ): String? {
        require(
            scene.nodes.values.filter { scene.isVisible(it.id) }
                .sumOf { it.meshAssetId?.let { id -> scene.assets.getValue(id).triangleCount.toLong() } ?: 0L } <= maxTriangles
        )
        val hasPresentationTransform = presentation.progress < 0.9999f || presentation.explodeFactor > 0.0001f
        val sceneBounds = if (hasPresentationTransform) scene.worldBounds() else null
        val layerMap = if (hasPresentationTransform) ScenePresentation3D.layerOrderMap(scene) else emptyMap()

        var nearest = Double.POSITIVE_INFINITY
        var selected: String? = null
        for (node in scene.nodes.values) {
            if (!scene.isVisible(node.id)) continue
            val asset = node.meshAssetId?.let { scene.assets.getValue(it) } ?: continue
            val transform = scene.worldTransform(node.id)
            val inverse = transform.inverse()
            val disp = if (hasPresentationTransform) {
                ScenePresentation3D.displayedNodeTransform(scene, node.id, presentation, sceneBounds, layerMap)
            } else {
                null
            }
            val effectiveRay = if (disp != null && disp.worldZShift != 0.0) {
                Ray3D(ray.origin + Vector3D(0.0, 0.0, -disp.worldZShift), ray.direction)
            } else {
                ray
            }
            val local = Ray3D(inverse.apply(effectiveRay.origin), inverse.rotation.rotate(effectiveRay.direction))
            val indices = asset.copyIndices()
            for (i in indices.indices step 3) {
                var a = asset.vertex(indices[i])
                var b = asset.vertex(indices[i + 1])
                var c = asset.vertex(indices[i + 2])
                if (disp != null && disp.scaleZ != 1.0) {
                    a = disp.extrudeLocal(a)
                    b = disp.extrudeLocal(b)
                    c = disp.extrudeLocal(c)
                }
                val distance = hit(local, a, b, c) ?: continue
                val worldDistance = distance * transform.scale
                if (worldDistance < nearest) {
                    nearest = worldDistance
                    selected = node.id
                }
            }
        }
        return selected
    }

    private fun hit(ray: Ray3D, a: Point3D, b: Point3D, c: Point3D): Double? {
        val e1 = b - a
        val e2 = c - a
        val p = ray.direction.cross(e2)
        val det = e1.dot(p)
        if (abs(det) <= 1e-12 * e1.length * e2.length) return null
        val t = ray.origin - a
        val u = t.dot(p) / det
        if (u < 0 || u > 1) return null
        val q = t.cross(e1)
        val v = ray.direction.dot(q) / det
        if (v < 0 || u + v > 1) return null
        return (e2.dot(q) / det).takeIf { it.isFinite() && it >= 0 }
    }
}
