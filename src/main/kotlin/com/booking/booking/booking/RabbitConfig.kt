package com.booking.booking.booking

import org.springframework.amqp.core.Binding
import org.springframework.amqp.core.BindingBuilder
import org.springframework.amqp.core.Queue
import org.springframework.amqp.core.QueueBuilder
import org.springframework.amqp.core.TopicExchange
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

object Amqp {
    const val EXCHANGE = "booking.events"
    const val ROUTING_BOOKING_CREATED = "booking.created"
    const val QUEUE_NOTIFICATION = "notifications"
    const val QUEUE_NOTIFICATIONS_RETRY = "notifications.retry"
    const val QUEUE_NOTIFICATIONS_DLQ = "notifications.dlq"
    const val RETRY_DELAY_MS = 5_000
}

@Configuration
class RabbitConfig {
    @Bean
    fun bookingExchange() = TopicExchange(Amqp.EXCHANGE, true, false)

    @Bean
    fun notificationQueue(): Queue = QueueBuilder.durable(Amqp.QUEUE_NOTIFICATION).build()

    @Bean
    fun notificationBinding(): Binding =
        BindingBuilder.bind(notificationQueue()).to(bookingExchange()).with(
            Amqp.ROUTING_BOOKING_CREATED
        )

    @Bean
    fun notificationsRetryQueue(): Queue =
        QueueBuilder.durable(Amqp.QUEUE_NOTIFICATIONS_RETRY).ttl(Amqp.RETRY_DELAY_MS)
            .deadLetterExchange("").deadLetterRoutingKey(Amqp.QUEUE_NOTIFICATION).build()

    @Bean
    fun notificationDlq(): Queue = QueueBuilder.durable(Amqp.QUEUE_NOTIFICATIONS_DLQ).build()
}