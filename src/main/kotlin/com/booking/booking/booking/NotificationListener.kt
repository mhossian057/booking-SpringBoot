package com.booking.booking.booking

import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.amqp.core.Message
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

class PermanentFailure(message: String) : RuntimeException(message)

@Component
class NotificationListener(
    private val handler: NotificationHandler,
    private val json: JsonMapper,
    private val rabbit: RabbitTemplate,
    private val metrics: MeterRegistry,
    @Value($$"${app.notifications.max-retries:3}") private val maxRetries: Int,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @RabbitListener(queues = [Amqp.QUEUE_NOTIFICATION])
    fun onMessage(message: Message) {
        val props = message.messageProperties
        val attempt = (props.headers["x-retry-count"] as? Number)?.toInt() ?: 0

        // Same ID as the HTTP request that created the booking
        MDC.put("cid", props.headers["x-correlation-id"]?.toString() ?: props.messageId ?: "none")
        try {
            process(message, attempt)
        } finally {
            MDC.remove("cid")
        }
    }

    private fun process(message: Message, attempt: Int) {
        val props = message.messageProperties
        try {
            val messageId = props.messageId ?: throw PermanentFailure("message has no message_id")
            val event = try {
                json.readValue(message.body, BookingCreatedEvent::class.java)
            } catch (e: Exception) {
                throw PermanentFailure("unreadable payload: ${e.message}")
            }

            log.info(
                "Received {} messageId={} bookingId={} attempt={}",
                event.type,
                messageId,
                event.bookingId,
                attempt
            )
            val sent = handler.handle(messageId, event)
            // Counted here, after the handler's transaction has committed
            metrics.counter("notifications.processed", "result", if (sent) "sent" else "duplicate")
                .increment()

        } catch (e: PermanentFailure) {
            sendToDlq(message, attempt, "permanent: ${e.message}", "permanent")
        } catch (e: Exception) {
            if (attempt < maxRetries) {
                props.setHeader("x-retry-count", attempt + 1)
                e.message?.take(200)?.let { props.setHeader("x-last-error", it) }
                rabbit.send("", Amqp.QUEUE_NOTIFICATIONS_RETRY, Message(message.body, props))
                metrics.counter("notifications.retried").increment()
                log.warn(
                    "Attempt {} failed for messageId={}: {}. Retry {}/{} in {} ms",
                    attempt,
                    props.messageId,
                    e.message,
                    attempt + 1,
                    maxRetries,
                    Amqp.RETRY_DELAY_MS
                )
            } else {
                sendToDlq(
                    message,
                    attempt,
                    "gave up after ${attempt + 1} attempts: ${e.message}",
                    "exhausted"
                )
            }
        }
    }

    private fun sendToDlq(message: Message, attempt: Int, reason: String, kind: String) {
        val props = message.messageProperties
        props.setHeader("x-retry-count", attempt)
        props.setHeader("x-dlq-reason", reason.take(300))
        rabbit.send("", Amqp.QUEUE_NOTIFICATIONS_DLQ, Message(message.body, props))
        metrics.counter("notifications.dead_lettered", "reason", kind).increment()
        log.error("DEAD-LETTERED messageId={} reason={}", props.messageId, reason)
    }
}
