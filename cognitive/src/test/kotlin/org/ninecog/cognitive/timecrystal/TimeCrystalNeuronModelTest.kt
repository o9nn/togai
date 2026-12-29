package org.ninecog.cognitive.timecrystal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model builder against the output of the `time-crystal-neuron` skill's generator
 * (`generate_tcn_model.py --context "deep tree echo agent" --structure 3,4,3,3`), kept as test data
 * in `timecrystal/dte_tcn.json`.
 */
class TimeCrystalNeuronModelTest {

    private val referenceText: String =
        javaClass.getResourceAsStream("/timecrystal/dte_tcn.json")!!.readBytes().toString(Charsets.UTF_8)
    private val reference: JsonObject = Json.parseToJsonElement(referenceText).jsonObject
    private val model = TimeCrystalNeuronModel.build("deep tree echo agent", listOf(3, 4, 3, 3))

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun `builder reproduces the skill's domains, layers and components`() {
        assertEquals(reference.str("context"), model.context)
        assertEquals(reference.getValue("structure").jsonArray.map { it.jsonPrimitive.int }, model.structure)
        val refDomains = reference.getValue("domains").jsonArray.map { it.jsonObject }
        assertEquals(refDomains.map { it.str("name") }, model.domains.map { it.name })
        assertEquals(listOf("dendrite", "soma", "axon"), model.domains.map { it.name })
        refDomains.zip(model.domains).forEach { (refDomain, domain) ->
            val refLayers = refDomain.getValue("layers").jsonArray.map { it.jsonObject }
            assertEquals(refLayers.map { it.str("name") }, domain.layers.map { it.name })
            refLayers.zip(domain.layers).forEach { (refLayer, layer) ->
                val expected = refLayer.getValue("components").jsonArray.map { it.jsonObject }.map { c ->
                    listOf(c.str("abbreviation"), c.str("temporal_scale"), c.getValue("period").jsonPrimitive.double.toString(),
                        c.str("category"), c.str("context_mapping"))
                }
                val actual = layer.components.map { c ->
                    listOf(c.abbreviation, c.scale.key, c.periodSeconds.toString(), c.category, c.contextMapping)
                }
                assertEquals("${domain.name}/${layer.name}", expected, actual)
            }
        }
        assertEquals(
            mapOf("dendrite" to listOf(8, 9, 9, 9), "soma" to listOf(9, 9, 9, 8), "axon" to listOf(8, 8, 9, 9)),
            model.layerComponentCounts()
        )
    }

    @Test
    fun `cycle length is the exact LCM of the periods, 1716 s`() {
        assertEquals(1_716_000L, model.cycleLengthMs)
        assertEquals(reference.getValue("cycle_length").jsonPrimitive.double, model.cycleLengthSeconds, 0.0)
        assertEquals(TemporalScale.values().toList(), model.scales)
        model.scales.forEach { assertEquals(0L, model.cycleLengthMs % it.periodMs) }
    }

    @Test
    fun `name-keyed set lists match the skill's universal_sets and particular_sets`() {
        val names = { key: String -> reference.getValue(key).jsonArray.map { it.jsonPrimitive.content } }
        assertEquals(listOf("Bu", "Au", "Gl-S", "Me-Rh", "Fi-lo", "Ui-p"), model.universalSetNames)
        assertEquals(names("universal_sets"), model.universalSetNames)
        assertEquals(names("particular_sets"), model.particularSetNames)
        assertEquals(17, model.particularSetNames.size)
    }

    @Test
    fun `components are identified by abbreviation and scale, so no component is in both sets`() {
        val universal = model.universal.map { it.key }.toSet()
        val particular = model.particular.map { it.key }.toSet()
        assertTrue(universal.intersect(particular).isEmpty())
        assertEquals(model.components.size, universal.size + particular.size)
        assertEquals(26, model.components.size)
        assertEquals(
            listOf("Bu@ultra_slow", "Au@ultra_slow", "Gl-S@ultra_slow", "Me-Rh@slowest", "Fi-lo@slowest", "Ui-p@slowest"),
            model.universal.map { it.key.label }
        )
        assertEquals(20, particular.size)
        // The same abbreviation at two scales is two oscillators: Fi-lo is universal at 1 s and particular at 0.25 s
        assertTrue(ComponentKey("Fi-lo", TemporalScale.SLOWEST) in universal)
        assertTrue(ComponentKey("Fi-lo", TemporalScale.SLOW) in particular)
        assertTrue(ComponentKey("Ax", TemporalScale.ULTRA_FAST) in particular && ComponentKey("Ax", TemporalScale.FAST) in particular)
        // ...which the name-keyed lists (the skill's) cannot tell apart
        assertEquals(setOf("Fi-lo"), model.universalSetNames.toSet().intersect(model.particularSetNames.toSet()))
    }

    @Test
    fun `components carry names and functions from the component reference`() {
        val ais = model.components.first { it.abbreviation == "AIS[3]" }
        assertEquals("Axon initial segment", ais.name)
        assertEquals("Action potential initiation", ais.function)
        assertEquals("anatomic", ais.category)
        assertEquals(110, ais.periodMs)
        assertEquals("Glial-Synapse", model.components.first { it.abbreviation == "Gl-S" }.name)
    }

    @Test
    fun `the skill's JSON imports to the built model`() {
        assertEquals(model, TimeCrystalNeuronModel.fromJson(referenceText))
    }

    @Test
    fun `JSON export round-trips and keeps the skill's field names`() {
        val text = model.toJson()
        assertEquals(model, TimeCrystalNeuronModel.fromJson(text))
        val json = Json.parseToJsonElement(text).jsonObject
        assertEquals(setOf("context", "structure", "domains", "cycle_length", "universal_sets", "particular_sets"),
            reference.keys.intersect(json.keys))
        assertEquals(1716.0, json.getValue("cycle_length").jsonPrimitive.double, 0.0)
        assertEquals(1_716_000L, json.getValue("cycle_length_ms").jsonPrimitive.long)
        assertEquals(reference.getValue("universal_sets"), json.getValue("universal_sets"))
        assertEquals(reference.getValue("particular_sets"), json.getValue("particular_sets"))
        assertEquals(20, json.getValue("particular_components").jsonArray.size)
        val component = json.getValue("domains").jsonArray[0].jsonObject.getValue("layers").jsonArray[0].jsonObject
            .getValue("components").jsonArray[0].jsonObject
        assertEquals(setOf("name", "abbreviation", "temporal_scale", "period", "category", "context_mapping", "function"), component.keys)

        val other = TimeCrystalNeuronModel.build("financial markets", listOf(4, 2, 10, 1))
        assertEquals(listOf("domain_1", "domain_2", "domain_3", "domain_4"), other.domains.map { it.name })
        assertEquals("tick_data", other.components.first { it.key == ComponentKey("Ax", TemporalScale.ULTRA_FAST) }.contextMapping)
        assertEquals(other, TimeCrystalNeuronModel.fromJson(other.toJson()))
    }

    @Test
    fun `invalid structures and files are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { TimeCrystalNeuronModel.build(structure = listOf(3, 4, 3)) }
        assertThrows(IllegalArgumentException::class.java) { TimeCrystalNeuronModel.build(structure = listOf(3, 0, 3, 3)) }
        val badScale = referenceText.replaceFirst("\"ultra_fast\"", "\"hyper_fast\"")
        assertThrows(IllegalArgumentException::class.java) { TimeCrystalNeuronModel.fromJson(badScale) }
        val badPeriod = referenceText.replaceFirst("\"period\": 0.008", "\"period\": 0.009")
        assertFalse(badPeriod == referenceText)
        assertThrows(IllegalArgumentException::class.java) { TimeCrystalNeuronModel.fromJson(badPeriod) }
    }
}
