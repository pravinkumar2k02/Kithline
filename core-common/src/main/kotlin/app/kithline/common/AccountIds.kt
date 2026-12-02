package app.kithline.common

/** Random 128-bit account identifiers written in Crockford base32 (26 characters). */
object AccountIds {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val LENGTH = 26

    fun generate(): String = encode(Bytes.random(16))

    fun encode(bytes: ByteArray): String {
        require(bytes.size == 16)
        var value = java.math.BigInteger(1, bytes)
        val chars = CharArray(LENGTH)
        val base = java.math.BigInteger.valueOf(32)
        for (i in LENGTH - 1 downTo 0) {
            val (quotient, remainder) = value.divideAndRemainder(base)
            chars[i] = ALPHABET[remainder.toInt()]
            value = quotient
        }
        return String(chars)
    }

    fun isValid(id: String): Boolean = id.length == LENGTH && id.all { it in ALPHABET } && id[0] <= '7'

    /** Accepts what people type: spaces, dashes, lower case, O for 0, I or L for 1. */
    fun parse(input: String): String? {
        val cleaned = input.trim().uppercase().removePrefix("KL-")
            .filterNot { it == '-' || it.isWhitespace() }
            .map { if (it == 'O') '0' else if (it == 'I' || it == 'L') '1' else it }
            .joinToString("")
        return cleaned.takeIf(::isValid)
    }

    fun display(id: String): String = "KL-" + id.chunked(5).joinToString("-")
}
