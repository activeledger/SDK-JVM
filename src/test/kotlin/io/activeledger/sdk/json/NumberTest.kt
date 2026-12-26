package io.activeledger.sdk.json

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Canonical number formatting, against the published vectors.
 *
 * What gets signed is JSON.stringify($tx) and the ledger verifies against a
 * re-stringified $tx, so JavaScript's number formatting is the specification.
 * A number written differently produces a signature the ledger rejects as
 * 1220, with nothing in the message about numbers.
 *
 * These exist because the `float` case in pq-vectors.json - 1, 0.1, -2.5, 0 -
 * sits entirely inside the range where every language already agrees.
 */
class NumberTest {

    private val vectors: List<Triple<String, Double, String>> by lazy {
        val json = javaClass.getResourceAsStream("/number-vectors.json")!!.bufferedReader().readText()
        JsonParser.parseString(json).asJsonObject.getAsJsonArray("vectors").map {
            val o = it.asJsonObject
            Triple(o["name"].asString, o["value"].asDouble, o["expected"].asString)
        }
    }

    @Test
    fun `the vector file is not empty`() {
        assertTrue(vectors.isNotEmpty(), "the tests below would pass by not running")
    }

    @Test
    fun `whole numbers around the 2^53 boundary keep JavaScript digits`() {
        assertEquals("9007199254740992", CanonicalJson.jsNumber(9007199254740992.0))
        assertEquals("9007199254740994", CanonicalJson.jsNumber(9007199254740994.0))
        assertEquals("9007199254740991", CanonicalJson.jsNumber(9007199254740991.0))
        assertEquals("-9007199254740991", CanonicalJson.jsNumber(-9007199254740991.0))
        assertEquals("1e+21", CanonicalJson.jsNumber(1e21))
        assertEquals("100000000000000000000", CanonicalJson.jsNumber(1e20))
    }

    @Test
    fun `jsNumber matches the reference`() {
        vectors.forEach { (name, value, expected) ->
            assertEquals(expected, CanonicalJson.jsNumber(value), name)
        }
    }

    /** The formatter being right is not enough if the encoder does not call it. */
    @Test
    fun `the encoder uses it`() {
        vectors.forEach { (name, value, expected) ->
            assertEquals(
                """{"n":$expected}""",
                CanonicalJson.stringify(JsonObject().put("n", value)),
                name,
            )
        }
    }

    @Test
    fun `negative zero loses its sign`() {
        assertEquals("0", CanonicalJson.jsNumber(-0.0))
    }

    /** Double.toString gives 1.0E21; JavaScript writes 1e+21. */
    @Test
    fun `exponent form matches javascript`() {
        assertEquals("1e+21", CanonicalJson.jsNumber(1e21))
        assertEquals("1e-7", CanonicalJson.jsNumber(1e-7))
        assertEquals("-1.5e-9", CanonicalJson.jsNumber(-1.5e-9))
    }

    /** Both sides of both boundaries - where implementations part company. */
    @Test
    fun `the plain exponent boundaries`() {
        assertEquals("100000000000000000000", CanonicalJson.jsNumber(1e20))
        assertEquals("1e+21", CanonicalJson.jsNumber(1e21))
        assertEquals("0.000001", CanonicalJson.jsNumber(1e-6))
        assertEquals("1e-7", CanonicalJson.jsNumber(1e-7))
    }

    /** The doubles either side of a power of two are not evenly spaced. */
    @Test
    fun `powers of two print the shortest form`() {
        assertEquals("7.120236347223045e-307", CanonicalJson.jsNumber(Math.scalb(1.0, -1017)))
        assertEquals("7.291122019556398e-304", CanonicalJson.jsNumber(Math.scalb(1.0, -1007)))
    }

    /** toLong() SATURATES, so 1e19 used to print as Long.MAX_VALUE. */
    @Test
    fun `large whole values no longer saturate to Long MAX_VALUE`() {
        assertEquals("10000000000000000000", CanonicalJson.jsNumber(1e19))
        assertFalse(CanonicalJson.jsNumber(1e20) == "9223372036854775807")
    }

    /**
     * Double.toString cannot be relied on, and this SDK targets 11, 17 and 21.
     *
     * Before JDK 19 it is not the shortest round-tripping form - on 17,
     * 1.0E23 comes back as 9.999999999999999E22 - and JDK 19 changed it. So
     * the value it returns is a property of the RUNTIME, not of the number.
     *
     * The assertion is therefore on jsNumber alone, which must give the same
     * answer on every JDK. An earlier version of this test pinned the JDK 17
     * string and failed on 21, which is the same class of mistake it exists
     * to catch: an expectation that encodes the environment rather than the
     * behaviour.
     */
    @Test
    fun `shortest form is found rather than taken from Double toString`() {
        assertEquals("1e+23", CanonicalJson.jsNumber(1.0E23))
        assertEquals("1e+21", CanonicalJson.jsNumber(1.0E21))

        // Whatever this runtime prints, the canonical form does not follow it.
        val platform = (1.0E23).toString()
        assertTrue(
            platform == "1.0E23" || platform == "9.999999999999999E22",
            "unexpected platform rendering: $platform",
        )
    }

    @Test
    fun `an integer JavaScript would change is refused`() {
        // JavaScript has no integer type, so the ledger holds every number
        // as a double.
        for (value in listOf(9007199254740993L, -9007199254740993L, 828242271212005300L, (1L shl 60) + 1, 1152921504606847001L, (1L shl 62) + 1, Long.MAX_VALUE, Long.MIN_VALUE + 1)) {
            for (use in listOf<(Long) -> Any>(
                { JsonObject().put("n", it) },
                { JsonArray().add(it) },
                { JsonNumber(it) },
            )) {
                val error = assertFailsWith<IllegalArgumentException> { use(value) }
                assertTrue(error.message!!.startsWith("$value cannot be represented exactly"), error.message)
            }
        }
    }

    @Test
    fun `an accepted integer is written as JavaScript writes it`() {
        val expected = mapOf(
            9007199254740991L to "9007199254740991",
            -9007199254740991L to "-9007199254740991",
            9007199254740992L to "9007199254740992",
            -9007199254740992L to "-9007199254740992",
            9007199254740994L to "9007199254740994",
            (1L shl 60) to "1152921504606847000",
            // Not exact as a double, but JavaScript prints the same digits.
            1152921504606847000L to "1152921504606847000",
            -1152921504606847000L to "-1152921504606847000",
            828242271212005200L to "828242271212005200",
            1580926121283304448L to "1580926121283304400",
            (1L shl 62) to "4611686018427388000",
            Long.MIN_VALUE to "-9223372036854776000",
        )
        for ((value, text) in expected) {
            assertEquals("[$text]", CanonicalJson.stringify(JsonArray().add(value)))
            assertEquals("{\"n\":$text}", CanonicalJson.stringify(JsonObject().put("n", value)))
        }
    }
}
