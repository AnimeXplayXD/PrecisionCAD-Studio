package com.precisioncad.studio.cad.model3d

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Right-handed, Z-up domain coordinates. Domain values never use GPU float precision. */
data class Vector3D(val x: Double, val y: Double, val z: Double) {
    init { require(x.isFinite() && y.isFinite() && z.isFinite()) { "Non-finite vector" } }
    operator fun plus(v: Vector3D) = Vector3D(x + v.x, y + v.y, z + v.z)
    operator fun minus(v: Vector3D) = Vector3D(x - v.x, y - v.y, z - v.z)
    operator fun times(s: Double) = Vector3D(x * s, y * s, z * s)
    fun dot(v: Vector3D) = x * v.x + y * v.y + z * v.z
    fun cross(v: Vector3D) = Vector3D(y * v.z - z * v.y, z * v.x - x * v.z, x * v.y - y * v.x)
    val length: Double get() = hypot(hypot(x, y), z)
    fun normalized(): Vector3D {
        // Scale first to avoid overflow/underflow in the norm.
        val magnitude = maxOf(abs(x), abs(y), abs(z))
        require(magnitude > 0.0) { "Zero direction" }
        val scaled = Vector3D(x / magnitude, y / magnitude, z / magnitude)
        return scaled * (1.0 / scaled.length)
    }
    companion object {
        val ZERO = Vector3D(0.0, 0.0, 0.0)
        val X = Vector3D(1.0, 0.0, 0.0)
        val Y = Vector3D(0.0, 1.0, 0.0)
        val Z = Vector3D(0.0, 0.0, 1.0)
    }
}

data class Point3D(val x: Double, val y: Double, val z: Double) {
    init { require(x.isFinite() && y.isFinite() && z.isFinite()) { "Non-finite point" } }
    operator fun plus(v: Vector3D) = Point3D(x + v.x, y + v.y, z + v.z)
    operator fun minus(p: Point3D) = Vector3D(x - p.x, y - p.y, z - p.z)
    fun distanceTo(p: Point3D) = (this - p).length
    companion object { val ORIGIN = Point3D(0.0, 0.0, 0.0) }
}

/** Unit quaternion; construction normalizes input and rejects invalid rotations. */
class QuaternionD private constructor(val x: Double, val y: Double, val z: Double, val w: Double) {
    fun rotate(v: Vector3D): Vector3D {
        val q = Vector3D(x, y, z)
        val t = q.cross(v) * 2.0
        return v + t * w + q.cross(t)
    }
    fun inverse() = of(-x, -y, -z, w)
    /** Apply [other] first, then this rotation. */
    operator fun times(other: QuaternionD) = of(
        w * other.x + x * other.w + y * other.z - z * other.y,
        w * other.y - x * other.z + y * other.w + z * other.x,
        w * other.z + x * other.y - y * other.x + z * other.w,
        w * other.w - x * other.x - y * other.y - z * other.z
    )
    companion object {
        val IDENTITY = QuaternionD(0.0, 0.0, 0.0, 1.0)
        fun of(x: Double, y: Double, z: Double, w: Double): QuaternionD {
            require(listOf(x, y, z, w).all { it.isFinite() })
            val scale = maxOf(abs(x), abs(y), abs(z), abs(w))
            require(scale > 0.0) { "Zero quaternion" }
            val norm = hypot(hypot(x / scale, y / scale), hypot(z / scale, w / scale))
            return QuaternionD(x / scale / norm, y / scale / norm, z / scale / norm, w / scale / norm)
        }
        fun axisAngle(axis: Vector3D, degrees: Double): QuaternionD {
            require(degrees.isFinite())
            val unit = axis.normalized()
            val half = Math.toRadians(degrees % 360.0) * 0.5
            return of(unit.x * sin(half), unit.y * sin(half), unit.z * sin(half), cos(half))
        }
    }
}

/** Local point -> uniform scale -> rotation -> translation. Mirroring/shear are not supported yet. */
data class Transform3D(
    val translation: Vector3D = Vector3D.ZERO,
    val rotation: QuaternionD = QuaternionD.IDENTITY,
    val scale: Double = 1.0
) {
    init { require(scale.isFinite() && scale > 0.0 && (1.0 / scale).isFinite()) { "Invalid scale" } }
    fun apply(point: Point3D): Point3D = Point3D.ORIGIN + (rotation.rotate(point - Point3D.ORIGIN) * scale + translation)
    fun inverse() = Transform3D(rotation.inverse().rotate(translation) * (-1.0 / scale), rotation.inverse(), 1.0 / scale)
    /** Parent.compose(child) maps a child-local point directly to world space. */
    fun compose(child: Transform3D) = Transform3D(
        rotation.rotate(child.translation) * scale + translation,
        rotation * child.rotation,
        scale * child.scale
    )
}

data class BoundingBox3D(val min: Point3D, val max: Point3D) {
    init { require(min.x <= max.x && min.y <= max.y && min.z <= max.z) }
    fun union(other: BoundingBox3D) = BoundingBox3D(
        Point3D(minOf(min.x, other.min.x), minOf(min.y, other.min.y), minOf(min.z, other.min.z)),
        Point3D(maxOf(max.x, other.max.x), maxOf(max.y, other.max.y), maxOf(max.z, other.max.z))
    )
    fun transformed(transform: Transform3D): BoundingBox3D {
        var result: BoundingBox3D? = null
        for (x in listOf(min.x, max.x)) for (y in listOf(min.y, max.y)) for (z in listOf(min.z, max.z)) {
            val p = transform.apply(Point3D(x, y, z))
            result = result?.union(BoundingBox3D(p, p)) ?: BoundingBox3D(p, p)
        }
        return requireNotNull(result)
    }
}

class Ray3D(val origin: Point3D, direction: Vector3D) {
    val direction = direction.normalized()
    fun pointAt(distance: Double): Point3D {
        require(distance.isFinite() && distance >= 0.0)
        return origin + direction * distance
    }
}

/** Orthogonal workplane basis supplied by a rotation, so skewed sketch planes cannot be created. */
data class Workplane3D(val origin: Point3D = Point3D.ORIGIN, val rotation: QuaternionD = QuaternionD.IDENTITY) {
    fun toWorld(x: Double, y: Double, elevation: Double = 0.0) = origin + rotation.rotate(Vector3D(x, y, elevation))
    fun toLocal(point: Point3D) = rotation.inverse().rotate(point - origin)
    fun intersect(ray: Ray3D): Point3D? {
        val normal = rotation.rotate(Vector3D.Z)
        val denominator = normal.dot(ray.direction)
        if (abs(denominator) <= 1e-12) return null
        val distance = normal.dot(origin - ray.origin) / denominator
        return if (distance.isFinite() && distance >= 0.0) ray.pointAt(distance) else null
    }
}

/** glTF meters / Y-up -> domain millimeters / Z-up; conversion preserves handedness. */
object GltfCoordinates {
    fun toDomain(point: Point3D) = Point3D(point.x * 1000.0, -point.z * 1000.0, point.y * 1000.0)
    fun fromDomain(point: Point3D) = Point3D(point.x / 1000.0, point.z / 1000.0, -point.y / 1000.0)
}
