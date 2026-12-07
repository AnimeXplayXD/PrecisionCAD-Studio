# PrecisionCAD Studio: 3D model implementation plan

Status: implementation in progress; an opt-in 3D viewport prototype is available for mixed catalogue projects. External model imports remain disabled.

Source baseline: local checkout `71f281a`, branch `work`, reviewed 7 December 2026. The checkout was clean before this document was added. The baseline analysis was source-only; subsequent implementation progress is recorded below. No device benchmark has been performed. Paths below are repository-relative; new types and paths are proposals.

## Implementation progress

Completed foundations:

- Lossless native 2D restoration, dimension-style persistence, staged picker imports and strict schema/entity guards.
- Double-precision 3D math, immutable mesh assets, validated scene hierarchies, layer rules and bounded scene history: [scene foundation](../3D_SCENE_FOUNDATION.md).
- Versioned portable mixed-document packages with shared binary meshes, integrity/resource checks, atomic replacement and legacy JSON compatibility: [package format](../3D_PROJECT_PACKAGE.md).
- Complete-document workspace state, catalogue save/load/rename, public saving, background checkpoints, scene undo/redo, layer binding, unit rescaling and drawing-export guards: [workspace/storage integration](../3D_WORKSPACE_STORAGE.md).

- An opt-in [3D viewport prototype](../3D_VIEWPORT_PREVIEW.md): orthographic navigation, fit/preset views, flat-shaded depth-tested mesh rendering and object picking, integrated in both layouts. The existing 2D canvas remains the default.

Remaining work includes real-device GPU/lifecycle/performance validation, asynchronous explicit-save confirmations, automatic recovery controls, external package/mesh import, full modeling UI and solid modeling. External format filters remain planar-only. The OpenGL ES prototype is not the full planned renderer, and its GPU instrumentation test has not run in this environment.

Current validation: all 81 JVM/Robolectric tests, Android instrumentation compilation and release lint passed. Device-only GPU tests and performance/lifecycle benchmarks have not run; the preview remains opt-in.

## 1. Recommended product scope

Introduce 3D alongside the existing 2D drawing workflow in two deliverable releases:

1. **3D model workspace:** import STL and a defined static GLB subset; orbit/pan/zoom; select objects; move, rotate, uniformly scale, duplicate, delete, hide and isolate; inspect dimensions and measure distances; save/reopen complete projects; export supported mesh geometry.
2. **3D CAD authoring:** create primitives and solids from planar sketches using extrusion/revolution; Boolean union/subtract/intersect; inspect exact faces/edges; STEP import/export; generate drawing views. This release depends on validating a solid-modeling kernel on Android.

A mesh is a triangulated surface. Moving it or measuring its triangles does not make it an editable CAD solid. STEP generally carries boundary representation (B-rep); importing STEP must retain that exact geometry if solid editing is promised. Imported STEP solids also do not contain the original application's parametric feature history.

The first release must support useful work, rather than ending at model viewing. Direct triangle/vertex sculpting, animation, skinning, assemblies with mechanical mates, photorealistic rendering, and automatic mesh-to-parametric-solid conversion are outside these initial releases. OBJ, multi-file glTF and IGES follow only after the core workflow is reliable.

## 2. Findings in the current codebase

| Area | Observed implementation | Consequence for 3D |
| --- | --- | --- |
| Android foundation | One `:app` module; Kotlin/Compose, Room, Moshi, coroutines; API 24 minimum. `app/build.gradle.kts` and `gradle/libs.versions.toml` contain no explicit 3D renderer or native CAD kernel dependency. | A GPU renderer and, later, a solid kernel are new infrastructure. Validate minimum API, supported ABIs and GPU requirements before adopting either. |
| Geometry | `cad/model/CadEntities.kt`: `Point2D`, `BoundingBox2D`, sealed `CadEntity`; transform methods accept XY coordinates, one planar angle and uniform scale. | Preserve these planar contracts; add independent 3D geometry types instead of changing every existing entity to XYZ. |
| Geometry operations | `cad/kernel/CadGeometryKernel.kt`, `CadModificationEngine.kt`, and `CadSnapAndCoordEngine.kt` implement analytical planar editing, coordinate parsing, snapping and `ViewportTransform`. | Reuse planar sketch calculations locally on workplanes; they cannot perform solid operations or 3D picking. |
| Rendering/input | `ui/components/CadViewportCanvas.kt` uses Compose's technical 2D canvas and a defined gesture policy. Sheet taps currently do not select; selection uses the controller. `CadWorkspaceScreen.kt` has separate portrait/landscape viewport call sites. | Introduce a GPU viewport and explicit 3D input policy in both layouts. Preserve existing 2D navigation, IME and overlay invariants. |
| State and commands | `CadWorkspaceViewModel.kt` is approximately 4,805 lines; `CadWorkspaceScreen.kt` approximately 4,269. `CadWorkspaceUiState` embeds `List<CadEntity>`, XY cursor, selection and 2D command step points. | Extract document/session orchestration incrementally; keep new 3D operations in focused services and a dedicated controller. |
| History | `DocumentSnapshot` stores planar entities and related settings; undo retains up to 80 snapshots. | Share immutable mesh assets and record transforms/geometry revisions; never copy mesh arrays into every history entry. |
| Persistence | `CadPcadPersistence.kt`: JSON `.pcad`, schema 2, schema 1 compatibility, atomic quick-save. Current deserialization does not reject future schema versions and uses `maxOf` to normalize the version. | Define strict feature/version handling before writing 3D documents. Unsupported geometry must never disappear during a save. |
| Catalogue open/save | `CadRoomDatabase.kt`: `CadProjectRepository.loadProjectDocument()` deserializes `.pcad` then returns `doc.toDxfPayload()`. Save accepts `DxfDocumentPayload` and optionally a native document, and also writes DXF. `CadWorkspaceViewModel.loadProject()` restores this planar payload. | Native project loading/saving must use the full native document as the authoritative representation. DXF becomes an explicit derived export, with a compatibility cache only for eligible planar documents. |
| Autosave/save execution | `triggerAutomaticQuickSave()` calls persistence from the ViewModel scope, including a synchronous immediate path; explicit save also performs file writes synchronously. | Move document serialization and file operations off-main, with revision-aware completion and serialized writes before mesh payloads increase cost. |
| External imports | `CadIncomingDocumentRouter.kt` stages URI content, hashes it, caps incoming size at 25 MiB and reserves a 4 MiB storage margin. It accepts DXF/PCAD and deliberately rejects STEP/STL/OBJ/GLB/glTF. Staged parsing currently reads all bytes and decodes text. | Extend typed format dispatch after staging, with binary parsers and decoded-resource budgets. Do not simply remove the binary rejection. |
| Home picker | `CadWorkspaceScreen.kt` uses `OpenDocument`, opens `*/*`, and calls `bufferedReader().readText()` before importing text. | Route picker and external intents through the same bounded, cancellable import pipeline. Binary formats cannot use this callback. |
| Interchange | `CadDxfInterchange.kt` exports ASCII AC1015 DXF, SVG and vector PDF; exported Z coordinates are zero. | Keep these drawing formats separate from mesh/solid exports. 3D drawing views need an explicit projection operation. |
| Verification | Existing JVM geometry/format tests, router tests, Robolectric UI/import suites and instrumented suites; CI separates filtered test classes and lint. | Add focused 3D suites, preserve lifecycle teardown rules and add real-device GPU/native coverage. |
| Documentation | README explicitly declares 2D-only scope; `docs/STORAGE_AND_FORMATS.md` lists 3D formats as unsupported. Some architecture documentation names files/types that differ from the current source. | Update supported capabilities only when implemented and tested. Use source, rather than historical plans, as the implementation baseline. |

## 3. Proposed architecture and boundaries

```text
Compose workspace / command dock / model tree / properties
    ├── existing 2D viewport + planar command controller
    └── 3D viewport host + 3D command controller
                 │
       shared document session + transactional edit history
                 │
       native project repository / import-export services
                 │
    planar kernel   mesh services   solid-kernel adapter (later)
                 │
       immutable geometry assets + native project storage

GPU renderer consumes derived scene snapshots; it does not own the document.
```

### Document and geometry model

- Introduce `CadDocument` containing existing planar drawings plus a `Model3DScene`, shared project metadata and units. Existing `CadEntity` remains the planar entity hierarchy.
- Add `Point3D`/`Vector3D`, `QuaternionD`, `Transform3D`, `BoundingBox3D`, `Ray3D` and `Workplane3D` in `cad/model3d/`. Store domain coordinates/transforms in `Double`.
- Use a right-handed, Z-up domain convention; existing drawings occupy XY at Z=0. Define explicit import/export adapters for GLB's Y-up coordinates and meters. STL/OBJ units are unspecified: require an import unit choice, remembering the last choice without silently assuming millimeters.
- `SceneNode3D` has a stable node ID, optional parent, geometry asset ID, local transform, layer reference, name, visibility/lock state and appearance overrides. Compute world transforms through the hierarchy. Do not reimplement layer visibility/freeze semantics inconsistently.
- `MeshAsset` stores immutable indexed geometry, normals and optional material/texture references. Use packed primitive arrays or file-backed data internally rather than boxed `List<Point3D>` for large meshes; expose immutable handles and explicit revisions.
- Add `SolidAsset` only with the solid-kernel integration. Retain exact kernel geometry separately from its display tessellation. Do not serialize process-local native pointers.
- Separate persistent document content, view/session preferences, transient selections/previews and derived GPU/BVH/tessellation caches. Rebuild derived data after reopening. Treat camera navigation as session state, not a geometry edit.
- Display-unit changes leave geometry unchanged. Explicit rescaling updates all relevant XYZ geometry, translations, tolerances and feature lengths consistently; shared instances must not be rescaled twice.

### Rendering choice

Use **Filament behind a small renderer interface** as the preferred candidate, subject to a time-boxed Android prototype. Compare direct OpenGL ES only if the candidate fails CAD-specific selection, lifecycle, licensing or device requirements. Avoid tying document objects to a high-level scene wrapper's object model.

Prototype requirements:

- Embed the rendering surface through Compose/AndroidView; verify SurfaceView versus TextureView overlay behavior, clipping, screenshots and portrait/landscape transitions. Both screen layouts must use the same viewport host abstraction.
- Orthographic default for engineering work; optional perspective; fit visible/selected, home/isometric/top/front/right views and deterministic camera restoration.
- Shaded and shaded-with-feature-edges modes, world axes, grid/workplane, selection highlight and a view orientation control. Feature edges derive from boundaries/dihedral criteria, avoiding a wireframe of every triangle by default.
- Use a camera-relative floating origin when creating float GPU buffers; preserve full domain precision. Handle near/far planes, tiny/large extents, normals and mirrored transforms explicitly.
- Render only as needed while idle. Own GPU objects on the renderer thread; create/dispose surfaces safely on background/foreground, rotation and process recreation. Bound GPU and CPU caches.
- Render snapshots contain asset handles and scene revisions; do not emit mesh buffers through `StateFlow` on every pointer movement or recreate GPU buffers on every recomposition.

### Picking, input and editing

- Add ray construction/unprojection, object AABB broad phase, and cached per-asset triangle BVH narrow phase. Resolve nearest visible hit under transforms; ignore hidden/frozen objects and prevent editing locked objects. Preserve stable object/triangle identity while geometry is unchanged.
- Default 3D touch policy: one-finger drag orbits, two-finger drag/pinch pans/zooms; stationary tap selects; active gizmo drags take precedence. Explicitly arbitrate the existing left-edge drawer gesture and suppress leftover single-finger motion after pinch.
- Offer controller-based selection and numeric placement for precise work. Add axis/plane constraints, pivot choice, absolute/relative XYZ entry and rotation around an explicit axis. Define local/world transform semantics in the properties panel.
- Keep 2D OSNAP/polar logic scoped to planar drafting. First 3D snapping: vertices, object origin and active workplane; add edges/face centers using screen-space tolerances and spatial indexes. A screen pick does not define an arbitrary 3D point without a ray target or workplane.
- Start with object-level translation, rotation, positive uniform scale, duplication, deletion, visibility and isolation. Introduce nonuniform scaling/mirroring only after normal, handedness and solid validity rules are covered.
- A gesture is one transaction: begin → preview → validate → commit once, or cancel with no document change. Undo/redo stores object/asset revisions and inverse/delta edits. Deleting an object retains assets while referenced by history or recovery.
- First measurements: object extents and picked-point distances in document units. Show mesh measurements as tessellation-based; expose area/volume only with appropriate topology validation, and exact solid properties once supported.

### Commands and UI integration

- Add a `WorkspaceMode` (2D drafting / 3D modeling) separate from `WorkspaceSpace` (model / paper). Preserve each mode's camera and selection; mode switching cannot silently commit an active operation.
- Introduce `Cad3DCommandController` and command capability predicates. Extend `CadCommandSpec.kt` and `CADCommandMatrix.kt` deliberately; existing tests assert coverage of 43 commands and must evolve alongside the catalogue.
- Add a model tree, selection properties, 3D transform tools, import progress/cancel, unit choice and unsupported-feature summaries. Disable operations with a concrete reason when an object is a mesh rather than a solid.
- Keep the existing 2D canvas for paper space and drawing annotations. Generate explicit 2D projected views from models in a later phase; do not pass 3D nodes into the existing canvas/exporters.

## 4. Durable native storage and import contract

### Native project format

Adopt a versioned **schema 3 project package** for 3D documents, using a ZIP container with a JSON manifest, planar entities and binary mesh/material assets. Keep `.pcad` as the extension, detecting legacy JSON versus the package by validated content. Record container version separately from document schema, plus required capabilities and asset hashes. Validate this format in phase 0 before implementation; avoid base64-embedding large meshes in the current JSON DOM.

- Continue opening schema 1/2 JSON losslessly. Keep writing schema 2 for documents that use only its supported planar data; use the package when 3D content requires it. Make conversion explicit when it affects compatibility.
- Ship a compatibility guard before, or with, the package rollout: current readers must reject unknown required schema/features instead of accepting and resaving incomplete content. Already installed older apps cannot be made safe retroactively; the changed container will fail their JSON parser, and the UI must explain the minimum reader version.
- Native repository APIs load/save the complete `CadDocument`; converters to `DxfDocumentPayload` live at interchange boundaries. Refactor catalogue open, explicit save, quick-save, rename, duplicate, delete and recovery together.
- Package limits cover entry count, uncompressed bytes, compression ratio, asset counts, image dimensions and manifest nesting. Reject absolute/parent-traversal paths, duplicate entries, broken references and invalid numeric/index data. Do not trust declared archive sizes.
- Write to a temporary package, flush/validate it, then atomically replace app-private state with recoverable backup. Export a complete independent copy through Android storage APIs. Asset references must remain valid after source URI grants expire or original files move.
- Serialize writes per project. Capture immutable document + revision at save start; clear dirty state only for that captured revision after successful completion. Edits made while saving remain dirty. Handle cancellation, disk-full, interrupted writes and startup recovery.
- Keep catalogue metadata in Room; add 3D object counts/document capabilities or thumbnail fields only as needed. If schema changes, add a real non-destructive Room migration from database version 1 and export schemas.
- Garbage collection considers active documents, retained undo/redo, autosave, backups and in-flight operations. Do not delete assets merely because their current scene node was removed.

### Unified import pipeline

Route Home picker, external `ACTION_VIEW` and in-app model insertion through:

`URI request → bounded app-private staging/hash → format detection → parser → resource validation → units/feature summary → atomic document transaction`.

Distinguish **Open project** (replace with existing unsaved-work protection) from **Insert model** (append in one undoable transaction). A cancelled or failed import leaves the active document unchanged. Preserve request IDs, cancellation and cold/warm launch handling from the current router. Add supported MIME/extension filters in `AndroidManifest.xml` only when the corresponding parser ships; do not advertise wildcard external handling.

| Format | Delivery | Initial contract |
| --- | --- | --- |
| Native PCAD 1/2 | Always | Existing planar JSON read/write and migration regression fixtures. |
| Native PCAD package 3 | 3D workspace | Full scene, assets, units and transforms; lossless reopen. |
| STL ASCII + binary | 3D workspace | Geometry only; ask units; validate declared facet count, lengths, finite values and degenerate triangles. Binary detection cannot rely on a `solid` prefix. |
| GLB 2.0 | 3D workspace | Static triangle meshes, scene hierarchy/transforms and an explicitly tested material subset. Bundled buffers/textures only. Identify required unsupported extensions; never silently drop meaningful animation/skinning/morph features. |
| OBJ | Follow-up | Geometry subset first; reject or report unsupported elements. Multi-file MTL/textures require explicit document-tree access or a safe bundle workflow. |
| glTF JSON | Follow-up | Resource resolution with granted local access; no implicit network/file fetching. |
| STEP/STP | Solid-authoring release | Preserve exact B-rep plus display tessellation; validate units and multiple bodies; disclose import/healing issues. |
| IGES/IGS | Later | Decide after STEP quality is demonstrated. |
| DXF/PDF/SVG | Existing 2D + later generated views | Keep documented planar output. A mesh-only project cannot produce a misleading empty successful drawing export. |

Keep the current 25 MiB cap initially for mesh import, then tune from device measurements; a file-size cap alone is insufficient. Add independent limits for decoded vertices/triangles, textures, hierarchy depth, parse time, temporary disk use and resident memory. Stream file parsing where practical; perform parsing/BVH construction on workers, throttle progress, and bound concurrent jobs. Never convert an entire binary payload into UTF-8 text.

Mesh export initially supports STL for geometry and GLB for supported scene data. Specify units, selected/all-visible scope, applied world transforms, normal handling and winding. Exporting a mesh as STEP is unavailable unless a valid solid conversion is explicitly implemented.

## 5. Solid modeling and the 2D-to-3D bridge

Time-box a native **Open CASCADE Technology (OCCT) via JNI** feasibility study as the preferred solid-kernel candidate. This is a recommendation, not a dependency already verified in the project. Check current license/exception obligations, redistribution notices, Android API/NDK requirements, 16 KiB page compatibility, supported ABIs, binary size, build reproducibility and thread-safety. Include any renderer/transitive codec licenses in `THIRD_PARTY_NOTICES.md` and `NOTICE` as required.

Proposed `SolidKernel` boundary: create primitives, import/export STEP, build planar profiles, extrude, revolve, transform, Boolean operations, validate, tessellate, compute properties and release owned resources. Use typed errors and cancellable requests where supported. Do not assume coroutine cancellation interrupts a native call: discard stale results and define resource cleanup and long-operation policy. If native isolation is necessary, prototype an Android service process before promising crash recovery.

Implementation sequence:

1. Create box, cylinder and sphere as exact solids, then display derived meshes.
2. Map selected existing planar entities to a workplane with origin and orthonormal basis. Validate closure, coplanarity, self-intersections, nesting/holes, zero-length edges and tolerance. Preserve polyline bulges and circles as analytic curves; bound spline approximation error if exact conversion is unavailable.
3. Extrude valid profiles with numeric depth and reversible preview. Support holes correctly. Start with explicit profile snapshots so later 2D edits do not secretly alter a solid.
4. Revolve a profile around a workplane axis; reject invalid axis/profile configurations with diagnostics.
5. Boolean union, subtraction and intersection with tolerance-aware validation. Reject invalid output while preserving both inputs; no silent healing or shape loss.
6. Add STEP round-trip and multi-body selection/property tests. Imported solids support direct operations without implying recovered design history.
7. Add feature records and dependency/rebuild semantics before offering associative sketch edits. Resolve stable face/edge naming across recomputation, or mark measurements/references invalid and ask for reselection; triangle indexes are not stable B-rep identifiers.
8. Generate top/front/right/isometric drawing views, then hidden-line and section views. Include source revision/projection metadata and define update/invalidation behavior. Feed resulting 2D geometry to existing dimension and paper/export flows only after validating scale and annotation references.

Fillets/chamfers on solids follow successful Booleans and stable subshape selection. Existing planar fillet/chamfer functions are not solid implementations.

## 6. Delivery sequence and reviewable work packages

Estimates assume one engineer familiar with Android/Kotlin, code review support, and access to representative physical devices. They are planning ranges, not measured delivery commitments. Re-estimate after the prototypes; advanced CAD authoring can exceed these ranges substantially.

| Phase | Work packages / primary files | Exit criteria | Estimate |
| --- | --- | --- | --- |
| 0 — Feasibility and decisions | Renderer lifecycle/picking prototype; native kernel build/Boolean/STEP spike; ADRs for format, units and input. Update version catalogue/build config only in prototype scope. | Renderer meets overlay/device criteria; kernel candidate's feasibility and distribution constraints recorded; project format approved through review. | 1–2 weeks |
| 1 — Document foundation | Extract `cad/document/` session/store and transactions; add `cad/model3d/`; refactor `CadRoomDatabase.kt`, `CadPcadPersistence.kt` and ViewModel document load/save; unify picker with router; introduce compatibility guards. | Legacy projects survive every open/save path; typed 3D nodes round-trip with placeholder geometry; asynchronous saves preserve dirty revisions. | 2–3 weeks |
| 2 — Viewport and mesh import | Add `cad/render3d/`, `ui/components/Cad3DViewport.kt`, camera/picking/BVH; STL + bounded static GLB import; model tree and units. Integrate both screen layouts. | Import → inspect → select → hide/isolate → save → kill process → reopen works on target devices; failures/cancellation preserve the old document. | 2–3 weeks |
| 3 — Useful mesh editing release | `cad/commands3d/`, numeric/gizmo transforms, duplicate/delete, measurement, history, native assets and STL/GLB export; documentation and device checks. | One transaction per edit; correct unit/transform export; independent portable project recovery; release criteria below pass. | 2–3 weeks |
| 4 — Solid authoring | Native build/JNI adapter, primitives, profile conversion, extrusion/revolution, Boolean operations, exact persistence and STEP interoperability. | Known analytical dimensions/volumes and STEP round-trips pass; bad profiles/Booleans fail without changing document. | 4–8+ weeks |
| 5 — Drawing integration | Projection/section services, paper-space views, source tracking, annotations/export updates. | Generated views have verified scale, visibility and revision updates; existing 2D plotting remains correct. | 2–4+ weeks |

Mesh-workspace planning envelope: **7–11 engineer-weeks** including feasibility. Solid authoring plus drawing integration adds **6–12+ weeks**. Keep phases independently reviewable; do not hold mesh manipulation hostage to STEP support.

Suggested PR order within those phases:

1. ADRs, reproducible fixtures and bounded prototype findings.
2. Full native document repository APIs + regression coverage; remove mandatory DXF conversion from native load.
3. Shared bounded import entry point for picker/intents and strict schema guards.
4. 3D math, scene nodes, immutable asset store and transactional history.
5. Packaged persistence, migration/recovery, revision-safe background save and Room migration if needed.
6. Renderer host, cameras, lifecycle and mode switching in both layouts.
7. STL/GLB parsers, units and validation; staged import/insert UX.
8. Picking, tree/properties, transforms and measurements.
9. Mesh exports, performance hardening and supported-format documentation.
10. Native kernel integration and individual solid features in separate PRs.
11. Drawing projection and annotation integration.

Each PR should leave the existing 2D app usable. Keep unfinished 3D UI behind an internal feature flag until save/reopen and undo are dependable.

## 7. Verification and release acceptance

### Automated coverage

- Pure JVM: vector/quaternion math, transform composition/inverse, workplane mapping, ray hits/BVH versus brute-force fixtures, unit/axis conversions and bounds after rotation; verify actual numeric results rather than source-string patterns.
- Formats: legacy PCAD golden fixtures, schema 3 manifest/assets round-trip, future-schema rejection, unknown required features, corrupt hashes, missing assets and archive traversal/decompression limits. Save/load via direct native open, catalogue, quick-save/recovery and rename, not just the serializer.
- Import: ASCII/binary STL (including binary headers starting `solid`), malformed counts/indices/nonfinite values, GLB hierarchy/instancing/materials, unsupported required extensions, cancelled staging/parsing and memory budgets. Include same bytes via picker, cold `ACTION_VIEW`, warm `ACTION_VIEW` and generic MIME fallback.
- State/history: one drag = one undo, cancel = no mutation, redo invalidation, deletion/asset retention, shared instances, save while editing, failed saves, process death and dirty-session replacement.
- UI: selection versus orbit/gizmo/drawer arbitration, numeric XYZ input, workplane constraints, mode switch with pending edits, portrait/landscape, background/resume and permission loss. Follow `ExternalScenarioOwnerRule` teardown ordering in Robolectric tests.
- GPU/native device tests: surface recreation, correct occlusion and selection, mirrored normals if enabled, large-coordinate precision, GPU memory disposal, native ownership and packaged ABI loading. Robolectric alone cannot establish these.
- Solid fixtures: holed extrusion, full/partial revolve, touching/disjoint/overlapping Boolean cases, degenerate/self-intersecting profiles, expected dimensions/volume and STEP round-trip tolerances. Check validity and topology, not only rendered appearance.

### Provisional performance acceptance

Establish the reference phone/tablet and profile in phase 0. Initial targets, to be adjusted from measured evidence: at least 30 FPS during navigation of a 250k-triangle scene, selection feedback within 100 ms, and no persistent geometry/assets leaked after repeated open/close cycles. Record median/p95 frame time, import time, peak memory and package size. Include 1M-triangle stress fixtures with either acceptable operation or a clear bounded refusal; do not promise their performance before measurement.

Cover an API 24-compatible device/emulator path and current Android devices, including a mid-range physical GPU and a tablet. If the chosen renderer cannot support a device, show a clear capability result while retaining the usable 2D workspace. A kernel that cannot meet the supported ABI/API requirements delays solid tools rather than silently raising the app's requirements.

### Existing checks to retain

Run the existing filtered unit/router/Robolectric suites and release lint using the CI commands and diagnostic wrapper described in `docs/BUILD_AND_RELEASE.md`. Add new 3D test classes to the workflow explicitly: current filtered gates will not automatically exercise new classes. Add native build/ABI packaging checks and device rendering tests when those dependencies arrive; preserve signing/versioning behavior.

### End-to-end acceptance scenarios

1. Open a legacy PCAD drawing, edit, save, reopen from the Home catalogue and confirm geometry, units, dimensions and settings are retained.
2. Import a unitless STL as inches into a millimeter document; verify a known 1-inch feature measures 25.4 mm. Translate/rotate it numerically, duplicate it, undo/redo and export correct transformed geometry.
3. Import a supported GLB hierarchy; verify orientation, scale, instances and appearance; select an occluded scene correctly and report unsupported content honestly.
4. Save a mixed 2D/3D project, terminate the process, revoke the original URI grant and reopen the saved copy; every object/asset remains available.
5. Cancel or fail an import/save while an edited document is active; no data loss, false success, stale completion or incorrect dirty-state reset occurs.
6. Navigate, open the keyboard/drawer, rotate the device and background/resume repeatedly; cameras remain stable and rendering resources recover.
7. In the solid release, extrude a planar profile with a hole, subtract a cylinder, export STEP, reimport and verify exact dimensions/volume within a documented tolerance.
8. In the drawing release, generate projected/section views, dimension them and export a PDF at a verified sheet scale; changed source models update or invalidate those views explicitly.

## 8. Decisions to resolve during phase 0

Proceed with mesh manipulation first and local, offline processing as the default. Record answers to these product questions before extending scope:

- Is the highest priority existing-model manipulation or creating engineering solids? If STEP/Boolean work is required for the first public release, move the solid-kernel feasibility gate to the critical path and re-estimate.
- Which real source files and device classes define the acceptance corpus? File size alone does not describe scene complexity.
- Are textured GLB assets essential, or can the first supported material subset be simpler? Which external applications must exported files interoperate with?
- Is snapshot-based sketch-to-solid creation sufficient initially, or is associative parametric rebuilding required? The latter needs feature dependencies and stable topology references.

These decisions refine the plan; they do not prevent starting the document, storage and renderer prototypes described above.
