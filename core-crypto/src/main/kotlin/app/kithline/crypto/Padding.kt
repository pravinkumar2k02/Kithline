package app.kithline.crypto

/** Pads plaintext to a multiple of [BLOCK] bytes so that ciphertext length reveals less. */
object Padding {
    const val BLOCK = 256
    private const val MARKER = 0x80.toByte()

    fun pad(data: ByteArray): ByteArray {
        val length = ((data.size + 1 + BLOCK - 1) / BLOCK) * BLOCK
        val out = data.copyOf(length)
        out[data.size] = MARKER
        return out
    }

    fun unpad(data: ByteArray): ByteArray {
        var index = data.size - 1
        while (index >= 0 && data[index] == 0.toByte()) index--
        if (data.isEmpty() || data.size % BLOCK != 0 || index < 0 || data[index] != MARKER) {
            throw CryptoException.Invalid("bad padding")
        }
        return data.copyOf(index)
    }
}
