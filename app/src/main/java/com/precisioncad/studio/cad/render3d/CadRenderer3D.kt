package com.precisioncad.studio.cad.render3d

enum class CadRendererBackendKind(val displayName: String) {
    GLES2("OpenGL ES 2.0"),
    FILAMENT_VULKAN("Filament (Vulkan)"),
    FILAMENT_OPENGL("Filament (OpenGL ES)")
}

/**
 * Backend-agnostic 3D renderer boundary isolating [Model3DScene] / [Camera3D] / Compose overlays
 * from the underlying GPU engine (OpenGL ES 2.0 or Google Filament Vulkan/GLES).
 */
interface CadRenderer3D {
    val backendKind: CadRendererBackendKind
    fun updateScene(prepared: PreparedScene3D)
    fun updateCamera(camera: Camera3D)
    fun updateSelection(selectedId: String?)
    fun updatePresentation(presentation: RenderPresentationState3D)
    fun dispose()
}
