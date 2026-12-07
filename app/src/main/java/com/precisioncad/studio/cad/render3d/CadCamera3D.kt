package com.precisioncad.studio.cad.render3d

import com.precisioncad.studio.cad.model3d.*
import kotlin.math.*

/** Orthographic camera session state, independent of document revisions and planar camera. */
data class Camera3D(
    val target: Point3D = Point3D.ORIGIN,
    val azimuth: Double = 45.0,
    val elevation: Double = ISOMETRIC_ELEVATION,
    val verticalSpan: Double = 100.0
) {
    init { require(azimuth.isFinite() && elevation.isFinite() && elevation in -90.0..90.0 && verticalSpan.isFinite() && verticalSpan in 1e-8..1e16) }
    val backward: Vector3D get() {
        val a = Math.toRadians(azimuth % 360); val e = Math.toRadians(elevation)
        return Vector3D(cos(a) * cos(e), sin(a) * cos(e), sin(e))
    }
    val right: Vector3D get() = Math.toRadians(azimuth % 360).let { Vector3D(-sin(it), cos(it), 0.0) }
    val up: Vector3D get() = backward.cross(right).normalized()
    fun orbit(dx: Double, dy: Double) = copy(azimuth = (azimuth - dx * 0.35) % 360, elevation = (elevation + dy * 0.35).coerceIn(-89.5, 89.5))
    fun navigate(dx: Double, dy: Double, zoom: Double, height: Int): Camera3D {
        require(dx.isFinite() && dy.isFinite() && zoom.isFinite() && zoom > 0 && height > 0)
        val unit = verticalSpan / height
        return copy(target = target + right * (-dx * unit) + up * (dy * unit), verticalSpan = (verticalSpan / zoom).coerceIn(1e-8, 1e16))
    }
    fun rescaled(factor: Double): Camera3D {
        require(factor.isFinite() && factor > 0)
        return copy(target = Point3D.ORIGIN + (target - Point3D.ORIGIN) * factor,
            verticalSpan = (verticalSpan * factor).coerceIn(1e-8, 1e16))
    }
    fun fitViewport(bounds: BoundingBox3D?, width: Int, height: Int, left: Double, top: Double, right: Double, bottom: Double): Camera3D {
        require(width > 0 && height > 0 && left >= 0 && top >= 0 && right <= width && bottom <= height && right > left && bottom > top)
        val fitted = fit(bounds, (right - left) / (bottom - top))
        val span = (fitted.verticalSpan * height / (bottom - top)).coerceIn(1e-8, 1e16)
        return fitted.copy(verticalSpan = span).navigate((left + right - width) * 0.5, (top + bottom - height) * 0.5, 1.0, height)
    }
    fun project(point: Point3D, width: Int, height: Int): Pair<Double, Double> {
        require(width > 0 && height > 0)
        val delta = point - target
        return width * 0.5 + delta.dot(right) * height / verticalSpan to height * 0.5 - delta.dot(up) * height / verticalSpan
    }
    fun ray(x: Double, y: Double, width: Int, height: Int, depth: Double): Ray3D {
        require(x.isFinite() && y.isFinite() && width > 0 && height > 0 && depth.isFinite() && depth > 0)
        return Ray3D(target + right * ((x - width * 0.5) * verticalSpan / height) +
            up * ((height * 0.5 - y) * verticalSpan / height) + backward * depth, backward * -1.0)
    }
    fun depth(bounds: BoundingBox3D?): Double {
        if (bounds == null) return verticalSpan
        val center = midpoint(bounds)
        return maxOf((bounds.max - bounds.min).length, verticalSpan, 1e-6) + center.distanceTo(target)
    }
    fun fit(bounds: BoundingBox3D?, aspect: Double): Camera3D {
        require(aspect.isFinite() && aspect > 0)
        if (bounds == null) return this
        val center = midpoint(bounds)
        var halfWidth = 0.0; var halfHeight = 0.0
        for (x in listOf(bounds.min.x, bounds.max.x)) for (y in listOf(bounds.min.y, bounds.max.y)) for (z in listOf(bounds.min.z, bounds.max.z)) {
            val delta = Point3D(x, y, z) - center
            halfWidth = max(halfWidth, abs(delta.dot(right))); halfHeight = max(halfHeight, abs(delta.dot(up)))
        }
        return copy(target = center, verticalSpan = (max(halfHeight, halfWidth / aspect) * 2.4).coerceIn(1e-8, 1e16))
    }
    companion object {
        const val ISOMETRIC_ELEVATION = 35.264389682754654
        fun midpoint(box: BoundingBox3D) = Point3D(box.min.x * 0.5 + box.max.x * 0.5, box.min.y * 0.5 + box.max.y * 0.5, box.min.z * 0.5 + box.max.z * 0.5)
    }
}

/** Bounded prototype picking; a BVH is required before enabling large-scene import. */
object ScenePicking3D {
    fun pick(scene: Model3DScene, ray: Ray3D, maxTriangles: Long = 250_000): String? {
        require(scene.nodes.values.filter { scene.isVisible(it.id) }.sumOf { it.meshAssetId?.let { id -> scene.assets.getValue(id).triangleCount.toLong() } ?: 0L } <= maxTriangles)
        var nearest = Double.POSITIVE_INFINITY; var selected: String? = null
        for (node in scene.nodes.values) {
            if (!scene.isVisible(node.id)) continue
            val asset = node.meshAssetId?.let { scene.assets.getValue(it) } ?: continue
            val transform = scene.worldTransform(node.id)
            val inverse = transform.inverse()
            val local = Ray3D(inverse.apply(ray.origin), inverse.rotation.rotate(ray.direction))
            val indices = asset.copyIndices()
            for (i in indices.indices step 3) {
                val distance = hit(local, asset.vertex(indices[i]), asset.vertex(indices[i + 1]), asset.vertex(indices[i + 2])) ?: continue
                val worldDistance = distance * transform.scale
                if (worldDistance < nearest) { nearest = worldDistance; selected = node.id }
            }
        }
        return selected
    }
    private fun hit(ray: Ray3D, a: Point3D, b: Point3D, c: Point3D): Double? {
        val e1 = b - a; val e2 = c - a; val p = ray.direction.cross(e2); val det = e1.dot(p)
        if (abs(det) <= 1e-12 * e1.length * e2.length) return null
        val t = ray.origin - a; val u = t.dot(p) / det
        if (u < 0 || u > 1) return null
        val q = t.cross(e1); val v = ray.direction.dot(q) / det
        if (v < 0 || u + v > 1) return null
        return (e2.dot(q) / det).takeIf { it.isFinite() && it >= 0 }
    }
}
