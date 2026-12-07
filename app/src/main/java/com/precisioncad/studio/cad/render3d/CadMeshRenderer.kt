package com.precisioncad.studio.cad.render3d

import android.opengl.GLES20 as GL
import android.opengl.GLSurfaceView
import com.precisioncad.studio.cad.model3d.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tan

class PreparedMesh3D(
    val asset: MeshAsset,
    val center: Point3D,
    val data: FloatBuffer,
    val count: Int,
    val edgeData: FloatBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder()).asFloatBuffer(),
    val edgeVertexCount: Int = 0,
    val positionData: FloatBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder()).asFloatBuffer(),
    val normalData: FloatBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder()).asFloatBuffer(),
    val indexArray: IntArray = IntArray(0)
)

class PreparedScene3D(
    val scene: Model3DScene,
    val meshes: Map<String, PreparedMesh3D>,
    val bounds: BoundingBox3D?
)

private data class UndirectedEdgeKey(val a: Int, val b: Int) {
    companion object {
        fun of(u: Int, v: Int): UndirectedEdgeKey =
            if (u <= v) UndirectedEdgeKey(u, v) else UndirectedEdgeKey(v, u)
    }
}

/** CPU preparation occurs on a worker, not the GL, Filament, or UI thread. */
fun prepareScene3D(scene: Model3DScene): PreparedScene3D {
    val visible = scene.nodes.values.filter { scene.isVisible(it.id) }
    require(visible.sumOf { it.meshAssetId?.let { id -> scene.assets.getValue(id).triangleCount.toLong() } ?: 0L } <= 250_000) {
        "Preview supports up to 250,000 visible triangles"
    }
    require(visible.count { it.meshAssetId != null } <= 2048) {
        "Preview supports up to 2,048 visible mesh objects"
    }
    val assets = visible.mapNotNull { it.meshAssetId }.toSet().associateWith { id ->
        val mesh = scene.assets.getValue(id)
        val center = Camera3D.midpoint(mesh.bounds)
        val indices = mesh.copyIndices()
        val vertCount = mesh.triangleCount * 3

        val data = ByteBuffer.allocateDirect(vertCount * 6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val posOnly = ByteBuffer.allocateDirect(vertCount * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val normOnly = ByteBuffer.allocateDirect(vertCount * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val triIndices = IntArray(vertCount) { it }

        // Weld coincident vertices for dihedral/boundary feature-edge detection.
        val canonicalIds = HashMap<Point3D, Int>(mesh.vertexCount)
        val canonicalPoints = ArrayList<Point3D>(mesh.vertexCount)
        val vertexCanonical = IntArray(mesh.vertexCount) { idx ->
            val pt = mesh.vertex(idx)
            canonicalIds.getOrPut(pt) {
                val nextId = canonicalPoints.size
                canonicalPoints.add(pt)
                nextId
            }
        }
        val edgeNormals = HashMap<UndirectedEdgeKey, MutableList<Vector3D>>(mesh.triangleCount * 2)

        for (i in indices.indices step 3) {
            val i0 = indices[i]
            val i1 = indices[i + 1]
            val i2 = indices[i + 2]
            val a = mesh.vertex(i0)
            val b = mesh.vertex(i1)
            val c = mesh.vertex(i2)
            val cross = (b - a).cross(c - a)
            val normal = if (cross.length > 0) cross.normalized() else Vector3D.Z

            val c0 = vertexCanonical[i0]
            val c1 = vertexCanonical[i1]
            val c2 = vertexCanonical[i2]
            if (c0 != c1) edgeNormals.getOrPut(UndirectedEdgeKey.of(c0, c1)) { ArrayList(2) }.add(normal)
            if (c1 != c2) edgeNormals.getOrPut(UndirectedEdgeKey.of(c1, c2)) { ArrayList(2) }.add(normal)
            if (c2 != c0) edgeNormals.getOrPut(UndirectedEdgeKey.of(c2, c0)) { ArrayList(2) }.add(normal)

            val nx = normal.x.toFloat()
            val ny = normal.y.toFloat()
            val nz = normal.z.toFloat()
            require(nx.isFinite() && ny.isFinite() && nz.isFinite()) { "Geometry exceeds preview normal range" }

            for (point in listOf(a, b, c)) {
                val d = point - center
                val dx = d.x.toFloat()
                val dy = d.y.toFloat()
                val dz = d.z.toFloat()
                require(dx.isFinite() && dy.isFinite() && dz.isFinite()) { "Geometry exceeds preview coordinate range" }
                data.put(dx); data.put(dy); data.put(dz)
                data.put(nx); data.put(ny); data.put(nz)
                posOnly.put(dx); posOnly.put(dy); posOnly.put(dz)
                normOnly.put(nx); normOnly.put(ny); normOnly.put(nz)
            }
        }
        data.position(0)
        posOnly.position(0)
        normOnly.position(0)

        val featureEdges = ArrayList<UndirectedEdgeKey>(edgeNormals.size / 2)
        val dihedralDotThreshold = 0.9063 // cos(25 deg)
        for ((edge, normals) in edgeNormals) {
            val emit = when {
                normals.size == 1 -> true
                normals.size > 2 -> true
                else -> normals[0].dot(normals[1]) < dihedralDotThreshold
            }
            if (emit) featureEdges.add(edge)
        }
        val edgeVertexCount = featureEdges.size * 2
        val edgeData = ByteBuffer.allocateDirect(edgeVertexCount * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (edge in featureEdges) {
            val p0 = canonicalPoints[edge.a] - center
            val p1 = canonicalPoints[edge.b] - center
            edgeData.put(p0.x.toFloat()); edgeData.put(p0.y.toFloat()); edgeData.put(p0.z.toFloat())
            edgeData.put(p1.x.toFloat()); edgeData.put(p1.y.toFloat()); edgeData.put(p1.z.toFloat())
        }
        edgeData.position(0)

        PreparedMesh3D(
            asset = mesh,
            center = center,
            data = data,
            count = vertCount,
            edgeData = edgeData,
            edgeVertexCount = edgeVertexCount,
            positionData = posOnly,
            normalData = normOnly,
            indexArray = triIndices
        )
    }
    return PreparedScene3D(scene, assets, scene.worldBounds())
}

/**
 * OpenGL ES 2.0 renderer owning VBOs and shader programs on the GL thread.
 * Retained as the verified fallback/baseline behind [CadRenderer3D].
 */
class CadMeshRenderer(private val onFailure: (String) -> Unit) : GLSurfaceView.Renderer, CadRenderer3D {
    override val backendKind: CadRendererBackendKind = CadRendererBackendKind.GLES2

    @Volatile var prepared: PreparedScene3D? = null
    @Volatile var camera = Camera3D()
    @Volatile var selectedId: String? = null
    @Volatile var presentation = RenderPresentationState3D()

    override fun updateScene(prepared: PreparedScene3D) {
        this.prepared = prepared
    }

    override fun updateCamera(camera: Camera3D) {
        this.camera = camera
    }

    override fun updateSelection(selectedId: String?) {
        this.selectedId = selectedId
    }

    override fun updatePresentation(presentation: RenderPresentationState3D) {
        this.presentation = presentation
    }

    private val buffers = HashMap<MeshAsset, Int>()
    private val edgeBuffers = HashMap<MeshAsset, Int>()
    private var groundVbo = 0
    private var surfaceProgram = 0
    private var edgeProgram = 0
    private var groundProgram = 0
    private var width = 1
    private var height = 1

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        buffers.clear()
        edgeBuffers.clear()
        groundVbo = 0
        surfaceProgram = 0
        edgeProgram = 0
        groundProgram = 0
        try {
            val surfaceVs = """
                attribute vec3 position;
                attribute vec3 normal;
                uniform mat4 mvp;
                uniform mat3 rotation;
                uniform vec3 keyDir;
                uniform float studioFactor;
                varying mediump vec3 litFactor;
                void main() {
                    gl_Position = mvp * vec4(position, 1.0);
                    vec3 n = normalize(rotation * normal);
                    float key = abs(dot(n, normalize(keyDir)));
                    float rim = pow(1.0 - min(abs(n.z), 1.0), 1.5);
                    float baseAmb = mix(0.38, 0.32, studioFactor);
                    float keyAmt = mix(0.62, 0.68, studioFactor) * key;
                    float fillAmt = 0.14 * studioFactor * (0.5 + 0.5 * n.z);
                    float rimAmt = 0.16 * studioFactor * rim;
                    litFactor = vec3(baseAmb + keyAmt + fillAmt * 0.8 + rimAmt * 0.7,
                                     baseAmb + keyAmt * 0.98 + fillAmt * 0.9 + rimAmt * 0.85,
                                     baseAmb + keyAmt * 0.94 + fillAmt + rimAmt);
                }
            """.trimIndent()
            val surfaceFs = """
                precision mediump float;
                uniform vec4 color;
                varying mediump vec3 litFactor;
                void main() {
                    gl_FragColor = vec4(clamp(color.rgb * litFactor, 0.0, 1.0), color.a);
                }
            """.trimIndent()
            surfaceProgram = linkProgram(surfaceVs, surfaceFs)

            val edgeVs = """
                attribute vec3 position;
                uniform mat4 mvp;
                void main() {
                    gl_Position = mvp * vec4(position, 1.0);
                }
            """.trimIndent()
            val edgeFs = """
                precision mediump float;
                uniform vec4 color;
                void main() {
                    gl_FragColor = color;
                }
            """.trimIndent()
            edgeProgram = linkProgram(edgeVs, edgeFs)

            val groundVs = """
                attribute vec2 uv;
                uniform mat4 mvp;
                uniform mediump float halfExtent;
                varying mediump vec2 worldXY;
                void main() {
                    worldXY = uv * halfExtent;
                    gl_Position = mvp * vec4(worldXY, 0.0, 1.0);
                }
            """.trimIndent()
            val groundFs = """
                precision mediump float;
                uniform float halfExtent;
                uniform float gridStep;
                uniform float gridOpacity;
                uniform float groundOpacity;
                uniform float scanRingRadius;
                uniform float scanRingOpacity;
                uniform vec3 groundTint;
                varying mediump vec2 worldXY;
                void main() {
                    float dist = length(worldXY);
                    float stepSz = max(gridStep, 0.001);
                    vec2 cell = abs(fract(worldXY / stepSz - 0.5) - 0.5);
                    float lineDist = min(cell.x, cell.y) * stepSz;
                    float gridLine = 1.0 - smoothstep(0.0, stepSz * 0.04, lineDist);
                    float majorStep = stepSz * 5.0;
                    vec2 majCell = abs(fract(worldXY / majorStep - 0.5) - 0.5);
                    float majDist = min(majCell.x, majCell.y) * majorStep;
                    float majLine = 1.0 - smoothstep(0.0, stepSz * 0.06, majDist);
                    float fade = 1.0 - smoothstep(halfExtent * 0.25, halfExtent * 0.95, dist);
                    float gAlpha = clamp(gridLine * 0.35 + majLine * 0.65, 0.0, 1.0) * gridOpacity * fade;
                    float ringDelta = abs(dist - scanRingRadius);
                    float ringWidth = max(halfExtent * 0.025, 0.25);
                    float ringNorm = ringDelta / ringWidth;
                    float ringGlow = exp(-(ringNorm * ringNorm)) * scanRingOpacity;
                    vec3 rgb = groundTint * (groundOpacity * fade * 0.55) + vec3(0.24, 0.58, 0.85) * gAlpha + vec3(0.43, 0.82, 1.0) * ringGlow;
                    float alpha = clamp(groundOpacity * fade * 0.55 + gAlpha + ringGlow, 0.0, 1.0);
                    gl_FragColor = vec4(rgb, alpha);
                }
            """.trimIndent()
            groundProgram = linkProgram(groundVs, groundFs)

            val quadData = floatArrayOf(-1f, -1f, 1f, -1f, 1f, 1f, -1f, -1f, 1f, 1f, -1f, 1f)
            val quadBuf = ByteBuffer.allocateDirect(quadData.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quadData); position(0)
            }
            val qid = IntArray(1)
            GL.glGenBuffers(1, qid, 0)
            groundVbo = qid[0]
            GL.glBindBuffer(GL.GL_ARRAY_BUFFER, groundVbo)
            GL.glBufferData(GL.GL_ARRAY_BUFFER, quadData.size * 4, quadBuf, GL.GL_STATIC_DRAW)
            GL.glBindBuffer(GL.GL_ARRAY_BUFFER, 0)

            GL.glEnable(GL.GL_DEPTH_TEST)
            GL.glDepthFunc(GL.GL_LEQUAL)
            GL.glClearColor(0.025f, 0.045f, 0.065f, 1f)
        } catch (error: Exception) {
            dispose()
            android.util.Log.w("PrecisionCAD3D", "GPU initialization failed", error)
            onFailure("3D GPU preview unavailable on this device")
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        this.width = width.coerceAtLeast(1)
        this.height = height.coerceAtLeast(1)
        GL.glViewport(0, 0, this.width, this.height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val pres = presentation
        val frame = pres.frameState
        val studio = frame?.studioLightFactor ?: if (pres.renderStyle == RenderStyleId.BLUEPRINT) 0f else 0.7f
        when (pres.atmosphere) {
            AtmosphereId.GALLERY -> {
                val r = 0.025f + 0.015f * studio
                val g = 0.045f + 0.020f * studio
                val b = 0.065f + 0.030f * studio
                GL.glClearColor(r, g, b, 1f)
            }
            AtmosphereId.GOLDEN -> {
                GL.glClearColor(0.03f + 0.045f * studio, 0.04f + 0.03f * studio, 0.06f + 0.01f * studio, 1f)
            }
            AtmosphereId.NOCTURNE -> {
                GL.glClearColor(0.015f, 0.025f, 0.045f, 1f)
            }
        }
        GL.glClear(GL.GL_COLOR_BUFFER_BIT or GL.GL_DEPTH_BUFFER_BIT)
        if (surfaceProgram == 0) return
        val snapshot = prepared ?: return
        try {
            draw(snapshot, pres)
        } catch (error: Exception) {
            dispose()
            android.util.Log.w("PrecisionCAD3D", "GPU frame failed", error)
            onFailure("3D GPU preview unavailable on this device")
        }
    }

    private fun draw(snapshot: PreparedScene3D, pres: RenderPresentationState3D) {
        val active = snapshot.meshes.values.map { it.asset }.toSet()
        val obsolete = buffers.keys.filter { it !in active }
        for (asset in obsolete) {
            buffers.remove(asset)?.let { GL.glDeleteBuffers(1, intArrayOf(it), 0) }
            edgeBuffers.remove(asset)?.let { GL.glDeleteBuffers(1, intArrayOf(it), 0) }
        }

        val cam = camera
        val frame = pres.frameState
        val bounds = snapshot.bounds
        val presInput = ScenePresentationInput3D(pres.progress, pres.explodeFactor)
        val usePresentationTransform = pres.progress < 0.9999f || pres.explodeFactor > 0.0001f
        val layerMap = if (usePresentationTransform) ScenePresentation3D.layerOrderMap(snapshot.scene) else emptyMap()

        // Pass 1: Ground plane & scan ring (drawn during reveal or Blueprint mode).
        if (frame != null && (frame.blueprintGridOpacity > 0.01f || frame.studioGroundOpacity > 0.01f || frame.scanRingOpacity > 0.01f)) {
            drawGroundPass(cam, bounds, frame, pres.atmosphere)
        }

        // Pass 2: Surfaces
        GL.glUseProgram(surfaceProgram)
        val posAttr = GL.glGetAttribLocation(surfaceProgram, "position")
        val normAttr = GL.glGetAttribLocation(surfaceProgram, "normal")
        GL.glEnableVertexAttribArray(posAttr)
        GL.glEnableVertexAttribArray(normAttr)

        val keyAzimuthRad = Math.toRadians(35.0 + (frame?.keyLightAzimuthOffsetDeg ?: 0.0))
        val keyDir = Vector3D(cos(keyAzimuthRad) * 0.65, sin(keyAzimuthRad) * 0.65, 0.85).normalized()
        GL.glUniform3f(GL.glGetUniformLocation(surfaceProgram, "keyDir"), keyDir.x.toFloat(), keyDir.y.toFloat(), keyDir.z.toFloat())
        val studioFactor = frame?.studioLightFactor ?: when (pres.renderStyle) {
            RenderStyleId.BLUEPRINT -> 0.15f
            else -> if (pres.frameState == null) 0f else 1f
        }
        GL.glUniform1f(GL.glGetUniformLocation(surfaceProgram, "studioFactor"), studioFactor)

        val mvpLoc = GL.glGetUniformLocation(surfaceProgram, "mvp")
        val rotLoc = GL.glGetUniformLocation(surfaceProgram, "rotation")
        val colorLoc = GL.glGetUniformLocation(surfaceProgram, "color")

        for (node in snapshot.scene.nodes.values) {
            if (!snapshot.scene.isVisible(node.id)) continue
            val mesh = node.meshAssetId?.let { snapshot.meshes[it] } ?: continue
            val buffer = buffers.getOrPut(mesh.asset) {
                val id = IntArray(1)
                GL.glGenBuffers(1, id, 0)
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER, id[0])
                mesh.data.position(0)
                GL.glBufferData(GL.GL_ARRAY_BUFFER, mesh.data.capacity() * 4, mesh.data, GL.GL_STATIC_DRAW)
                id[0]
            }
            GL.glBindBuffer(GL.GL_ARRAY_BUFFER, buffer)
            GL.glVertexAttribPointer(posAttr, 3, GL.GL_FLOAT, false, 24, 0)
            GL.glVertexAttribPointer(normAttr, 3, GL.GL_FLOAT, false, 24, 12)

            val transform = snapshot.scene.worldTransform(node.id)
            val disp = if (usePresentationTransform) {
                ScenePresentation3D.displayedNodeTransform(snapshot.scene, node.id, presInput, bounds, layerMap)
            } else null

            val scaleZ = disp?.scaleZ ?: 1.0
            val worldZShift = disp?.worldZShift ?: 0.0
            val extrudedCenter = if (disp != null && scaleZ != 1.0) {
                Point3D(mesh.center.x, mesh.center.y, mesh.center.z + (disp.anchorLocalZ - mesh.center.z) * (1.0 - scaleZ))
            } else mesh.center

            val mvp = computeMvpMatrix(cam, bounds, transform, extrudedCenter, scaleZ, worldZShift)
            GL.glUniformMatrix4fv(mvpLoc, 1, false, mvp, 0)

            val axes = listOf(Vector3D.X, Vector3D.Y, Vector3D.Z).map { transform.rotation.rotate(it) }
            val rotation = axes.flatMap { listOf(it.x.toFloat(), it.y.toFloat(), it.z.toFloat()) }.toFloatArray()
            GL.glUniformMatrix3fv(rotLoc, 1, false, rotation, 0)

            val solidAlpha = when {
                pres.renderStyle == RenderStyleId.BLUEPRINT -> (disp?.extrusion?.solidOpacity ?: 1f) * 0.35f
                disp != null -> disp.extrusion.solidOpacity
                else -> 1f
            }
            if (solidAlpha < 0.999f) {
                GL.glEnable(GL.GL_BLEND)
                GL.glBlendFunc(GL.GL_SRC_ALPHA, GL.GL_ONE_MINUS_SRC_ALPHA)
            } else {
                GL.glDisable(GL.GL_BLEND)
            }

            val baseHex = when {
                node.id == selectedId -> 0xFFFFBB44L
                pres.renderStyle == RenderStyleId.CLAY -> 0xFFD8D3C8L
                pres.renderStyle == RenderStyleId.BLUEPRINT -> 0xFF0E1A2BL
                else -> snapshot.scene.layers.getValue(node.layerName).colorHex
            }
            GL.glUniform4f(
                colorLoc,
                ((baseHex shr 16) and 255) / 255f,
                ((baseHex shr 8) and 255) / 255f,
                (baseHex and 255) / 255f,
                solidAlpha
            )
            GL.glDrawArrays(GL.GL_TRIANGLES, 0, mesh.count)
        }
        GL.glDisable(GL.GL_BLEND)
        GL.glDisableVertexAttribArray(normAttr)

        // Pass 3: Dihedral feature edges (during transitions, Blueprint style, or on selected node)
        val drawEdgesGlobally = frame != null || pres.renderStyle == RenderStyleId.BLUEPRINT
        if (drawEdgesGlobally || selectedId != null) {
            GL.glUseProgram(edgeProgram)
            val edgePosAttr = GL.glGetAttribLocation(edgeProgram, "position")
            GL.glEnableVertexAttribArray(edgePosAttr)
            GL.glEnable(GL.GL_BLEND)
            GL.glBlendFunc(GL.GL_SRC_ALPHA, GL.GL_ONE_MINUS_SRC_ALPHA)
            GL.glLineWidth(1.5f)
            val edgeMvpLoc = GL.glGetUniformLocation(edgeProgram, "mvp")
            val edgeColorLoc = GL.glGetUniformLocation(edgeProgram, "color")

            for (node in snapshot.scene.nodes.values) {
                if (!snapshot.scene.isVisible(node.id)) continue
                val isSelected = node.id == selectedId
                if (!drawEdgesGlobally && !isSelected) continue
                val mesh = node.meshAssetId?.let { snapshot.meshes[it] } ?: continue
                if (mesh.edgeVertexCount == 0) continue

                val ebo = edgeBuffers.getOrPut(mesh.asset) {
                    val id = IntArray(1)
                    GL.glGenBuffers(1, id, 0)
                    GL.glBindBuffer(GL.GL_ARRAY_BUFFER, id[0])
                    mesh.edgeData.position(0)
                    GL.glBufferData(GL.GL_ARRAY_BUFFER, mesh.edgeData.capacity() * 4, mesh.edgeData, GL.GL_STATIC_DRAW)
                    id[0]
                }
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER, ebo)
                GL.glVertexAttribPointer(edgePosAttr, 3, GL.GL_FLOAT, false, 12, 0)

                val transform = snapshot.scene.worldTransform(node.id)
                val disp = if (usePresentationTransform) {
                    ScenePresentation3D.displayedNodeTransform(snapshot.scene, node.id, presInput, bounds, layerMap)
                } else null
                val scaleZ = disp?.scaleZ ?: 1.0
                val worldZShift = disp?.worldZShift ?: 0.0
                val extrudedCenter = if (disp != null && scaleZ != 1.0) {
                    Point3D(mesh.center.x, mesh.center.y, mesh.center.z + (disp.anchorLocalZ - mesh.center.z) * (1.0 - scaleZ))
                } else mesh.center

                GL.glUniformMatrix4fv(edgeMvpLoc, 1, false, computeMvpMatrix(cam, bounds, transform, extrudedCenter, scaleZ, worldZShift), 0)

                val highlight = disp?.extrusion?.edgeHighlight ?: 0f
                val edgeAlpha = when {
                    isSelected -> 0.95f
                    pres.renderStyle == RenderStyleId.BLUEPRINT -> 0.85f
                    else -> disp?.extrusion?.blueprintEdgeOpacity ?: 0.24f
                }
                val r = if (isSelected) 1f else CinematicChoreographer3D.lerp(0.43f, 0.95f, highlight)
                val g = if (isSelected) 0.73f else CinematicChoreographer3D.lerp(0.82f, 0.72f, highlight)
                val b = if (isSelected) 0.27f else CinematicChoreographer3D.lerp(1.0f, 0.29f, highlight)
                GL.glUniform4f(edgeColorLoc, r, g, b, edgeAlpha)
                GL.glDrawArrays(GL.GL_LINES, 0, mesh.edgeVertexCount)
            }
            GL.glDisable(GL.GL_BLEND)
            GL.glDisableVertexAttribArray(edgePosAttr)
        }

        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, 0)
        check(GL.glGetError() == GL.GL_NO_ERROR) { "OpenGL render error" }
    }

    private fun drawGroundPass(
        cam: Camera3D,
        bounds: BoundingBox3D?,
        frame: CinematicFrameState3D,
        atmosphere: AtmosphereId
    ) {
        if (groundProgram == 0 || groundVbo == 0) return
        val extent = bounds?.let { max((it.max - it.min).length * 0.9, 10.0) } ?: max(cam.effectiveVerticalSpan(), 10.0)
        val gridStep = (extent / 12.0).coerceAtLeast(0.1).toFloat()
        val groundCenter = Point3D(cam.target.x, cam.target.y, (bounds?.min?.z ?: 0.0) - extent * 0.002)

        GL.glUseProgram(groundProgram)
        GL.glEnable(GL.GL_BLEND)
        GL.glBlendFunc(GL.GL_SRC_ALPHA, GL.GL_ONE_MINUS_SRC_ALPHA)
        GL.glDepthMask(false)

        val uvAttr = GL.glGetAttribLocation(groundProgram, "uv")
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, groundVbo)
        GL.glEnableVertexAttribArray(uvAttr)
        GL.glVertexAttribPointer(uvAttr, 2, GL.GL_FLOAT, false, 8, 0)

        val mvp = computeMvpMatrix(cam, bounds, Transform3D(), groundCenter, 1.0, 0.0)
        GL.glUniformMatrix4fv(GL.glGetUniformLocation(groundProgram, "mvp"), 1, false, mvp, 0)
        GL.glUniform1f(GL.glGetUniformLocation(groundProgram, "halfExtent"), extent.toFloat())
        GL.glUniform1f(GL.glGetUniformLocation(groundProgram, "gridStep"), gridStep)
        GL.glUniform1f(GL.glGetUniformLocation(groundProgram, "gridOpacity"), frame.blueprintGridOpacity)
        GL.glUniform1f(GL.glGetUniformLocation(groundProgram, "groundOpacity"), frame.studioGroundOpacity)
        GL.glUniform1f(GL.glGetUniformLocation(groundProgram, "scanRingRadius"), frame.scanRingRadius)
        GL.glUniform1f(GL.glGetUniformLocation(groundProgram, "scanRingOpacity"), frame.scanRingOpacity)
        val tint = when (atmosphere) {
            AtmosphereId.GALLERY -> floatArrayOf(0.06f, 0.08f, 0.12f)
            AtmosphereId.GOLDEN -> floatArrayOf(0.10f, 0.08f, 0.06f)
            AtmosphereId.NOCTURNE -> floatArrayOf(0.03f, 0.05f, 0.09f)
        }
        GL.glUniform3f(GL.glGetUniformLocation(groundProgram, "groundTint"), tint[0], tint[1], tint[2])
        GL.glDrawArrays(GL.GL_TRIANGLES, 0, 6)

        GL.glDisableVertexAttribArray(uvAttr)
        GL.glDepthMask(true)
        GL.glDisable(GL.GL_BLEND)
    }

    private fun computeMvpMatrix(
        cam: Camera3D,
        bounds: BoundingBox3D?,
        transform: Transform3D,
        extrudedCenter: Point3D,
        scaleZ: Double,
        worldZShift: Double
    ): FloatArray {
        val axes = listOf(
            transform.rotation.rotate(Vector3D.X) * transform.scale,
            transform.rotation.rotate(Vector3D.Y) * transform.scale,
            transform.rotation.rotate(Vector3D.Z) * (transform.scale * scaleZ)
        )
        val delta = transform.apply(extrudedCenter) + Vector3D(0.0, 0.0, worldZShift) - cam.target
        val matrix = FloatArray(16)
        val aspect = width.toDouble() / height.coerceAtLeast(1)

        if (cam.projectionMode == CameraProjectionMode.ORTHOGRAPHIC) {
            val depth = cam.depth(bounds)
            val halfY = cam.verticalSpan * 0.5
            val halfX = halfY * aspect
            for (i in 0..2) {
                matrix[i * 4] = (axes[i].dot(cam.right) / halfX).toFloat()
                matrix[i * 4 + 1] = (axes[i].dot(cam.up) / halfY).toFloat()
                matrix[i * 4 + 2] = (-axes[i].dot(cam.backward) / depth).toFloat()
            }
            matrix[12] = (delta.dot(cam.right) / halfX).toFloat()
            matrix[13] = (delta.dot(cam.up) / halfY).toFloat()
            matrix[14] = (-delta.dot(cam.backward) / depth).toFloat()
            matrix[15] = 1f
        } else {
            val dist = cam.effectiveDistance()
            val near = cam.nearPlane(bounds)
            val far = cam.farPlane(bounds)
            val nf = near - far
            val f = 1.0 / tan(Math.toRadians(cam.fovDegrees * 0.5))
            val fx = f / aspect
            val zScale = (far + near) / nf
            val zTrans = (2.0 * far * near) / nf

            for (i in 0..2) {
                val xr = axes[i].dot(cam.right)
                val yu = axes[i].dot(cam.up)
                val zb = axes[i].dot(cam.backward)
                matrix[i * 4] = (fx * xr).toFloat()
                matrix[i * 4 + 1] = (f * yu).toFloat()
                matrix[i * 4 + 2] = (zScale * zb).toFloat()
                matrix[i * 4 + 3] = (-zb).toFloat()
            }
            val tx = delta.dot(cam.right)
            val ty = delta.dot(cam.up)
            val tzCam = delta.dot(cam.backward) - dist
            matrix[12] = (fx * tx).toFloat()
            matrix[13] = (f * ty).toFloat()
            matrix[14] = (zScale * tzCam + zTrans).toFloat()
            matrix[15] = (-tzCam).toFloat()
        }
        require(matrix.all { it.isFinite() }) { "Scene exceeds preview transform range" }
        return matrix
    }

    override fun dispose() {
        for (id in buffers.values) GL.glDeleteBuffers(1, intArrayOf(id), 0)
        buffers.clear()
        for (id in edgeBuffers.values) GL.glDeleteBuffers(1, intArrayOf(id), 0)
        edgeBuffers.clear()
        if (groundVbo != 0) GL.glDeleteBuffers(1, intArrayOf(groundVbo), 0)
        groundVbo = 0
        if (surfaceProgram != 0) GL.glDeleteProgram(surfaceProgram)
        surfaceProgram = 0
        if (edgeProgram != 0) GL.glDeleteProgram(edgeProgram)
        edgeProgram = 0
        if (groundProgram != 0) GL.glDeleteProgram(groundProgram)
        groundProgram = 0
    }

    private fun linkProgram(vsSource: String, fsSource: String): Int {
        val vertex = shader(GL.GL_VERTEX_SHADER, vsSource)
        val fragment = shader(GL.GL_FRAGMENT_SHADER, fsSource)
        val prog = GL.glCreateProgram()
        GL.glAttachShader(prog, vertex)
        GL.glAttachShader(prog, fragment)
        GL.glLinkProgram(prog)
        GL.glDeleteShader(vertex)
        GL.glDeleteShader(fragment)
        val result = IntArray(1)
        GL.glGetProgramiv(prog, GL.GL_LINK_STATUS, result, 0)
        check(result[0] != 0) { GL.glGetProgramInfoLog(prog) }
        return prog
    }

    private fun shader(type: Int, source: String): Int {
        val shader = GL.glCreateShader(type)
        GL.glShaderSource(shader, source)
        GL.glCompileShader(shader)
        val status = IntArray(1)
        GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val error = GL.glGetShaderInfoLog(shader)
            GL.glDeleteShader(shader)
            error(error)
        }
        return shader
    }
}
