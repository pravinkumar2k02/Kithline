package app.kithline.designsystem

import androidx.annotation.StringRes
import app.kithline.crypto.CryptoException
import app.kithline.engine.UnsupportedServer
import app.kithline.network.ApiFailure
import app.kithline.network.CertificateMismatch
import app.kithline.network.NetworkFailure

/** The message to show for a failed action. Details of failures are never shown or logged. */
@StringRes
fun errorMessage(error: Throwable): Int = when (error) {
    is CertificateMismatch -> R.string.error_certificate
    is NetworkFailure -> R.string.error_network
    is UnsupportedServer -> R.string.error_unsupported_server
    is CryptoException.UntrustedIdentity -> R.string.error_key_changed
    is ApiFailure -> when {
        error.status == 429 -> R.string.error_rate_limited
        error.status == 404 -> R.string.error_not_found
        error.code == "needs_server" -> R.string.error_needs_server
        error.code == "number_verified_elsewhere" -> R.string.error_number_taken
        error.status == 413 -> R.string.error_too_large
        else -> R.string.error_generic
    }
    else -> R.string.error_generic
}
