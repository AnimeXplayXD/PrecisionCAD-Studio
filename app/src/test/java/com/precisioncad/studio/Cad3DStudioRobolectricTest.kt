package com.precisioncad.studio

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.test.core.app.ActivityScenario
import com.precisioncad.studio.cad.document.CadDocument
import com.precisioncad.studio.cad.io.CadPcadPersistence
import com.precisioncad.studio.cad.io.PcadProjectDocument
import com.precisioncad.studio.cad.model.CadEntity
import com.precisioncad.studio.cad.model.CadLayer
import com.precisioncad.studio.cad.model.CadUnit
import com.precisioncad.studio.cad.model.Point2D
import com.precisioncad.studio.cad.model.WorkspaceSpace
import com.precisioncad.studio.cad.model3d.MeshAsset
import com.precisioncad.studio.cad.model3d.Model3DScene
import com.precisioncad.studio.cad.model3d.Point3D
import com.precisioncad.studio.cad.model3d.SceneNode3D
import com.precisioncad.studio.cad.model3d.Transform3D
import com.precisioncad.studio.cad.model3d.Vector3D
import com.precisioncad.studio.cad.render3d.AtmosphereId
import com.precisioncad.studio.cad.render3d.CameraPresetId
import com.precisioncad.studio.cad.render3d.CameraProjectionMode
import com.precisioncad.studio.cad.render3d.DimensionGuidesCalculator3D
import com.precisioncad.studio.cad.render3d.RenderStyleId
import com.precisioncad.studio.cad.render3d.ScenePresentation3D
import com.precisioncad.studio.cad.render3d.ScenePresentationInput3D
import com.precisioncad.studio.cad.render3d.TransitionPace
import com.precisioncad.studio.testsupport.ExternalScenarioOwnerRule
import com.precisioncad.studio.ui.CadWorkspaceViewModel
import com.precisioncad.studio.ui.components.Cad3DViewportRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-port")
class Cad3DStudioRobolectricTest {

    private val scenarioOwner = ExternalScenarioOwnerRule(clearAppPreferencesAndFiles = true)
    private val composeTestRule = createEmptyComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain.outerRule(scenarioOwner).around(composeTestRule)

    private val context: Context
        get() = scenarioOwner.context

    @Before
    fun installSurfaceOverride() {
        Cad3DViewportRuntime.surfaceFactoryOverrideForTesting = { ctx -> View(ctx) }
        Cad3DViewportRuntime.choreographerTransitionsInTesting = false
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    @After
    fun resetSurfaceOverride() {
        Cad3DViewportRuntime.surfaceFactoryOverrideForTesting = null
        Cad3DViewportRuntime.choreographerTransitionsInTesting = false
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    private fun launchWorkspace(): Pair<ActivityScenario<MainActivity>, CadWorkspaceViewModel> {
        val scenario = scenarioOwner.launch<MainActivity>(Intent(context, MainActivity::class.java))
        waitForTagDisplayed("cad_home_screen")
        composeTestRule.onNodeWithTag("home_new_drawing_button").performScrollTo().performClick()
        waitForTagDisplayed("cad_technical_viewport")
        lateinit var vm: CadWorkspaceViewModel
        scenario.onActivity { activity -> vm = extractViewModel(activity) }
        return scenario to vm
    }

    private fun extractViewModel(activity: MainActivity): CadWorkspaceViewModel {
        val field = MainActivity::class.java.getDeclaredField("workspaceViewModel\$delegate").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        return (field.get(activity) as Lazy<CadWorkspaceViewModel>).value
    }

    private fun waitForBoundedCondition(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        composeTestRule.waitUntil(timeoutMillis = timeoutMs) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        composeTestRule.waitForIdle()
    }

    private fun waitForTagDisplayed(tag: String, timeoutMs: Long = 10_000L) {
        waitForBoundedCondition(timeoutMs) {
            composeTestRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithTag(tag).assertIsDisplayed()
    }

    private fun waitForTagAbsent(tag: String, timeoutMs: Long = 10_000L) {
        waitForBoundedCondition(timeoutMs) {
            composeTestRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun mixedAssemblyDocument(displayUnit: CadUnit = CadUnit.IN): CadDocument {
        val baseLayer = CadLayer(name = "0")
        val upperLayer = CadLayer(name = "UPPER")
        val layers = listOf(baseLayer, upperLayer)
        val mesh = MeshAsset(
            "housing_block",
            doubleArrayOf(
                -25.4, -12.7, 0.0, 25.4, -12.7, 0.0, 25.4, 12.7, 0.0, -25.4, 12.7, 0.0,
                -25.4, -12.7, 12.7, 25.4, -12.7, 12.7, 25.4, 12.7, 12.7, -25.4, 12.7, 12.7
            ),
            intArrayOf(
                0, 2, 1, 0, 3, 2,
                4, 5, 6, 4, 6, 7,
                0, 1, 5, 0, 5, 4,
                2, 3, 7, 2, 7, 6,
                1, 2, 6, 1, 6, 5,
                0, 4, 7, 0, 7, 3
            )
        )
        val drawing = PcadProjectDocument(
            schemaVersion = CadPcadPersistence.CURRENT_SCHEMA_VERSION,
            projectId = "proj_3d_studio_test",
            projectName = "Bracket_3D_Assembly",
            savedAtEpochMs = 1_700_000_000_000L,
            storageUnit = CadUnit.MM,
            displayUnit = displayUnit,
            layers = layers,
            entities = listOf(
                CadEntity.LineEntity(id = "outline_bottom", start = Point2D(-25.4, -12.7), end = Point2D(25.4, -12.7))
            )
        )
        val scene = Model3DScene(
            nodes = listOf(
                SceneNode3D("base", meshAssetId = "housing_block", layerName = "0"),
                SceneNode3D("cap", meshAssetId = "housing_block", layerName = "UPPER", transform = Transform3D(Vector3D(0.0, 0.0, 25.4)))
            ),
            assets = listOf(mesh),
            layers = layers
        )
        return CadDocument(drawing, scene)
    }

    @Test
    fun `twoD only project keeps Preview 3D gated and hides it in Paper Space`() {
        val (scenario, vm) = launchWorkspace()
        assertFalse(vm.uiState.value.has3DContent)
        waitForTagAbsent("toggle_3d_preview")

        // Attempting to force 3D mode on a 2D-only project must stay gated.
        scenario.onActivity { vm.show3DViewport(true) }
        composeTestRule.waitForIdle()
        assertFalse(vm.uiState.value.show3DViewport)
        waitForTagAbsent("toggle_3d_preview")
        waitForTagAbsent("cad_3d_viewport")

        // Restoring a mixed 2D+3D project unlocks Preview 3D in Model Space, but still gates Paper Space.
        scenario.onActivity { vm.restoreCompleteDocument(mixedAssemblyDocument()) }
        waitForBoundedCondition { vm.uiState.value.has3DContent }
        waitForTagDisplayed("toggle_3d_preview")

        scenario.onActivity { vm.toggleWorkspaceSpace() }
        waitForBoundedCondition { vm.uiState.value.workspaceSpace == WorkspaceSpace.PAPER_SPACE }
        waitForTagAbsent("toggle_3d_preview")

        scenario.onActivity { vm.toggleWorkspaceSpace() }
        waitForBoundedCondition { vm.uiState.value.workspaceSpace == WorkspaceSpace.MODEL_SPACE }
        waitForTagDisplayed("toggle_3d_preview")
    }

    @Test
    fun `floating pill bar starts collapsed and expands studio controls inside portrait safe bounds`() {
        val (scenario, vm) = launchWorkspace()
        scenario.onActivity { vm.restoreCompleteDocument(mixedAssemblyDocument()) }
        waitForTagDisplayed("toggle_3d_preview")

        composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
        waitForTagDisplayed("cad_3d_viewport")
        waitForTagDisplayed("cad_3d_pill_bar")
        waitForTagDisplayed("toggle_3d_studio_controls")
        waitForTagAbsent("cad_3d_expanded_panel")

        composeTestRule.onNodeWithTag("toggle_3d_studio_controls").performClick()
        waitForTagDisplayed("cad_3d_expanded_panel")
        composeTestRule.onNodeWithTag("preset_3d_hero").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("style_3d_clay").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("atmosphere_3d_golden").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("pace_3d_dramatic").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("explode_3d_slider").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("toggle_3d_extents").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("toggle_3d_backend").performScrollTo().assertIsDisplayed()

        val rootBounds = composeTestRule.onRoot().fetchSemanticsNode().boundsInRoot
        val panelBounds = composeTestRule.onNodeWithTag("cad_3d_expanded_panel").fetchSemanticsNode().boundsInRoot
        assertTrue("Expanded panel left must stay inside root: $panelBounds", panelBounds.left >= rootBounds.left - 1f)
        assertTrue("Expanded panel right must stay inside root: $panelBounds", panelBounds.right <= rootBounds.right + 1f)
        assertTrue("Expanded panel top must stay inside root: $panelBounds", panelBounds.top >= rootBounds.top - 1f)
        assertTrue("Expanded panel bottom must stay inside root: $panelBounds", panelBounds.bottom <= rootBounds.bottom + 1f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w891dp-h411dp-land")
    fun `floating pill bar starts collapsed and fits expanded studio panel within landscape safe bounds`() {
        val (scenario, vm) = launchWorkspace()
        scenario.onActivity { vm.restoreCompleteDocument(mixedAssemblyDocument()) }
        waitForTagDisplayed("toggle_3d_preview")

        composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
        waitForTagDisplayed("cad_3d_pill_bar")
        waitForTagAbsent("cad_3d_expanded_panel")

        composeTestRule.onNodeWithTag("toggle_3d_studio_controls").performClick()
        waitForTagDisplayed("cad_3d_expanded_panel")

        val rootBounds = composeTestRule.onRoot().fetchSemanticsNode().boundsInRoot
        val pillBounds = composeTestRule.onNodeWithTag("cad_3d_pill_bar").fetchSemanticsNode().boundsInRoot
        val panelBounds = composeTestRule.onNodeWithTag("cad_3d_expanded_panel").fetchSemanticsNode().boundsInRoot
        assertTrue("Landscape pill right <= root: $pillBounds vs $rootBounds", pillBounds.right <= rootBounds.right + 1f)
        assertTrue("Landscape panel right <= root: $panelBounds vs $rootBounds", panelBounds.right <= rootBounds.right + 1f)
        assertTrue("Landscape panel top >= root: $panelBounds vs $rootBounds", panelBounds.top >= rootBounds.top - 1f)
        assertTrue("Landscape panel bottom <= root: $panelBounds vs $rootBounds", panelBounds.bottom <= rootBounds.bottom + 1f)
    }

    @Test
    fun `ortho persp toggle retains session choice and presets enforce engineered defaults`() {
        val (scenario, vm) = launchWorkspace()
        scenario.onActivity { vm.restoreCompleteDocument(mixedAssemblyDocument()) }
        waitForTagDisplayed("toggle_3d_preview")

        composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
        waitForTagDisplayed("cad_3d_viewport")

        // Engineering default is Orthographic on ISO.
        assertEquals(CameraPresetId.ISO, vm.uiState.value.cameraPreset3D)
        assertEquals(CameraProjectionMode.ORTHOGRAPHIC, vm.uiState.value.projectionMode3D)
        assertEquals(CameraProjectionMode.ORTHOGRAPHIC, vm.uiState.value.camera3D.projectionMode)

        // User toggles Ortho -> Persp and round-trips through 2D; session retains Persp.
        composeTestRule.onNodeWithTag("toggle_3d_projection").performClick()
        waitForBoundedCondition { vm.uiState.value.projectionMode3D == CameraProjectionMode.PERSPECTIVE }

        composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
        waitForTagAbsent("cad_3d_viewport")
        assertEquals(CameraProjectionMode.PERSPECTIVE, vm.uiState.value.projectionMode3D)

        composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
        waitForTagDisplayed("cad_3d_viewport")
        assertEquals(CameraProjectionMode.PERSPECTIVE, vm.uiState.value.projectionMode3D)
        assertEquals(CameraProjectionMode.PERSPECTIVE, vm.uiState.value.camera3D.projectionMode)

        // Selecting TOP settles Orthographic; HERO/LOW/ORBIT settle Perspective; ISO returns to Orthographic.
        composeTestRule.onNodeWithTag("top_3d_preview").performClick()
        waitForBoundedCondition { vm.uiState.value.projectionMode3D == CameraProjectionMode.ORTHOGRAPHIC }
        assertEquals(CameraPresetId.TOP, vm.uiState.value.cameraPreset3D)

        composeTestRule.onNodeWithTag("toggle_3d_studio_controls").performClick()
        waitForTagDisplayed("cad_3d_expanded_panel")
        for ((tag, preset) in listOf(
            "preset_3d_hero" to CameraPresetId.HERO,
            "preset_3d_low" to CameraPresetId.LOW,
            "preset_3d_orbit" to CameraPresetId.ORBIT
        )) {
            composeTestRule.onNodeWithTag(tag).performScrollTo().performClick()
            waitForBoundedCondition { vm.uiState.value.cameraPreset3D == preset }
            assertEquals(CameraProjectionMode.PERSPECTIVE, vm.uiState.value.projectionMode3D)
            assertEquals(CameraProjectionMode.PERSPECTIVE, vm.uiState.value.camera3D.projectionMode)
        }

        composeTestRule.onNodeWithTag("iso_3d_preview").performClick()
        waitForBoundedCondition { vm.uiState.value.cameraPreset3D == CameraPresetId.ISO }
        assertEquals(CameraProjectionMode.ORTHOGRAPHIC, vm.uiState.value.projectionMode3D)
    }

    @Test
    fun `skip completes active cinematic transition and reduced motion accelerates completion`() {
        Cad3DViewportRuntime.choreographerTransitionsInTesting = true
        val (scenario, vm) = launchWorkspace()
        scenario.onActivity { vm.restoreCompleteDocument(mixedAssemblyDocument()) }
        waitForTagDisplayed("toggle_3d_preview")

        composeTestRule.mainClock.autoAdvance = false
        try {
            composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
            composeTestRule.mainClock.advanceTimeBy(80)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "Expected isTransitioning3D=true, got show=${vm.uiState.value.show3DViewport}, progress=${vm.uiState.value.transitionProgress3D}",
                vm.uiState.value.isTransitioning3D
            )
            composeTestRule.onNodeWithTag("skip_3d_transition").assertIsDisplayed()

            // Tap while locked by transition should not select any 3D node before Skip.
            composeTestRule.onNodeWithTag("cad_3d_viewport").performTouchInput { click() }
            composeTestRule.mainClock.advanceTimeBy(32)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNull(vm.uiState.value.selected3DNodeId)

            composeTestRule.onNodeWithTag("skip_3d_transition").performClick()
            composeTestRule.mainClock.advanceTimeBy(32)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(vm.uiState.value.isTransitioning3D)
            assertTrue(vm.uiState.value.show3DViewport)
            assertEquals(1f, vm.uiState.value.transitionProgress3D, 1e-6f)
            assertTrue(composeTestRule.onAllNodesWithTag("skip_3d_transition").fetchSemanticsNodes().isEmpty())

            // Return to 2D via Skip, then verify ANIMATOR_DURATION_SCALE = 0 completes automatically in ~150ms.
            composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
            composeTestRule.mainClock.advanceTimeBy(64)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.onNodeWithTag("skip_3d_transition").assertIsDisplayed().performClick()
            composeTestRule.mainClock.advanceTimeBy(32)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(vm.uiState.value.isTransitioning3D)
            assertFalse(vm.uiState.value.show3DViewport)

            Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
            composeTestRule.mainClock.advanceTimeBy(32)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(vm.uiState.value.isTransitioning3D)

            var elapsedMs = 0L
            while (vm.uiState.value.isTransitioning3D && elapsedMs < 1_000L) {
                composeTestRule.mainClock.advanceTimeBy(40)
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
                elapsedMs += 40L
            }
            assertFalse("Reduced motion transition must finish swiftly (elapsed=${elapsedMs}ms)", vm.uiState.value.isTransitioning3D)
            assertTrue(vm.uiState.value.show3DViewport)
        } finally {
            composeTestRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun `studio presentation effects never mutate geometry revision dirty flag or undo history`() {
        val (scenario, vm) = launchWorkspace()
        scenario.onActivity { vm.restoreCompleteDocument(mixedAssemblyDocument(displayUnit = CadUnit.IN)) }
        waitForTagDisplayed("toggle_3d_preview")

        val initial = vm.uiState.value
        val expectedScene = checkNotNull(initial.scene3D)
        val expectedRevision = initial.documentRevision
        val expectedEntities = initial.entities
        val expectedDirty = initial.isDocumentDirty
        val expectedUndo = initial.canUndo

        composeTestRule.onNodeWithTag("toggle_3d_preview").performClick()
        waitForTagDisplayed("cad_3d_viewport")
        composeTestRule.onNodeWithTag("toggle_3d_studio_controls").performClick()
        waitForTagDisplayed("cad_3d_expanded_panel")

        composeTestRule.onNodeWithTag("style_3d_blueprint").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("atmosphere_3d_nocturne").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("pace_3d_dramatic").performScrollTo().performClick()
        scenario.onActivity {
            vm.set3DExplodeFactor(0.8f)
            vm.orbit3D(32.0, -14.0)
        }
        waitForBoundedCondition {
            val st = vm.uiState.value
            st.renderStyle3D == RenderStyleId.BLUEPRINT &&
                st.atmosphere3D == AtmosphereId.NOCTURNE &&
                st.transitionPace3D == TransitionPace.DRAMATIC &&
                st.explodeFactor3D == 0.8f
        }

        // Pick "cap" using its exploded screen projection and check DimensionGuides + overlay stay display-unit accurate.
        val stBeforePick = vm.uiState.value
        val w = stBeforePick.viewportWidthPx.toInt().coerceAtLeast(800)
        val h = stBeforePick.viewportHeightPx.toInt().coerceAtLeast(800)
        val dispCap = ScenePresentation3D.displayedNodeTransform(
            expectedScene,
            "cap",
            ScenePresentationInput3D(progress = 1f, explodeFactor = 0.8f)
        )
        val capScreen = stBeforePick.camera3D.project(dispCap.apply(Point3D(0.0, 0.0, 6.35)), w, h)
        scenario.onActivity { vm.pick3D(capScreen.first, capScreen.second, w, h) }
        waitForBoundedCondition { vm.uiState.value.selected3DNodeId == "cap" }

        waitForTagDisplayed("cad_3d_dimension_overlay")
        composeTestRule.onNodeWithTag("toggle_3d_extents").performScrollTo().performClick()
        waitForTagAbsent("cad_3d_dimension_overlay")
        composeTestRule.onNodeWithTag("toggle_3d_extents").performScrollTo().performClick()
        waitForTagDisplayed("cad_3d_dimension_overlay")

        val guides = checkNotNull(
            DimensionGuidesCalculator3D.compute(
                expectedScene,
                "cap",
                CadUnit.MM,
                CadUnit.IN,
                ScenePresentationInput3D(progress = 1f, explodeFactor = 0.8f)
            )
        )
        assertEquals(2.0, guides.widthDisplay, 1e-6)
        assertEquals(1.0, guides.depthDisplay, 1e-6)
        assertEquals(0.5, guides.heightDisplay, 1e-6)
        assertEquals(1.0, guides.elevationDisplay, 1e-6)

        val finalState = vm.uiState.value
        assertEquals(expectedRevision, finalState.documentRevision)
        assertEquals(expectedDirty, finalState.isDocumentDirty)
        assertEquals(expectedUndo, finalState.canUndo)
        assertEquals(expectedEntities, finalState.entities)
        assertEquals(expectedScene.nodes, finalState.scene3D?.nodes)
        assertEquals(expectedScene.assets.keys, finalState.scene3D?.assets?.keys)
        assertNotNull(finalState.scene3D)
        assertEquals(expectedScene.worldBounds(), finalState.scene3D?.worldBounds())
    }
}
