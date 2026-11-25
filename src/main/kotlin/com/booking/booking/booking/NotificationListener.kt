package com.booking.booking.booking

import org.slf4j.LoggerFactory
import org.springframework.amqp.core.Message
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/** A failure that retrying can't fix: send straight to the DLQ. */
class PermanentFailure(message: String) : RuntimeException(message)

@Component
class NotificationListener(
    private val handler: NotificationHandler,
    private val json: JsonMapper,
    private val rabbit: RabbitTemplate,
    @Value("\${app.notifications.max-retries:3}") private val maxRetries: Int,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @RabbitListener(queues = [Amqp.QUEUE_NOTIFICATION])
    fun onMessage(message: Message) {
        val props = message.messageProperties
        val attempt = (props.headers["x-retry-count"] as? Number)?.toInt() ?: 0

        // We catch everything here, so this method never throws.
        // Returning normally = ack, so the endless redelivery loop can't happen anymore.
        try {
            val messageId = props.messageId ?: throw PermanentFailure("message has no message_id")
            val event = try {
                json.readValue(message.body, BookingCreatedEvent::class.java)
            } catch (e: Exception) {
                throw PermanentFailure("unreadable payload: ${e.message}")
            }

            log.info("Received {} messageId={} bookingId={} attempt={}", event.type, messageId, event.bookingId, attempt)
            handler.handle(messageId, event)

        } catch (e: PermanentFailure) {
            sendToDlq(message, attempt, "permanent: ${e.message}")
        } catch (e: Exception) {
            if (attempt < maxRetries) {
                props.setHeader("x-retry-count", attempt + 1)
                e.message?.take(200)?.let { props.setHeader("x-last-error", it) }
                rabbit.send("", Amqp.QUEUE_NOTIFICATIONS_RETRY, Message(message.body, props))
                log.warn("Attempt {} failed for messageId={}: {}. Retry {}/{} in {} ms",
                    attempt, props.messageId, e.message, attempt + 1, maxRetries, Amqp.RETRY_DELAY_MS)
            } else {
                sendToDlq(message, attempt, "gave up after ${attempt + 1} attempts: ${e.message}")
            }
        }
    }

    private fun sendToDlq(message: Message, attempt: Int, reason: String) {
        val props = message.messageProperties
        props.setHeader("x-retry-count", attempt)
        props.setHeader("x-dlq-reason", reason.take(300))
        rabbit.send("", Amqp.QUEUE_NOTIFICATIONS_DLQ, Message(message.body, props))
        log.error("DEAD-LETTERED messageId={} reason={}", props.messageId, reason)
    }
}
