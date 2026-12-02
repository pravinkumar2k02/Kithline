package app.kithline.server

import app.kithline.protocol.ServerAddress
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.CountDownLatch

fun main() {
    val config = ServerConfig.fromEnvironment()
    val server = KithlineServer(config)
    val stopped = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            server.close()
            stopped.countDown()
        },
    )
    server.start()
    println(banner(server))
    stopped.await()
}

private fun banner(server: KithlineServer): String = buildString {
    val config = server.config
    appendLine()
    appendLine("Kithline server is running. Data: ${config.dataDir}")
    config.httpPort?.let { appendLine("Plain HTTP (for a TLS proxy or local testing only): port $it") }
    val tls = server.tls ?: return@buildString
    val addresses = config.tlsHosts + Tls.lanAddresses()
    appendLine("Certificate SHA-256: ${tls.sha256}")
    appendLine()
    appendLine("In the app, scan the QR code or paste one of these lines:")
    for (address in addresses.distinct()) {
        appendLine("  " + ServerAddress("https://$address:${config.httpsPort}", tls.sha256).toUri())
    }
    appendLine("  (Android emulator on this computer) " + ServerAddress("https://10.0.2.2:${config.httpsPort}", tls.sha256).toUri())
    addresses.firstOrNull()?.let {
        appendLine()
        appendLine("QR for https://$it:${config.httpsPort}")
        appendLine(qr(ServerAddress("https://$it:${config.httpsPort}", tls.sha256).toUri()))
    }
}

/** Two characters per module on a forced light background, so it scans from any console theme. */
private fun qr(text: String): String {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 1, 1, mapOf(EncodeHintType.MARGIN to 2))
    return (0 until matrix.height).joinToString("\n") { y ->
        (0 until matrix.width).joinToString("", prefix = "\u001b[30;107m", postfix = "\u001b[0m") { x ->
            if (matrix[x, y]) "██" else "  "
        }
    }
}
