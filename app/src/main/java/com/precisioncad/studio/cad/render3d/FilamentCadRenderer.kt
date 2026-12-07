package com.precisioncad.studio.cad.render3d

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.Surface
import com.google.android.filament.Box as FilamentBox
import com.google.android.filament.Camera
import com.google.android.filament.Colors
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Filament
import com.google.android.filament.IndexBuffer
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.PixelBufferDescriptor
import com.google.android.filament.RenderableManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.SwapChain
import com.google.android.filament.Texture
import com.google.android.filament.VertexBuffer
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.precisioncad.studio.cad.model3d.BoundingBox3D
import com.precisioncad.studio.cad.model3d.MeshAsset
import com.precisioncad.studio.cad.model3d.Point3D
import com.precisioncad.studio.cad.model3d.Transform3D
import com.precisioncad.studio.cad.model3d.Vector3D
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

object FilamentEngineFactory {
    private const val PREFS = "precision_cad_filament_prefs"
    private const val KEY_VULKAN_STATE = "vulkan_probe_state"
    private const val STATE_UNPROBED = "UNPROBED"
    private const val STATE_PROBING = "PROBING"
    private const val STATE_VERIFIED = "VERIFIED"

    @Volatile
    private var initialized = false

    fun ensureInitialized() {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    Filament.init()
                    initialized = true
                }
            }
        }
    }

    fun isVulkanHardwareEligible(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
    }

    fun createEngine(
        context: Context,
        forcedBackend: Engine.Backend? = null
    ): Engine {
        ensureInitialized()
        if (forcedBackend != null) {
            return Engine.create(forcedBackend)
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val probeState = prefs.getString(KEY_VULKAN_STATE, STATE_UNPROBED)
        val shouldTryVulkan = isVulkanHardwareEligible(context) && probeState != STATE_PROBING

        if (shouldTryVulkan) {
            if (probeState != STATE_VERIFIED) {
                prefs.edit().putString(KEY_VULKAN_STATE, STATE_PROBING).apply()
            }
            try {
                val engine = Engine.create(Engine.Backend.VULKAN)
                if (engine.backend == Engine.Backend.VULKAN) {
                    return engine
                }
                engine.destroy()
            } catch (error: Throwable) {
                android.util.Log.w("PrecisionCAD3D", "Filament Vulkan init failed; falling back to OpenGL ES", error)
                prefs.edit().putString(KEY_VULKAN_STATE, STATE_PROBING).apply()
            }
        }
        return Engine.create(Engine.Backend.OPENGL)
    }

    fun markVulkanFrameVerified(context: Context, engine: Engine) {
        if (engine.backend == Engine.Backend.VULKAN) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_VULKAN_STATE, STATE_VERIFIED)
                .apply()
        }
    }
}

/**
 * Google Filament renderer implementing [CadRenderer3D] with Vulkan primary + OpenGL ES fallback,
 * Z-up double-precision floating-origin camera/transforms, precompiled `.filamat` materials,
 * 3-point studio lighting, dihedral feature edges, and ground/scan-ring shader pass.
 *
 * All Filament calls must occur on the single UI/render thread owning this instance.
 */
class FilamentCadRenderer(
    private val context: Context,
    forcedBackend: Engine.Backend? = null,
    private val onFailure: (String) -> Unit
) : CadRenderer3D {

    private class GpuMeshBuffers(
        val asset: MeshAsset,
        val center: Point3D,
        val vertexBuffer: VertexBuffer,
        val indexBuffer: IndexBuffer,
        val edgeVertexBuffer: VertexBuffer?,
        val edgeIndexBuffer: IndexBuffer?,
        val triangleVertexCount: Int,
        val edgeVertexCount: Int
    )

    private class NodeRenderEntities(
        val nodeId: String,
        val surfaceEntity: Int,
        val edgeEntity: Int?,
        val opaqueMaterial: MaterialInstance,
        val fadeMaterial: MaterialInstance,
        val edgeMaterial: MaterialInstance?,
        var usingFadeMaterial: Boolean = false
    )

    val engine: Engine = FilamentEngineFactory.createEngine(context, forcedBackend)

    override val backendKind: CadRendererBackendKind = when (engine.backend) {
        Engine.Backend.VULKAN -> CadRendererBackendKind.FILAMENT_VULKAN
        else -> CadRendererBackendKind.FILAMENT_OPENGL
    }

    private val renderer: Renderer = engine.createRenderer()
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    private val cameraEntity: Int = EntityManager.get().create()
    private val filamentCamera: Camera = engine.createCamera(cameraEntity)

    private val opaqueSurfaceMat: Material
    private val fadeSurfaceMat: Material
    private val edgeMat: Material
    private val groundRingMat: Material
    private val groundMatInstance: MaterialInstance

    private val indirectLight: IndirectLight
    private val keyLightEntity: Int
    private val fillLightEntity: Int
    private val rimLightEntity: Int

    private val groundEntity: Int
    private val groundVb: VertexBuffer
    private val groundIb: IndexBuffer

    private val meshCache = HashMap<MeshAsset, GpuMeshBuffers>()
    private val nodeEntities = HashMap<String, NodeRenderEntities>()

    private var swapChain: SwapChain? = null
    private var width: Int = 1
    private var height: Int = 1
    private var disposed: Boolean = false
    private var sceneDirty: Boolean = true
    private var frameVerified: Boolean = false

    private var currentPrepared: PreparedScene3D? = null
    private var currentCamera: Camera3D = Camera3D()
    private var currentSelectedId: String? = null
    private var currentPresentation: RenderPresentationState3D = RenderPresentationState3D()

    init {
        engine.transformManager.setAccurateTranslationsEnabled(true)

        view.camera = filamentCamera
        view.scene = scene
        view.antiAliasing = View.AntiAliasing.FXAA

        opaqueSurfaceMat = loadMaterial("materials/cad_surface_opaque.filamat")
        fadeSurfaceMat = loadMaterial("materials/cad_surface_fade.filamat")
        edgeMat = loadMaterial("materials/cad_edge.filamat")
        groundRingMat = loadMaterial("materials/cad_ground_ring.filamat")
        groundMatInstance = groundRingMat.createInstance()

        // Rotate Y-up SH bundle so zenith aligns with Z-up (+Z).
        val yToZRotation = floatArrayOf(
            1f, 0f, 0f,
            0f, 0f, 1f,
            0f, -1f, 0f
        )
        indirectLight = IndirectLight.Builder()
            .irradiance(1, floatArrayOf(0.85f, 0.88f, 0.94f))
            .rotation(yToZRotation)
            .intensity(28_000f)
            .build(engine)
        scene.indirectLight = indirectLight

        keyLightEntity = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1.0f, 0.84f, 0.63f) // Warm #FFD6A0
            .intensity(95_000f)
            .direction(-0.45f, -0.55f, -0.70f)
            .castShadows(false)
            .build(engine, keyLightEntity)
        scene.addEntity(keyLightEntity)

        fillLightEntity = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(0.54f, 0.71f, 0.91f) // Cool #8AB4E8
            .intensity(32_000f)
            .direction(0.55f, 0.45f, -0.65f)
            .build(engine, fillLightEntity)
        scene.addEntity(fillLightEntity)

        rimLightEntity = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(0.61f, 0.78f, 1.0f) // Rim #9BC8FF
            .intensity(28_000f)
            .direction(0.25f, 0.80f, 0.35f)
            .build(engine, rimLightEntity)
        scene.addEntity(rimLightEntity)

        // Build ground quad in local XY plane (UV 0..1).
        val qVerts = floatArrayOf(
            -1f, -1f, 0f, 0f, 0f,
            1f, -1f, 0f, 1f, 0f,
            1f, 1f, 0f, 1f, 1f,
            -1f, 1f, 0f, 0f, 1f
        )
        val qIdx = shortArrayOf(0, 1, 2, 0, 2, 3)
        val qvBuf = ByteBuffer.allocateDirect(qVerts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(qVerts); rewind()
        }
        val qiBuf = ByteBuffer.allocateDirect(qIdx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().apply {
            put(qIdx); rewind()
        }
        groundVb = VertexBuffer.Builder()
            .bufferCount(1)
            .vertexCount(4)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 20)
            .attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 12, 20)
            .build(engine)
        groundVb.setBufferAt(engine, 0, qvBuf)
        groundIb = IndexBuffer.Builder()
            .indexCount(6)
            .bufferType(IndexBuffer.Builder.IndexType.USHORT)
            .build(engine)
        groundIb.setBuffer(engine, qiBuf)

        groundEntity = EntityManager.get().create()
        RenderableManager.Builder(1)
            .boundingBox(FilamentBox(0f, 0f, 0f, 1f, 1f, 0.01f))
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, groundVb, groundIb, 0, 6)
            .material(0, groundMatInstance)
            .culling(false)
            .blendOrder(0, 0)
            .build(engine, groundEntity)
    }

    fun attachSurface(surface: Surface) {
        if (disposed) return
        swapChain?.let { engine.destroySwapChain(it) }
        swapChain = engine.createSwapChain(surface)
    }

    fun createOffscreenSwapChain(width: Int, height: Int) {
        if (disposed) return
        swapChain?.let { engine.destroySwapChain(it) }
        this.width = width.coerceAtLeast(1)
        this.height = height.coerceAtLeast(1)
        view.viewport = Viewport(0, 0, this.width, this.height)
        swapChain = engine.createSwapChain(this.width, this.height)
    }

    fun detachSurface() {
        swapChain?.let {
            engine.destroySwapChain(it)
            swapChain = null
        }
    }

    fun resize(width: Int, height: Int) {
        if (disposed) return
        this.width = width.coerceAtLeast(1)
        this.height = height.coerceAtLeast(1)
        view.viewport = Viewport(0, 0, this.width, this.height)
    }

    override fun updateScene(prepared: PreparedScene3D) {
        if (currentPrepared !== prepared) {
            currentPrepared = prepared
            sceneDirty = true
        }
    }

    override fun updateCamera(camera: Camera3D) {
        currentCamera = camera
    }

    override fun updateSelection(selectedId: String?) {
        currentSelectedId = selectedId
    }

    override fun updatePresentation(presentation: RenderPresentationState3D) {
        currentPresentation = presentation
    }

    fun renderFrame(frameTimeNanos: Long, readPixelsOut: ByteBuffer? = null, onReadComplete: Runnable? = null): Boolean {
        if (disposed) return false
        val sc = swapChain ?: return false
        return try {
            if (sceneDirty) {
                syncSceneEntities()
                sceneDirty = false
            }
            applyCameraAndLighting()
            applyNodeTransformsAndMaterials()
            if (!renderer.beginFrame(sc, frameTimeNanos)) {
                return false
            }
            renderer.render(view)
            if (readPixelsOut != null && onReadComplete != null) {
                val descriptor = PixelBufferDescriptor(
                    readPixelsOut,
                    Texture.Format.RGBA,
                    Texture.Type.UBYTE,
                    1,
                    0,
                    0,
                    width,
                    Executor { it.run() },
                    onReadComplete
                )
                renderer.readPixels(0, 0, width, height, descriptor)
            }
            renderer.endFrame()
            if (!frameVerified) {
                frameVerified = true
                FilamentEngineFactory.markVulkanFrameVerified(context, engine)
            }
            true
        } catch (error: Throwable) {
            android.util.Log.w("PrecisionCAD3D", "Filament renderFrame failed", error)
            onFailure("3D Filament render error: ${error.message ?: "unknown"}")
            false
        }
    }

    private fun syncSceneEntities() {
        val snapshot = currentPrepared ?: return
        val tm = engine.transformManager
        val activeAssets = snapshot.meshes.values.map { it.asset }.toSet()

        // Remove stale node entities first.
        for (entry in nodeEntities.values) {
            scene.remove(entry.surfaceEntity)
            entry.edgeEntity?.let { scene.remove(it) }
            engine.destroyEntity(entry.surfaceEntity)
            EntityManager.get().destroy(entry.surfaceEntity)
            entry.edgeEntity?.let {
                engine.destroyEntity(it)
                EntityManager.get().destroy(it)
            }
            engine.destroyMaterialInstance(entry.opaqueMaterial)
            engine.destroyMaterialInstance(entry.fadeMaterial)
            entry.edgeMaterial?.let { engine.destroyMaterialInstance(it) }
        }
        nodeEntities.clear()

        // Dispose unused mesh buffers.
        val staleAssets = meshCache.keys.filter { it !in activeAssets }
        for (asset in staleAssets) {
            val buf = meshCache.remove(asset) ?: continue
            engine.destroyVertexBuffer(buf.vertexBuffer)
            engine.destroyIndexBuffer(buf.indexBuffer)
            buf.edgeVertexBuffer?.let { engine.destroyVertexBuffer(it) }
            buf.edgeIndexBuffer?.let { engine.destroyIndexBuffer(it) }
        }

        // Upload any new mesh assets.
        for (mesh in snapshot.meshes.values) {
            if (!meshCache.containsKey(mesh.asset)) {
                meshCache[mesh.asset] = uploadMeshBuffers(mesh)
            }
        }

        // Create node renderables.
        for (node in snapshot.scene.nodes.values) {
            if (!snapshot.scene.isVisible(node.id)) continue
            val mesh = node.meshAssetId?.let { snapshot.meshes[it] } ?: continue
            val gpuMesh = meshCache.getValue(mesh.asset)

            val opaqueMat = opaqueSurfaceMat.createInstance()
            val fadeMat = fadeSurfaceMat.createInstance()
            val surfEntity = EntityManager.get().create()
            val halfExtents = mesh.asset.bounds.let {
                floatArrayOf(
                    ((it.max.x - it.min.x) * 0.5).toFloat().coerceAtLeast(0.001f),
                    ((it.max.y - it.min.y) * 0.5).toFloat().coerceAtLeast(0.001f),
                    ((it.max.z - it.min.z) * 0.5).toFloat().coerceAtLeast(0.001f)
                )
            }
            RenderableManager.Builder(1)
                .boundingBox(FilamentBox(0f, 0f, 0f, halfExtents[0], halfExtents[1], halfExtents[2]))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, gpuMesh.vertexBuffer, gpuMesh.indexBuffer, 0, gpuMesh.triangleVertexCount)
                .material(0, opaqueMat)
                .culling(false)
                .blendOrder(0, 1)
                .build(engine, surfEntity)
            tm.create(surfEntity)
            scene.addEntity(surfEntity)

            var edgeEntity: Int? = null
            var edgeMatInst: MaterialInstance? = null
            if (gpuMesh.edgeVertexBuffer != null && gpuMesh.edgeIndexBuffer != null && gpuMesh.edgeVertexCount > 0) {
                edgeMatInst = edgeMat.createInstance()
                val eId = EntityManager.get().create()
                RenderableManager.Builder(1)
                    .boundingBox(FilamentBox(0f, 0f, 0f, halfExtents[0], halfExtents[1], halfExtents[2]))
                    .geometry(0, RenderableManager.PrimitiveType.LINES, gpuMesh.edgeVertexBuffer, gpuMesh.edgeIndexBuffer, 0, gpuMesh.edgeVertexCount)
                    .material(0, edgeMatInst)
                    .culling(false)
                    .blendOrder(0, 3)
                    .build(engine, eId)
                tm.create(eId)
                scene.addEntity(eId)
                edgeEntity = eId
            }

            nodeEntities[node.id] = NodeRenderEntities(
                nodeId = node.id,
                surfaceEntity = surfEntity,
                edgeEntity = edgeEntity,
                opaqueMaterial = opaqueMat,
                fadeMaterial = fadeMat,
                edgeMaterial = edgeMatInst
            )
        }
    }

    private fun uploadMeshBuffers(mesh: PreparedMesh3D): GpuMeshBuffers {
        val posBuf = mesh.positionData.duplicate().apply { position(0) }
        val normBuf = mesh.normalData.duplicate().apply { position(0) }
        val idxOrientBuf = ByteBuffer.allocateDirect(mesh.indexArray.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer().apply {
            put(mesh.indexArray); rewind()
        }
        val orient = SurfaceOrientation.Builder()
            .vertexCount(mesh.count)
            .positions(posBuf)
            .normals(normBuf)
            .triangleCount(mesh.asset.triangleCount)
            .triangles_uint32(idxOrientBuf)
            .build()
        val quatBuf = ByteBuffer.allocateDirect(mesh.count * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        orient.getQuatsAsFloat(quatBuf)
        quatBuf.rewind()
        orient.destroy()

        posBuf.position(0)
        val vb = VertexBuffer.Builder()
            .bufferCount(2)
            .vertexCount(mesh.count)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 12)
            .attribute(VertexBuffer.VertexAttribute.TANGENTS, 1, VertexBuffer.AttributeType.FLOAT4, 0, 16)
            .build(engine)
        vb.setBufferAt(engine, 0, posBuf)
        vb.setBufferAt(engine, 1, quatBuf)

        val ibBuf = ByteBuffer.allocateDirect(mesh.indexArray.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer().apply {
            put(mesh.indexArray); rewind()
        }
        val ib = IndexBuffer.Builder()
            .indexCount(mesh.indexArray.size)
            .bufferType(IndexBuffer.Builder.IndexType.UINT)
            .build(engine)
        ib.setBuffer(engine, ibBuf)

        var edgeVb: VertexBuffer? = null
        var edgeIb: IndexBuffer? = null
        if (mesh.edgeVertexCount > 0) {
            val ePos = mesh.edgeData.duplicate().apply { position(0) }
            edgeVb = VertexBuffer.Builder()
                .bufferCount(1)
                .vertexCount(mesh.edgeVertexCount)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 12)
                .build(engine)
            edgeVb.setBufferAt(engine, 0, ePos)

            val eIdxArr = IntArray(mesh.edgeVertexCount) { it }
            val eIdxBuf = ByteBuffer.allocateDirect(eIdxArr.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer().apply {
                put(eIdxArr); rewind()
            }
            edgeIb = IndexBuffer.Builder()
                .indexCount(eIdxArr.size)
                .bufferType(IndexBuffer.Builder.IndexType.UINT)
                .build(engine)
            edgeIb.setBuffer(engine, eIdxBuf)
        }

        return GpuMeshBuffers(
            asset = mesh.asset,
            center = mesh.center,
            vertexBuffer = vb,
            indexBuffer = ib,
            edgeVertexBuffer = edgeVb,
            edgeIndexBuffer = edgeIb,
            triangleVertexCount = mesh.count,
            edgeVertexCount = mesh.edgeVertexCount
        )
    }

    private fun applyCameraAndLighting() {
        val cam = currentCamera
        val bounds = currentPrepared?.bounds
        val pres = currentPresentation
        val frame = pres.frameState
        val aspect = width.toDouble() / height.coerceAtLeast(1)

        if (cam.projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            val depth = cam.depth(bounds)
            val eyeRel = cam.backward * depth
            filamentCamera.lookAt(
                eyeRel.x, eyeRel.y, eyeRel.z,
                0.0, 0.0, 0.0,
                cam.up.x, cam.up.y, cam.up.z
            )
            val halfY = cam.verticalSpan * 0.5
            val halfX = halfY * aspect
            filamentCamera.setProjection(
                Camera.Projection.ORTHO,
                -halfX, halfX, -halfY, halfY,
                0.05, max(depth * 2.5, 1.0)
            )
        } else {
            val dist = cam.effectiveDistance()
            val eyeRel = cam.backward * dist
            filamentCamera.lookAt(
                eyeRel.x, eyeRel.y, eyeRel.z,
                0.0, 0.0, 0.0,
                cam.up.x, cam.up.y, cam.up.z
            )
            filamentCamera.setProjection(
                cam.fovDegrees,
                aspect,
                cam.nearPlane(bounds),
                cam.farPlane(bounds),
                Camera.Fov.VERTICAL
            )
        }

        val studio = frame?.studioLightFactor ?: if (pres.renderStyle == RenderStyleId.BLUEPRINT) 0.15f else 0.85f
        val bg = when (pres.atmosphere) {
            AtmosphereId.GALLERY -> doubleArrayOf(0.025 + 0.015 * studio, 0.045 + 0.020 * studio, 0.065 + 0.030 * studio, 1.0)
            AtmosphereId.GOLDEN -> doubleArrayOf(0.03 + 0.045 * studio, 0.04 + 0.03 * studio, 0.06 + 0.01 * studio, 1.0)
            AtmosphereId.NOCTURNE -> doubleArrayOf(0.015, 0.025, 0.045, 1.0)
        }
        renderer.clearOptions = Renderer.ClearOptions().apply {
            clear = true
            clearColor = bg
        }

        val lm = engine.lightManager
        val keyAz = Math.toRadians(35.0 + (frame?.keyLightAzimuthOffsetDeg ?: 0.0))
        val keyDir = Vector3D(-cos(keyAz) * 0.65, -sin(keyAz) * 0.65, -0.75).normalized()
        lm.getInstance(keyLightEntity).let { inst ->
            lm.setDirection(inst, keyDir.x.toFloat(), keyDir.y.toFloat(), keyDir.z.toFloat())
            val intensity = when (pres.atmosphere) {
                AtmosphereId.GOLDEN -> 115_000f
                AtmosphereId.NOCTURNE -> 55_000f
                AtmosphereId.GALLERY -> 95_000f
            } * (0.4f + 0.6f * studio)
            lm.setIntensity(inst, intensity)
        }
        lm.getInstance(fillLightEntity).let { inst ->
            lm.setIntensity(inst, 32_000f * (0.5f + 0.5f * studio))
        }
        lm.getInstance(rimLightEntity).let { inst ->
            lm.setIntensity(inst, 28_000f * (0.2f + 0.8f * studio))
        }
        indirectLight.intensity = when (pres.atmosphere) {
            AtmosphereId.NOCTURNE -> 18_000f
            else -> 28_000f
        }

        // Ground ring visibility & transform
        if (frame != null && (frame.blueprintGridOpacity > 0.01f || frame.studioGroundOpacity > 0.01f || frame.scanRingOpacity > 0.01f)) {
            if (!scene.hasEntity(groundEntity)) scene.addEntity(groundEntity)
            val extent = bounds?.let { max((it.max - it.min).length * 0.9, 10.0) } ?: max(cam.effectiveVerticalSpan(), 10.0)
            val zGround = (bounds?.min?.z ?: 0.0) - extent * 0.002 - cam.target.z
            val tm = engine.transformManager
            val tmInst = tm.getInstance(groundEntity)
            if (tmInst != 0) {
                tm.setTransform(
                    tmInst,
                    doubleArrayOf(
                        extent, 0.0, 0.0, 0.0,
                        0.0, extent, 0.0, 0.0,
                        0.0, 0.0, 1.0, 0.0,
                        0.0, 0.0, zGround, 1.0
                    )
                )
            }
            groundMatInstance.setParameter("quadHalfExtent", extent.toFloat())
            groundMatInstance.setParameter("gridStep", (extent / 12.0).coerceAtLeast(0.1).toFloat())
            groundMatInstance.setParameter("gridOpacity", frame.blueprintGridOpacity)
            groundMatInstance.setParameter("groundOpacity", frame.studioGroundOpacity)
            groundMatInstance.setParameter("scanRingRadius", frame.scanRingRadius)
            groundMatInstance.setParameter("scanRingOpacity", frame.scanRingOpacity)
            val tint = when (pres.atmosphere) {
                AtmosphereId.GALLERY -> floatArrayOf(0.06f, 0.08f, 0.12f)
                AtmosphereId.GOLDEN -> floatArrayOf(0.10f, 0.08f, 0.06f)
                AtmosphereId.NOCTURNE -> floatArrayOf(0.03f, 0.05f, 0.09f)
            }
            groundMatInstance.setParameter("groundTint", Colors.RgbType.SRGB, tint[0], tint[1], tint[2])
        } else if (scene.hasEntity(groundEntity)) {
            scene.remove(groundEntity)
        }
    }

    private fun applyNodeTransformsAndMaterials() {
        val snapshot = currentPrepared ?: return
        val cam = currentCamera
        val pres = currentPresentation
        val bounds = snapshot.bounds
        val presInput = ScenePresentationInput3D(pres.progress, pres.explodeFactor)
        val usePresentation = pres.progress < 0.9999f || pres.explodeFactor > 0.0001f
        val layerMap = if (usePresentation) ScenePresentation3D.layerOrderMap(snapshot.scene) else emptyMap()
        val tm = engine.transformManager
        val rm = engine.renderableManager
        val edgeBias = cam.backward * (cam.effectiveVerticalSpan() * 0.0005)
        val showEdgesGlobal = pres.frameState != null || pres.renderStyle == RenderStyleId.BLUEPRINT

        for ((nodeId, entry) in nodeEntities) {
            val node = snapshot.scene.nodes[nodeId] ?: continue
            val mesh = node.meshAssetId?.let { snapshot.meshes[it] } ?: continue
            val transform = snapshot.scene.worldTransform(nodeId)
            val disp = if (usePresentation) {
                ScenePresentation3D.displayedNodeTransform(snapshot.scene, nodeId, presInput, bounds, layerMap)
            } else null

            val scaleZ = disp?.scaleZ ?: 1.0
            val worldZShift = disp?.worldZShift ?: 0.0
            val extrudedCenter = if (disp != null && scaleZ != 1.0) {
                Point3D(mesh.center.x, mesh.center.y, mesh.center.z + (disp.anchorLocalZ - mesh.center.z) * (1.0 - scaleZ))
            } else mesh.center

            val xAxis = transform.rotation.rotate(Vector3D.X) * transform.scale
            val yAxis = transform.rotation.rotate(Vector3D.Y) * transform.scale
            val zAxis = transform.rotation.rotate(Vector3D.Z) * (transform.scale * scaleZ)
            val delta = transform.apply(extrudedCenter) + Vector3D(0.0, 0.0, worldZShift) - cam.target

            val surfTm = tm.getInstance(entry.surfaceEntity)
            if (surfTm != 0) {
                tm.setTransform(
                    surfTm,
                    doubleArrayOf(
                        xAxis.x, xAxis.y, xAxis.z, 0.0,
                        yAxis.x, yAxis.y, yAxis.z, 0.0,
                        zAxis.x, zAxis.y, zAxis.z, 0.0,
                        delta.x, delta.y, delta.z, 1.0
                    )
                )
            }

            val isSelected = nodeId == currentSelectedId
            val baseHex = when {
                isSelected -> 0xFFFFBB44L
                pres.renderStyle == RenderStyleId.CLAY -> 0xFFD8D3C8L
                pres.renderStyle == RenderStyleId.BLUEPRINT -> 0xFF0E1A2BL
                else -> snapshot.scene.layers.getValue(node.layerName).colorHex
            }
            val r = ((baseHex shr 16) and 255) / 255f
            val g = ((baseHex shr 8) and 255) / 255f
            val b = (baseHex and 255) / 255f

            val metallic = when (pres.renderStyle) {
                RenderStyleId.PBR -> if (isSelected) 0.15f else 0.1f
                RenderStyleId.CLAY -> 0f
                RenderStyleId.BLUEPRINT -> 0f
            }
            val roughness = when (pres.renderStyle) {
                RenderStyleId.PBR -> 0.45f
                RenderStyleId.CLAY -> 0.85f
                RenderStyleId.BLUEPRINT -> 0.9f
            }
            val solidAlpha = when {
                pres.renderStyle == RenderStyleId.BLUEPRINT -> (disp?.extrusion?.solidOpacity ?: 1f) * 0.35f
                disp != null -> disp.extrusion.solidOpacity
                else -> 1f
            }
            val needsFade = solidAlpha < 0.999f
            val surfRm = rm.getInstance(entry.surfaceEntity)
            if (needsFade) {
                if (!entry.usingFadeMaterial) {
                    rm.setMaterialInstanceAt(surfRm, 0, entry.fadeMaterial)
                    entry.usingFadeMaterial = true
                }
                entry.fadeMaterial.setParameter("baseColor", Colors.RgbaType.SRGB, r, g, b, solidAlpha)
                entry.fadeMaterial.setParameter("metallic", metallic)
                entry.fadeMaterial.setParameter("roughness", roughness)
            } else {
                if (entry.usingFadeMaterial) {
                    rm.setMaterialInstanceAt(surfRm, 0, entry.opaqueMaterial)
                    entry.usingFadeMaterial = false
                }
                entry.opaqueMaterial.setParameter("baseColor", Colors.RgbType.SRGB, r, g, b)
                entry.opaqueMaterial.setParameter("metallic", metallic)
                entry.opaqueMaterial.setParameter("roughness", roughness)
            }

            val edgeId = entry.edgeEntity
            val edgeMatInst = entry.edgeMaterial
            if (edgeId != null && edgeMatInst != null) {
                if (showEdgesGlobal || isSelected) {
                    if (!scene.hasEntity(edgeId)) scene.addEntity(edgeId)
                    val edgeTm = tm.getInstance(edgeId)
                    if (edgeTm != 0) {
                        val ed = delta + edgeBias
                        tm.setTransform(
                            edgeTm,
                            doubleArrayOf(
                                xAxis.x, xAxis.y, xAxis.z, 0.0,
                                yAxis.x, yAxis.y, yAxis.z, 0.0,
                                zAxis.x, zAxis.y, zAxis.z, 0.0,
                                ed.x, ed.y, ed.z, 1.0
                            )
                        )
                    }
                    val highlight = disp?.extrusion?.edgeHighlight ?: 0f
                    val edgeAlpha = when {
                        isSelected -> 0.95f
                        pres.renderStyle == RenderStyleId.BLUEPRINT -> 0.85f
                        else -> disp?.extrusion?.blueprintEdgeOpacity ?: 0.24f
                    }
                    val er = if (isSelected) 1f else CinematicChoreographer3D.lerp(0.43f, 0.95f, highlight)
                    val eg = if (isSelected) 0.73f else CinematicChoreographer3D.lerp(0.82f, 0.72f, highlight)
                    val eb = if (isSelected) 0.27f else CinematicChoreographer3D.lerp(1.0f, 0.29f, highlight)
                    edgeMatInst.setParameter("edgeColor", Colors.RgbaType.SRGB, er, eg, eb, edgeAlpha)
                } else if (scene.hasEntity(edgeId)) {
                    scene.remove(edgeId)
                }
            }
        }
    }

    private fun loadMaterial(assetPath: String): Material {
        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val payload = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
            put(bytes); rewind()
        }
        return Material.Builder().payload(payload, payload.remaining()).build(engine)
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        detachSurface()

        for (entry in nodeEntities.values) {
            if (scene.hasEntity(entry.surfaceEntity)) scene.remove(entry.surfaceEntity)
            entry.edgeEntity?.let { if (scene.hasEntity(it)) scene.remove(it) }
            engine.destroyEntity(entry.surfaceEntity)
            EntityManager.get().destroy(entry.surfaceEntity)
            entry.edgeEntity?.let {
                engine.destroyEntity(it)
                EntityManager.get().destroy(it)
            }
            engine.destroyMaterialInstance(entry.opaqueMaterial)
            engine.destroyMaterialInstance(entry.fadeMaterial)
            entry.edgeMaterial?.let { engine.destroyMaterialInstance(it) }
        }
        nodeEntities.clear()

        for (buf in meshCache.values) {
            engine.destroyVertexBuffer(buf.vertexBuffer)
            engine.destroyIndexBuffer(buf.indexBuffer)
            buf.edgeVertexBuffer?.let { engine.destroyVertexBuffer(it) }
            buf.edgeIndexBuffer?.let { engine.destroyIndexBuffer(it) }
        }
        meshCache.clear()

        if (scene.hasEntity(groundEntity)) scene.remove(groundEntity)
        engine.destroyEntity(groundEntity)
        EntityManager.get().destroy(groundEntity)
        engine.destroyVertexBuffer(groundVb)
        engine.destroyIndexBuffer(groundIb)
        engine.destroyMaterialInstance(groundMatInstance)

        for (light in listOf(keyLightEntity, fillLightEntity, rimLightEntity)) {
            if (scene.hasEntity(light)) scene.remove(light)
            engine.destroyEntity(light)
            EntityManager.get().destroy(light)
        }
        engine.destroyEntity(cameraEntity)
        EntityManager.get().destroy(cameraEntity)

        engine.destroyMaterial(opaqueSurfaceMat)
        engine.destroyMaterial(fadeSurfaceMat)
        engine.destroyMaterial(edgeMat)
        engine.destroyMaterial(groundRingMat)
        engine.destroyIndirectLight(indirectLight)
        engine.destroyView(view)
        engine.destroyScene(scene)
        engine.destroyRenderer(renderer)
        engine.destroy()
    }
}
