package com.precisioncad.studio.cad.render3d

import android.opengl.GLES20 as GL
import android.opengl.GLSurfaceView
import com.precisioncad.studio.cad.model3d.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class PreparedMesh3D(val asset: MeshAsset, val center: Point3D, val data: FloatBuffer, val count: Int)
class PreparedScene3D(val scene: Model3DScene, val meshes: Map<String, PreparedMesh3D>, val bounds: BoundingBox3D?)

/** CPU preparation occurs on a worker, not the GL or UI thread. */
fun prepareScene3D(scene: Model3DScene): PreparedScene3D {
    val visible = scene.nodes.values.filter { scene.isVisible(it.id) }
    require(visible.sumOf { it.meshAssetId?.let { id -> scene.assets.getValue(id).triangleCount.toLong() } ?: 0L } <= 250_000) { "Preview supports up to 250,000 visible triangles" }
    require(visible.count { it.meshAssetId != null } <= 2048) { "Preview supports up to 2,048 visible mesh objects" }
    val assets = visible.mapNotNull { it.meshAssetId }.toSet().associateWith { id ->
        val mesh = scene.assets.getValue(id); val center = Camera3D.midpoint(mesh.bounds)
        val indices = mesh.copyIndices()
        val data = ByteBuffer.allocateDirect(mesh.triangleCount * 3 * 6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in indices.indices step 3) {
            val a = mesh.vertex(indices[i]); val b = mesh.vertex(indices[i + 1]); val c = mesh.vertex(indices[i + 2])
            val cross = (b - a).cross(c - a)
            val normal = if (cross.length > 0) cross.normalized() else Vector3D.Z
            for (point in listOf(a, b, c)) {
                val d = point - center
                for (value in listOf(d.x, d.y, d.z, normal.x, normal.y, normal.z)) {
                    val f = value.toFloat(); require(f.isFinite()) { "Geometry exceeds preview coordinate range" }; data.put(f)
                }
            }
        }
        data.position(0)
        PreparedMesh3D(mesh, center, data, mesh.triangleCount * 3)
    }
    return PreparedScene3D(scene, assets, scene.worldBounds())
}

/** Renderer owns VBOs/program only on the GL thread; context recreation rebuilds its cache. */
class CadMeshRenderer(private val onFailure: (String) -> Unit) : GLSurfaceView.Renderer {
    @Volatile var prepared: PreparedScene3D? = null
    @Volatile var camera = Camera3D()
    @Volatile var selectedId: String? = null
    private val buffers = HashMap<MeshAsset, Int>()
    private var program = 0
    private var width = 1; private var height = 1
    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        buffers.clear(); program = 0
        try {
            val vertex = shader(GL.GL_VERTEX_SHADER, "attribute vec3 position; attribute vec3 normal; uniform mat4 mvp; uniform mat3 rotation; varying mediump float light; void main(){ gl_Position=mvp*vec4(position,1.0); light=0.35+0.65*abs(dot(normalize(rotation*normal),normalize(vec3(0.4,0.5,0.8)))); }")
            val fragment = shader(GL.GL_FRAGMENT_SHADER, "precision mediump float; uniform vec4 color; varying mediump float light; void main(){ gl_FragColor=vec4(color.rgb*light,color.a); }")
            program = GL.glCreateProgram(); GL.glAttachShader(program, vertex); GL.glAttachShader(program, fragment); GL.glLinkProgram(program)
            GL.glDeleteShader(vertex); GL.glDeleteShader(fragment)
            val result = IntArray(1); GL.glGetProgramiv(program, GL.GL_LINK_STATUS, result, 0)
            check(result[0] != 0) { GL.glGetProgramInfoLog(program) }
            GL.glEnable(GL.GL_DEPTH_TEST); GL.glDepthFunc(GL.GL_LEQUAL)
            GL.glClearColor(0.025f, 0.045f, 0.065f, 1f)
        } catch (error: Exception) { dispose(); android.util.Log.w("PrecisionCAD3D", "GPU initialization failed", error); onFailure("3D GPU preview unavailable on this device") }
    }
    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { this.width = width.coerceAtLeast(1); this.height = height.coerceAtLeast(1); GL.glViewport(0, 0, width, height) }
    override fun onDrawFrame(gl: GL10?) {
        GL.glClear(GL.GL_COLOR_BUFFER_BIT or GL.GL_DEPTH_BUFFER_BIT)
        if (program == 0) return
        val snapshot = prepared ?: return
        try { draw(snapshot) } catch (error: Exception) { dispose(); android.util.Log.w("PrecisionCAD3D", "GPU frame failed", error); onFailure("3D GPU preview unavailable on this device") }
    }
    private fun draw(snapshot: PreparedScene3D) {
        val active = snapshot.meshes.values.map { it.asset }.toSet()
        val obsolete = buffers.keys.filter { it !in active }
        for (asset in obsolete) GL.glDeleteBuffers(1, intArrayOf(buffers.remove(asset)!!), 0)
        GL.glUseProgram(program)
        val position = GL.glGetAttribLocation(program, "position"); val normal = GL.glGetAttribLocation(program, "normal")
        GL.glEnableVertexAttribArray(position); GL.glEnableVertexAttribArray(normal)
        val cam = camera; val depth = cam.depth(snapshot.bounds)
        for (node in snapshot.scene.nodes.values) {
            if (!snapshot.scene.isVisible(node.id)) continue
            val mesh = node.meshAssetId?.let { snapshot.meshes[it] } ?: continue
            val buffer = buffers.getOrPut(mesh.asset) {
                val id = IntArray(1); GL.glGenBuffers(1, id, 0); GL.glBindBuffer(GL.GL_ARRAY_BUFFER, id[0])
                mesh.data.position(0); GL.glBufferData(GL.GL_ARRAY_BUFFER, mesh.data.capacity() * 4, mesh.data, GL.GL_STATIC_DRAW); id[0]
            }
            GL.glBindBuffer(GL.GL_ARRAY_BUFFER, buffer)
            GL.glVertexAttribPointer(position, 3, GL.GL_FLOAT, false, 24, 0); GL.glVertexAttribPointer(normal, 3, GL.GL_FLOAT, false, 24, 12)
            val transform = snapshot.scene.worldTransform(node.id)
            val axes = listOf(Vector3D.X, Vector3D.Y, Vector3D.Z).map { transform.rotation.rotate(it) }
            val delta = transform.apply(mesh.center) - cam.target
            val halfY = cam.verticalSpan * 0.5; val halfX = halfY * width / height
            val matrix = FloatArray(16)
            for (i in 0..2) {
                matrix[i * 4] = (axes[i].dot(cam.right) * transform.scale / halfX).toFloat()
                matrix[i * 4 + 1] = (axes[i].dot(cam.up) * transform.scale / halfY).toFloat()
                matrix[i * 4 + 2] = (-axes[i].dot(cam.backward) * transform.scale / depth).toFloat()
            }
            matrix[12] = (delta.dot(cam.right) / halfX).toFloat(); matrix[13] = (delta.dot(cam.up) / halfY).toFloat(); matrix[14] = (-delta.dot(cam.backward) / depth).toFloat(); matrix[15] = 1f
            require(matrix.all { it.isFinite() }) { "Scene exceeds preview transform range" }
            GL.glUniformMatrix4fv(GL.glGetUniformLocation(program, "mvp"), 1, false, matrix, 0)
            val rotation = axes.flatMap { listOf(it.x.toFloat(), it.y.toFloat(), it.z.toFloat()) }.toFloatArray()
            GL.glUniformMatrix3fv(GL.glGetUniformLocation(program, "rotation"), 1, false, rotation, 0)
            val color = if (node.id == selectedId) 0xFFFFBB44L else snapshot.scene.layers.getValue(node.layerName).colorHex
            GL.glUniform4f(GL.glGetUniformLocation(program, "color"), ((color shr 16) and 255) / 255f, ((color shr 8) and 255) / 255f, (color and 255) / 255f, 1f)
            GL.glDrawArrays(GL.GL_TRIANGLES, 0, mesh.count)
        }
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, 0)
        check(GL.glGetError() == GL.GL_NO_ERROR) { "OpenGL render error" }
    }
    fun dispose() { for (id in buffers.values) GL.glDeleteBuffers(1, intArrayOf(id), 0); buffers.clear(); if (program != 0) GL.glDeleteProgram(program); program = 0 }
    private fun shader(type: Int, source: String): Int {
        val shader = GL.glCreateShader(type); GL.glShaderSource(shader, source); GL.glCompileShader(shader)
        val status = IntArray(1); GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) { val error = GL.glGetShaderInfoLog(shader); GL.glDeleteShader(shader); error(error) }
        return shader
    }
}
