package app.kithline.common

/** Account ids for accounts without a server: derived from the account's relay signing key. */
object RelayIds {
    private val PUBLIC_KEY = Regex("[0-9a-f]{64}")

    fun isPublicKey(value: String): Boolean = PUBLIC_KEY.matches(value)

    fun accountId(publicKeyHex: String): String {
        require(isPublicKey(publicKeyHex)) { "bad relay key" }
        return AccountIds.encode(Bytes.sha256("kithline/account/v1".toByteArray(), publicKeyHex.fromHex()).copyOf(16))
    }
}
