package org.ninecog.cognitive.hypergraph

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Serialisable copy of a [Hypergraph]'s content: every atom (id, type, name, truth value,
 * attention value) and every link (id, type, targets, strength), in insertion order.
 *
 * Cognitive tensors are not stored because they are derived from the atoms
 * ([Atom.toCognitiveTensor]); restoring the atoms restores them exactly. [formatVersion] is
 * checked on load so a future incompatible format is rejected instead of misread.
 */
@Serializable
data class HypergraphSnapshot(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val atoms: List<AtomRecord>,
    val links: List<LinkRecord>
) {
    /** The snapshot format this build writes and reads. */
    companion object {
        /** Version written by [HypergraphPersistence]; loading any other version fails. */
        const val CURRENT_FORMAT_VERSION: Int = 1
    }
}

/** Stored form of an [Atom]. */
@Serializable
data class AtomRecord(
    val id: String,
    val type: AtomType,
    val name: String,
    @SerialName("tv") val truthValue: TruthValueRecord,
    @SerialName("av") val attentionValue: AttentionValueRecord
) {
    /** The [Atom] this record describes. */
    fun toAtom(): Atom = Atom(
        id = id,
        type = type,
        name = name,
        truthValue = TruthValue(truthValue.strength, truthValue.confidence),
        attentionValue = AttentionValue(attentionValue.sti, attentionValue.lti)
    )

    /** Conversion from the in-memory form. */
    companion object {
        /** Record holding [atom]'s fields. */
        fun of(atom: Atom): AtomRecord = AtomRecord(
            id = atom.id,
            type = atom.type,
            name = atom.name,
            truthValue = TruthValueRecord(atom.truthValue.strength, atom.truthValue.confidence),
            attentionValue = AttentionValueRecord(atom.attentionValue.sti, atom.attentionValue.lti)
        )
    }
}

/** Stored form of a [TruthValue]. */
@Serializable
data class TruthValueRecord(
    val strength: Float,
    val confidence: Float
)

/** Stored form of an [AttentionValue]. */
@Serializable
data class AttentionValueRecord(
    val sti: Float,
    val lti: Float
)

/** Stored form of a [HyperLink]. */
@Serializable
data class LinkRecord(
    val id: String,
    val type: LinkType,
    val targets: List<String>,
    val strength: Float = 1.0f
) {
    /** The [HyperLink] this record describes (its constructor re-validates targets and strength). */
    fun toLink(): HyperLink = HyperLink(id = id, type = type, targets = targets, strength = strength)

    /** Conversion from the in-memory form. */
    companion object {
        /** Record holding [link]'s fields. */
        fun of(link: HyperLink): LinkRecord = LinkRecord(link.id, link.type, link.targets, link.strength)
    }
}

/**
 * Saves and loads [Hypergraph] content as JSON ([HypergraphSnapshot]) with kotlinx.serialization.
 *
 * Float values round-trip exactly (they are written in their shortest exact decimal form;
 * NaN and infinities are written as such).
 * Loading replaces the target graph's content: it is cleared first, then atoms are added before
 * links, so every link's targets exist when it is added.
 */
object HypergraphPersistence {

    private val json = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = false
        // Atoms can hold non-finite values (see CognitiveEngine.resetTensor); keep them as-is
        allowSpecialFloatingPointValues = true
    }

    /** Snapshot of [hypergraph]'s current atoms and links. */
    fun snapshot(hypergraph: Hypergraph): HypergraphSnapshot = HypergraphSnapshot(
        atoms = hypergraph.getAllAtoms().map(AtomRecord::of),
        links = hypergraph.getAllLinks().map(LinkRecord::of)
    )

    /**
     * Replace [hypergraph]'s content with [snapshot]'s. Throws IllegalArgumentException for an
     * unsupported format version, a duplicate atom id, or a link whose targets are not atoms of
     * the snapshot; the graph is left empty in that case.
     */
    fun restore(hypergraph: Hypergraph, snapshot: HypergraphSnapshot) {
        require(snapshot.formatVersion == HypergraphSnapshot.CURRENT_FORMAT_VERSION) {
            "unsupported hypergraph snapshot format ${snapshot.formatVersion}"
        }
        hypergraph.clear()
        try {
            snapshot.atoms.forEach { record ->
                require(hypergraph.addAtom(record.toAtom())) { "duplicate atom id ${record.id}" }
            }
            snapshot.links.forEach { record ->
                require(hypergraph.addLink(record.toLink())) {
                    "link ${record.id} targets atoms missing from the snapshot"
                }
            }
        } catch (e: IllegalArgumentException) {
            hypergraph.clear()
            throw e
        }
    }

    /** [snapshot] encoded as a JSON string. */
    fun encode(snapshot: HypergraphSnapshot): String =
        json.encodeToString(HypergraphSnapshot.serializer(), snapshot)

    /** Snapshot decoded from [text] (as written by [encode]). */
    fun decode(text: String): HypergraphSnapshot =
        json.decodeFromString(HypergraphSnapshot.serializer(), text)

    /** Write [hypergraph]'s snapshot as UTF-8 JSON to [output]; the stream is flushed, not closed. */
    fun save(hypergraph: Hypergraph, output: OutputStream) {
        output.write(encode(snapshot(hypergraph)).toByteArray(Charsets.UTF_8))
        output.flush()
    }

    /** Write [hypergraph]'s snapshot to [file], replacing it. */
    fun save(hypergraph: Hypergraph, file: File) {
        file.outputStream().use { save(hypergraph, it) }
    }

    /** Read a snapshot from [input] (read to the end, not closed) and restore it into [hypergraph]. */
    fun load(hypergraph: Hypergraph, input: InputStream) {
        restore(hypergraph, decode(input.readBytes().toString(Charsets.UTF_8)))
    }

    /** Read a snapshot from [file] and restore it into [hypergraph]. */
    fun load(hypergraph: Hypergraph, file: File) {
        file.inputStream().use { load(hypergraph, it) }
    }
}
