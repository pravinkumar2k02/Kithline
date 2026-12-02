package app.kithline.server

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration

/** Operational numbers only: no account ids, phone numbers or content in any label. */
class Metrics(hub: ConnectionHub) {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val accepted = registry.counter("kithline_envelopes_accepted_total")
    private val latency = Timer.builder("kithline_envelope_delivery_latency")
        .publishPercentileHistogram()
        .register(registry)

    init {
        Gauge.builder("kithline_websocket_connections", hub) { it.size.toDouble() }.register(registry)
    }

    fun envelopesAccepted(count: Int) = accepted.increment(count.toDouble())

    fun deliveryLatency(millis: Long) = latency.record(Duration.ofMillis(millis.coerceAtLeast(0)))
}
