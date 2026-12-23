package io.activeledger.sdk.json

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Object key order, against the published vectors.
 *
 * JSON.stringify writes keys that are array indexes first, in ascending
 * numeric order, then the rest in insertion order. The ledger verifies
 * against a re-stringified $tx, so a port that keeps plain insertion order
 * signs bytes the ledger never sees whenever an object has an integer-like
 * key after another key.
 */
class KeyOrderTest {

    private val vectors: List<Triple<String, JsonElement, String>> by lazy {
        val json = javaClass.getResourceAsStream("/key-order-vectors.json")!!.bufferedReader().readText()
        JsonParser.parseString(json).asJsonObject.getAsJsonArray("vectors").map {
            val o = it.asJsonObject
            Triple(o["name"].asString, o["input"], o["expected"].asString)
        }
    }

    /**
     * Reads the vector input form: an object is {"object": [[key, value], ...]}
     * in insertion order, an array is {"array": [...]}.
     */
    private fun fromVector(e: JsonElement): JsonValue = when {
        e.isJsonNull -> JsonNull
        e.isJsonObject && e.asJsonObject.has("object") -> JsonObject().apply {
            e.asJsonObject.getAsJsonArray("object").forEach { pair ->
                val p = pair.asJsonArray
                put(p[0].asString, fromVector(p[1]))
            }
        }
        e.isJsonObject && e.asJsonObject.has("array") -> JsonArray().apply {
            e.asJsonObject.getAsJsonArray("array").forEach { add(fromVector(it)) }
        }
        e.asJsonPrimitive.isBoolean -> JsonBool(e.asBoolean)
        e.asJsonPrimitive.isNumber -> JsonNumber(e.asDouble)
        else -> JsonString(e.asString)
    }

    @Test
    fun `the vector file is not empty`() {
        assertTrue(vectors.isNotEmpty(), "the test below would pass by not running")
    }

    @Test
    fun `key order matches the reference`() {
        vectors.forEach { (name, input, expected) ->
            assertEquals(expected, CanonicalJson.stringify(fromVector(input)), name)
        }
    }

    @Test
    fun `keys still list insertion order`() {
        assertEquals(listOf("b", "2"), JsonObject().put("b", 1).put("2", 2).keys.toList())
    }
}
