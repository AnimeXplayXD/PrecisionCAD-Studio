package com.precisioncad.studio.cad.data

import com.precisioncad.studio.cad.document.CadDocument
import com.precisioncad.studio.cad.io.CadProjectPackage
import android.content.Context
import androidx.core.content.edit
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.precisioncad.studio.cad.dimension.AutoDimensionEngine
import com.precisioncad.studio.cad.dimension.QDimDensityPolicy
import com.precisioncad.studio.cad.io.CadPcadPersistence
import com.precisioncad.studio.cad.io.PcadProjectDocument
import com.precisioncad.studio.cad.io.CadDxfInterchange
import com.precisioncad.studio.cad.io.DxfDocumentPayload
import com.precisioncad.studio.cad.kernel.CadGeometryKernel
import com.precisioncad.studio.cad.model.BlockDefinition
import com.precisioncad.studio.cad.model.CadEntity
import com.precisioncad.studio.cad.model.CadLayer
import com.precisioncad.studio.cad.model.CadLineType
import com.precisioncad.studio.cad.model.CadUnit
import com.precisioncad.studio.cad.model.HatchPattern
import com.precisioncad.studio.cad.model.Point2D
import com.precisioncad.studio.cad.model.PrecisionFormatConfig
import com.precisioncad.studio.cad.model.SheetPreset
import com.precisioncad.studio.cad.model.SheetSetupConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

@Entity(tableName = "cad_projects")
data class CadProjectMetadataEntity(
    @PrimaryKey val projectId: String,
    val name: String,
    val description: String,
    val workingUnitSymbol: String = "mm",
    val sheetPresetName: String = "ISO_A3",
    val entityCount: Int = 0,
    val dimensionCount: Int = 0,
    val schemaVersion: Int = 1,
    val updatedAtEpochMs: Long = System.currentTimeMillis()
)

@Dao
interface CadProjectDao {
    @Query("SELECT * FROM cad_projects ORDER BY updatedAtEpochMs DESC")
    fun observeAllProjects(): Flow<List<CadProjectMetadataEntity>>

    @Query("SELECT * FROM cad_projects ORDER BY updatedAtEpochMs DESC")
    suspend fun getAllProjectsOnce(): List<CadProjectMetadataEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProject(project: CadProjectMetadataEntity)

    @Query("DELETE FROM cad_projects WHERE projectId = :projectId")
    suspend fun deleteProjectById(projectId: String)
}

@Database(entities = [CadProjectMetadataEntity::class], version = 1, exportSchema = false)
abstract class CadAppDatabase : RoomDatabase() {
    abstract fun projectDao(): CadProjectDao

    companion object {
        @Volatile
        private var INSTANCE: CadAppDatabase? = null

        fun getInstance(context: Context): CadAppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CadAppDatabase::class.java,
                    "precision_cad_studio.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}

/**
 * Manages Room metadata indexing and versioned CAD document storage on disk.
 */
class CadProjectRepository(
    private val context: Context,
    private val dao: CadProjectDao
) {
    val projectsFlow: Flow<List<CadProjectMetadataEntity>> = dao.observeAllProjects()

    // AtomicFile requires callers to coordinate readers and writers, including across sessions.
    private companion object {
        val documentMutex = Mutex()
    }

    private val projectsDir: File
        get() = File(context.filesDir, "projects").apply { mkdirs() }

    /**
     * Section 62.4 & 62.5 — Safe One-Time Legacy Template Cleanup Migration:
     * Never seeds starter drawings on launch. On upgrade from earlier versions, removes the three
     * known stock industrial templates ONLY if their ID, name, and stock description remain untouched.
     * Preserves all user-created or user-modified drawings.
     */
    suspend fun cleanupUntouchedLegacyTemplatesOnce() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("precision_cad_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("v16_legacy_templates_cleaned", false)) return@withContext

        val stockTemplates = mapOf(
            "proj_mounting_plate" to (
                "CNC 6-Hole Mounting Plate" to
                    "136 × 96 mm rectangular plate with 6 equally spaced ⌀10 mm mounting holes and ⌀28 mm central bore (Section 23 & 28 QDIM Showcase)."
                ),
            "proj_flanged_housing" to (
                "Flanged Bearing Housing" to
                    "Circular ⌀140 mm industrial bearing flange with 6-bolt polar array, keyway bore, and centerlines."
                ),
            "proj_bellcrank_bracket" to (
                "Slotted Bellcrank & Section" to
                    "Machined bellcrank lever with ANSI31 hatched cross-section view, fillets, and GD&T callout leader."
                )
        )

        val existing = dao.getAllProjectsOnce()
        for (proj in existing) {
            val stock = stockTemplates[proj.projectId]
            if (stock != null && proj.name == stock.first && proj.description == stock.second) {
                deleteProject(proj.projectId)
            }
        }
        prefs.edit { putBoolean("v16_legacy_templates_cleaned", true) }
    }

    // Compatibility adapter for legacy DXF callers. Native callers use the complete document API.
    suspend fun saveProjectDocument(
        projectId: String,
        name: String,
        description: String,
        payload: DxfDocumentPayload,
        saveToPublicDocuments: Boolean = true,
        pcadDocument: PcadProjectDocument? = null
    ) = saveProjectDocument(
        document = (pcadDocument ?: documentFromDxf(payload, projectId, name, description))
            .copy(projectId = projectId).withSynchronizedProjectName(name),
        saveToPublicDocuments = saveToPublicDocuments
    )

    suspend fun saveProjectDocument(document: PcadProjectDocument, saveToPublicDocuments: Boolean = true) = withContext(Dispatchers.IO) {
        documentMutex.withLock {
            require(readNativeDocument(document.projectId)?.has3DContent != true) { "Use complete document API for mixed projects" }
            writeNativeDocument(CadDocument(document), saveToPublicDocuments)
        }
    }

    suspend fun saveCompleteDocument(document: CadDocument, saveToPublicDocuments: Boolean = true) = withContext(Dispatchers.IO) {
        documentMutex.withLock { writeNativeDocument(document, saveToPublicDocuments) }
    }

    private suspend fun writeNativeDocument(document: CadDocument, saveToPublicDocuments: Boolean) {
        val doc = document.drawing.withSynchronizedProjectName(document.drawing.projectName)
        val complete = CadDocument(doc, document.scene)
        val pcadFile = File(projectsDir, "${doc.projectId}.pcad")
        CadProjectPackage.save(pcadFile, complete)
        val dxfFile = File(projectsDir, "${doc.projectId}.dxf")
        if (complete.has3DContent) dxfFile.delete()
        else dxfFile.writeText(CadDxfInterchange.exportToDxf(doc.toDxfPayload()), Charsets.UTF_8)
        if (saveToPublicDocuments) CadPcadPersistence.saveExplicitToDocumentsPrecisionCad(context, complete)
        dao.upsertProject(CadProjectMetadataEntity(
            projectId = doc.projectId, name = doc.canonicalBasename, description = doc.projectDescription,
            workingUnitSymbol = doc.displayUnit.symbol, sheetPresetName = doc.sheetSetup.preset.name,
            entityCount = doc.entities.size + complete.scene.nodes.values.count { it.meshAssetId != null },
            dimensionCount = doc.entities.count { it is CadEntity.DimensionEntity },
            schemaVersion = if (complete.has3DContent) 3 else doc.schemaVersion,
            updatedAtEpochMs = System.currentTimeMillis()
        ))
    }

    private fun documentFromDxf(
        payload: DxfDocumentPayload,
        projectId: String,
        name: String,
        description: String = ""
    ) = PcadProjectDocument(
        projectId = projectId,
        projectName = name,
        projectDescription = description,
        storageUnit = payload.storageUnit,
        displayUnit = payload.displayUnit,
        precision = payload.precision,
        sheetSetup = payload.sheetSetup,
        layers = payload.layers,
        blocks = payload.blocks,
        entities = payload.entities
    )

    suspend fun renameProject(projectId: String, newName: String) = withContext(Dispatchers.IO) {
        documentMutex.withLock {
            val document = readNativeDocument(projectId) ?: return@withLock
            writeNativeDocument(CadDocument(document.drawing.withSynchronizedProjectName(newName), document.scene), saveToPublicDocuments = true)
        }
    }

    suspend fun loadProjectDocument(projectId: String): PcadProjectDocument? = withContext(Dispatchers.IO) {
        documentMutex.withLock { readNativeDocument(projectId)?.takeUnless { it.has3DContent }?.drawing }
    }

    suspend fun loadCompleteDocument(projectId: String): CadDocument? = withContext(Dispatchers.IO) {
        documentMutex.withLock { readNativeDocument(projectId) }
    }

    private suspend fun readNativeDocument(projectId: String): CadDocument? {
        val pcadFile = File(projectsDir, "$projectId.pcad")
        val atomicFile = android.util.AtomicFile(pcadFile)
        if (pcadFile.exists() || File("${pcadFile.path}.bak").exists()) {
            // An invalid/unsupported native file must not fall back to a lossy DXF cache.
            return runCatching {
                CadProjectPackage.load(pcadFile)
            }.getOrNull()
        }
        val docFile = File(projectsDir, "$projectId.dxf")
        if (!docFile.exists()) return null
        val meta = dao.getAllProjectsOnce().firstOrNull { it.projectId == projectId }
        val payload = CadDxfInterchange.importFromDxf(docFile.readText(Charsets.UTF_8))
        return CadDocument(documentFromDxf(payload, projectId, meta?.name ?: projectId, meta?.description.orEmpty()))
    }

    suspend fun deleteProject(projectId: String) = withContext(Dispatchers.IO) {
        documentMutex.withLock {
            android.util.AtomicFile(File(projectsDir, "$projectId.pcad")).delete()
            File(projectsDir, "$projectId.dxf").delete()
            dao.deleteProjectById(projectId)
        }
    }
}

object CadTemplateFactory {

    /**
     * Creates 3 realistic industrial 2D technical drawings demonstrating
     * QDIM automatic dimensioning, hole patterns, section hatching, centerlines, and blocks.
     */
    fun createIndustrialTemplates(): List<Pair<CadProjectMetadataEntity, DxfDocumentPayload>> {
        val platePayload = createSixHoleMountingPlate()
        val flangePayload = createFlangedValveHousing()
        val bracketPayload = createSlottedBellcrankBracket()

        return listOf(
            CadProjectMetadataEntity(
                projectId = "proj_mounting_plate",
                name = "CNC 6-Hole Mounting Plate",
                description = "136 × 96 mm rectangular plate with 6 equally spaced ⌀10 mm mounting holes and ⌀28 mm central bore (Section 23 & 28 QDIM Showcase)."
            ) to platePayload,
            CadProjectMetadataEntity(
                projectId = "proj_flanged_housing",
                name = "Flanged Bearing Housing",
                description = "Circular ⌀140 mm industrial bearing flange with 6-bolt polar array, keyway bore, and centerlines."
            ) to flangePayload,
            CadProjectMetadataEntity(
                projectId = "proj_bellcrank_bracket",
                name = "Slotted Bellcrank & Section",
                description = "Machined bellcrank lever with ANSI31 hatched cross-section view, fillets, and GD&T callout leader."
            ) to bracketPayload
        )
    }

    /**
     * Section 23.2 & 28.4 — Authoritative 136 × 96 mm CNC 6-Hole Mounting Plate:
     * - Outer profile: 136 × 96 mm (`X = 32..168`, `Y = 102..198`) with R6 filleted corners (`bulge = 0.41421356`).
     * - Central precision bore: ⌀28 mm (`R14`) at `(100.0, 150.0)`.
     * - Six ⌀10 mm (`R5`) mounting holes at `X = 60, 100, 140` and `Y = 126, 174`.
     * - Symmetry centerlines passing through `(100.0, 150.0)`.
     */
    fun createSixHoleMountingPlate(): DxfDocumentPayload {
        val layers = CadLayer.defaultLayers()
        val rawEntities = mutableListOf<CadEntity>()

        // Outer 136 x 96 mm plate (X: 32..168, Y: 102..198) with R6 filleted corners
        rawEntities.add(
            CadGeometryKernel.createRectanglePolyline(
                corner1 = Point2D(32.0, 102.0),
                corner2 = Point2D(168.0, 198.0),
                filletRadius = 6.0,
                layerName = "0"
            )
        )

        // Central ⌀28 mm precision bore at (100, 150)
        rawEntities.add(
            CadEntity.CircleEntity(
                layerName = "0",
                center = Point2D(100.0, 150.0),
                radius = 14.0
            )
        )

        // 6 equally spaced ⌀10 mm mounting holes (2 rows x 3 cols: X = 60, 100, 140; Y = 126, 174)
        for (y in listOf(126.0, 174.0)) {
            for (x in listOf(60.0, 100.0, 140.0)) {
                rawEntities.add(
                    CadEntity.CircleEntity(
                        layerName = "0",
                        center = Point2D(x, y),
                        radius = 5.0
                    )
                )
            }
        }

        // Symmetry centerlines through (100, 150)
        rawEntities.add(
            CadEntity.LineEntity(
                layerName = "CENTERLINES",
                lineTypeOverride = CadLineType.CENTER,
                start = Point2D(24.0, 150.0),
                end = Point2D(176.0, 150.0)
            )
        )
        rawEntities.add(
            CadEntity.LineEntity(
                layerName = "CENTERLINES",
                lineTypeOverride = CadLineType.CENTER,
                start = Point2D(100.0, 94.0),
                end = Point2D(100.0, 206.0)
            )
        )

        val boltBlock = BlockDefinition(
            name = "M8_HEX_SOCKET",
            basePoint = Point2D(0.0, 0.0),
            entities = listOf(
                CadEntity.CircleEntity(center = Point2D(0.0, 0.0), radius = 6.5),
                CadGeometryKernel.createRegularPolygon(Point2D(0.0, 0.0), 4.0, 6, circumscribed = true)
            )
        )

        // Note: Quick Dimension is OFF by default on a new sheet/page until explicitly enabled by the user.
        return DxfDocumentPayload(
            storageUnit = CadUnit.MM,
            displayUnit = CadUnit.MM,
            layers = layers,
            entities = rawEntities,
            blocks = listOf(boltBlock),
            sheetSetup = SheetSetupConfig(
                preset = SheetPreset.ISO_A3,
                titleBlockTitle = "CNC 6-HOLE MOUNTING PLATE",
                titleBlockDrawingNo = "DWG-2026-104"
            ),
            precision = PrecisionFormatConfig(linearDecimals = 2, angularDecimals = 1)
        )
    }

    fun createFlangedValveHousing(): DxfDocumentPayload {
        val layers = CadLayer.defaultLayers()
        val rawEntities = mutableListOf<CadEntity>()
        val center = Point2D(80.0, 60.0)

        // Outer flange ⌀140 (R70), Pitch circle ⌀108 (R54), Inner boss ⌀76 (R38), Shaft bore ⌀44 (R22)
        rawEntities.add(CadEntity.CircleEntity(layerName = "0", center = center, radius = 70.0))
        rawEntities.add(
            CadEntity.CircleEntity(
                layerName = "CENTERLINES",
                lineTypeOverride = CadLineType.CENTER,
                center = center,
                radius = 54.0
            )
        )
        rawEntities.add(CadEntity.CircleEntity(layerName = "0", center = center, radius = 38.0))
        rawEntities.add(CadEntity.CircleEntity(layerName = "0", center = center, radius = 22.0))

        // 6-bolt polar hole array (⌀12 holes on R54 bolt circle)
        for (i in 0 until 6) {
            val angle = i * 60.0
            val hc = center.polarOffset(54.0, angle)
            rawEntities.add(CadEntity.CircleEntity(layerName = "0", center = hc, radius = 6.0))
        }

        return DxfDocumentPayload(
            storageUnit = CadUnit.MM,
            displayUnit = CadUnit.MM,
            layers = layers,
            entities = rawEntities,
            sheetSetup = SheetSetupConfig(
                preset = SheetPreset.ISO_A3,
                titleBlockTitle = "FLANGED BEARING HOUSING",
                titleBlockDrawingNo = "DWG-2026-208"
            ),
            precision = PrecisionFormatConfig(linearDecimals = 2, angularDecimals = 1)
        )
    }

    fun createSlottedBellcrankBracket(): DxfDocumentPayload {
        val layers = CadLayer.defaultLayers()
        val rawEntities = mutableListOf<CadEntity>()

        // L-shaped bracket outer profile
        val profile = CadGeometryKernel.createRectanglePolyline(
            corner1 = Point2D(0.0, 0.0),
            corner2 = Point2D(100.0, 65.0),
            chamferDistance = 8.0,
            layerName = "0"
        )
        rawEntities.add(profile)

        // Two precision bearing bores
        rawEntities.add(CadEntity.CircleEntity(layerName = "0", center = Point2D(25.0, 32.5), radius = 10.0))
        rawEntities.add(CadEntity.CircleEntity(layerName = "0", center = Point2D(75.0, 32.5), radius = 8.0))

        // Cross-section hatched rib zone
        rawEntities.add(
            CadEntity.HatchEntity(
                layerName = "HATCH",
                boundaryPoints = listOf(
                    Point2D(40.0, 26.0),
                    Point2D(62.0, 26.0),
                    Point2D(62.0, 39.0),
                    Point2D(40.0, 39.0)
                ),
                pattern = HatchPattern.ANSI31,
                patternScale = 1.0,
                patternAngleDeg = 45.0
            )
        )

        return DxfDocumentPayload(
            storageUnit = CadUnit.MM,
            displayUnit = CadUnit.MM,
            layers = layers,
            entities = rawEntities,
            sheetSetup = SheetSetupConfig(
                preset = SheetPreset.ISO_A4,
                titleBlockTitle = "SLOTTED BELLCRANK BRACKET",
                titleBlockDrawingNo = "DWG-2026-312"
            ),
            precision = PrecisionFormatConfig(linearDecimals = 2, angularDecimals = 1)
        )
    }
}
