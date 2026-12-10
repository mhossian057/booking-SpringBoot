package com.booking.booking.booking

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import org.springframework.amqp.core.AmqpAdmin
import org.springframework.stereotype.Component

@Component
class QueueMetrics(private val admin: AmqpAdmin) : MeterBinder {

    override fun bindTo(registry: MeterRegistry) {
        listOf(
            Amqp.QUEUE_NOTIFICATION, Amqp.QUEUE_NOTIFICATIONS_RETRY, Amqp.QUEUE_NOTIFICATIONS_DLQ
        ).forEach { q ->
            Gauge.builder("rabbit.queue.depth") {
                // Asks RabbitMQ each time the metric is read. NaN = RabbitMQ unreachable.
                admin.getQueueInfo(q)?.messageCount?.toDouble() ?: Double.NaN
            }.tag("queue", q).register(registry)
        }
    }
}
