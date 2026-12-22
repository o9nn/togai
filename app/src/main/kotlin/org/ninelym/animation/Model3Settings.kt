package org.ninelym.animation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File

/** A Live2D file format error: names the file and what is wrong with it. */
class Live2DFormatException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** One motion entry of a `.model3.json` motion group. */
data class MotionReference(
    /** Path of the `.motion3.json` file, relative to the model directory. */
    val file: String,
    /** Fade-in time overriding the motion file's, seconds; null to use the file's. */
    val fadeInSeconds: Float? = null,
    /** Fade-out time overriding the motion file's, seconds; null to use the file's. */
    val fadeOutSeconds: Float? = null,
    /** Sound file played with the motion, relative to the model directory, if any. */
    val sound: String? = null
)

/** One named expression of a `.model3.json`. */
data class ExpressionReference(
    /** Expression name (e.g. `f01` or `happy`). */
    val name: String,
    /** Path of the `.exp3.json` file, relative to the model directory. */
    val file: String
)

/** A touchable area: a drawable whose vertex bounds are hit-tested. */
data class HitArea(
    /** Id of the drawable (art mesh) whose bounds form the area. */
    val drawableId: String,
    /** Name the app refers to the area by (e.g. `Head`, `Body`). */
    val name: String
)

/**
 * The contents of a `.model3.json` file: which files make up a Live2D model and how the model's
 * parameters are grouped.
 *
 * Parse with [parse]. All file paths are relative to the directory of the `.model3.json` file
 * ([resolve] makes them absolute).
 */
data class Model3Settings(
    /** File format version (3 for Cubism 3 and later). */
    val version: Int,
    /** The `.moc3` file. */
    val moc: String,
    /** Texture images, in texture-index order. */
    val textures: List<String>,
    /** The `.physics3.json` file, if the model has physics. */
    val physics: String? = null,
    /** The `.pose3.json` file, if the model has a pose. */
    val pose: String? = null,
    /** The `.cdi3.json` display-info file, if any (names of parameters and parts). */
    val displayInfo: String? = null,
    /** Expressions, in file order. */
    val expressions: List<ExpressionReference> = emptyList(),
    /** Motion groups (e.g. `Idle`, `TapBody`) and their motions, in file order. */
    val motionGroups: Map<String, List<MotionReference>> = emptyMap(),
    /** Parameter ids of the `EyeBlink` group (closed by automatic blinking). */
    val eyeBlinkParameterIds: List<String> = emptyList(),
    /** Parameter ids of the `LipSync` group (opened by the speech level). */
    val lipSyncParameterIds: List<String> = emptyList(),
    /** Touchable areas. */
    val hitAreas: List<HitArea> = emptyList(),
    /** The optional `Layout` block (keys such as `CenterX`, `Y`, `Width`, `Height`). */
    val layout: Map<String, Float> = emptyMap()
) {
    /** [path] (one of the relative paths above) resolved against the model directory [modelDir]. */
    fun resolve(modelDir: File, path: String): File = File(modelDir, path.replace('\\', '/'))

    /** Every file the model refers to (moc, textures, motions, expressions, physics, pose, display info). */
    fun referencedFiles(): List<String> = buildList {
        add(moc)
        addAll(textures)
        physics?.let { add(it) }
        pose?.let { add(it) }
        displayInfo?.let { add(it) }
        expressions.forEach { add(it.file) }
        motionGroups.values.forEach { group -> group.forEach { motion -> add(motion.file); motion.sound?.let { add(it) } } }
    }

    companion object {
        /** File name suffix of model settings files. */
        const val SUFFIX = ".model3.json"

        private val json = Json { isLenient = true }

        /**
         * Parses the text of a `.model3.json` file; [fileName] names it in error messages.
         * @throws Live2DFormatException when the JSON is malformed or required entries are missing
         */
        fun parse(text: String, fileName: String = "model3.json"): Model3Settings {
            val root = parseObject(text, fileName)
            val refs = root.obj("FileReferences", fileName)
                ?: throw Live2DFormatException("$fileName has no FileReferences")
            val moc = refs.string("Moc", fileName)?.takeIf { it.isNotBlank() }
                ?: throw Live2DFormatException("$fileName does not name its .moc3 file (FileReferences.Moc)")
            val textures = refs.array("Textures", fileName)?.mapIndexed { i, e ->
                (e as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw Live2DFormatException("$fileName: FileReferences.Textures[$i] is not a file name")
            } ?: emptyList()
            val expressions = refs.array("Expressions", fileName)?.mapIndexed { i, e ->
                val o = e as? JsonObject ?: throw Live2DFormatException("$fileName: Expressions[$i] is not an object")
                ExpressionReference(
                    name = o.string("Name", fileName) ?: throw Live2DFormatException("$fileName: Expressions[$i] has no Name"),
                    file = o.string("File", fileName) ?: throw Live2DFormatException("$fileName: Expressions[$i] has no File")
                )
            } ?: emptyList()
            val motions = LinkedHashMap<String, List<MotionReference>>()
            refs.obj("Motions", fileName)?.forEach { (group, entries) ->
                val list = entries as? JsonArray ?: throw Live2DFormatException("$fileName: motion group $group is not a list")
                motions[group] = list.mapIndexed { i, e ->
                    val o = e as? JsonObject ?: throw Live2DFormatException("$fileName: motion $group[$i] is not an object")
                    MotionReference(
                        file = o.string("File", fileName) ?: throw Live2DFormatException("$fileName: motion $group[$i] has no File"),
                        fadeInSeconds = o.float("FadeInTime", fileName),
                        fadeOutSeconds = o.float("FadeOutTime", fileName),
                        sound = o.string("Sound", fileName)?.takeIf { it.isNotBlank() }
                    )
                }
            }
            val groups = root.array("Groups", fileName).orEmpty().mapIndexed { i, e ->
                val o = e as? JsonObject ?: throw Live2DFormatException("$fileName: Groups[$i] is not an object")
                val ids = o.array("Ids", fileName).orEmpty().map { (it as? JsonPrimitive)?.content ?: "" }.filter { it.isNotEmpty() }
                Triple(o.string("Target", fileName) ?: "Parameter", o.string("Name", fileName) ?: "", ids)
            }
            fun group(name: String) = groups.filter { it.first == "Parameter" && it.second == name }.flatMap { it.third }.distinct()
            val hitAreas = root.array("HitAreas", fileName).orEmpty().mapIndexed { i, e ->
                val o = e as? JsonObject ?: throw Live2DFormatException("$fileName: HitAreas[$i] is not an object")
                HitArea(
                    drawableId = o.string("Id", fileName) ?: throw Live2DFormatException("$fileName: HitAreas[$i] has no Id"),
                    name = o.string("Name", fileName) ?: o.string("Id", fileName)!!
                )
            }
            val layout = root.obj("Layout", fileName)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.floatOrNull?.let { k to it } }?.toMap()
                ?: emptyMap()
            return Model3Settings(
                version = root.int("Version", fileName) ?: 3,
                moc = moc,
                textures = textures,
                physics = refs.string("Physics", fileName)?.takeIf { it.isNotBlank() },
                pose = refs.string("Pose", fileName)?.takeIf { it.isNotBlank() },
                displayInfo = refs.string("DisplayInfo", fileName)?.takeIf { it.isNotBlank() },
                expressions = expressions,
                motionGroups = motions,
                eyeBlinkParameterIds = group("EyeBlink"),
                lipSyncParameterIds = group("LipSync"),
                hitAreas = hitAreas,
                layout = layout
            )
        }

        /** Parses the `.model3.json` [file]. */
        fun load(file: File): Model3Settings {
            if (!file.isFile) throw Live2DFormatException("Model settings file ${file.name} does not exist")
            return parse(file.readText(), file.name)
        }

        internal fun parseObject(text: String, fileName: String): JsonObject {
            val element = try {
                json.parseToJsonElement(text.removePrefix("\uFEFF"))
            } catch (e: Exception) {
                throw Live2DFormatException("$fileName is not valid JSON: ${e.message}", e)
            }
            return element as? JsonObject ?: throw Live2DFormatException("$fileName does not contain a JSON object")
        }
    }
}

// Small typed accessors for the Live2D JSON formats; each names the file and key in its error.

internal fun JsonObject.member(key: String): JsonElement? = this[key]?.takeIf { it !is JsonNull }

internal fun JsonObject.obj(key: String, file: String): JsonObject? = member(key)?.let {
    it as? JsonObject ?: throw Live2DFormatException("$file: $key is not an object")
}

internal fun JsonObject.array(key: String, file: String): JsonArray? = member(key)?.let {
    it as? JsonArray ?: throw Live2DFormatException("$file: $key is not a list")
}

internal fun JsonObject.string(key: String, file: String): String? = member(key)?.let {
    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw Live2DFormatException("$file: $key is not text")
}

internal fun JsonObject.float(key: String, file: String): Float? = member(key)?.let {
    (it as? JsonPrimitive)?.floatOrNull ?: throw Live2DFormatException("$file: $key is not a number")
}

internal fun JsonObject.int(key: String, file: String): Int? = member(key)?.let {
    (it as? JsonPrimitive)?.let { p -> p.intOrNull ?: p.floatOrNull?.toInt() } ?: throw Live2DFormatException("$file: $key is not a number")
}

internal fun JsonObject.bool(key: String, file: String): Boolean? = member(key)?.let {
    (it as? JsonPrimitive)?.booleanOrNull ?: throw Live2DFormatException("$file: $key is not true/false")
}
