package com.booking.booking

import com.booking.booking.auth.UserRepository
import com.booking.booking.booking.Amqp
import com.booking.booking.booking.BookingService
import com.booking.booking.booking.Slot
import com.booking.booking.booking.SlotRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.amqp.core.AmqpAdmin
import org.springframework.amqp.core.Message
import org.springframework.amqp.core.MessageProperties
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.server.ResponseStatusException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.awaitility.Awaitility.await

@SpringBootTest(properties = ["app.notifications.max-retries=1"])   // 1 retry keeps the DLQ test to ~5 s
@Import(TestcontainersConfiguration::class)
class BookingFlowIntegrationTest @Autowired constructor(
    private val bookingService: BookingService,
    private val slots: SlotRepository,
    private val users: UserRepository,
    private val rabbit: RabbitTemplate,
    private val amqpAdmin: AmqpAdmin,
    private val jdbc: JdbcTemplate,
) {
    private val wait = await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))

    @BeforeEach
    fun emptyDlq() {
        amqpAdmin.purgeQueue(Amqp.QUEUE_NOTIFICATIONS_DLQ, false)
    }

    // ---------- Step 3: the database prevents double booking ----------

    @Test
    fun `20 parallel bookings for one slot - exactly one wins`() {
        val slotId = newSlot()
        val userId = adminId()
        val pool = Executors.newFixedThreadPool(20)
        val startGun = CountDownLatch(1)

        val results = (1..20).map {
            pool.submit<Int> {
                startGun.await()                       // all 20 threads fire at the same moment
                try {
                    bookingService.book(slotId, userId); 201
                } catch (e: ResponseStatusException) {
                    e.statusCode.value()
                }
                // Any OTHER exception (e.g. a constraint-name typo -> raw DataIntegrityViolationException)
                // escapes, and the test fails. That is exactly the step 3 bug.
            }
        }
        startGun.countDown()
        val codes = results.map { it.get(15, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(1, codes.count { it == 201 }, "codes=$codes")
        assertEquals(19, codes.count { it == 409 }, "codes=$codes")
    }

    // ---------- Steps 4 + 5: booking -> event -> consumer -> notification ----------

    @Test
    fun `a booking produces exactly one notification`() {
        val booking = bookingService.book(newSlot(), adminId())

        wait.untilAsserted {
            assertEquals(
                1,
                count("SELECT count(*) FROM notifications WHERE booking_id = ?", booking.id)
            )
        }
    }

    // ---------- Step 5: idempotency ----------

    @Test
    fun `the same message delivered three times sends one notification`() {
        val messageId = UUID.randomUUID().toString()
        val bookingId = Random.nextLong(1_000_000, 9_000_000)
        repeat(3) { publish(messageId, eventJson(messageId, bookingId)) }

        // Wait until all three copies have been consumed...
        wait.untilAsserted {
            assertEquals(
                1,
                count("SELECT count(*) FROM processed_messages WHERE message_id = ?", messageId)
            )
            assertEquals(0, depth(Amqp.QUEUE_NOTIFICATION))
        }
        // ...then check that only one notification went out
        assertEquals(1, count("SELECT count(*) FROM notifications WHERE message_id = ?", messageId))
    }

    // ---------- Step 6: retries and dead-letter queue ----------

    @Test
    fun `a message that keeps failing is retried then dead-lettered`() {
        val messageId = UUID.randomUUID().toString()
        publish(
            messageId,
            eventJson(messageId, bookingId = -1)
        )   // -1 = the test hook from step 6.5

        wait.untilAsserted { assertEquals(1, depth(Amqp.QUEUE_NOTIFICATIONS_DLQ)) }

        val parked = rabbit.receive(Amqp.QUEUE_NOTIFICATIONS_DLQ)!!
        assertEquals(messageId, parked.messageProperties.messageId)
        assertEquals(1, (parked.messageProperties.headers["x-retry-count"] as Number).toInt())
        assertEquals(0, count("SELECT count(*) FROM notifications WHERE message_id = ?", messageId))
    }

    @Test
    fun `unreadable JSON goes straight to the dead-letter queue`() {
        publish(UUID.randomUUID().toString(), "this is not json")

        wait.untilAsserted { assertEquals(1, depth(Amqp.QUEUE_NOTIFICATIONS_DLQ)) }

        val parked = rabbit.receive(Amqp.QUEUE_NOTIFICATIONS_DLQ)!!
        assertEquals(
            0,
            (parked.messageProperties.headers["x-retry-count"] as Number).toInt()
        )  // no retries
    }

    // ---------- helpers ----------

    private fun adminId(): Long = users.findByEmail("admin@booking.local")!!.id!!

    // Random start time far in the future, so tests never collide on uq_slot_start
    private fun newSlot(): Long {
        val start =
            Instant.parse("2030-01-01T00:00:00Z").plusSeconds(Random.nextLong(1, 5_000_000) * 60)
        return slots.save(Slot(startsAt = start, endsAt = start.plusSeconds(45 * 60))).id!!
    }

    private fun eventJson(eventId: String, bookingId: Long) =
        """{"eventId":"$eventId","bookingId":$bookingId,"slotId":1,"userId":1,""" +
                """"occurredAt":"2030-01-01T00:00:00Z","type":"BookingCreated"}"""

    private fun publish(messageId: String, body: String) {
        val props = MessageProperties().apply {
            this.messageId = messageId
            contentType = MessageProperties.CONTENT_TYPE_JSON
        }
        rabbit.send(Amqp.EXCHANGE, Amqp.ROUTING_BOOKING_CREATED, Message(body.toByteArray(), props))
    }

    private fun count(sql: String, arg: Any?): Int =
        jdbc.queryForObject(sql, Int::class.java, arg)!!

    private fun depth(queue: String): Int =
        (amqpAdmin.getQueueInfo(queue)?.messageCount ?: -1).toInt()
}
