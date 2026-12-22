package org.ninelym.animation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/** A Live2D model imported into the app. */
data class ImportedLive2DModel(
    /** Id of the model (its directory name in the library). */
    val id: String,
    /** Name shown to the user (from the `.model3.json` file name). */
    val name: String,
    /** Directory holding the model's files. */
    val directory: File,
    /** The `.model3.json` file. */
    val settingsFile: File
) {
    /** Parses the model's settings. */
    fun settings(): Model3Settings = Model3Settings.load(settingsFile)
}

/**
 * The user's Live2D models: imported from a folder or a `.zip` that contains a `.model3.json`
 * file, copied into [root], checked, and assigned to characters.
 *
 * An import is checked before it is kept: the model settings must parse; the `.moc3` file, the
 * textures and every referenced motion, expression, pose and physics file must exist; motions,
 * expressions, the pose and the physics must parse; and the `.moc3` file must start with the MOC3 signature
 * and, when [mocValidator] is given (the app passes [CubismCoreModel.validate]), load in the
 * Live2D core. Anything else fails with a message naming the problem — no partial model is kept.
 *
 * Layout: `root/models/<id>/…` (the imported files) and `root/assignments.json`
 * (character id → model id).
 */
class Live2DModelLibrary(
    /** Library directory. */
    val root: File,
    /** Extra check of the `.moc3` bytes; throws with the reason when unusable. */
    private val mocValidator: ((ByteArray) -> Unit)? = null
) {
    private val modelsDir = File(root, "models")
    private val assignmentsFile = File(root, "assignments.json")
    private val lock = Any()

    /** The imported models, by name. */
    fun models(): List<ImportedLive2DModel> = synchronized(lock) {
        modelsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
            .mapNotNull { dir -> runCatching { describe(dir) }.getOrNull() }
            .sortedBy { it.name.lowercase() }
    }

    /** The imported model [id], or null. */
    fun model(id: String): ImportedLive2DModel? = synchronized(lock) {
        val dir = File(modelsDir, id)
        if (!isSafeId(id) || !dir.isDirectory) null else runCatching { describe(dir) }.getOrNull()
    }

    /**
     * Imports the model in directory [source] (copied, the source is left alone); [label] names the
     * source in messages.
     */
    fun importDirectory(source: File, label: String = source.name): Result<ImportedLive2DModel> = runCatching {
        if (!source.isDirectory) throw Live2DFormatException("$label is not a folder")
        stageAndKeep(label) { staging -> source.copyRecursively(staging, overwrite = true) }
    }

    /** Imports the model in the `.zip` archive read from [input]; [label] names it in messages. */
    fun importZip(input: InputStream, label: String = "the archive"): Result<ImportedLive2DModel> = runCatching {
        stageAndKeep(label) { staging -> unzip(input, staging, label) }
    }

    /** Assigns model [modelId] to [characterId]; null removes the assignment. */
    fun assign(characterId: String, modelId: String?): Result<Unit> = runCatching {
        synchronized(lock) {
            val map = readAssignments().toMutableMap()
            if (modelId == null) {
                map.remove(characterId)
            } else {
                requireNotNull(model(modelId)) { "No imported Live2D model $modelId" }
                map[characterId] = modelId
            }
            writeAssignments(map)
        }
    }

    /** The model assigned to [characterId], or null. */
    fun assignedModel(characterId: String): ImportedLive2DModel? = synchronized(lock) {
        readAssignments()[characterId]?.let { model(it) }
    }

    /** Character id → model id of every assignment. */
    fun assignments(): Map<String, String> = synchronized(lock) { readAssignments() }

    /** Deletes model [modelId] and its assignments; false when there is no such model. */
    fun delete(modelId: String): Boolean = synchronized(lock) {
        val dir = File(modelsDir, modelId)
        if (!isSafeId(modelId) || !dir.isDirectory) return false
        writeAssignments(readAssignments().filterValues { it != modelId })
        dir.deleteRecursively()
    }

    private fun stageAndKeep(label: String, fill: (File) -> Unit): ImportedLive2DModel {
        modelsDir.mkdirs()
        val staging = File(modelsDir, ".import-${UUID.randomUUID()}")
        try {
            staging.mkdirs()
            fill(staging)
            val settingsFile = findSettings(staging, label)
            check(settingsFile, label)
            val base = settingsFile.name.removeSuffix(Model3Settings.SUFFIX).ifBlank { "model" }
            val id = synchronized(lock) {
                var candidate = sanitize(base)
                var n = 2
                while (File(modelsDir, candidate).exists()) candidate = "${sanitize(base)}-${n++}"
                val target = File(modelsDir, candidate)
                // Keep the folder that holds the .model3.json (its paths are relative to it)
                val modelRoot = settingsFile.parentFile
                if (!modelRoot.renameTo(target)) {
                    modelRoot.copyRecursively(target, overwrite = true)
                }
                candidate
            }
            return describe(File(modelsDir, id))
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun findSettings(dir: File, label: String): File {
        val found = dir.walkTopDown().maxDepth(MAX_DEPTH)
            .filter { it.isFile && it.name.endsWith(Model3Settings.SUFFIX, ignoreCase = true) && !it.path.contains("__MACOSX") }
            .toList()
        if (found.isEmpty()) {
            throw Live2DFormatException("No ${Model3Settings.SUFFIX} file in $label: a Live2D model folder or .zip must contain one")
        }
        val shallowest = found.minOf { depth(dir, it) }
        val candidates = found.filter { depth(dir, it) == shallowest }
        if (candidates.size > 1) {
            throw Live2DFormatException(
                "$label contains several models (${candidates.joinToString { it.name }}); import them one at a time"
            )
        }
        return candidates.single()
    }

    private fun check(settingsFile: File, label: String) {
        val settings = Model3Settings.load(settingsFile)
        val dir = settingsFile.parentFile
        val canonicalDir = dir.canonicalPath + File.separator
        val outside = settings.referencedFiles().filter { !settings.resolve(dir, it).canonicalPath.startsWith(canonicalDir) }
        if (outside.isNotEmpty()) {
            throw Live2DFormatException("$label: ${settingsFile.name} refers to files outside its folder: ${outside.joinToString()}")
        }
        val missing = settings.referencedFiles().filter { !settings.resolve(dir, it).isFile }
        if (missing.isNotEmpty()) {
            throw Live2DFormatException("$label: ${settingsFile.name} refers to missing files: ${missing.joinToString()}")
        }
        if (settings.textures.isEmpty()) throw Live2DFormatException("$label: ${settingsFile.name} lists no textures")
        val moc = settings.resolve(dir, settings.moc).readBytes()
        if (moc.size < 4 || String(moc, 0, 4, Charsets.ISO_8859_1) != "MOC3") {
            throw Live2DFormatException("$label: ${settings.moc} is not a .moc3 file")
        }
        mocValidator?.let { validate ->
            try {
                validate(moc)
            } catch (e: Exception) {
                throw Live2DFormatException("$label: ${settings.moc} cannot be loaded: ${e.message}", e)
            }
        }
        // Parses every motion, expression, the pose and the physics (errors name the file)
        CubismAnimator.load(settings, dir, ModelState(emptyList(), FloatArray(0), FloatArray(0), FloatArray(0), emptyList()))
    }

    private fun unzip(input: InputStream, target: File, label: String) {
        val canonicalTarget = target.canonicalFile
        var total = 0L
        var entries = 0
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(target, entry.name).canonicalFile
                if (!out.path.startsWith(canonicalTarget.path + File.separator)) {
                    throw Live2DFormatException("$label has an entry outside its folder: ${entry.name}")
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    if (++entries > MAX_ENTRIES) throw Live2DFormatException("$label has more than $MAX_ENTRIES files")
                    out.parentFile.mkdirs()
                    out.outputStream().use { sink ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > MAX_BYTES) throw Live2DFormatException("$label unpacks to more than ${MAX_BYTES / (1024 * 1024)} MB")
                            sink.write(buffer, 0, n)
                        }
                    }
                }
            }
        }
        if (entries == 0) throw Live2DFormatException("$label is not a .zip archive or is empty")
    }

    private fun describe(dir: File): ImportedLive2DModel {
        val settings = dir.listFiles { f -> f.isFile && f.name.endsWith(Model3Settings.SUFFIX, ignoreCase = true) }
            ?.singleOrNull() ?: throw Live2DFormatException("${dir.name} has no single ${Model3Settings.SUFFIX} file")
        return ImportedLive2DModel(dir.name, settings.name.dropLast(Model3Settings.SUFFIX.length), dir, settings)
    }

    private fun readAssignments(): Map<String, String> {
        if (!assignmentsFile.isFile) return emptyMap()
        val obj = runCatching { Json.parseToJsonElement(assignmentsFile.readText()) as? JsonObject }.getOrNull() ?: return emptyMap()
        return obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }.toMap()
    }

    private fun writeAssignments(map: Map<String, String>) {
        root.mkdirs()
        val tmp = File(root, "assignments.json.tmp")
        tmp.writeText(JsonObject(map.mapValues { JsonPrimitive(it.value) }).toString())
        if (!tmp.renameTo(assignmentsFile)) {
            assignmentsFile.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun depth(base: File, file: File) = file.relativeTo(base).path.count { it == File.separatorChar }

    private fun isSafeId(id: String) = id.isNotBlank() && !id.startsWith(".") && id.none { it == '/' || it == '\\' }

    private fun sanitize(name: String) = name.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').ifBlank { "model" }.take(48)

    companion object {
        /** Deepest folder level searched for the `.model3.json` file. */
        const val MAX_DEPTH = 4
        /** Most files accepted from an archive. */
        const val MAX_ENTRIES = 2000
        /** Largest unpacked size accepted from an archive, bytes. */
        const val MAX_BYTES = 512L * 1024 * 1024
    }
}
