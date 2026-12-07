# 3D scene foundation

This module establishes the domain API used by the forthcoming 3D viewport, importers and native package storage. Workspace state and complete-document storage now retain scenes through saves, checkpoints and undo/redo; see [the integration notes](3D_WORKSPACE_STORAGE.md). Schema 2 JSON remains the 2D drawing representation. Existing PCAD/DXF behavior and advertised file formats remain unchanged. Do not expose a model import in the UI until a scene can be saved and restored losslessly.

## Coordinates and transforms

`cad/model3d/CadGeometry3D.kt` defines finite double-precision points and vectors, normalized unit quaternions, positive uniform transforms, bounds, rays and orthogonal workplanes. Domain axes are right-handed with Z up. Existing 2D sketches map to workplane XY at elevation zero. Point coordinates and translations use the containing document's storage unit.

Transform order is scale, rotation, then translation. `parent.compose(child)` maps a child-local point to world coordinates; inverse transforms reverse this mapping. This increment deliberately excludes negative/nonuniform scale and shear. A future importer must reject or explicitly convert unsupported transforms rather than dropping components.

`GltfCoordinates` explicitly converts glTF meters/Y-up to millimeters/Z-up: `(x,y,z) -> (1000x,-1000z,1000y)`. The inverse is supplied. Conversion into a document using another storage unit needs a further unit conversion at the importer boundary. These helpers convert positions, not normals or rotation matrices.

Ray directions are normalized so their parameter is a nonnegative distance. Workplane intersection returns no hit for parallel or rear-facing rays. Very large arithmetic results outside Double's representable range are rejected when constructing new vectors, points or transforms; this is not an arbitrary-precision kernel.

## Assets, hierarchy and edits

`cad/model3d/CadScene3D.kt` defines:

- `MeshAsset`: immutable packed XYZ doubles and triangle indices, copied on input and export. Validates finite positions, array lengths, index ranges and configurable per-asset vertex/triangle limits before copying. Default limits are one million vertices and one million triangles. This container does not assert manifoldness or repair degenerate triangles; import diagnostics and aggregate resource limits remain importer work.
- `SceneNode3D`: stable identity, parent/asset references, transform, existing layer name, visibility and lock state. Nodes without geometry serve as groups.
- `Model3DScene`: defensive unmodifiable maps, duplicate/reference/cycle validation, iterative hierarchy traversal, composed world transforms and conservative world bounds. Empty scenes have no bounds. Default node limit is 100,000. Hidden/frozen layers and hidden ancestors suppress visibility; node, layer and ancestor locks prevent transforms. Mesh instances retain the same immutable asset object.
- `SceneHistory3D`: bounded standalone undo/redo of committed immutable scenes, defaulting to 80 entries. Preview scenes remain outside history until commit. New commits invalidate redo; repeated commits of the same instance do not add entries. This history is not yet wired into the workspace's document revisions or save status.

A caller should create one replacement scene per completed operation and commit it once. Cancelling a preview means discarding the replacement. No renderer, native handles or mutable GPU buffers belong in these objects.

## Verification and next integration

`CadScene3DTest` verifies numeric outcomes, transform/inverse composition, coordinate conversion, workplane intersections, rotated bounds, immutable buffers, invalid scene/mesh rejection, layer behavior and history sharing. CI includes an explicit gate for the class.

Next steps are the renderer feasibility prototype and 3D viewport host, asynchronous explicit saving and recovery controls, and importer adapters with aggregate memory/time budgets. The current module requires no new library or native dependency. GPU behavior and large-model performance have not been benchmarked.

Validation: the complete JVM/Robolectric suite passed (62 tests, no failures or skips), including ten new scene/math tests. `:app:lintRelease` passed. No GPU or device benchmarks were performed.
