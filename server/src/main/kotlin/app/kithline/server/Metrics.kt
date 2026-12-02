package app.kithline.server

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration

/** Operational numbers only: no account ids, phone numbers or content in any label. */
class Metrics(hub: ConnectionHub) {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    // Registered on first use, after the HTTP plugin has configured the registry.
    private val accepted by lazy { registry.counter("kithline_envelopes_accepted_total") }
    private val latency by lazy {
        Timer.builder("kithline_envelope_delivery_latency").publishPercentileHistogram().register(registry)
    }
    private val connections = hub

    fun registerGauges() {
        Gauge.builder("kithline_websocket_connections", connections) { it.size.toDouble() }.register(registry)
    }

    fun envelopesAccepted(count: Int) = accepted.increment(count.toDouble())

    fun deliveryLatency(millis: Long) = latency.record(Duration.ofMillis(millis.coerceAtLeast(0)))
}
