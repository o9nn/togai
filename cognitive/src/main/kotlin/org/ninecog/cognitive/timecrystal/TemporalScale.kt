package org.ninecog.cognitive.timecrystal

/**
 * The nine temporal scales of the generalized time crystal neuron (Nanobrain, Fig 6.14), from the
 * 8 ms protein dynamics to the 1 s global rhythm. [key] and [periodMs] are the names and periods
 * of the `time-crystal-neuron` skill (`TEMPORAL_SCALES` in `generate_tcn_model.py`), in the same
 * order; that order is what the model builder walks through.
 *
 * Periods are kept as whole milliseconds so that the cycle length of a model (the least common
 * multiple of its periods) is exact.
 */
enum class TemporalScale(
    /** Name used by the skill and in the JSON model, e.g. `ultra_fast`. */
    val key: String,
    /** Oscillation period in milliseconds. */
    val periodMs: Int,
    /** Display name, e.g. `Ultra-fast`. */
    val label: String,
    /** What oscillates at this scale in the neuron (from the skill's theory reference). */
    val role: String
) {
    /** 8 ms: protein dynamics. */
    ULTRA_FAST("ultra_fast", 8, "Ultra-fast", "Protein dynamics"),

    /** 26 ms: ion channel gating. */
    FAST("fast", 26, "Fast", "Ion channel gating"),

    /** 52 ms: membrane dynamics. */
    MEDIUM_FAST("medium_fast", 52, "Medium-fast", "Membrane dynamics"),

    /** 0.11 s: axon initial segment. */
    MEDIUM("medium", 110, "Medium", "Axon initial segment"),

    /** 0.16 s: dendritic integration. */
    MEDIUM_SLOW("medium_slow", 160, "Medium-slow", "Dendritic integration"),

    /** 0.25 s: synaptic plasticity. */
    SLOW("slow", 250, "Slow", "Synaptic plasticity"),

    /** 0.33 s: soma processing. */
    VERY_SLOW("very_slow", 330, "Very-slow", "Soma processing"),

    /** 0.5 s: network synchronization (the fastest universal scale). */
    ULTRA_SLOW("ultra_slow", 500, "Ultra-slow", "Network synchronization"),

    /** 1 s: global rhythm. */
    SLOWEST("slowest", 1000, "Slowest", "Global rhythm");

    /** Period in seconds. */
    val periodSeconds: Double get() = periodMs / 1000.0

    /**
     * Whether components at this scale belong to the sys-n universal sets (slow oscillators,
     * period >= [UNIVERSAL_THRESHOLD_MS]); faster ones form the particular sets.
     */
    val isUniversal: Boolean get() = periodMs >= UNIVERSAL_THRESHOLD_MS

    /** Lookup by [key]. */
    companion object {
        /** Scales with a period of at least this many milliseconds are universal (sys-n). */
        const val UNIVERSAL_THRESHOLD_MS: Int = 500

        /** The scale named [key] (e.g. `very_slow`). @throws IllegalArgumentException for an unknown key. */
        fun fromKey(key: String): TemporalScale =
            values().firstOrNull { it.key == key } ?: throw IllegalArgumentException("unknown temporal scale '$key'")
    }
}

/**
 * Full name and function of a component abbreviation, from the skill's `references/components.md`.
 */
data class ComponentInfo(
    /** Full name, e.g. `Axon initial segment`. */
    val fullName: String,
    /** What it does in the neuron, e.g. `Action potential initiation`. */
    val function: String
)

/**
 * The component tables of the `time-crystal-neuron` skill: which components oscillate at each
 * temporal scale ([scaleComponents], in the skill's order, which decides what the builder picks),
 * their categories ([category], the skill's `COMPONENT_CATEGORIES`), their full names and functions
 * ([info], `components.md`) and the skill's context mappings ([contextMapping]).
 */
object ComponentCatalog {

    /** Components at each scale, in the order the skill lists them (`SCALE_COMPONENTS`). */
    val scaleComponents: Map<TemporalScale, List<String>> = linkedMapOf(
        TemporalScale.ULTRA_FAST to listOf("Ax", "Pr-Ch(3)"),
        TemporalScale.FAST to listOf("Io-Ch", "Li", "Ax"),
        TemporalScale.MEDIUM_FAST to listOf("Me", "Ac", "Li"),
        TemporalScale.MEDIUM to listOf("AIS[3]", "An-n", "En-re-Mi", "P-As", "An"),
        TemporalScale.MEDIUM_SLOW to listOf("Ch-Co", "Ac", "Se-n", "Br", "PNN"),
        TemporalScale.SLOW to listOf("Ca", "Mu-p", "Fi-lo", "Ax-d", "Ax-s", "Ax-s-d", "Sn-cl-co"),
        TemporalScale.VERY_SLOW to listOf(
            "Rh", "Ep", "Io", "Mi-fm", "A", "Jn", "Soma", "β-sp-A", "Fi-fe", "Mo-n", "Mu-in", "Br", "Li"
        ),
        TemporalScale.ULTRA_SLOW to listOf("Bu", "Au", "Gl-S", "Nt", "El", "Ax-s-d", "Jn", "Gl"),
        TemporalScale.SLOWEST to listOf(
            "Me-Rh", "Fi-lo", "Ui-p", "Bi", "Bu", "Gl-S", "Ax-Ax-d", "Io", "Mo-n", "G", "P-As", "El", "Nt", "Ax-d", "Ac", "Sy-c"
        )
    )

    /** Category → abbreviations, as in the skill (`COMPONENT_CATEGORIES`); first match wins. */
    val categories: Map<String, List<String>> = linkedMapOf(
        "feedback" to listOf("Fi-lo", "Fi-fe", "Mi-fm", "β-sp-A", "A"),
        "rhythm" to listOf("Rh", "Io", "Ep", "Me-Rh"),
        "morphological" to listOf("Ca", "Bi", "Py", "Ui-p", "Mu-p"),
        "mechanical" to listOf("Au", "Bu", "Ch-Co"),
        "anatomic" to listOf(
            "AIS[3]", "Mu-in", "Mo-n", "Se-n", "An-n", "En-re-Mi", "P-As", "PNN", "G", "Br", "Li", "Ax", "Ac", "Me", "Io-Ch", "Pr-Ch(3)"
        ),
        "junction" to listOf("Ax-d", "Ax-s", "Ax-Ax-d", "Ax-x", "El", "GlS", "Gl", "Sy-c", "Sn-cl-co", "Nt")
    )

    private val infos: Map<String, ComponentInfo> = mapOf(
        "Fi-lo" to ComponentInfo("Feedback loop", "Primary feedback mechanism"),
        "Fi-fe" to ComponentInfo("Filamentary feedback", "Cytoskeletal feedback"),
        "Mi-fm" to ComponentInfo("Microtubule-Neurofilament network", "Structural feedback"),
        "β-sp-A" to ComponentInfo("β-spectrin actin network", "Membrane-cytoskeleton coupling"),
        "A" to ComponentInfo("Ankyrin & ordered proteins", "Membrane anchoring"),
        "Rh" to ComponentInfo("Rhythm", "Oscillatory timing"),
        "Io" to ComponentInfo("Ionic", "Ion-based signaling"),
        "Ep" to ComponentInfo("Electrical polarization", "Membrane potential"),
        "Me-Rh" to ComponentInfo("Mechanical rhythm", "Mechanical oscillations"),
        "Ca" to ComponentInfo("Cavity type", "Hollow structure"),
        "Bi" to ComponentInfo("Bipolar", "Two main processes"),
        "Py" to ComponentInfo("Pyramidal", "Triangular soma"),
        "Ui-p" to ComponentInfo("Unipolar", "Single process"),
        "Mu-p" to ComponentInfo("Multipolar", "Multiple processes"),
        "Au" to ComponentInfo("Automic", "Self-regulating"),
        "Bu" to ComponentInfo("Mechanical Thrust", "Force generation"),
        "Ch-Co" to ComponentInfo("Fractal geometry", "Self-similar structure"),
        "AIS[3]" to ComponentInfo("Axon initial segment", "Action potential initiation"),
        "Mu-in" to ComponentInfo("Multipolar neuron", "Integration neuron"),
        "Mo-n" to ComponentInfo("Motor neuron", "Efferent signaling"),
        "Se-n" to ComponentInfo("Sensory neuron", "Afferent signaling"),
        "An-n" to ComponentInfo("Anaxonic neuron", "Local processing"),
        "En-re-Mi" to ComponentInfo("Endoplasmic reticulum–Mitochondria", "Energy/calcium"),
        "P-As" to ComponentInfo("PNN-Astrocyte", "Glial support"),
        "PNN" to ComponentInfo("Peri-neural network", "Extracellular matrix"),
        "G" to ComponentInfo("Golgi body, Lysosome", "Processing/degradation"),
        "Br" to ComponentInfo("Branch", "Dendritic/axonal branching"),
        "Li" to ComponentInfo("Lipid bilayer", "Membrane structure"),
        "Ax" to ComponentInfo("Axonal", "Signal transmission"),
        "Ac" to ComponentInfo("Actin-microtubule antenna", "Sensory/structural"),
        "Me" to ComponentInfo("Membrane", "Boundary/signaling"),
        "Io-Ch" to ComponentInfo("Ion channel-GR", "Gated ion flow"),
        "Pr-Ch(3)" to ComponentInfo("Protein channel", "Sheet, tear drop, wires"),
        "Ax-d" to ComponentInfo("Axo-dendrite", "Axon to dendrite"),
        "Ax-s" to ComponentInfo("Axo-spino dendrite", "Axon to spine"),
        "Ax-Ax-d" to ComponentInfo("Axo-axo-dendrite", "Axon to axon to dendrite"),
        "Ax-x" to ComponentInfo("Axo-somatic", "Axon to cell body"),
        "El" to ComponentInfo("Electrical", "Gap junction"),
        // The scale table writes "Gl-S", the junction table "GlS": the same tripartite synapse
        "GlS" to ComponentInfo("Glial-Synapse", "Tripartite synapse"),
        "Gl-S" to ComponentInfo("Glial-Synapse", "Tripartite synapse"),
        "Gl" to ComponentInfo("Spiral Glial cell", "Glial wrapping"),
        "Sy-c" to ComponentInfo("Synaptic cleft", "Chemical synapse"),
        "Sn-cl-co" to ComponentInfo("SNARE-clathrin complex", "Vesicle machinery"),
        "Nt" to ComponentInfo("Neuro-Glial-transmitter", "Signaling molecule"),
        // Group headings of components.md that also appear as scale components
        "An" to ComponentInfo("Anatomic", "Anatomic component group"),
        "Jn" to ComponentInfo("Junction", "Junction group"),
        "Soma" to ComponentInfo("Soma", "Cell body")
    )

    /**
     * The skill's category of [abbreviation]: the first category listing it exactly, else `other`
     * (so `Gl-S`, which the category table spells `GlS`, is `other`, as in the skill's output).
     */
    fun category(abbreviation: String): String =
        categories.entries.firstOrNull { abbreviation in it.value }?.key ?: "other"

    /** Full name and function of [abbreviation], or null when components.md does not describe it (e.g. `Ax-s-d`). */
    fun info(abbreviation: String): ComponentInfo? = infos[abbreviation]

    private val mappings: Map<String, Map<TemporalScale, Map<String, String>>> = mapOf(
        "language" to mapOf(
            TemporalScale.ULTRA_FAST to mapOf("Ax" to "character_encoding", "Pr-Ch(3)" to "byte_stream"),
            TemporalScale.FAST to mapOf("Io-Ch" to "token_boundary", "Li" to "embedding_layer"),
            TemporalScale.MEDIUM_FAST to mapOf("Me" to "token_embedding", "Ac" to "positional_encoding"),
            TemporalScale.MEDIUM to mapOf("AIS[3]" to "attention_head", "An-n" to "local_context"),
            TemporalScale.MEDIUM_SLOW to mapOf("PNN" to "phrase_structure", "Br" to "syntax_tree"),
            TemporalScale.SLOW to mapOf("Fi-lo" to "semantic_feedback", "Ax-d" to "cross_attention"),
            TemporalScale.VERY_SLOW to mapOf("Soma" to "sentence_repr", "Rh" to "discourse_rhythm"),
            TemporalScale.ULTRA_SLOW to mapOf("Nt" to "context_signal", "El" to "skip_connection"),
            TemporalScale.SLOWEST to mapOf("Me-Rh" to "document_context", "Bi" to "bidirectional")
        ),
        "financial" to mapOf(
            TemporalScale.ULTRA_FAST to mapOf("Ax" to "tick_data", "Pr-Ch(3)" to "order_flow"),
            TemporalScale.FAST to mapOf("Io-Ch" to "bid_ask_spread", "Li" to "price_level"),
            TemporalScale.MEDIUM_FAST to mapOf("Me" to "candle_data", "Ac" to "volume_profile"),
            TemporalScale.MEDIUM to mapOf("AIS[3]" to "signal_generation", "An-n" to "local_trend"),
            TemporalScale.MEDIUM_SLOW to mapOf("PNN" to "support_resistance", "Br" to "pattern_branch"),
            TemporalScale.SLOW to mapOf("Fi-lo" to "risk_feedback", "Ax-d" to "correlation"),
            TemporalScale.VERY_SLOW to mapOf("Soma" to "position_state", "Rh" to "volatility_cycle"),
            TemporalScale.ULTRA_SLOW to mapOf("Nt" to "market_signal", "El" to "arbitrage_link"),
            TemporalScale.SLOWEST to mapOf("Me-Rh" to "trend_cycle", "Bi" to "long_short")
        ),
        "audio" to mapOf(
            TemporalScale.ULTRA_FAST to mapOf("Ax" to "sample_data", "Pr-Ch(3)" to "waveform"),
            TemporalScale.FAST to mapOf("Io-Ch" to "frequency_bin", "Li" to "spectral_layer"),
            TemporalScale.MEDIUM_FAST to mapOf("Me" to "frame_data", "Ac" to "mel_feature"),
            TemporalScale.MEDIUM to mapOf("AIS[3]" to "onset_detection", "An-n" to "local_pitch"),
            TemporalScale.MEDIUM_SLOW to mapOf("PNN" to "note_structure", "Br" to "harmonic_branch"),
            TemporalScale.SLOW to mapOf("Fi-lo" to "tempo_feedback", "Ax-d" to "chord_progression"),
            TemporalScale.VERY_SLOW to mapOf("Soma" to "phrase_repr", "Rh" to "beat_rhythm"),
            TemporalScale.ULTRA_SLOW to mapOf("Nt" to "section_signal", "El" to "transition"),
            TemporalScale.SLOWEST to mapOf("Me-Rh" to "song_structure", "Bi" to "verse_chorus")
        )
    )

    /**
     * The skill's context mapping of a component: a named analogue when [context] mentions one of
     * the skill's example domains (language, financial, audio) and it lists one for this component,
     * else `<context>_<abbreviation>`.
     */
    fun contextMapping(context: String, scale: TemporalScale, abbreviation: String): String {
        val lower = context.lowercase()
        val domain = mappings.entries.firstOrNull { it.key in lower } ?: return "${context}_$abbreviation"
        return domain.value[scale]?.get(abbreviation) ?: "${context}_$abbreviation"
    }
}
