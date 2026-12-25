package io.activeledger.sdk.json

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * A JSON model and serialiser that reproduces JavaScript's `JSON.stringify`
 * byte for byte.
 *
 * This exists instead of Gson or Jackson because Activeledger signs the exact
 * bytes of `JSON.stringify($tx)` encoded UTF-8 - no hash prefix, no length
 * prefix, no domain separator, and no key ordering beyond JavaScript's own
 * (keys that are array indexes first, in ascending numeric order). A
 * signature over bytes that differ by one escape is simply invalid, and the
 * ledger reports it as 1220 "Signature Incorrect", which says nothing about
 * serialisation.
 *
 * The four things a general-purpose library gets wrong here - HTML escaping,
 * non-ASCII escaping, key sorting and number formatting - all produce
 * identical output to this one on an ASCII-only integer payload. That is why
 * they are worth owning rather than configuring.
 */
sealed interface JsonValue

/**
 * A JSON object preserving insertion order.
 *
 * Backed by LinkedHashMap deliberately: the ledger re-stringifies the signed
 * object, so JavaScript order applies (integer-like keys first, ascending,
 * then insertion order), and a signer must keep the order the caller built
 * for every other key. Anything that
 * sorts - or any plain HashMap - produces a valid-looking document with an
 * invalid signature.
 *
 * [CanonicalJson] writes keys that are array indexes ("0", "2", "10", ...)
 * first, in ascending numeric order, as `JSON.stringify` does; [keys] still
 * lists insertion order.
 */
class JsonObject : JsonValue {
    private val entries = LinkedHashMap<String, JsonValue>()

    val keys: Set<String> get() = entries.keys

    fun put(key: String, value: JsonValue): JsonObject = apply { entries[key] = value }
    fun put(key: String, value: String): JsonObject = put(key, JsonString(value))
    fun put(key: String, value: Int): JsonObject = put(key, JsonNumber(value.toDouble()))

    /** Refuses a value JavaScript would hold and print as a different one. */
    fun put(key: String, value: Long): JsonObject = put(key, JsonNumber(value))

    fun put(key: String, value: Double): JsonObject = put(key, JsonNumber(value))
    fun put(key: String, value: Boolean): JsonObject = put(key, JsonBool(value))
    fun putNull(key: String): JsonObject = put(key, JsonNull)

    operator fun get(key: String): JsonValue? = entries[key]

    fun getObject(key: String): JsonObject =
        entries[key] as? JsonObject ?: throw IllegalArgumentException("$key is not an object")

    fun getString(key: String): String =
        (entries[key] as? JsonString)?.value
            ?: throw IllegalArgumentException("$key is not a string")

    internal fun forEach(action: (String, JsonValue) -> Unit) = entries.forEach(action)
    internal fun isEmpty(): Boolean = entries.isEmpty()
}

class JsonArray : JsonValue {
    private val items = mutableListOf<JsonValue>()

    fun add(value: JsonValue): JsonArray = apply { items.add(value) }
    fun add(value: String): JsonArray = add(JsonString(value))
    fun add(value: Int): JsonArray = add(JsonNumber(value.toDouble()))

    /** Refuses a value JavaScript would hold and print as a different one. */
    fun add(value: Long): JsonArray = add(JsonNumber(value))

    fun add(value: Double): JsonArray = add(JsonNumber(value))
    fun add(value: Boolean): JsonArray = add(JsonBool(value))
    fun addNull(): JsonArray = add(JsonNull)

    internal fun items(): List<JsonValue> = items
}

data class JsonString(val value: String) : JsonValue
data class JsonNumber(val value: Double) : JsonValue {
    /**
     * An integer, refused if the ledger would store a different value. It
     * holds every number as a double, so that is an integer a double cannot
     * hold exactly and JavaScript prints as different digits.
     */
    constructor(value: Long) : this(unchangedDouble(value))
}
data class JsonBool(val value: Boolean) : JsonValue
data object JsonNull : JsonValue

private fun unchangedDouble(value: Long): Double {
    val double = value.toDouble()
    // Long.MAX_VALUE rounds up to 2^63 and toLong() saturates back to it, so
    // that one is excluded by name.
    val exact = value != Long.MAX_VALUE && double.toLong() == value
    // 1152921504606847000 is not exact, but JavaScript prints those digits.
    require(exact || CanonicalJson.jsNumber(double) == value.toString()) {
        "$value cannot be represented exactly as a JavaScript number - " +
            "the ledger would store a different value. Send it as a string."
    }
    return double
}

object CanonicalJson {

    private const val MAX_EXACT_INTEGER = 9007199254740992.0 // 2^53

    fun stringify(value: JsonValue): String {
        val out = StringBuilder()
        write(value, out)
        return out.toString()
    }

    /** The bytes that actually get signed. */
    fun bytes(value: JsonValue): ByteArray = stringify(value).toByteArray(Charsets.UTF_8)

    private fun write(value: JsonValue, out: StringBuilder) {
        when (value) {
            is JsonObject -> {
                out.append('{')
                var first = true
                jsOrder(value).forEach { (key, child) ->
                    if (!first) out.append(',')
                    first = false
                    writeString(key, out)
                    out.append(':')
                    write(child, out)
                }
                out.append('}')
            }
            is JsonArray -> {
                out.append('[')
                value.items().forEachIndexed { index, child ->
                    if (index > 0) out.append(',')
                    write(child, out)
                }
                out.append(']')
            }
            is JsonString -> writeString(value.value, out)
            is JsonNumber -> writeNumber(value.value, out)
            is JsonBool -> out.append(if (value.value) "true" else "false")
            is JsonNull -> out.append("null")
        }
    }

    /**
     * The members of an object in the order `JSON.stringify` writes them.
     *
     * JavaScript does not keep insertion order for every key. Keys that are
     * array indexes - `^(0|[1-9][0-9]*)$` with a value of at most
     * 4294967294 - come first, in ascending numeric order, then every other
     * key in insertion order. The ledger re-stringifies the `$tx` it parsed,
     * so `{"b":1,"2":2}` written in insertion order would be signed as bytes
     * the ledger never sees, and rejected as 1220.
     */
    private fun jsOrder(value: JsonObject): List<Pair<String, JsonValue>> {
        val indexed = mutableListOf<Pair<Long, Pair<String, JsonValue>>>()
        val rest = mutableListOf<Pair<String, JsonValue>>()
        value.forEach { key, child ->
            val index = arrayIndex(key)
            if (index != null) indexed.add(index to (key to child)) else rest.add(key to child)
        }
        if (indexed.isEmpty()) return rest
        indexed.sortBy { it.first }
        return indexed.map { it.second } + rest
    }

    /** The key's value if it is a JavaScript array index, otherwise null. */
    internal fun arrayIndex(key: String): Long? {
        if (key.isEmpty() || key.length > 10 || (key[0] == '0' && key.length > 1)) return null
        if (!key.all { it in '0'..'9' }) return null
        val value = key.toLong()
        return if (value <= 4294967294L) value else null
    }

    /**
     * JavaScript number formatting.
     *
     * `JSON.stringify(1.0)` is `1`, not `1.0`, because JavaScript has one
     * numeric type and prints the shortest representation that round-trips.
     * A JVM library printing `1.0` produces a different byte string and an
     * invalid signature.
     */
    private fun writeNumber(value: Double, out: StringBuilder) {
        // JSON.stringify emits null for these. Emitting null would silently
        // sign something the caller never wrote, so refuse instead.
        require(!value.isNaN()) { "NaN cannot be serialised - JSON.stringify emits null, which would sign bytes you did not intend" }
        require(!value.isInfinite()) { "Infinity cannot be serialised - JSON.stringify emits null, which would sign bytes you did not intend" }

        out.append(jsNumber(value))
    }

    /**
     * Formats a number exactly as `JSON.stringify` would.
     *
     * What gets signed is `JSON.stringify($tx)`, and the ledger verifies
     * against a RE-STRINGIFIED `$tx` - its crypto package calls
     * `JSON.stringify` on the object its HTTP layer already parsed.
     * JavaScript's formatting is therefore the specification rather than a
     * convention, and a number written differently produces a signature the
     * ledger rejects as 1220 "Signature Incorrect", with nothing in the
     * message about numbers.
     *
     * The JVM disagreed in three ways:
     *
     *  - `Double.toString` gives `1.0E21`, JavaScript writes `1e+21`.
     *  - `toLong()` SATURATES, so 1e19 printed as 9223372036854775807 -
     *    Long.MAX_VALUE - rather than 10000000000000000000.
     *  - `Double.toString` is NOT the shortest round-tripping form before
     *    JDK 19, whatever the previous comment here claimed: on 17 it gives
     *    9.999999999999999E22 for 1.0E23, and 18 significant digits where
     *    JavaScript uses 17. This SDK targets 11, 17 and 21, so the shortest
     *    form is found by increasing precision instead.
     *
     * Implements ECMA-262 Number::toString. Cross-checked against
     * `JSON.stringify` on 6139 doubles including every power of ten from
     * 1e-330 to 1e308.
     *
     * `String.format` is not used: on JDK 17 it rounds some large values
     * twice and gives different digits, and its decimal separator follows the
     * machine's locale.
     */
    fun jsNumber(value: Double): String {
        if (value == 0.0) return "0"          // covers -0.0, which JavaScript prints as "0"
        if (value < 0.0) return "-" + jsNumber(-value)

        // Whole numbers up to 2^53 are exact in a Long and JavaScript prints
        // them as plain digits, so the precision search below is not needed.
        if (value <= MAX_EXACT_INTEGER && value == Math.floor(value)) return value.toLong().toString()

        // BigDecimal(value) is the double's exact value, so each candidate is
        // rounded once. 17 digits always round-trip. At a power of two the
        // doubles below are closer together than those above, so the nearest
        // candidate can miss where the one above it round-trips.
        val exact = BigDecimal(value)
        var shortest = exact
        search@ for (precision in 1..17) {
            for (mode in listOf(RoundingMode.HALF_EVEN, RoundingMode.UP)) {
                shortest = exact.round(MathContext(precision, mode))
                if (shortest.toDouble() == value) break@search
            }
        }

        val n = shortest.precision() - shortest.scale()   // value == 0.<digits> * 10**n
        val digits = shortest.unscaledValue().toString().trimEnd('0')
        val k = digits.length

        // Plain decimal while -6 < n <= 21; exponent form outside it.
        if (k <= n && n <= 21) return digits + "0".repeat(n - k)
        if (n in 1..21) return digits.substring(0, n) + "." + digits.substring(n)
        if (n > -6 && n <= 0) return "0." + "0".repeat(-n) + digits

        // Exponent form: no leading zeros, explicit "+" when positive.
        val e = n - 1
        val head = if (k == 1) digits else digits.substring(0, 1) + "." + digits.substring(1)

        return head + "e" + (if (e >= 0) "+" else "-") + Math.abs(e)
    }

    /**
     * String escaping, matching JSON.stringify exactly.
     *
     * Escapes the two characters JSON requires plus the control characters
     * below 0x20, using the short forms where JavaScript has them. Everything
     * else - all non-ASCII - passes through and is emitted as raw UTF-8.
     * Escaping it as \\uXXXX is what makes Python's default output
     * incompatible, and HTML-escaping < > & is what makes Go's default output
     * incompatible.
     */
    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (char in value) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '' -> out.append("\\f")
                else ->
                    if (char < ' ') {
                        out.append("\\u").append(String.format("%04x", char.code))
                    } else {
                        out.append(char)
                    }
            }
        }
        out.append('"')
    }
}
