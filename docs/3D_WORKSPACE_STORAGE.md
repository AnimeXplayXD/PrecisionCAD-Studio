# Complete-document workspace and storage integration

The workspace now retains `scene3D` alongside its planar entities. `buildCurrentDocument()` produces a complete `CadDocument`; `restoreCompleteDocument()` restores drawing settings and scene in one state update. Scene commits use the existing document revision and undo/redo stacks, sharing immutable geometry assets. Creating a blank document or importing a planar replacement clears the active scene; undoable replacements retain the prior scene in history.

## Catalogue and explicit saving

`CadProjectRepository.saveCompleteDocument()` and `loadCompleteDocument()` persist complete native content with `CadProjectPackage`. Catalogue rename retains the scene; metadata records schema 3 and includes mesh instances in its object count. Mixed projects do not generate a DXF cache, and any stale cache is removed. No Room table migration is required.

The legacy drawing-only load accessor returns no document for mixed content, and its save accessor refuses to overwrite a mixed project. Those guards prevent callers from silently reducing a complete project to 2D. Full-document callers may intentionally save a scene after its 3D content has been removed.

Workspace explicit Save writes the complete document to the existing Documents/PrecisionCAD location and streams the saved file when updating MediaStore. The existing boolean success contract is retained for Save and Continue dialogs: a failed save leaves the active document dirty and does not proceed with replacement. Explicit Save is still synchronous; moving it to an asynchronous completion API and updating confirmation dialogs remains outstanding. Catalogue IO runs on workers.

## Checkpoints and recovery

Workspace checkpoints use `pcad_autosave/complete_working.pcad`, with atomic file replacement. They run on the injected IO dispatcher, with a 250 ms edit debounce. Home navigation queues a checkpoint without that debounce; it does not synchronously wait for disk IO. Checkpoint writes and reads are synchronized. Queued obsolete writes check cancellation after acquiring the writer lock, so a cancelled checkpoint cannot overwrite a newer explicit-save checkpoint after waiting for that lock.

`loadLatestCompleteQuickSave()` restores the complete checkpoint and falls back to the old drawing-only recovery API only when no complete checkpoint exists. It never replaces a corrupt complete project with an older drawing-only snapshot. Recovery is an API at this stage; automatic startup recovery/user-facing recovery controls remain future work. Checkpoints never clear the explicit-save dirty state.

## Editing and exports

Layer changes rebind scene layer references by stable layer ID, preserving visibility/lock semantics. Display-unit changes preserve model geometry. Explicit model rescaling multiplies mesh positions and local translations once, retains shared asset IDs and leaves dimensionless instance scale unchanged. Undo restores the prior geometry and units together.

DXF/PDF/SVG export actions and the project-hub DXF preview explain that a projected drawing is required for mixed projects. Drawing-only payload access rejects mixed content. Opening a mixed catalogue project reports that the scene is retained and offers the opt-in Preview 3D control; see [viewport prototype](3D_VIEWPORT_PREVIEW.md).

The external URI router and Home file picker still accept only the advertised planar formats. Packaged imports and mesh formats remain disabled pending GPU/device validation and importer integration. The separate viewport prototype can inspect existing mixed catalogue projects, but has no authoring tools.

## Verification

Coverage includes complete catalogue persistence/rename, legacy overwrite protection, explicit-file and checkpoint restore, cancelled checkpoint protection, scene undo/redo, layer state, unit rescaling, failed-save dirty state, and an Activity/ViewModel catalogue reopen plus asynchronous Home checkpoint. Existing planar format/import and UI suites remain required.

Validation: all 74 JVM/Robolectric tests passed, including complete-document catalogue, save/recovery and actual Activity/ViewModel checkpoint tests. Release lint passed. No device/GPU benchmarks were run.
