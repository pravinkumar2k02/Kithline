package app.kithline.server

import app.kithline.protocol.AckRequest
import app.kithline.protocol.ApiError
import app.kithline.protocol.ClientFrame
import app.kithline.protocol.CreateUploadRequest
import app.kithline.protocol.LoginRequest
import app.kithline.protocol.LookupRequest
import app.kithline.protocol.PrivacySettings
import app.kithline.protocol.Protocol
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.ReplaceIdentityRequest
import app.kithline.protocol.ReportRequest
import app.kithline.protocol.SendRequest
import app.kithline.protocol.ServerFrame
import app.kithline.protocol.ServerInfo
import app.kithline.protocol.SetPhoneRequest
import app.kithline.protocol.UploadKeysRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.security.MessageDigest
import kotlinx.coroutines.launch

private const val CLOSE_UNAUTHORIZED: Short = 4401
private const val LOW_KEY_THRESHOLD = 20

fun ApplicationCall.remoteAddress(config: ServerConfig): String {
    val forwarded = if (config.trustForwardedFor) request.headers["X-Forwarded-For"]?.substringAfterLast(',')?.trim() else null
    return forwarded?.takeIf { it.isNotEmpty() } ?: request.origin.remoteHost
}

suspend fun ApplicationCall.principal(services: Services): Principal =
    services.auth.authenticate(request.headers["Authorization"])

fun ApplicationCall.pathAccount(): String = parameters["account"]?.takeIf { it.length <= 64 } ?: badRequest("invalid_account")

private suspend fun ApplicationCall.ok() = respond(HttpStatusCode.NoContent)

private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

fun Route.publicRoutes(services: Services) {
    val config = services.config
    get("/health") { call.respondText("ok") }
    get("/metrics") {
        val expected = config.metricsToken ?: notFound()
        if (!constantTimeEquals(call.request.headers["Authorization"].orEmpty(), "Bearer $expected")) unauthorized()
        call.respondText(services.metrics.registry.scrape(), ContentType.Text.Plain)
    }
    route("/v1") {
        get("/info") {
            call.respond(
                ServerInfo(
                    Protocol.API_VERSION, config.maxAttachmentBytes, config.partBytes, config.maxGroupMembers,
                    config.attachmentRetentionDays,
                ),
            )
        }
        post("/challenge") { call.respond(services.auth.createChallenge(call.remoteAddress(config))) }
        post("/register") { call.respond(services.auth.register(call.receive<RegisterRequest>(), call.remoteAddress(config))) }
        post("/login") { call.respond(services.auth.login(call.receive<LoginRequest>(), call.remoteAddress(config))) }
    }
    // Operator actions. The token is a file in the server's data directory.
    post("/admin/verify-number/{account}") {
        if (!constantTimeEquals(call.request.headers["Authorization"].orEmpty(), "Bearer ${config.adminToken}")) unauthorized()
        if (!services.directory.verifyNumber(call.pathAccount())) notFound("no_number_to_verify")
        call.ok()
    }
}

fun Route.accountRoutes(services: Services) {
    route("/v1") {
        get("/devices") { call.respond(services.accounts.devices(call.principal(services))) }
        delete("/devices/{device}") {
            val principal = call.principal(services)
            val device = call.parameters["device"]?.toIntOrNull() ?: badRequest("invalid_device")
            services.accounts.removeDevice(principal.accountId, device)
            call.ok()
        }
        delete("/account") {
            services.accounts.delete(call.principal(services))
            call.ok()
        }
        get("/account/export") { call.respond(services.accounts.export(call.principal(services))) }
        get("/account/privacy") { call.respond(services.accounts.privacy(call.principal(services).accountId)) }
        put("/account/privacy") {
            val principal = call.principal(services)
            services.accounts.setPrivacy(principal, call.receive<PrivacySettings>())
            call.ok()
        }
        get("/account/phone") { call.respond(services.directory.status(call.principal(services).accountId)) }
        put("/account/phone") {
            val principal = call.principal(services)
            call.respond(services.directory.setPhone(principal, call.receive<SetPhoneRequest>()))
        }
        post("/directory/lookup") {
            val principal = call.principal(services)
            val request = call.receive<LookupRequest>()
            call.respond(services.directory.lookup(principal, request.e164, call.remoteAddress(services.config)))
        }
        get("/blocks") { call.respond(services.accounts.blocks(call.principal(services).accountId)) }
        put("/blocks/{account}") {
            services.accounts.block(call.principal(services), call.pathAccount())
            call.ok()
        }
        delete("/blocks/{account}") {
            services.accounts.unblock(call.principal(services), call.pathAccount())
            call.ok()
        }
        post("/reports") {
            val principal = call.principal(services)
            services.accounts.report(principal, call.receive<ReportRequest>())
            call.ok()
        }
        get("/accounts/{account}") {
            call.respond(services.keys.accountView(call.principal(services), call.pathAccount()))
        }
        get("/accounts/{account}/presence") {
            call.respond(services.accounts.presence(call.principal(services), call.pathAccount()))
        }
    }
}

fun Route.messagingRoutes(services: Services) {
    route("/v1") {
        put("/keys") {
            val principal = call.principal(services)
            services.keys.upload(principal, call.receive<UploadKeysRequest>())
            call.ok()
        }
        get("/keys/count") { call.respond(services.keys.count(call.principal(services))) }
        post("/keys/identity") {
            val principal = call.principal(services)
            services.keys.replaceIdentity(principal, call.receive<ReplaceIdentityRequest>())
            call.ok()
        }
        get("/accounts/{account}/prekeys") {
            val principal = call.principal(services)
            val device = call.request.queryParameters["device"]?.toIntOrNull()
            call.respond(services.keys.bundles(principal, call.pathAccount(), device))
        }
        post("/accounts/{account}/messages") {
            val principal = call.principal(services)
            call.respond(services.messages.send(principal, call.pathAccount(), call.receive<SendRequest>()))
        }
        get("/messages") {
            val principal = call.principal(services)
            call.respond(services.messages.pending(principal, 0, app.kithline.protocol.Limits.MAX_PENDING_BATCH).first)
        }
        post("/messages/ack") {
            val principal = call.principal(services)
            services.messages.acknowledge(principal, call.receive<AckRequest>().ids)
            call.ok()
        }
    }
}

fun Route.socketRoutes(services: Services) {
    webSocket("/v1/ws") {
        val principal = try {
            services.auth.authenticate(call.request.headers["Authorization"])
        } catch (_: ApiException) {
            close(CloseReason(CLOSE_UNAUTHORIZED, "unauthorized"))
            return@webSocket
        }
        val connection = services.hub.register(principal)
        suspend fun emit(frame: ServerFrame) = send(Frame.Text(Protocol.json.encodeToString(ServerFrame.serializer(), frame)))

        val writer = launch {
            var cursor = 0L
            suspend fun flush() {
                do {
                    val (page, last) = services.messages.pending(principal, cursor, app.kithline.protocol.Limits.MAX_PENDING_BATCH)
                    page.envelopes.forEach { emit(ServerFrame.Delivery(it)) }
                    cursor = last
                } while (page.more)
            }
            flush()
            emit(ServerFrame.Drained)
            val stock = services.keys.count(principal)
            if (stock.oneTimePreKeys < LOW_KEY_THRESHOLD || stock.oneTimeKyberPreKeys < LOW_KEY_THRESHOLD) {
                emit(ServerFrame.KeysLow(stock.oneTimePreKeys, stock.oneTimeKyberPreKeys))
            }
            for (signal in connection.signals) {
                when (signal) {
                    ConnectionHub.Signal.Wake -> flush()
                    is ConnectionHub.Signal.Close -> {
                        close(CloseReason(CLOSE_UNAUTHORIZED, signal.reason))
                        break
                    }
                }
            }
        }
        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val message = runCatching { Protocol.json.decodeFromString(ClientFrame.serializer(), frame.readText()) }.getOrNull()
                    ?: continue
                when (message) {
                    is ClientFrame.Ack -> services.messages.acknowledge(principal, message.ids)
                }
            }
        } finally {
            services.hub.unregister(principal, connection)
            writer.cancel()
            services.auth.touch(principal)
        }
    }
}

fun Route.attachmentRoutes(services: Services) {
    route("/v1") {
        get("/calls/ice") { call.respond(services.turn.iceConfig(call.principal(services))) }
        post("/attachments") {
            val principal = call.principal(services)
            call.respond(services.attachments.create(principal, call.receive<CreateUploadRequest>().size))
        }
        get("/attachments/{id}/status") {
            call.respond(services.attachments.status(call.principal(services), call.pathId()))
        }
        put("/attachments/{id}/parts/{part}") {
            val principal = call.principal(services)
            val id = call.pathId()
            val part = call.parameters["part"]?.toIntOrNull() ?: badRequest("invalid_part")
            val declared = decode(call.request.headers["X-Content-SHA256"] ?: badRequest("missing_checksum"), "checksum", 32)
            val bytes = call.receive<ByteArray>()
            if (bytes.size > services.attachments.maxPartBytes) badRequest("invalid_part_size")
            services.attachments.putPart(principal, id, part, bytes, declared)
            call.respond(HttpStatusCode.NoContent)
        }
        post("/attachments/{id}/complete") {
            call.respond(services.attachments.complete(call.principal(services), call.pathId()))
        }
        get("/attachments/{id}") {
            call.principal(services)
            val id = call.pathId()
            val size = services.attachments.size(id)
            val range = parseRange(call.request.headers[HttpHeaders.Range], size)
            val span = range ?: ByteSpan(0, size - 1)
            call.response.headers.append(HttpHeaders.AcceptRanges, "bytes")
            if (range != null) call.response.headers.append(HttpHeaders.ContentRange, "bytes ${span.start}-${span.endInclusive}/$size")
            call.respondOutputStream(
                ContentType.Application.OctetStream,
                if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK,
                span.length,
            ) { services.attachments.write(id, span, this) }
        }
        delete("/attachments/{id}") {
            services.attachments.delete(call.principal(services), call.pathId())
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

private fun ApplicationCall.pathId(): String = parameters["id"]?.takeIf { it.length in 20..64 } ?: badRequest("invalid_id")

fun apiError(error: ApiException) = ApiError(error.code, error.message ?: error.code)
