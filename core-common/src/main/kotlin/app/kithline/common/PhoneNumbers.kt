package app.kithline.common

import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat

/** E.164 normalisation with Google's libphonenumber. */
object PhoneNumbers {
    private val util: PhoneNumberUtil by lazy { PhoneNumberUtil.getInstance() }

    /**
     * Returns the E.164 form, or null when the input is not a valid number. Without a [defaultRegion]
     * the input must start with "+" and a country code.
     */
    fun toE164(input: String, defaultRegion: String? = null): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.length > 40) return null
        if (defaultRegion == null && !trimmed.startsWith("+")) return null
        return try {
            val number = util.parse(trimmed, defaultRegion ?: "ZZ")
            if (util.isValidNumber(number)) util.format(number, PhoneNumberFormat.E164) else null
        } catch (_: NumberParseException) {
            null
        }
    }

    /** True only for a string that already is a valid, canonical E.164 number. */
    fun isCanonicalE164(value: String): Boolean = toE164(value) == value
}
