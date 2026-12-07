# Opt-in 3D viewport prototype

Mixed projects now offer **Preview 3D** in Model Space, in both portrait and landscape. The default remains the existing 2D canvas; Paper Space always uses that canvas. The preview displays mesh objects only, with opaque layer colors, flat lighting, a depth buffer and a selected-object highlight. It does not project or display planar drawing entities, materials, textures or solid features. External package/mesh import remains disabled in this increment.

## Camera and interaction

- One-finger drag orbits; two-finger drag/pinch pans/zooms. A one-finger swipe beginning in the left-edge strip opens the existing drawer. After a two-finger gesture loses a pointer, further motion is suppressed until the gesture ends.
- A stationary tap selects the nearest visible triangle/object. Hidden and frozen objects are ignored. Locked objects can be inspected; the preview has no editing tools.
- Fit, Iso and Top controls use an orthographic camera. Fit respects the usable viewport between existing overlays. Switching to 2D and back preserves the camera, and activity recreation retains it in the ViewModel.
- Camera navigation and selection are session state and do not dirty the document or enter undo history. The planar camera is separate. Camera positions/spans are rescaled when storage units change, including undo/redo of unit changes.

Camera projection, ray construction, fitting and picking use double precision. Mesh coordinates are centered in local double precision before conversion to GPU floats; per-instance matrices subtract the camera target before conversion. Large world translations therefore do not erase small local mesh features merely by converting full world positions to float.

## Renderer decision and lifecycle

This is a focused renderer prototype using Android's built-in OpenGL ES 2.0 APIs, with no new dependency, ABI or minimum-Android change. The original plan's Filament candidate is still relevant for a broader material/glTF renderer; this prototype establishes the narrow mesh/camera/Compose boundary before that decision. It is not a claim that the full planned renderer is complete.

CPU mesh preparation runs on a worker. The GL thread owns shader programs and VBOs, shares buffers between instances of an immutable mesh asset, and reuses them when only camera/selection/instance transforms change. Removed assets release buffers, context creation rebuilds the cache, and the Compose host pauses/resumes with lifecycle events and releases renderer resources when removed. Rendering is requested only for changes.

Prototype limits are 250,000 visible triangles (counting instances) and 2,048 visible mesh objects. Unsupported geometry range, preparation failures or renderer errors display a fallback message while the 2D return control remains available. These limits are safeguards, not measured performance guarantees. Picking currently tests triangles directly on a worker; spatial acceleration, robust GPU capability/driver validation and large-model profiling remain outstanding. The prototype has no perspective camera, feature-edge mode, grid/axes, model tree, gizmos or model editing UI yet.

## Verification boundaries

`CadViewport3DTest` checks projection/ray agreement, large-coordinate recentering, fit in both aspect ratios and overlay rectangles, navigation, unit scaling, pole views, nearest-instance selection, visibility and rendering budgets. Activity/Compose regressions check Preview 3D controls, return to 2D, camera retention, activity recreation and unchanged document revisions. JVM UI tests substitute a plain native View; they do not validate OpenGL output.

`Cad3DGpuInstrumentedTest` creates EGL pbuffer contexts and checks shader output, depth occlusion and context recreation using pixel readback. Run it on an Android GPU device or emulator:

```sh
./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.precisioncad.studio.test.Cad3DGpuInstrumentedTest
```

ADB access was requested and allowed on 7 December 2026. Its server now starts successfully, but `adb devices -l` reports no attached devices. No emulator binary/system image or KVM device is available in this environment. The GPU test is compiled but remains unexecuted because there is no Android test target. Real SurfaceView/Compose overlay behavior, touch interaction, background/resume and rotation, frame time, GPU memory and device compatibility must be validated before making the preview the default or enabling broad model imports.

Validation in this increment: all 81 JVM/Robolectric tests passed; `:app:compileDebugAndroidTestKotlin` and `:app:lintRelease` passed. The EGL pixel/depth/context test is compiled but unexecuted. No frame-rate, GPU-memory or device-compatibility claim is made.
