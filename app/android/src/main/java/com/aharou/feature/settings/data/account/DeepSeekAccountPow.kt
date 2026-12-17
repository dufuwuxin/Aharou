package com.aharou.feature.settings.data.account

import com.google.gson.JsonObject
import java.util.Base64

/** DeepSeekHashV1 uses SHA3 padding and Keccak rounds 1..23 (round zero is omitted). */
internal object DeepSeekAccountPow {
    private const val KECCAK_LANE_SIDE = 5
    private const val KECCAK_ROW_Y2_OFFSET = 10
    private const val KECCAK_ROW_Y3_OFFSET = 15
    private const val KECCAK_ROW_Y4_OFFSET = 20
    private const val KECCAK_PI_X_FACTOR = 2
    private const val KECCAK_PI_Y_FACTOR = 3
    private const val KECCAK_LANE_BYTES = 8
    private const val SHA3_256_RATE_BYTES = 136
    private const val SHA3_PADDING_SUFFIX = 6
    private const val BYTE_MSB_MASK = 128
    private const val LFSR_STATE_MASK = 255
    private const val UNSIGNED_BYTE_MASK = 255L
    private const val LFSR_FEEDBACK_POLYNOMIAL = 0x71
    private const val LFSR_TAP_COUNT_PER_ROUND = 7
    private const val LAST_KECCAK_ROUND = 23
    private const val MAX_CHALLENGE_SALT_LENGTH = 4096
    private const val MAX_CHALLENGE_SIGNATURE_LENGTH = 8192
    private const val MILLISECONDS_PER_SECOND = 1000L
    private const val MAX_POW_DIFFICULTY = 5_000_000L
    private const val HEX_RADIX = 16
    private const val RHO_ROTATION_X0_Y0 = 0
    private const val RHO_ROTATION_X1_Y0 = 1
    private const val RHO_ROTATION_X2_Y0 = 62
    private const val RHO_ROTATION_X3_Y0 = 28
    private const val RHO_ROTATION_X4_Y0 = 27
    private const val RHO_ROTATION_X0_Y1 = 36
    private const val RHO_ROTATION_X1_Y1 = 44
    private const val RHO_ROTATION_X2_Y1 = 6
    private const val RHO_ROTATION_X3_Y1 = 55
    private const val RHO_ROTATION_X4_Y1 = 20
    private const val RHO_ROTATION_X0_Y2 = 3
    private const val RHO_ROTATION_X1_Y2 = 10
    private const val RHO_ROTATION_X2_Y2 = 43
    private const val RHO_ROTATION_X3_Y2 = 25
    private const val RHO_ROTATION_X4_Y2 = 39
    private const val RHO_ROTATION_X0_Y3 = 41
    private const val RHO_ROTATION_X1_Y3 = 45
    private const val RHO_ROTATION_X2_Y3 = 15
    private const val RHO_ROTATION_X3_Y3 = 21
    private const val RHO_ROTATION_X4_Y3 = 8
    private const val RHO_ROTATION_X0_Y4 = 18
    private const val RHO_ROTATION_X1_Y4 = 2
    private const val RHO_ROTATION_X2_Y4 = 61
    private const val RHO_ROTATION_X3_Y4 = 56
    private const val RHO_ROTATION_X4_Y4 = 14
    private val rotations = intArrayOf(
        RHO_ROTATION_X0_Y0, RHO_ROTATION_X1_Y0, RHO_ROTATION_X2_Y0, RHO_ROTATION_X3_Y0, RHO_ROTATION_X4_Y0,
        RHO_ROTATION_X0_Y1, RHO_ROTATION_X1_Y1, RHO_ROTATION_X2_Y1, RHO_ROTATION_X3_Y1, RHO_ROTATION_X4_Y1,
        RHO_ROTATION_X0_Y2, RHO_ROTATION_X1_Y2, RHO_ROTATION_X2_Y2, RHO_ROTATION_X3_Y2, RHO_ROTATION_X4_Y2,
        RHO_ROTATION_X0_Y3, RHO_ROTATION_X1_Y3, RHO_ROTATION_X2_Y3, RHO_ROTATION_X3_Y3, RHO_ROTATION_X4_Y3,
        RHO_ROTATION_X0_Y4, RHO_ROTATION_X1_Y4, RHO_ROTATION_X2_Y4, RHO_ROTATION_X3_Y4, RHO_ROTATION_X4_Y4
    )

    // Generate the Keccak round constants from its 8-bit LFSR, independently of provider code.
    private val constants = LongArray(size = 24).also { values ->
        var register = 1
        for (round in values.indices) {
            var value = 0L
            for (bit in 0 until LFSR_TAP_COUNT_PER_ROUND) {
                if (register and 1 != 0) value = value xor (1L shl ((1 shl bit) - 1))
                register = ((register shl 1) xor
                    (if (register and BYTE_MSB_MASK != 0) LFSR_FEEDBACK_POLYNOMIAL else 0)) and LFSR_STATE_MASK
            }
            values[round] = value
        }
    }

    fun digest(input: ByteArray): ByteArray {
        val padded = input.copyOf((input.size / SHA3_256_RATE_BYTES + 1) * SHA3_256_RATE_BYTES)
        padded[input.size] = SHA3_PADDING_SUFFIX.toByte()
        padded[padded.lastIndex] = (padded.last().toInt() or BYTE_MSB_MASK).toByte()
        val state = LongArray(size = 25)
        val columns = LongArray(size = 5)
        val moved = LongArray(size = 25)
        for (offset in padded.indices step SHA3_256_RATE_BYTES) {
            for (i in 0 until SHA3_256_RATE_BYTES) state[i / KECCAK_LANE_BYTES] =
                state[i / KECCAK_LANE_BYTES] xor
                    ((padded[offset + i].toLong() and UNSIGNED_BYTE_MASK) shl
                        (KECCAK_LANE_BYTES * (i % KECCAK_LANE_BYTES)))
            for (round in 1..LAST_KECCAK_ROUND) {
                for (x in columns.indices) columns[x] =
                    state[x] xor state[x + KECCAK_LANE_SIDE] xor state[x + KECCAK_ROW_Y2_OFFSET] xor
                    state[x + KECCAK_ROW_Y3_OFFSET] xor state[x + KECCAK_ROW_Y4_OFFSET]
                for (x in columns.indices) {
                    val d = columns[(x + columns.lastIndex) % columns.size] xor
                        java.lang.Long.rotateLeft(columns[(x + 1) % columns.size], 1)
                    for (y in columns.indices) state[x + KECCAK_LANE_SIDE * y] =
                        state[x + KECCAK_LANE_SIDE * y] xor d
                }
                for (x in columns.indices) for (y in columns.indices) {
                    val destination = y + KECCAK_LANE_SIDE *
                        ((KECCAK_PI_X_FACTOR * x + KECCAK_PI_Y_FACTOR * y) % KECCAK_LANE_SIDE)
                    moved[destination] = java.lang.Long.rotateLeft(
                        state[x + KECCAK_LANE_SIDE * y], rotations[x + KECCAK_LANE_SIDE * y]
                    )
                }
                for (x in columns.indices) for (y in columns.indices) {
                    val lane = x + KECCAK_LANE_SIDE * y
                    state[lane] = moved[lane] xor
                        (moved[(x + 1) % columns.size + KECCAK_LANE_SIDE * y].inv() and
                            moved[(x + 2) % columns.size + KECCAK_LANE_SIDE * y])
                }
                state[0] = state[0] xor constants[round]
            }
        }
        return ByteArray(size = 32) {
            (state[it / KECCAK_LANE_BYTES] ushr
                (KECCAK_LANE_BYTES * (it % KECCAK_LANE_BYTES))).toByte()
        }
    }

    fun header(challenge: JsonObject, checkActive: () -> Unit, now: () -> Long = System::currentTimeMillis): String {
        fun invalid(): Nothing = throw AccountProviderException(
            "invalid_pow",
            "Invalid or unsupported DeepSeek challenge"
        )
        if (challenge.text("algorithm") != "DeepSeekHashV1") invalid()
        val salt = challenge.text("salt")?.takeIf { it.length <= MAX_CHALLENGE_SALT_LENGTH } ?: invalid()
        val signature = challenge.text("signature")?.takeIf { it.length <= MAX_CHALLENGE_SIGNATURE_LENGTH } ?: invalid()
        val expires = challenge.text("expire_at")?.toLongOrNull()?.takeIf {
            it in 1..Long.MAX_VALUE / MILLISECONDS_PER_SECOND
        } ?: invalid()
        val difficulty = challenge.text("difficulty")?.toLongOrNull()?.takeIf {
            it in 1..MAX_POW_DIFFICULTY
        } ?: invalid()
        val hex = challenge.text("challenge")?.takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) } ?: invalid()
        if (challenge.text("target_path") != null && challenge.text("target_path") !=
            DeepSeekAccountProtocol.COMPLETION) invalid()
        val target = ByteArray(size = 32) { hex.substring(it * 2, it * 2 + 2).toInt(HEX_RADIX).toByte() }
        fun active() {
            checkActive()
            if (now() >= expires * MILLISECONDS_PER_SECOND) throw AccountProviderException(
                "pow_expired", "DeepSeek challenge expired",
                httpStatus = 408)
        }
        for (answer in 0 until difficulty) {
            active()
            if (!digest("${salt}_${expires}_$answer".toByteArray(Charsets.UTF_8)).contentEquals(target)) continue
            active()
            return Base64.getEncoder().encodeToString(JsonObject().apply {
                addProperty("algorithm", "DeepSeekHashV1"); addProperty("challenge", hex)
                addProperty("salt", salt); addProperty("answer", answer)
                addProperty("signature", signature); addProperty("target_path", DeepSeekAccountProtocol.COMPLETION)
            }.toString().toByteArray(Charsets.UTF_8))
        }
        throw AccountProviderException("pow_unsolved", "DeepSeek challenge has no solution in its declared range")
    }
}
