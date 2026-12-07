package com.precisioncad.studio.cad.document

import com.precisioncad.studio.cad.io.PcadProjectDocument
import com.precisioncad.studio.cad.model3d.Model3DScene

/** Complete native content. Render caches, selection and history are deliberately excluded. */
class CadDocument(
    val drawing: PcadProjectDocument,
    val scene: Model3DScene = Model3DScene(layers = drawing.layers)
) {
    init {
        require(drawing.layers.associateBy { it.name } == scene.layers) { "Drawing and scene layers must agree" }
    }
    val has3DContent get() = scene.nodes.isNotEmpty() || scene.assets.isNotEmpty()
}
