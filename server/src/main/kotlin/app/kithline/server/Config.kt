package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.protocol.Limits
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

data class ServerConfig(
    val dataDir: Path,
    val host: String = "0.0.0.0",
    /** HTTPS port, or null to disable the built-in TLS listener. */
    val httpsPort: Int? = 8443,
    /** Plain HTTP port. Only for tests or behind a TLS-terminating proxy on the same host. */
    val httpPort: Int? = null,
    val dbUrl: String? = null,
    val dbUser: String? = null,
    val dbPassword: String? = null,
    val phonePepper: ByteArray,
    val tlsKeystorePassword: String,
    /** Extra host names or IP addresses to put in the generated TLS certificate. */
    val tlsHosts: List<String> = emptyList(),
    val stunUrls: List<String> = emptyList(),
    val turnUrls: List<String> = emptyList(),
    val turnSecret: String? = null,
    val turnTtlSeconds: Long = 6 * 60 * 60,
    val maxAttachmentBytes: Long = Limits.DEFAULT_MAX_ATTACHMENT_BYTES,
    val partBytes: Int = Limits.DEFAULT_PART_BYTES,
    val attachmentRetentionDays: Int = 30,
    val accountStorageQuotaBytes: Long = 10L * 1024 * 1024 * 1024,
    val maxGroupMembers: Int = Limits.DEFAULT_MAX_GROUP_MEMBERS,
    val redisUrl: String? = null,
    val metricsToken: String? = null,
    /** Bearer token for operator endpoints. */
    val adminToken: String,
    /** Honour X-Forwarded-For. Enable only behind a proxy that overwrites the header. */
    val trustForwardedFor: Boolean = false,
    val registrationsPerHourPerIp: Int = 20,
    val lookupsPerHour: Int = 30,
    val lookupsPerDay: Int = 100,
) {
    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): ServerConfig {
            fun value(name: String): String? = env["KITHLINE_$name"]?.trim()?.takeIf { it.isNotEmpty() }
            fun list(name: String) = value(name)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
            fun port(name: String, default: Int?): Int? = when (val raw = value(name)) {
                null -> default
                "off" -> null
                else -> raw.toInt()
            }

            val dataDir = Paths.get(value("DATA_DIR") ?: "kithline-data").toAbsolutePath()
            Files.createDirectories(dataDir)
            val defaults = ServerConfig(dataDir = dataDir, phonePepper = ByteArray(0), tlsKeystorePassword = "", adminToken = "")
            return defaults.copy(
                host = value("HOST") ?: defaults.host,
                httpsPort = port("HTTPS_PORT", defaults.httpsPort),
                httpPort = port("HTTP_PORT", defaults.httpPort),
                dbUrl = value("DB_URL"),
                dbUser = value("DB_USER"),
                dbPassword = value("DB_PASSWORD"),
                phonePepper = value("PHONE_PEPPER")?.fromBase64()
                    ?: persistedSecret(dataDir.resolve("phone.pepper")).fromBase64(),
                tlsKeystorePassword = value("TLS_PASSWORD") ?: persistedSecret(dataDir.resolve("tls.password")),
                tlsHosts = list("TLS_HOSTS"),
                stunUrls = list("STUN_URLS"),
                turnUrls = list("TURN_URLS"),
                turnSecret = value("TURN_SECRET"),
                maxAttachmentBytes = value("MAX_ATTACHMENT_BYTES")?.toLong() ?: defaults.maxAttachmentBytes,
                attachmentRetentionDays = value("ATTACHMENT_RETENTION_DAYS")?.toInt() ?: defaults.attachmentRetentionDays,
                maxGroupMembers = value("MAX_GROUP_MEMBERS")?.toInt() ?: defaults.maxGroupMembers,
                redisUrl = value("REDIS_URL"),
                metricsToken = value("METRICS_TOKEN"),
                adminToken = value("ADMIN_TOKEN") ?: persistedSecret(dataDir.resolve("admin.token")),
                trustForwardedFor = value("TRUST_FORWARDED_FOR") == "true",
                registrationsPerHourPerIp = value("REGISTRATIONS_PER_HOUR")?.toInt() ?: defaults.registrationsPerHourPerIp,
            ).also { require(it.phonePepper.size >= 32) { "KITHLINE_PHONE_PEPPER must be at least 32 bytes (base64)" } }
        }

        /** Generates a random secret on first start and reuses it afterwards. */
        private fun persistedSecret(path: Path): String {
            if (!Files.exists(path)) {
                Files.writeString(path, Bytes.random(32).toBase64())
                runCatching { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")) }
            }
            return Files.readString(path).trim()
        }
    }
}
