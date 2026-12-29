package org.ninecog.cognitive.timecrystal

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Identity of a time crystal component: its abbreviation **and** its temporal scale.
 *
 * The neuron of Nanobrain Fig 6.14 lists some abbreviations at more than one scale (`Ax` at 8 ms
 * and 26 ms, `Fi-lo` at 0.25 s and 1 s, `Li`, `Ac`, `Br`, ...). Each of those is a separate
 * oscillator with its own period, so a component is identified by the pair. The skill's generator
 * keys its universal/particular sets by abbreviation alone, which puts `Fi-lo` in both sets; keyed
 * by this pair, `Fi-lo@slowest` is universal and `Fi-lo@slow` is particular, and no component is in
 * both.
 */
data class ComponentKey(
    /** Abbreviation from Fig 6.14, e.g. `Fi-lo`. */
    val abbreviation: String,
    /** The scale it oscillates at. */
    val scale: TemporalScale
) {
    /** `abbreviation@scale`, e.g. `Fi-lo@slowest`. */
    val label: String get() = "$abbreviation@${scale.key}"

    /** Same as [label]. */
    override fun toString(): String = label
}

/** One component of a layer: an oscillator of the time crystal neuron at one temporal scale. */
data class Component(
    /** Abbreviation from Fig 6.14, e.g. `AIS[3]`. */
    val abbreviation: String,
    /** Full name (components.md), or the abbreviation when it has none. */
    val name: String,
    /** What it does in the neuron (components.md), or empty. */
    val function: String,
    /** The skill's category (feedback, rhythm, morphological, mechanical, anatomic, junction, other). */
    val category: String,
    /** The scale it oscillates at. */
    val scale: TemporalScale,
    /** What it stands for in the model's context (the skill's context mapping). */
    val contextMapping: String
) {
    /** Identity of this component (abbreviation and scale). */
    val key: ComponentKey get() = ComponentKey(abbreviation, scale)

    /** Oscillation period in milliseconds. */
    val periodMs: Int get() = scale.periodMs

    /** Oscillation period in seconds. */
    val periodSeconds: Double get() = scale.periodSeconds
}

/** A functional layer: the components of its temporal scales, in order. */
data class Layer(
    /** Layer name, `layer_1` ... */
    val name: String,
    /** Components of the layer's scales; a component may recur in several layers. */
    val components: List<Component>
)

/** A spatial domain of the neuron (dendrite, soma, axon) with its layers. */
data class Domain(
    /** Domain name. */
    val name: String,
    /** The domain's layers. */
    val layers: List<Layer>
)

/**
 * A time crystal generalized neuron model `Neuron [a,b,c,d]` (Nanobrain Fig 6.14, built as the
 * `time-crystal-neuron` skill builds it): [a] spatial domains, each with [b] layers, each layer
 * covering [c] consecutive temporal scales with up to [d] components per scale.
 *
 * Derived structure:
 * - [components]: the distinct oscillators, one per [ComponentKey] (abbreviation and scale);
 * - [cycleLengthMs]: the exact least common multiple of the periods in the model, the time after
 *   which every uncoupled oscillator is back at its starting phase (1716 s for `[3,4,3,3]`);
 * - [universal] / [particular]: the sys-n universal sets (slow oscillators, period >= 0.5 s, the
 *   global state) and particular sets (faster ones, local processing), keyed by component identity.
 *
 * [build] reproduces the skill's selection; [toJson] / [fromJson] read and write the skill's JSON
 * format (`dte_tcn.json`).
 */
data class TimeCrystalNeuronModel(
    /** Application context, e.g. `deep tree echo agent`. */
    val context: String,
    /** `[a, b, c, d]`. */
    val structure: List<Int>,
    /** The spatial domains. */
    val domains: List<Domain>
) {
    init {
        require(structure.size == 4) { "structure must be [a,b,c,d], got $structure" }
    }

    /** Domains (a). */
    val a: Int get() = structure[0]

    /** Layers per domain (b). */
    val b: Int get() = structure[1]

    /** Temporal scales per layer (c). */
    val c: Int get() = structure[2]

    /** Components per scale (d). */
    val d: Int get() = structure[3]

    /** The distinct components (one per abbreviation and scale), in order of first appearance. */
    val components: List<Component> by lazy {
        domains.flatMap { it.layers }.flatMap { it.components }.distinctBy { it.key }
    }

    /** The temporal scales present in the model, fastest first. */
    val scales: List<TemporalScale> by lazy { components.map { it.scale }.distinct().sortedBy { it.periodMs } }

    /** Least common multiple of the model's periods in milliseconds (0 for an empty model). */
    val cycleLengthMs: Long by lazy { scales.map { it.periodMs.toLong() }.fold(0L) { acc, p -> if (acc == 0L) p else lcm(acc, p) } }

    /** [cycleLengthMs] in seconds. */
    val cycleLengthSeconds: Double get() = cycleLengthMs / 1000.0

    /** sys-n universal sets: components with a period of at least 0.5 s. */
    val universal: List<Component> by lazy { components.filter { it.scale.isUniversal } }

    /** sys-n particular sets: components faster than 0.5 s. */
    val particular: List<Component> by lazy { components.filterNot { it.scale.isUniversal } }

    /**
     * Abbreviations of [universal], de-duplicated: the skill's `universal_sets` list. Being keyed by
     * abbreviation, it can share names with [particularSetNames] (`Fi-lo`); [universal] cannot.
     */
    val universalSetNames: List<String> get() = universal.map { it.abbreviation }.distinct()

    /** Abbreviations of [particular], de-duplicated: the skill's `particular_sets` list. */
    val particularSetNames: List<String> get() = particular.map { it.abbreviation }.distinct()

    /** Number of components per domain and layer, e.g. `{dendrite: [8, 9, 9, 9], ...}`. */
    fun layerComponentCounts(): Map<String, List<Int>> =
        domains.associate { domain -> domain.name to domain.layers.map { it.components.size } }

    /**
     * This model in the skill's JSON format (`context`, `structure`, `domains` with `layers` and
     * `components` (`name`, `abbreviation`, `temporal_scale`, `period`, `category`,
     * `context_mapping`), `cycle_length` in seconds, `universal_sets`, `particular_sets`), plus
     * `function` per component and `cycle_length_ms`, `universal_components` and
     * `particular_components` keyed by abbreviation and scale. The skill's readers ignore the extras.
     */
    fun toJson(): String = JSON.encodeToString(ModelJson.serializer(), ModelJson(
        context = context,
        structure = structure,
        domains = domains.map { domain ->
            DomainJson(domain.name, domain.layers.map { layer ->
                LayerJson(layer.name, layer.components.map { c ->
                    ComponentJson(c.name, c.abbreviation, c.scale.key, c.periodSeconds, c.category, c.contextMapping, c.function)
                })
            })
        },
        cycleLength = cycleLengthSeconds,
        universalSets = universalSetNames,
        particularSets = particularSetNames,
        cycleLengthMs = cycleLengthMs,
        universalComponents = universal.map { KeyJson(it.abbreviation, it.scale.key) },
        particularComponents = particular.map { KeyJson(it.abbreviation, it.scale.key) }
    ))

    /** Building, reading and defaults. */
    companion object {
        /** Context of the app's neuron. */
        const val DEFAULT_CONTEXT: String = "deep tree echo agent"

        /** Structure of the app's neuron: `Neuron [3,4,3,3]`. */
        val DEFAULT_STRUCTURE: List<Int> = listOf(3, 4, 3, 3)

        private val JSON = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

        /**
         * Build `Neuron [a,b,c,d]` for [context] with the skill's selection (`build_model` in
         * `generate_tcn_model.py`): domains `dendrite`, `soma`, `axon` (or `domain_1` ... when a > 3);
         * layer `l` of domain `i` covers the `c` scales starting at index `(i*b + l) mod 9` of
         * [TemporalScale] (wrapping around), and takes the first `d` components the catalog lists for
         * each scale (fewer when the scale has fewer).
         */
        fun build(context: String = DEFAULT_CONTEXT, structure: List<Int> = DEFAULT_STRUCTURE): TimeCrystalNeuronModel {
            require(structure.size == 4) { "structure must be [a,b,c,d], got $structure" }
            require(structure.all { it >= 1 }) { "every entry of the structure must be at least 1, got $structure" }
            val (a, b, c, d) = structure
            val scales = TemporalScale.values()
            val domainNames = if (a <= 3) listOf("dendrite", "soma", "axon").take(a) else (1..a).map { "domain_$it" }
            val domains = domainNames.mapIndexed { domainIndex, domainName ->
                Domain(domainName, (0 until b).map { layerIndex ->
                    val offset = (domainIndex * b + layerIndex) % scales.size
                    val layerScales = (0 until c).map { scales[(offset + it) % scales.size] }
                    Layer("layer_${layerIndex + 1}", layerScales.flatMap { scale ->
                        ComponentCatalog.scaleComponents.getValue(scale).take(d).map { abbreviation ->
                            component(context, abbreviation, scale)
                        }
                    })
                })
            }
            return TimeCrystalNeuronModel(context, structure, domains)
        }

        /**
         * Read a model in the skill's JSON format (as written by `generate_tcn_model.py --output`
         * or by [toJson]). Names and functions come from the catalog where it describes the
         * abbreviation; the universal/particular sets and the cycle length are recomputed from the
         * components (the file's name-keyed lists are not identities).
         *
         * @throws IllegalArgumentException for an unknown temporal scale, or a period that does not
         *   match its scale.
         */
        fun fromJson(text: String): TimeCrystalNeuronModel {
            val dto = JSON.decodeFromString(ModelJson.serializer(), text)
            val domains = dto.domains.map { domain ->
                Domain(domain.name, domain.layers.map { layer ->
                    Layer(layer.name, layer.components.map { c ->
                        val scale = TemporalScale.fromKey(c.temporalScale)
                        require(kotlin.math.abs(c.period - scale.periodSeconds) < 1e-9) {
                            "${c.abbreviation}: period ${c.period} s does not match scale ${scale.key} (${scale.periodSeconds} s)"
                        }
                        val info = ComponentCatalog.info(c.abbreviation)
                        Component(
                            abbreviation = c.abbreviation,
                            name = info?.fullName ?: c.name,
                            function = info?.function ?: c.function,
                            category = c.category,
                            scale = scale,
                            contextMapping = c.contextMapping ?: ComponentCatalog.contextMapping(dto.context, scale, c.abbreviation)
                        )
                    })
                })
            }
            return TimeCrystalNeuronModel(dto.context, dto.structure, domains)
        }

        private fun component(context: String, abbreviation: String, scale: TemporalScale): Component {
            val info = ComponentCatalog.info(abbreviation)
            return Component(
                abbreviation = abbreviation,
                name = info?.fullName ?: abbreviation,
                function = info?.function ?: "",
                category = ComponentCatalog.category(abbreviation),
                scale = scale,
                contextMapping = ComponentCatalog.contextMapping(context, scale, abbreviation)
            )
        }

        private tailrec fun gcd(x: Long, y: Long): Long = if (y == 0L) x else gcd(y, x % y)

        private fun lcm(x: Long, y: Long): Long = x / gcd(x, y) * y
    }
}

// ---- JSON format of the time-crystal-neuron skill (dte_tcn.json), with optional extras ----

@Serializable
internal data class ComponentJson(
    val name: String,
    val abbreviation: String,
    @SerialName("temporal_scale") val temporalScale: String,
    val period: Double,
    val category: String = "other",
    @SerialName("context_mapping") val contextMapping: String? = null,
    val function: String = ""
)

@Serializable
internal data class LayerJson(val name: String, val components: List<ComponentJson> = emptyList())

@Serializable
internal data class DomainJson(val name: String, val layers: List<LayerJson> = emptyList())

@Serializable
internal data class KeyJson(val abbreviation: String, @SerialName("temporal_scale") val temporalScale: String)

@Serializable
internal data class ModelJson(
    val context: String,
    val structure: List<Int>,
    val domains: List<DomainJson> = emptyList(),
    @SerialName("cycle_length") val cycleLength: Double = 0.0,
    @SerialName("universal_sets") val universalSets: List<String> = emptyList(),
    @SerialName("particular_sets") val particularSets: List<String> = emptyList(),
    @SerialName("cycle_length_ms") val cycleLengthMs: Long? = null,
    @SerialName("universal_components") val universalComponents: List<KeyJson> = emptyList(),
    @SerialName("particular_components") val particularComponents: List<KeyJson> = emptyList()
)
