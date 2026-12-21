package org.ninecog.cognitive.federated

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToLong

/**
 * Pairwise-mask secure aggregation (Bonawitz et al., CCS 2017, without the dropout-recovery
 * secret sharing).
 *
 * Every participant i holds an ECDH (P-256) key pair. For each pair (i, j) both sides derive the same
 * shared secret by Diffie-Hellman key agreement and expand it, per round, into a pseudo-random
 * mask vector m_ij with HMAC-SHA256 in counter mode. Participant i uploads
 *
 *     y_i = q(x_i) + Σ_{j > i} m_ij − Σ_{j < i} m_ij   (mod 2^64)
 *
 * where q is fixed-point quantisation with [SCALE_BITS] fractional bits. In the sum over all
 * participants every mask appears once with + and once with −, so Σ y_i = Σ q(x_i) exactly
 * (wrapping 64-bit arithmetic), while each single y_i is indistinguishable from random to the
 * server, which only ever sees masked vectors and public keys.
 *
 * Limits: there is no dropout recovery, so every participant whose public key was used must
 * upload, or the masks do not cancel and the sum is garbage; quantisation adds at most
 * 2^-(SCALE_BITS+1) absolute error per value and participant; and the summed values must stay
 * within ±2^(63−SCALE_BITS) (about ±8.8e12). The protocol protects updates from the aggregator,
 * not from participants colluding with it.
 */
object SecureAggregation {

    /** Fractional bits of the fixed-point encoding. */
    const val SCALE_BITS: Int = 20

    private val SCALE: Double = (1L shl SCALE_BITS).toDouble()

    /** Fixed-point encoding of [values] (round to nearest multiple of 2^-SCALE_BITS). */
    fun quantize(values: DoubleArray): LongArray = LongArray(values.size) { i ->
        require(values[i].isFinite()) { "cannot aggregate a non-finite value" }
        (values[i] * SCALE).roundToLong()
    }

    /** Inverse of [quantize] for a (summed) fixed-point vector. */
    fun dequantize(values: LongArray): DoubleArray = DoubleArray(values.size) { i -> values[i] / SCALE }

    /**
     * Server side: sum masked vectors (wrapping 64-bit addition, so the pairwise masks cancel)
     * and decode the result. All vectors must have the same length.
     */
    fun aggregate(maskedInputs: List<LongArray>): DoubleArray {
        require(maskedInputs.isNotEmpty()) { "nothing to aggregate" }
        val size = maskedInputs.first().size
        require(maskedInputs.all { it.size == size }) { "masked vectors have differing dimensions" }
        val sum = LongArray(size)
        maskedInputs.forEach { v -> for (i in 0 until size) sum[i] += v[i] }
        return dequantize(sum)
    }

    /** Big-endian byte encoding of a masked vector (for transport or [FederatedLearningEngine.ModelUpdate.encryptedPayload]). */
    fun encode(masked: LongArray): ByteArray {
        val buffer = ByteBuffer.allocate(masked.size * 8)
        masked.forEach { buffer.putLong(it) }
        return buffer.array()
    }

    /** Inverse of [encode]. */
    fun decode(bytes: ByteArray): LongArray {
        require(bytes.size % 8 == 0) { "payload is not a whole number of 64-bit values" }
        val buffer = ByteBuffer.wrap(bytes)
        return LongArray(bytes.size / 8) { buffer.getLong() }
    }
}

/**
 * One participant's side of [SecureAggregation]. It generates its ECDH (P-256) key pair on construction
 * (the private key never leaves this object); [publicKey] is what the participant sends to the
 * server for distribution to its peers.
 */
class SecureAggregationClient(val participantId: String) {

    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** X.509-encoded ECDH (P-256) public key. */
    val publicKey: ByteArray get() = keyPair.public.encoded

    /**
     * Masked, quantised [values] for round [roundId]. [peerPublicKeys] maps every other
     * participant of the round (by id) to its public key; an entry for this participant itself is
     * ignored. Participant ids order the pairs, so all participants must use the same ids.
     */
    fun maskInput(values: DoubleArray, roundId: Int, peerPublicKeys: Map<String, ByteArray>): LongArray {
        val result = SecureAggregation.quantize(values)
        peerPublicKeys.forEach { (peerId, peerKey) ->
            if (peerId == participantId) return@forEach
            val mask = pairwiseMask(peerKey, roundId, values.size)
            val add = participantId < peerId
            for (i in result.indices) {
                result[i] = if (add) result[i] + mask[i] else result[i] - mask[i]
            }
        }
        return result
    }

    /** Mask shared with the holder of [peerPublicKey]: HMAC-SHA256(secret, round ‖ block) blocks as longs. */
    private fun pairwiseMask(peerPublicKey: ByteArray, roundId: Int, size: Int): LongArray {
        val peerKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPublicKey))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(peerKey, true)
        val secret = agreement.generateSecret()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val mask = LongArray(size)
        var filled = 0
        var block = 0
        while (filled < size) {
            mac.update(ByteBuffer.allocate(8).putInt(roundId).putInt(block++).array())
            val bytes = ByteBuffer.wrap(mac.doFinal())
            while (filled < size && bytes.remaining() >= 8) mask[filled++] = bytes.getLong()
        }
        return mask
    }
}
