package com.precisioncad.studio.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.precisioncad.studio.cad.render3d.AtmosphereId
import com.precisioncad.studio.cad.render3d.CameraPresetId
import com.precisioncad.studio.cad.render3d.CameraProjectionMode
import com.precisioncad.studio.cad.render3d.RenderStyleId
import com.precisioncad.studio.cad.render3d.TransitionPace
import com.precisioncad.studio.ui.theme.CadAmberSnap
import com.precisioncad.studio.ui.theme.CadBorderHairline
import com.precisioncad.studio.ui.theme.CadCyanPrimary
import com.precisioncad.studio.ui.theme.CadPanelElevated
import com.precisioncad.studio.ui.theme.CadSurfaceCard
import com.precisioncad.studio.ui.theme.CadTextPrimary
import com.precisioncad.studio.ui.theme.CadTextSecondary
import java.util.Locale

/**
 * Collapsible floating 3D pill bar constrained inside safe viewport bounds in both portrait and landscape.
 * Preserves TopEngineeringHeaderBar and VirtualCursorControllerDeck untouched and keeps advanced
 * style/atmosphere/explode controls collapsed initially.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Cad3DFloatingPillBar(
    show3DViewport: Boolean,
    isTransitioning3D: Boolean,
    activePreset: CameraPresetId,
    projectionMode: CameraProjectionMode,
    renderStyle: RenderStyleId,
    atmosphere: AtmosphereId,
    transitionPace: TransitionPace,
    explodeFactor: Float,
    showDimensionGuides: Boolean,
    useFilamentBackend: Boolean,
    activeBackendLabel: String,
    maxSafeWidth: Dp,
    maxSafeHeight: Dp,
    onToggle3D: () -> Unit,
    onFit: () -> Unit,
    onSelectPreset: (CameraPresetId) -> Unit,
    onToggleProjection: () -> Unit,
    onSkipTransition: () -> Unit,
    onSelectRenderStyle: (RenderStyleId) -> Unit,
    onSelectAtmosphere: (AtmosphereId) -> Unit,
    onSelectPace: (TransitionPace) -> Unit,
    onExplodeChanged: (Float) -> Unit,
    onToggleDimensionGuides: () -> Unit,
    onToggleBackend: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier.widthIn(max = maxSafeWidth.coerceAtLeast(160.dp)),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Surface(
            color = CadPanelElevated.copy(alpha = 0.94f),
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(1.dp, CadBorderHairline),
            shadowElevation = 4.dp,
            modifier = Modifier.testTag("cad_3d_pill_bar")
        ) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                TextButton(
                    onClick = onToggle3D,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp).testTag("toggle_3d_preview")
                ) {
                    Text(
                        text = if (show3DViewport) "2D" else "Preview 3D",
                        color = if (show3DViewport) CadAmberSnap else CadCyanPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (show3DViewport) {
                    if (isTransitioning3D) {
                        TextButton(
                            onClick = onSkipTransition,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.height(32.dp).testTag("skip_3d_transition")
                        ) {
                            Text("Skip", color = CadAmberSnap, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    TextButton(
                        onClick = onFit,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp).testTag("fit_3d_preview")
                    ) {
                        Text("Fit", color = CadTextPrimary, fontSize = 12.sp)
                    }
                    TextButton(
                        onClick = { onSelectPreset(CameraPresetId.ISO) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp).testTag("iso_3d_preview")
                    ) {
                        Text(
                            "Iso",
                            color = if (activePreset == CameraPresetId.ISO) CadCyanPrimary else CadTextPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (activePreset == CameraPresetId.ISO) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                    TextButton(
                        onClick = { onSelectPreset(CameraPresetId.TOP) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp).testTag("top_3d_preview")
                    ) {
                        Text(
                            "Top",
                            color = if (activePreset == CameraPresetId.TOP) CadCyanPrimary else CadTextPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (activePreset == CameraPresetId.TOP) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                    TextButton(
                        onClick = onToggleProjection,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp).testTag("toggle_3d_projection")
                    ) {
                        Text(
                            text = projectionMode.label,
                            color = if (projectionMode == CameraProjectionMode.PERSPECTIVE) CadAmberSnap else CadCyanPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    TextButton(
                        onClick = { expanded = !expanded },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp).testTag("toggle_3d_studio_controls")
                    ) {
                        Text("Studio", color = CadTextSecondary, fontSize = 11.sp)
                        Icon(
                            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (expanded) "Collapse 3D studio controls" else "Expand 3D studio controls",
                            tint = CadTextSecondary
                        )
                    }
                }
            }
        }

        AnimatedVisibility(visible = show3DViewport && expanded) {
            Surface(
                color = CadPanelElevated.copy(alpha = 0.96f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, CadBorderHairline),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .widthIn(max = maxSafeWidth.coerceAtLeast(220.dp))
                    .heightIn(max = (maxSafeHeight - 44.dp).coerceAtLeast(120.dp))
                    .testTag("cad_3d_expanded_panel")
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SectionLabel("CAMERA PRESETS")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CameraPresetId.entries.forEach { preset ->
                            PillOptionChip(
                                label = preset.label,
                                selected = activePreset == preset,
                                tag = "preset_3d_${preset.name.lowercase(Locale.ROOT)}",
                                onClick = { onSelectPreset(preset) }
                            )
                        }
                    }

                    SectionLabel("RENDER STYLE")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RenderStyleId.entries.forEach { style ->
                            PillOptionChip(
                                label = style.label,
                                selected = renderStyle == style,
                                tag = "style_3d_${style.name.lowercase(Locale.ROOT)}",
                                onClick = { onSelectRenderStyle(style) }
                            )
                        }
                    }

                    SectionLabel("ATMOSPHERE")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AtmosphereId.entries.forEach { atmo ->
                            PillOptionChip(
                                label = atmo.label,
                                selected = atmosphere == atmo,
                                tag = "atmosphere_3d_${atmo.name.lowercase(Locale.ROOT)}",
                                onClick = { onSelectAtmosphere(atmo) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "EXPLODE (${String.format(Locale.ROOT, "%.0f", explodeFactor * 100f)}%)",
                            color = CadTextSecondary,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TransitionPace.entries.forEach { pace ->
                                PillOptionChip(
                                    label = pace.label,
                                    selected = transitionPace == pace,
                                    tag = "pace_3d_${pace.name.lowercase(Locale.ROOT)}",
                                    onClick = { onSelectPace(pace) }
                                )
                            }
                            PillOptionChip(
                                label = "Extents",
                                selected = showDimensionGuides,
                                tag = "toggle_3d_extents",
                                onClick = onToggleDimensionGuides
                            )
                        }
                    }
                    Slider(
                        value = explodeFactor,
                        onValueChange = onExplodeChanged,
                        valueRange = 0f..1f,
                        colors = SliderDefaults.colors(
                            thumbColor = CadAmberSnap,
                            activeTrackColor = CadAmberSnap,
                            inactiveTrackColor = CadBorderHairline
                        ),
                        modifier = Modifier.fillMaxWidth().testTag("explode_3d_slider")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "ENGINE: $activeBackendLabel",
                            color = CadTextSecondary,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        PillOptionChip(
                            label = if (useFilamentBackend) "Filament" else "GLES2",
                            selected = useFilamentBackend,
                            tag = "toggle_3d_backend",
                            onClick = onToggleBackend
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(title: String) {
    Text(
        text = title,
        color = CadTextSecondary,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.Monospace
    )
}

@Composable
private fun PillOptionChip(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = if (selected) CadCyanPrimary.copy(alpha = 0.22f) else CadSurfaceCard,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (selected) CadCyanPrimary else CadBorderHairline),
        modifier = Modifier.testTag(tag)
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else CadTextSecondary,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}
