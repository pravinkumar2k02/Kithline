package app.kithline.network

import app.kithline.protocol.DeviceMismatch
import java.io.IOException

/** The server answered with an error. [code] is the machine-readable reason. */
class ApiFailure(val status: Int, val code: String) : IOException("server refused: $status $code")

/** The envelopes did not match the destination's current devices. */
class MismatchFailure(val mismatch: DeviceMismatch) : IOException("device list changed")

/** The server could not be reached or the connection broke. Worth retrying. */
class NetworkFailure(cause: Throwable) : IOException("network failure: ${cause.javaClass.simpleName}", cause)

/** The server's certificate is not the one pinned during setup. Never retried silently. */
class CertificateMismatch : IOException("server certificate does not match the saved fingerprint")
