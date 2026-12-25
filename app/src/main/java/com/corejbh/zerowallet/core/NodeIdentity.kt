package com.corejbh.zerowallet.core

import java.math.BigInteger
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The Lightning node id a recovery phrase belongs to, without starting a node.
 *
 * A restore has to know whether the store on this phone is the restored wallet's own before it
 * touches it, and at that moment there is no node to ask. The id is a pure function of the
 * phrase, so it is computed here the way ldk-node 0.7.0 and rust-lightning do:
 *
 * 1. BIP-39 seed, empty passphrase (`Builder::set_entropy_bip39_mnemonic`);
 * 2. BIP-32 master key of that seed; its 32 private key bytes are LDK's own seed;
 * 3. BIP-32 master key of *those* bytes, hardened child 0 (`KeysManager::new`);
 * 4. the compressed secp256k1 public key.
 *
 * The network plays no part: every chain's node has the same id. The vectors in the unit test
 * were printed by rust-lightning's own `KeysManager`, so a derivation that drifts fails there.
 *
 * The curve arithmetic is plain [BigInteger] and not constant time. It runs once per restore,
 * in this process, on a phrase the user has just typed; nothing outside can time it, and the
 * result is a public key that is only ever compared.
 */
internal object NodeIdentity {

    private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
    private val G = Point(
        BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16),
        BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)
    )
    private val THREE = BigInteger.valueOf(3L)

    private class Point(val x: BigInteger, val y: BigInteger)
    private class Key(val secret: ByteArray, val chainCode: ByteArray)

    /** The node id of [mnemonic], as the 66 hex digits ldk-node prints. */
    fun nodeIdOf(mnemonic: String): String {
        val ldkSeed = master(seedOf(Bip39.normalize(mnemonic))).secret
        val node = hardenedChild(master(ldkSeed), 0)
        val point = multiply(BigInteger(1, node.secret))
        val prefix = if (point.y.testBit(0)) "03" else "02"
        return prefix + point.x.toString(16).padStart(64, '0')
    }

    /** The words are ASCII ([Bip39] accepts only its English list), so NFKD changes nothing. */
    private fun seedOf(normalized: String): ByteArray {
        val spec = PBEKeySpec(normalized.toCharArray(), "mnemonic".toByteArray(Charsets.US_ASCII), 2048, 512)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun master(seed: ByteArray): Key =
        split(hmacSha512("Bitcoin seed".toByteArray(Charsets.US_ASCII), seed))

    private fun hardenedChild(parent: Key, index: Int): Key {
        val data = ByteBuffer.allocate(37)
            .put(0)
            .put(parent.secret)
            .putInt(index or Int.MIN_VALUE)
            .array()
        val raw = split(hmacSha512(parent.chainCode, data))
        val secret = BigInteger(1, raw.secret).add(BigInteger(1, parent.secret)).mod(N)
        return Key(bytes32(secret), raw.chainCode)
    }

    private fun split(digest: ByteArray) = Key(digest.copyOfRange(0, 32), digest.copyOfRange(32, 64))

    private fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(key, "HmacSHA512")) }.doFinal(data)

    private fun bytes32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        val size = minOf(raw.size, 32)
        raw.copyInto(out, 32 - size, raw.size - size, raw.size)
        return out
    }

    private fun multiply(scalar: BigInteger): Point {
        var result: Point? = null
        for (bit in scalar.bitLength() - 1 downTo 0) {
            result = result?.let { add(it, it) }
            if (scalar.testBit(bit)) result = result?.let { add(it, G) } ?: G
        }
        return requireNotNull(result) { "A zero key has no public key" }
    }

    /** Point addition; the scalars here never produce a point and its negative. */
    private fun add(a: Point, b: Point): Point {
        val slope = if (a.x == b.x) {
            a.x.multiply(a.x).multiply(THREE).multiply(a.y.shiftLeft(1).modInverse(P))
        } else {
            b.y.subtract(a.y).multiply(b.x.subtract(a.x).modInverse(P))
        }.mod(P)
        val x = slope.multiply(slope).subtract(a.x).subtract(b.x).mod(P)
        return Point(x, slope.multiply(a.x.subtract(x)).subtract(a.y).mod(P))
    }
}
