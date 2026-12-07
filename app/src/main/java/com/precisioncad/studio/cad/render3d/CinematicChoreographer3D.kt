package com.precisioncad.studio.cad.render3d

import androidx.compose.runtime.Immutable
import com.precisioncad.studio.cad.kernel.ViewportTransform
import com.precisioncad.studio.cad.model.Point2D
import com.precisioncad.studio.cad.model3d.BoundingBox3D
import com.precisioncad.studio.cad.model3d.Point3D
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

enum class CameraProjectionMode(val label: String) {
    ORTHOGRAPHIC("Ortho"),
    PERSPECTIVE("Persp")
}

enum class CameraPresetId(val label: String, val defaultProjection: CameraProjectionMode) {
    ISO("Iso", CameraProjectionMode.ORTHOGRAPHIC),
    TOP("Top", CameraProjectionMode.ORTHOGRAPHIC),
    HERO("Hero", CameraProjectionMode.PERSPECTIVE),
    LOW("Low", CameraProjectionMode.PERSPECTIVE),
    ORBIT("Orbit", CameraProjectionMode.PERSPECTIVE)
}

enum class RenderStyleId(val label: String) {
    PBR("PBR"),
    CLAY("Clay"),
    BLUEPRINT("Blueprint")
}

enum class AtmosphereId(val label: String) {
    GALLERY("Gallery"),
    GOLDEN("Golden"),
    NOCTURNE("Nocturne")
}

enum class TransitionPace(val label: String, val durationMs: Long) {
    CRISP("Crisp", 1250L),
    DRAMATIC("Dramatic", 2200L);

    fun effectiveDurationSeconds(animatorDurationScale: Float): Float {
        if (!animatorDurationScale.isFinite() || animatorDurationScale <= 0f) return 0.15f
        return (durationMs / 1000f) * animatorDurationScale.coerceIn(0.1f, 4f)
    }
}

@Immutable
data class LayerExtrusionState(
    val localProgress: Float,
    val scaleZ: Float,
    val elevationFactor: Float,
    val edgeHighlight: Float,
    val blueprintEdgeOpacity: Float,
    val solidOpacity: Float
)

@Immutable
data class CinematicFrameState3D(
    val progress: Float,
    val camera: Camera3D,
    val studioLightFactor: Float,
    val blueprintGridOpacity: Float,
    val studioGroundOpacity: Float,
    val scanRingRadius: Float,
    val scanRingOpacity: Float,
    val letterboxFactor: Float,
    val keyLightAzimuthOffsetDeg: Double
)

/**
 * Pure deterministic choreographer for the cinematic 2D -> 3D CAD reveal in Z-up coordinates.
 *
 * Start alignment (`progress = 0`) sits directly overhead at `azimuth = -90°` so screen +X/+Y
 * aligns 1:1 with the 2D drafting [ViewportTransform].
 */
object CinematicChoreographer3D {

    data class CameraPresetSpec(
        val azimuthDeg: Double,
        val elevationDeg: Double,
        val radiusScale: Double,
        val fovDegrees: Double,
        val targetZOffsetFraction: Double
    )

    val cameraPresets: Map<CameraPresetId, CameraPresetSpec> = mapOf(
        CameraPresetId.ISO to CameraPresetSpec(
            azimuthDeg = 45.0,
            elevationDeg = Camera3D.ISOMETRIC_ELEVATION,
            radiusScale = 1.15,
            fovDegrees = 24.0,
            targetZOffsetFraction = 0.0
        ),
        CameraPresetId.TOP to CameraPresetSpec(
            azimuthDeg = -90.0,
            elevationDeg = 90.0,
            radiusScale = 1.0,
            fovDegrees = 14.0,
            targetZOffsetFraction = 0.0
        ),
        CameraPresetId.HERO to CameraPresetSpec(
            azimuthDeg = -48.0,
            elevationDeg = 27.55,
            radiusScale = 1.0,
            fovDegrees = 38.0,
            targetZOffsetFraction = 0.05
        ),
        CameraPresetId.LOW to CameraPresetSpec(
            azimuthDeg = -62.0,
            elevationDeg = 14.0,
            radiusScale = 0.86,
            fovDegrees = 42.0,
            targetZOffsetFraction = 0.12
        ),
        CameraPresetId.ORBIT to CameraPresetSpec(
            azimuthDeg = -137.0,
            elevationDeg = 25.8,
            radiusScale = 1.04,
            fovDegrees = 36.0,
            targetZOffsetFraction = 0.03
        )
    )

    fun clamp(value: Float, minVal: Float, maxVal: Float): Float = value.coerceIn(minVal, maxVal)

    fun clamp(value: Double, minVal: Double, maxVal: Double): Double = value.coerceIn(minVal, maxVal)

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t

    fun lerpAngleDeg(startDeg: Double, endDeg: Double, t: Double): Double {
        var delta = (endDeg - startDeg) % 360.0
        if (delta > 180.0) delta -= 360.0
        if (delta < -180.0) delta += 360.0
        return startDeg + delta * t
    }

    fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = clamp((x - edge0) / (edge1 - edge0), 0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun easeInOutCubic(t: Double): Double {
        val x = clamp(t, 0.0, 1.0)
        return if (x < 0.5) 4.0 * x * x * x else 1.0 - (-2.0 * x + 2.0).pow(3.0) / 2.0
    }

    fun easeInOutQuart(t: Double): Double {
        val x = clamp(t, 0.0, 1.0)
        return if (x < 0.5) 8.0 * x * x * x * x else 1.0 - (-2.0 * x + 2.0).pow(4.0) / 2.0
    }

    fun easeOutCubic(t: Float): Float {
        val x = clamp(t, 0f, 1f)
        return 1f - (1f - x).pow(3)
    }

    fun easeOutExpo(t: Float): Float {
        val x = clamp(t, 0f, 1f)
        return if (x >= 1f) 1f else 1f - 2f.pow(-10f * x)
    }

    fun getLayerExtrusion(progress: Float, layer: Int, maxLayer: Int = 4): LayerExtrusionState {
        val p = clamp(progress, 0f, 1f)
        val safeMax = maxLayer.coerceAtLeast(1)
        val clampedLayer = layer.coerceIn(0, safeMax)
        val start = 0.10f + (clampedLayer.toFloat() / safeMax) * 0.42f
        val duration = 0.36f
        val rawLocal = clamp((p - start) / duration, 0f, 1f)

        val easedRise = easeOutCubic(rawLocal)
        val elevationRise = easeOutExpo(rawLocal)
        val edgeHighlight = sin(rawLocal * PI.toFloat())

        return LayerExtrusionState(
            localProgress = rawLocal,
            scaleZ = lerp(0.008f, 1.0f, easedRise),
            elevationFactor = lerp(0.012f, 1.0f, elevationRise),
            edgeHighlight = edgeHighlight,
            blueprintEdgeOpacity = lerp(0.92f, 0.24f, smoothstep(0.15f, 0.95f, rawLocal)),
            solidOpacity = lerp(0.28f, 1.0f, smoothstep(0.0f, 0.65f, rawLocal))
        )
    }

    /**
     * Exact top-down Z-up camera matching the 2D drafting [ViewportTransform] at `progress = 0`.
     */
    fun cameraFromPlanarViewport(
        viewport: ViewportTransform,
        widthPx: Int,
        heightPx: Int
    ): Camera3D {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        val safeScale = viewport.pixelsPerModelUnit.coerceAtLeast(0.05f)
        val center = viewport.screenToModel(
            androidx.compose.ui.geometry.Offset(safeW * 0.5f, safeH * 0.5f)
        )
        return Camera3D(
            target = Point3D(center.x, center.y, 0.0),
            azimuth = -90.0,
            elevation = 90.0,
            verticalSpan = (safeH / safeScale).toDouble().coerceIn(1e-8, 1e16),
            projectionMode = CameraProjectionMode.ORTHOGRAPHIC,
            fovDegrees = 14.0
        )
    }

    fun computeFrame(
        progress: Float,
        presetId: CameraPresetId = CameraPresetId.ISO,
        settledProjection: CameraProjectionMode = presetId.defaultProjection,
        startTarget: Point3D = Point3D.ORIGIN,
        startVerticalSpan: Double = 100.0,
        heroTarget: Point3D = Point3D.ORIGIN,
        heroVerticalSpan: Double = 100.0,
        sceneBounds: BoundingBox3D? = null
    ): CinematicFrameState3D {
        val p = clamp(progress, 0f, 1f)
        val preset = cameraPresets.getValue(presetId)

        val camT = smoothstep(0.0f, 0.94f, p).toDouble()
        val craneEase = easeInOutCubic(camT)
        val orbitEase = easeInOutQuart(camT)

        val fov2d = 14.0
        val fov3d = preset.fovDegrees
        val fov = lerp(fov2d, fov3d, craneEase)

        val halfHeight2d = (startVerticalSpan * 0.5).coerceIn(1e-8, 1e15)
        val halfHeight3d = ((heroVerticalSpan * preset.radiusScale) * 0.5).coerceIn(1e-8, 1e15)
        val currentHalfHeight = lerp(halfHeight2d, halfHeight3d, craneEase)
        val radius = currentHalfHeight / tan(Math.toRadians(fov * 0.5))

        val startElevation = if (p <= 0.0001f) 90.0 else 90.0 - Math.toDegrees(0.003)
        val endElevation = preset.elevationDeg
        val elevation = lerp(startElevation, endElevation, craneEase).coerceIn(-89.5, 90.0)

        val azimuthFlourish = if (presetId == CameraPresetId.TOP) 0.0 else -sin(camT * PI) * 9.0
        val azimuth = lerpAngleDeg(-90.0, preset.azimuthDeg, orbitEase) + azimuthFlourish

        val sceneHeight = sceneBounds?.let { (it.max.z - it.min.z).coerceAtLeast(0.0) } ?: 0.0
        val target = Point3D(
            x = lerp(startTarget.x, heroTarget.x, craneEase),
            y = lerp(startTarget.y, heroTarget.y, craneEase),
            z = lerp(startTarget.z, heroTarget.z + sceneHeight * preset.targetZOffsetFraction, craneEase)
        )

        val mode = when {
            p <= 0.0001f -> CameraProjectionMode.ORTHOGRAPHIC
            p >= 0.9999f -> settledProjection
            presetId == CameraPresetId.TOP && settledProjection == CameraProjectionMode.ORTHOGRAPHIC -> CameraProjectionMode.ORTHOGRAPHIC
            else -> CameraProjectionMode.PERSPECTIVE
        }

        val camera = Camera3D(
            target = target,
            azimuth = azimuth,
            elevation = elevation,
            verticalSpan = (currentHalfHeight * 2.0).coerceIn(1e-8, 1e16),
            projectionMode = mode,
            fovDegrees = fov,
            orbitDistance = radius.coerceIn(1e-8, 1e16)
        )

        val scanT = clamp((p - 0.05f) / 0.65f, 0f, 1f)
        val extent = sceneBounds?.let { max((it.max - it.min).length * 0.6, 1.0) } ?: max(heroVerticalSpan * 0.5, 1.0)
        val scanRingRadius = lerp((0.03 * extent).toFloat(), (1.15 * extent).toFloat(), easeOutCubic(scanT))
        val scanRingOpacity = if (scanT > 0f && scanT < 1f) sin(scanT * PI.toFloat()) * 0.85f else 0f

        val studioLightFactor = smoothstep(0.18f, 0.90f, p)
        val blueprintGridOpacity = lerp(0.92f, 0.16f, smoothstep(0.24f, 0.86f, p))
        val studioGroundOpacity = smoothstep(0.22f, 0.82f, p)
        val letterboxFactor = sin(p * PI.toFloat())
        val keyLightAzimuthOffsetDeg = lerp(-31.5, 0.0, smoothstep(0.20f, 1.0f, p).toDouble())

        return CinematicFrameState3D(
            progress = p,
            camera = camera,
            studioLightFactor = studioLightFactor,
            blueprintGridOpacity = blueprintGridOpacity,
            studioGroundOpacity = studioGroundOpacity,
            scanRingRadius = scanRingRadius,
            scanRingOpacity = scanRingOpacity,
            letterboxFactor = letterboxFactor,
            keyLightAzimuthOffsetDeg = keyLightAzimuthOffsetDeg
        )
    }

    /**
     * Computes a transition frame interpolating seamlessly between an exact [startCamera]
     * (2D aligned view) and an arbitrary settled [endCamera] (either preset or user-orbited pose).
     */
    fun computeFrameBetween(
        progress: Float,
        startCamera: Camera3D,
        endCamera: Camera3D,
        presetId: CameraPresetId = CameraPresetId.ISO,
        sceneBounds: BoundingBox3D? = null
    ): CinematicFrameState3D {
        val p = clamp(progress, 0f, 1f)
        if (p <= 0.0001f) {
            return CinematicFrameState3D(
                progress = 0f,
                camera = startCamera,
                studioLightFactor = 0f,
                blueprintGridOpacity = 0.92f,
                studioGroundOpacity = 0f,
                scanRingRadius = 0.8f,
                scanRingOpacity = 0f,
                letterboxFactor = 0f,
                keyLightAzimuthOffsetDeg = -31.5
            )
        }
        if (p >= 0.9999f) {
            return CinematicFrameState3D(
                progress = 1f,
                camera = endCamera,
                studioLightFactor = 1f,
                blueprintGridOpacity = 0.16f,
                studioGroundOpacity = 1f,
                scanRingRadius = 0f,
                scanRingOpacity = 0f,
                letterboxFactor = 0f,
                keyLightAzimuthOffsetDeg = 0.0
            )
        }

        val camT = smoothstep(0.0f, 0.94f, p).toDouble()
        val craneEase = easeInOutCubic(camT)
        val orbitEase = easeInOutQuart(camT)

        val fov2d = 14.0
        val fov3d = endCamera.fovDegrees
        val fov = lerp(fov2d, fov3d, craneEase)

        val halfHeight2d = (startCamera.effectiveVerticalSpan() * 0.5).coerceIn(1e-8, 1e15)
        val halfHeight3d = (endCamera.effectiveVerticalSpan() * 0.5).coerceIn(1e-8, 1e15)
        val currentHalfHeight = lerp(halfHeight2d, halfHeight3d, craneEase)
        val radius = currentHalfHeight / tan(Math.toRadians(fov * 0.5))

        val startElev = if (startCamera.elevation >= 89.99) 90.0 - Math.toDegrees(0.003) else startCamera.elevation
        val elevation = lerp(startElev, endCamera.elevation, craneEase).coerceIn(-89.5, 90.0)
        val azimuthFlourish = if (presetId == CameraPresetId.TOP) 0.0 else -sin(camT * PI) * 9.0
        val azimuth = lerpAngleDeg(startCamera.azimuth, endCamera.azimuth, orbitEase) + azimuthFlourish

        val target = Point3D(
            x = lerp(startCamera.target.x, endCamera.target.x, craneEase),
            y = lerp(startCamera.target.y, endCamera.target.y, craneEase),
            z = lerp(startCamera.target.z, endCamera.target.z, craneEase)
        )

        val midMode = if (presetId == CameraPresetId.TOP && endCamera.projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            CameraProjectionMode.ORTHOGRAPHIC
        } else {
            CameraProjectionMode.PERSPECTIVE
        }
        val camera = Camera3D(
            target = target,
            azimuth = azimuth,
            elevation = elevation,
            verticalSpan = (currentHalfHeight * 2.0).coerceIn(1e-8, 1e16),
            projectionMode = midMode,
            fovDegrees = fov,
            orbitDistance = radius.coerceIn(1e-8, 1e16)
        )

        val scanT = clamp((p - 0.05f) / 0.65f, 0f, 1f)
        val extent = sceneBounds?.let { max((it.max - it.min).length * 0.6, 1.0) }
            ?: max(endCamera.effectiveVerticalSpan() * 0.5, 1.0)
        val scanRingRadius = lerp((0.03 * extent).toFloat(), (1.15 * extent).toFloat(), easeOutCubic(scanT))
        val scanRingOpacity = if (scanT > 0f && scanT < 1f) sin(scanT * PI.toFloat()) * 0.85f else 0f

        return CinematicFrameState3D(
            progress = p,
            camera = camera,
            studioLightFactor = smoothstep(0.18f, 0.90f, p),
            blueprintGridOpacity = lerp(0.92f, 0.16f, smoothstep(0.24f, 0.86f, p)),
            studioGroundOpacity = smoothstep(0.22f, 0.82f, p),
            scanRingRadius = scanRingRadius,
            scanRingOpacity = scanRingOpacity,
            letterboxFactor = sin(p * PI.toFloat()),
            keyLightAzimuthOffsetDeg = lerp(-31.5, 0.0, smoothstep(0.20f, 1.0f, p).toDouble())
        )
    }
}
