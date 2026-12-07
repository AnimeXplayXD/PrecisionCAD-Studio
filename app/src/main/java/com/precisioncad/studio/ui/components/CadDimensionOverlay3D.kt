package com.precisioncad.studio.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.precisioncad.studio.cad.model.CadUnit
import com.precisioncad.studio.cad.model3d.Model3DScene
import com.precisioncad.studio.cad.model3d.Point3D
import com.precisioncad.studio.cad.render3d.Camera3D
import com.precisioncad.studio.cad.render3d.DimensionGuidesCalculator3D
import com.precisioncad.studio.cad.render3d.ScenePresentationInput3D
import com.precisioncad.studio.ui.theme.CadModelSpaceBg

/**
 * Projects Z-up XY witness lines, 45-degree ticks, height leader, and true unscaled W/D/H+EL
 * callout tags directly above the 3D viewport, tracking displayed node transforms.
 */
@Composable
fun CadDimensionOverlay3D(
    scene: Model3DScene,
    selectedNodeId: String?,
    camera: Camera3D,
    storageUnit: CadUnit,
    displayUnit: CadUnit,
    presentation: ScenePresentationInput3D,
    viewportWidthPx: Int,
    viewportHeightPx: Int,
    opacity: Float,
    modifier: Modifier = Modifier
) {
    if (selectedNodeId == null || opacity <= 0.02f || viewportWidthPx <= 0 || viewportHeightPx <= 0) return

    val guides = remember(scene, selectedNodeId, storageUnit, displayUnit, presentation) {
        DimensionGuidesCalculator3D.compute(
            scene = scene,
            nodeId = selectedNodeId,
            storageUnit = storageUnit,
            displayUnit = displayUnit,
            presentation = presentation
        )
    } ?: return

    val textMeasurer = rememberTextMeasurer()
    val alpha = opacity.coerceIn(0f, 1f)
    val amber = Color(0xFFE5A93C).copy(alpha = alpha)
    val witnessColor = Color(0xFF7BD4FF).copy(alpha = alpha * 0.55f)
    val tagBg = Color(0xEE0B111C).copy(alpha = alpha * 0.94f)
    val tagBorder = Color(0xFFE5A93C).copy(alpha = alpha * 0.65f)
    val textStyle = TextStyle(
        color = Color(0xFFF3F6FB).copy(alpha = alpha),
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.Monospace,
        fontFeatureSettings = "tnum"
    )

    fun project(pt: Point3D): Offset? {
        val projected = camera.projectOrNull(pt, viewportWidthPx, viewportHeightPx) ?: return null
        val x = projected.first.toFloat()
        val y = projected.second.toFloat()
        if (!x.isFinite() || !y.isFinite()) return null
        return Offset(x, y)
    }

    Canvas(modifier = modifier.fillMaxSize().testTag("cad_3d_dimension_overlay")) {
        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)

        for (seg in guides.witnessLines) {
            val a = project(seg.start) ?: continue
            val b = project(seg.end) ?: continue
            drawLine(color = witnessColor, start = a, end = b, strokeWidth = 1.dp.toPx(), pathEffect = dash)
        }

        for (seg in guides.dimensionLines) {
            val a = project(seg.start) ?: continue
            val b = project(seg.end) ?: continue
            drawLine(color = amber, start = a, end = b, strokeWidth = 1.5.dp.toPx())
        }

        fun drawCallout(anchor: Point3D, label: String) {
            val pt = project(anchor) ?: return
            val layout = textMeasurer.measure(text = label, style = textStyle)
            val padH = 6.dp.toPx()
            val padV = 3.dp.toPx()
            val boxW = layout.size.width + padH * 2f
            val boxH = layout.size.height + padV * 2f
            val topLeft = Offset(pt.x - boxW * 0.5f, pt.y - boxH * 0.5f)
            drawRoundRect(
                color = tagBg,
                topLeft = topLeft,
                size = Size(boxW, boxH),
                cornerRadius = CornerRadius(4.dp.toPx())
            )
            drawRoundRect(
                color = tagBorder,
                topLeft = topLeft,
                size = Size(boxW, boxH),
                cornerRadius = CornerRadius(4.dp.toPx()),
                style = Stroke(1.dp.toPx())
            )
            drawText(layout, topLeft = Offset(topLeft.x + padH, topLeft.y + padV))
        }

        drawCallout(guides.widthAnchor, guides.widthLabel)
        drawCallout(guides.depthAnchor, guides.depthLabel)
        drawCallout(guides.heightAnchor, guides.heightLabel)
    }
}

/** Non-interactive 24dp top/bottom matte framing bars driven by [letterboxFactor]. */
@Composable
fun CinematicLetterboxBars(
    letterboxFactor: Float,
    modifier: Modifier = Modifier
) {
    val barHeight = (24f * letterboxFactor.coerceIn(0f, 1f)).dp
    if (barHeight <= 0.5.dp) return
    Column(modifier = modifier.fillMaxSize().testTag("cad_3d_letterbox")) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(barHeight)
                .background(CadModelSpaceBg)
        )
        Spacer(modifier = Modifier.weight(1f))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(barHeight)
                .background(CadModelSpaceBg)
        )
    }
}
