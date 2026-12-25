package io.activeledger.sdk.tx

import io.activeledger.sdk.crypto.KeyPair
import io.activeledger.sdk.json.CanonicalJson
import io.activeledger.sdk.json.JsonNull
import io.activeledger.sdk.json.JsonObject
import io.activeledger.sdk.json.JsonString
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * A signed Activeledger transaction, ready to submit.
 *
 * [body] is the `$tx` object. [sigs] maps a signer label to a base64
 * signature over **the canonical bytes of `body` and nothing else** - not the
 * envelope, not a hash of it, not a length-prefixed form.
 */
class Transaction internal constructor(
    val body: JsonObject,
    val sigs: Map<String, String>,
    val selfSign: Boolean,
    /** `$territoriality` on the envelope, or null. Not signed. */
    val territoriality: String? = null,
) {
    /** The full envelope, as submitted. */
    fun envelope(): JsonObject {
        val out = JsonObject().put("\$tx", body)
        if (selfSign) out.put("\$selfsign", true)
        val sigObject = JsonObject()
        sigs.forEach { (label, signature) -> sigObject.put(label, signature) }
        out.put("\$sigs", sigObject)
        territoriality?.takeIf { it.isNotEmpty() }?.let { out.put("\$territoriality", it) }
        return out
    }

    fun toJson(): String = CanonicalJson.stringify(envelope())

    /** The exact bytes that were signed. Useful when debugging a 1220. */
    fun signedBytes(): ByteArray = CanonicalJson.bytes(body)

    companion object {

        /**
         * Builds the onboarding transaction for a new identity.
         *
         * Two things here are the most common first failure in a port, so
         * they are done in one place rather than left to a caller:
         *
         * - `$selfsign` is true, and `$sigs` is keyed by the `$i` **label**
         *   ("identity"), not by a stream id. There is no stream yet.
         * - `type` is always present. The ledger defaults a missing type to
         *   `"rsa"` and then attempts RSA verification against a base64
         *   post-quantum blob, which returns 1220 "Signature Incorrect" and
         *   says nothing about the key type.
         */
        @JvmStatic
        @JvmOverloads
        fun onboard(keyPair: KeyPair, label: String = "identity"): Transaction {
            val body = JsonObject()
                .put("\$namespace", "default")
                .put("\$contract", "onboard")
                .put(
                    "\$i",
                    JsonObject().put(
                        label,
                        JsonObject()
                            .put("type", keyPair.type.wire)
                            .put("publicKey", keyPair.exportPublic()),
                    ),
                )
                .put("\$o", JsonObject())

            return Transaction(body, mapOf(label to sign(keyPair, body)), selfSign = true)
        }

        @JvmStatic
        fun builder(): Builder = Builder()

        private val ISO_MILLIS: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        internal fun sign(keyPair: KeyPair, body: JsonObject): String =
            Base64.getEncoder().encodeToString(keyPair.sign(CanonicalJson.bytes(body)))
    }

    /**
     * Builds an ordinary transaction.
     *
     * Insertion order is preserved throughout, because the signature covers
     * the order actually written. The ledger re-stringifies the signed
     * object, so JavaScript order applies: integer-like keys first,
     * ascending, then insertion order.
     */
    class Builder internal constructor() {
        private var namespace: String? = null
        private var contract: String? = null
        private var entry: String? = null
        private var expire: String? = null
        private var leader = false
        private var territoriality: String? = null
        private val inputs = JsonObject()
        private val outputs = JsonObject()
        private val readonly = JsonObject()
        private val signers = LinkedHashMap<String, KeyPair>()

        fun namespace(value: String): Builder = apply { namespace = value }
        fun contract(value: String): Builder = apply { contract = value }
        fun entry(value: String): Builder = apply { entry = value }

        /**
         * Sets `$expire`: after this time, nodes refuse the transaction.
         *
         * Setting it also stops the same signed transaction being accepted
         * twice: a repeat is refused with `Transaction Exists` rather than
         * run again. Set it on anything you might retry. Written as ISO 8601
         * UTC with milliseconds, the form JavaScript's `toISOString` gives.
         */
        fun expire(at: Instant): Builder = apply { expire = ISO_MILLIS.format(at) }

        /**
         * Sets `$leader`: asks for leader mode, where the node that owns the
         * stream commits as soon as its own vote is yes. It is signed, and
         * omitted when false. Only applies when the transaction writes
         * streams owned by one node and the contract accepts it; otherwise
         * it runs as a normal transaction.
         */
        @JvmOverloads
        fun leader(on: Boolean = true): Builder = apply { leader = on }

        /**
         * Sets `$territoriality` on the envelope: the node that must write
         * first. It is not signed. The node refuses it together with
         * [leader], so [build] does too. An empty string counts as not set
         * and is not sent, as the node treats it.
         */
        fun territoriality(node: String): Builder = apply { territoriality = node }

        /** Adds an input stream, its signing key, and any payload fields. */
        @JvmOverloads
        fun input(streamId: String, keyPair: KeyPair, payload: Map<String, Any?> = emptyMap()): Builder = apply {
            inputs.put(streamId, toJsonObject(payload))
            signers[streamId] = keyPair
        }

        @JvmOverloads
        fun output(streamId: String, payload: Map<String, Any?> = emptyMap()): Builder = apply {
            outputs.put(streamId, toJsonObject(payload))
        }

        /**
         * Adds a stream to `$r`, the read-only set.
         *
         * The contract receives the named streams and can hand values back
         * with returnToRemote, which arrive in LedgerResponse.responses. To
         * read a stream's stored state without a transaction, a node also
         * serves `POST /a/stream` and `GET /a/status` on its API port; see
         * the Activeledger API guide.
         *
         * @param label the name the contract will look the stream up by
         */
        fun readonly(label: String, streamId: String): Builder = apply {
            readonly.put(label, streamId)
        }

        /**
         * Signs and returns the transaction.
         *
         * Throws if the namespace, contract or any input is missing, the
         * contract is empty, or a `$stream` in `$i` or `$o` is not a string.
         */
        fun build(): Transaction {
            val ns = namespace ?: throw IllegalStateException("namespace is required")
            val con = contract?.takeIf { it.isNotEmpty() } ?: throw IllegalStateException("contract is required")
            require(signers.isNotEmpty()) { "at least one input with a signing key is required" }
            requireStringStreams("\$i", inputs)
            requireStringStreams("\$o", outputs)
            // The node tests $territoriality for truthiness, so an empty
            // string is not territorial and does not conflict with leader.
            check(!(leader && !territoriality.isNullOrEmpty())) {
                "leader mode and territoriality cannot be combined; the node refuses both"
            }

            val body = JsonObject()
            entry?.let { body.put("\$entry", it) }
            body.put("\$namespace", ns).put("\$contract", con).put("\$i", inputs)
            if (outputs.keys.isNotEmpty()) body.put("\$o", outputs)
            if (readonly.keys.isNotEmpty()) body.put("\$r", readonly)
            expire?.let { body.put("\$expire", it) }
            if (leader) body.put("\$leader", true)

            val sigs = signers.mapValues { (_, key) -> sign(key, body) }
            return Transaction(body, sigs, selfSign = false, territoriality = territoriality)
        }

        private fun requireStringStreams(section: String, streams: JsonObject) =
            streams.forEach { label, payload ->
                val stream = (payload as JsonObject)["\$stream"]
                // The node treats a null $stream as not set.
                require(stream == null || stream is JsonNull || stream is JsonString) {
                    "\$stream in $section \"$label\" must be a string"
                }
            }

        private fun toJsonObject(payload: Map<String, Any?>): JsonObject {
            val out = JsonObject()
            payload.forEach { (key, value) ->
                when (value) {
                    null -> out.putNull(key)
                    is String -> out.put(key, value)
                    is Int -> out.put(key, value)
                    is Long -> out.put(key, value)
                    is Double -> out.put(key, value)
                    is Boolean -> out.put(key, value)
                    is JsonObject -> out.put(key, value)
                    else -> throw IllegalArgumentException(
                        "Unsupported payload value for '$key': ${value::class.java.name}. " +
                            "Build a JsonObject explicitly rather than relying on reflection - what gets " +
                            "signed is these exact bytes, so an inferred conversion would be a silent risk."
                    )
                }
            }
            return out
        }
    }
}
