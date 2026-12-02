package app.kithline.server

import app.kithline.protocol.DeviceMismatch
import io.ktor.http.HttpStatusCode

class ApiException(val status: HttpStatusCode, val code: String, message: String = code) : RuntimeException(message)

class MismatchException(val mismatch: DeviceMismatch) : RuntimeException("device mismatch")

fun badRequest(code: String, message: String = code): Nothing = throw ApiException(HttpStatusCode.BadRequest, code, message)
fun unauthorized(code: String = "unauthorized"): Nothing = throw ApiException(HttpStatusCode.Unauthorized, code)
fun forbidden(code: String = "forbidden"): Nothing = throw ApiException(HttpStatusCode.Forbidden, code)
fun notFound(code: String = "not_found"): Nothing = throw ApiException(HttpStatusCode.NotFound, code)
fun conflict(code: String): Nothing = throw ApiException(HttpStatusCode.Conflict, code)
fun tooMany(): Nothing = throw ApiException(HttpStatusCode.TooManyRequests, "rate_limited", "Too many requests")
