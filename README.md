<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/activeledger/activeledger/master/docs/assets/Asset-23-dark.png">
  <img src="https://raw.githubusercontent.com/activeledger/activeledger/master/docs/assets/Asset-23.png" alt="Activeledger" width="300"/>
</picture>

[![Maven Central](https://img.shields.io/maven-central/v/io.github.activeledger/activeledger)](https://central.sonatype.com/artifact/io.github.activeledger/activeledger)
[![licence](https://img.shields.io/badge/licence-MIT-blue)](https://github.com/activeledger/SDK-JVM/blob/master/LICENSE)

# Activeledger SDK for JVM, Java and Android

**Documentation:** [SDK guide](https://activeledger.github.io/activeledger/sdks/jvm/) | [All SDKs](https://activeledger.github.io/activeledger/sdks/) | [Activeledger guide](https://activeledger.github.io/activeledger/)

Kotlin SDK for [Activeledger](https://github.com/activeledger/activeledger). Identities can be post-quantum (ML-DSA-65, Falcon-512) or classical (secp256k1).

One artefact serves Kotlin, Java and Android. Replaces `SDK-Kotlin`, `SDK-Java` and `SDK-Android`, none of which supported post-quantum identities.

**Requires Activeledger 4.7.0 or later** for `ml-dsa-65` and `falcon-512`.

## Install

```kotlin
dependencies {
    implementation("io.github.activeledger:activeledger:1.2.0")
}
```

From Maven Central. Each version is also attached to a
[GitHub release](https://github.com/activeledger/SDK-JVM/releases) under the
same coordinate; resolving from there needs an ivy repository, set up as in
[`.github/consumer-check`](.github/consumer-check/build.gradle.kts). Up to
0.4.0 the artifact was `activeledger-sdk`; from 1.0.0 it is `activeledger`.

Android: `minSdk 26`. The bytecode is checked against the Android 26 API surface at build time, so an API the floor lacks fails our build rather than your users' phones.

Verified: resolves from Maven Central into a clean project, with its runtime
dependencies, and derives keys for all three schemes.

### BouncyCastle 1.84 or later is required

The published metadata brings in BouncyCastle 1.85.2, so a plain Maven Central
dependency needs nothing more. But if something else in your build pins an
older BouncyCastle, it fails at **runtime**, not at compile time:

```
NoClassDefFoundError: org/bouncycastle/crypto/generators/MLDSAKeyPairGenerator
```

BouncyCastle moved ML-DSA out of `org.bouncycastle.pqc.crypto.mldsa` and into
`org.bouncycastle.crypto.generators`. This SDK uses the new location. Verified
by inspecting the published jars:

| Version | ML-DSA location |
|---|---|
| 1.78.1 and earlier | absent entirely |
| 1.81 – 1.83 | `pqc.crypto.mldsa` only — **will not work** |
| **1.84 and later** | `crypto.generators` — what this SDK imports |

Built and tested against **1.85.2**. If you have to override the version,
override it upwards:

```kotlin
implementation("org.bouncycastle:bcprov-jdk18on:1.85.2")
```

### Runtime dependencies

Beyond BouncyCastle, this SDK needs **okhttp 4.12.0**,
**kotlinx-coroutines-core 1.9.0** and **gson 2.11.0** at runtime. Maven Central
resolution brings all four. If you add the bare jar instead, you must declare
them yourself, or `ActiveledgerClient` and `EventStream` fail with
`NoClassDefFoundError` in exactly the same way ML-DSA does.

## Key types

| Type | Wire string | Public key | Signature |
| --- | --- | --- | --- |
| ML-DSA-65 | `ml-dsa-65` | 1952 bytes | 3309 bytes |
| Falcon-512 | `falcon-512` | 897 bytes | 649-662 bytes, variable |
| secp256k1 | `secp256k1` | 33 or 65 bytes | ~70-72 bytes DER, variable |
| RSA | `rsa` | not supported | not supported |

**RSA is not implemented.** `KeyType.RSA` exists only so a wire string read from the ledger can be named; `KeyPair.generate`, `sign` and `verify` throw `UnsupportedOperationException` for it. Use ML-DSA-65, Falcon-512 or secp256k1.

Post-quantum keys are base64 of raw algorithm bytes. Falcon signature length **varies** — nothing may assume it fixed.

**secp256k1 is encoded completely differently**, and reusing the base64 path
for it produces material the ledger rejects as 1220 "Signature Incorrect"
while saying nothing else:

- **Keys are `0x`-prefixed hex, not base64.** The prefix is required rather
  than tolerated, because hex without it can decode as base64 into
  plausible-looking bytes of the wrong length.
- **Public keys have two valid lengths** — 33 compressed and 65 uncompressed.
  The ledger accepts both; `KeyPair.generate` produces compressed, and
  `KeyPair.generateSecp256k1(compressed = false)` the other.
- **Private scalars are left-padded to 32 bytes.** A leading zero byte occurs
  about once in 400 keys, and an unpadded key is a different value.
- **Signatures are SHA-256 → ECDSA → DER**, and DER length varies.

**Signing is deterministic (RFC 6979) and always low-S.** Emitting low-S is
not for the ledger, which accepts either; it is for everything else, because
`@noble/curves` rejects high-S unless told not to and libsecp256k1 rejects it
outright. Verification deliberately does **not** enforce low-S, because the
ledger verifies through OpenSSL and produces high-S freely — rejecting those
would be the same bug in the opposite direction.

Because signing is deterministic, this SDK's secp256k1 signatures are
byte-identical to `@noble/curves` for the same key and message, and the test
suite asserts exactly that against published reference bytes.

Use secp256k1 when you do not need post-quantum guarantees: it is roughly
**22x smaller** per transaction, works with hardware wallets and HSMs, and is
the only way to sign for an identity created before post-quantum support.

## Seeds and recovery phrases

```kotlin
val key = KeyPair.fromSeed(KeyType.ML_DSA_65, seed)        // 32 bytes
val key = KeyPair.fromSeed(KeyType.FALCON_512, seed)       // 48 bytes
val key = KeyPair.fromPhrase(KeyType.ML_DSA_65, phrase)    // BIP-39
val key = KeyPair.fromPhrase(KeyType.SECP256K1, phrase, "passphrase")
```

The same seed gives the same identity in every Activeledger SDK, which is what
makes a seed the portable private-key format — it is how a private key moves
between languages. It matters most for PHP, whose ML-DSA-65 private key **is**
a 32-byte seed and which has no 4032-byte form at all.

A seed of the wrong length is **refused, not padded**: a padded seed is a
different identity, not a malformed one.

For `secp256k1` the seed **is** the private scalar, so it has to be a valid
one. A seed of zero, or one at or above the curve order, is refused rather
than reduced mod *n* — reducing produces a perfectly functional key belonging
to a different identity, and nothing downstream ever reports a problem.

The phrase is validated, wordlist **and** checksum. A mistyped phrase that is
not checked does not fail; it derives a valid key for an identity nobody owns,
and the only symptom is the ledger not recognising it.

`KeyPair.fromLegacyPhrase` recovers a phrase made by the older
`@activeledger/sdk-bip39` package — recovery only, never for new keys.

### The derivation

| Type | Seed from the BIP-39 seed `S` |
| --- | --- |
| `secp256k1` | `HMAC-SHA512("Bitcoin seed", S)[0..32]` |
| `ml-dsa-65` | `HKDF-SHA512(S, salt="", info="activeledger-seed-v1:ml-dsa-65", 32)` |
| `falcon-512` | `HKDF-SHA512(S, salt="", info="activeledger-seed-v1:falcon-512", 48)` |

`secp256k1` deliberately does not use HKDF: the JavaScript SDK shipped that
derivation before the post-quantum types existed, so phrases are already in
use, and changing it would hand those users a different key for a phrase that
used to work.

One phrase can back all three identity types at once, since each derives its
own seed.

BouncyCastle's PBKDF2 and HKDF are used rather than `javax.crypto`'s:
BouncyCastle is already a dependency, `PBKDF2WithHmacSHA512` is not guaranteed
present on every JRE, and the platform has no HKDF at all.

## Kotlin

```kotlin
import io.activeledger.sdk.Activeledger
import io.activeledger.sdk.crypto.KeyPair
import io.activeledger.sdk.crypto.KeyType
import io.activeledger.sdk.tx.Transaction

suspend fun main() {
    val ledger = Activeledger("http://localhost:5260")

    // Onboard a post-quantum identity (KeyType.SECP256K1 works the same way)
    val key = KeyPair.generate(KeyType.ML_DSA_65)
    val identity = ledger.connection.onboard(key)
    println("identity: ${identity.streamId}")

    // Send a transaction
    val tx = Transaction.builder()
        .namespace("mynamespace")
        .contract("mycontract")
        .input(identity.streamId, identity.keyPair, mapOf("message" to "hello"))
        .build()

    val response = ledger.connection.submit(tx)
    check(response.committed) { "rejected: ${response.errors}" }
}
```

## Java

```java
import io.activeledger.sdk.Identity;
import io.activeledger.sdk.LedgerResponse;
import io.activeledger.sdk.crypto.KeyPair;
import io.activeledger.sdk.crypto.KeyType;
import io.activeledger.sdk.java.ActiveledgerClient;
import io.activeledger.sdk.tx.Transaction;

public class Example {
    public static void main(String[] args) {
        try (ActiveledgerClient client = new ActiveledgerClient("http://localhost:5260")) {

            KeyPair key = KeyPair.generate(KeyType.FALCON_512);
            Identity identity = client.onboard(key);
            System.out.println("identity: " + identity.getStreamId());

            Transaction tx = Transaction.builder()
                    .namespace("mynamespace")
                    .contract("mycontract")
                    .input(identity.getStreamId(), identity.getKeyPair())
                    .build();

            LedgerResponse response = client.submit(tx);
            if (!response.getCommitted()) {
                throw new IllegalStateException("rejected: " + response.getErrors());
            }
        }
    }
}
```

Blocking calls. Same implementation underneath.

## Events - deprecated

`EventStream` (`ledger.events`) and `ActiveledgerClient.subscribe` are
**deprecated** and will be removed in the next major version.

Events are no longer served by ActiveCore, which is itself deprecated and
should not be used. A node serves contract events from its own storage
service at `http://localhost:<storage port>/activeledgerevents/events`, and
that service must never be reachable beyond the node's host - so a client
SDK has nothing it should connect to.

To react to events, run your own server-sent events listener on the node's
host and relay what your application needs through your own backend. Each
event is an SSE frame whose `id` is `<milliseconds>-<counter>,<umid>` and
whose `data` is `{"name", "data", "phase", "contract"}`.

The builder covers `$namespace`, `$contract`, `$entry`, `$i`, `$o` and `$r`.
From the next release (not in 1.2.0) it also covers `$expire` and `$leader`,
and `$territoriality` on the envelope:

```kotlin
Transaction.builder()
    // ...
    .expire(Instant.now().plusSeconds(300))  // $expire
    .leader()                                // $leader: true
    .build()
```

`expire` sets `$tx.$expire`. After that time nodes refuse the transaction, and
a repeat of the same signed transaction is refused with `Transaction Exists`
instead of running twice, so set it on anything you might retry. `leader` asks
the node that owns the stream to commit on its own vote; it only applies when
the streams written belong to one node. Both are signed.
`territoriality(node)` sets `$territoriality` on the envelope (not signed); the
node refuses it together with `$leader`, so `build()` does too.

## Reading state

A node's storage service listens only on the node's own host, so it is not
something a client can reach. A node does serve reads on its API port:
`POST /a/stream` returns stream state, `<id>:stream` metadata and `<umid>:umid`
transactions by id, and `GET /a/status` reports the node. This SDK has no
methods for them yet; see the
[API guide](https://github.com/activeledger/activeledger/blob/master/docs/guide/api.md).

A contract can also read streams for you. Name them in `$r`, and have the
contract hand values back with `returnToRemote`:

```kotlin
val tx = Transaction.builder()
    .namespace("mynamespace")
    .contract("mycontract")
    .input(identity.streamId, identity.keyPair)
    .readonly("target", someStreamId)   // arrives as $r
    .build()

val response = ledger.connection.submit(tx)
response.responses().forEach { println(it) }  // whatever returnToRemote sent
```

## Things that will bite you

**Integer-like keys come first** (fixed in the next release; 1.2.0 writes plain insertion order). `$tx` is written exactly as JavaScript's `JSON.stringify` writes it, because the node verifies against its own `JSON.stringify` of the `$tx` it parsed. Keys that are array indexes (`"0"`, `"2"`, `"10"`, up to `"4294967294"`) are written first, in ascending numeric order, then the other keys in insertion order, so `{"b":1,"2":2}` is signed as `{"2":2,"b":1}`. The SDK does this for you. Payload maps passed to `input` and `output` are read in their iteration order, so use an ordered map (`mapOf`, `linkedMapOf`, `LinkedHashMap`), not a `HashMap`.

**Always send the key type.** The ledger defaults a missing `type` to `"rsa"` and then attempts RSA verification against a base64 post-quantum blob. The SDK always sends it; if you build an envelope by hand, do the same.

**A rejected transaction is HTTP 200.** Check `response.committed`, not the status code. A reply is `committed` only if the HTTP status is 2xx, the body is a JSON object, it contains a `$summary` object, and `$summary.errors` is absent or empty. Otherwise `committed` is false, with an entry in `errors`: a non-2xx status, an empty body, `{}`, a proxy's HTML error page. The getters never throw.

**The client URL must be the node's own** (next release). Submitting does not follow redirects: a 3xx reply is a response with `committed` false. A reply may be up to 32 MiB; a larger one throws `IOException`. `onboard` returns an identity when the reply lists the new stream and is `committed`, or has a `$summary.commit` above 0 alongside a node's error.

**Integers must keep their value as JavaScript numbers** (next release). The ledger holds every number as a double. Every integer up to 2^53 does; a larger `Long` is accepted if it is exact as a double or JavaScript prints the same digits (`1152921504606847000`). Any other, such as `9007199254740993`, throws `IllegalArgumentException`: send it as a string. Send .NET ticks or nanoseconds as a string.

**`build()` checks what it signs** (next release). The contract must not be empty, and any `$stream` given in an input or output payload must be a string (`null` counts as not set).

**Errors are unhelpful by design.** A wrong type string, a wrong-length key, or bytes that differ by one escape all surface as **1220 "Signature Incorrect"** — never as "unknown algorithm" or "bad key length". The SDK validates key lengths and type strings up front so these fail here, with a message naming the problem, rather than at a node.

**Signing is hedged.** Two signatures over the same message differ, and both verify. This matches the reference implementation; FIPS 204 permits a deterministic variant, which is deliberately not used.

## Building

```bash
./gradlew build          # compile, unit tests, Android API check
./gradlew integrationTest # needs a live network, see below
```

Integration tests run against a real 4-node network. From an `activeledger` checkout:

```bash
npm run test:network:serve
```

then, with the URLs it prints:

```bash
AL_NODES=http://127.0.0.1:5510 AL_STORAGE=http://127.0.0.1:5509 ./gradlew integrationTest
```

Without `AL_NODES` they skip, so `./gradlew build` works with no ledger present.

## How correctness is established

Signatures cover the exact bytes of `JSON.stringify($tx)` as UTF-8 — no hash prefix, no length prefix, no key sorting beyond JavaScript's own (integer-like keys first). Four things a general-purpose JSON library gets wrong here (HTML escaping, non-ASCII escaping, key sorting, number formatting) all produce identical output on an ASCII-only integer payload, so this SDK serialises by hand and checks itself against published cross-language vectors (generated by the JavaScript SDK, and by node's `JSON.stringify` for key order), plus a live network.

## Licence

MIT
