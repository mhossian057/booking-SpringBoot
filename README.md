# Booking Service: events, idempotency and retries

A small Kotlin + Spring Boot 4 service that books time slots and sends a notification
for each booking through RabbitMQ. Built to practise the parts of backend work that
matter in production: correctness under concurrency, reliable messaging, and operability.

## Architecture

```
POST /bookings (JWT)
   │
   ▼
[API] ──INSERT──► PostgreSQL   UNIQUE(slot_id) → 409 if the slot is taken
   │
   └─ after commit ─► exchange booking.events ─► queue notifications
                                                     │
                                               [Consumer]
                         message_id already processed? → skip (idempotent)
                          fails? → notifications.retry (5 s TTL) → back to queue
                         failed 4 times, or bad JSON? → notifications.dlq
```

## What it demonstrates

| Problem | Solution |
|---|---|
| Two users book the same slot at the same moment | `UNIQUE` constraint in Postgres decides; the code maps the violation to 409. Proven by a 20-thread race test |
| Announcing a booking that was rolled back | Event published with `@TransactionalEventListener(AFTER_COMMIT)` |
| RabbitMQ delivers at least once, so duplicates happen | `processed_messages` table + `INSERT … ON CONFLICT DO NOTHING`, in the same transaction as the notification |
| A failing message loops forever | Delayed retry queue (TTL + dead-lettering), then a dead-letter queue with `x-dlq-reason` |
| "Which log lines belong to my request?" | `X-Correlation-Id` in MDC, carried through RabbitMQ as a message header |
| Is it healthy? Is anything stuck? | Actuator health (liveness/readiness), Micrometer counters, a gauge on DLQ depth |

## Stack

Kotlin · Spring Boot 4 · Spring Security (JWT, roles USER/ADMIN) · Spring Data JPA ·
PostgreSQL 17 · Flyway · RabbitMQ 4 · Micrometer · Testcontainers

## Run it

Requires Docker and JDK 21.

```bash
docker compose up -d
./gradlew bootRun          # http://localhost:8081
./gradlew test             # starts its own Postgres + RabbitMQ in containers
```

Default admin: `admin@booking.local` / `Admin12345` (override with `ADMIN_PASSWORD`).
Set `JWT_SECRET` (at least 32 bytes) outside local development.

## Try it

```bash
# log in
TOKEN=$(curl -s -X POST localhost:8081/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin@booking.local","password":"Admin12345"}' | jq -r .accessToken)

# create a slot and book it, with your own correlation id
SLOT=$(curl -s -X POST localhost:8081/admin/slots -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"startsAt":"2030-01-01T10:00:00Z","endsAt":"2030-01-01T10:45:00Z"}' | jq -r .id)
curl -s -X POST localhost:8081/bookings -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'X-Correlation-Id: demo-1' \
  -d "{\"slotId\":$SLOT}"

# follow that request across the web thread and the consumer thread
grep 'cid=demo-1' logs/booking.log

# race: 20 parallel bookings of one slot → one 201, nineteen 409
seq 20 | xargs -P 20 -I{} curl -s -o /dev/null -w '%{http_code}\n' -X POST localhost:8081/bookings \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{\"slotId\":$SLOT}" | sort | uniq -c
```

RabbitMQ dashboard: http://localhost:15672 (guest / guest).

## Endpoints

| Method | Path | Access |
|---|---|---|
| POST | `/auth/register`, `/auth/login` | public |
| GET | `/me`, `/slots`, `/bookings/me` | logged in |
| POST | `/bookings` | logged in |
| POST | `/admin/slots` | ADMIN |
| GET | `/actuator/health/**` | public |
| GET | `/actuator/metrics/**` | ADMIN |

## Known limitations and next steps

- **Lost event if RabbitMQ is down at commit time.** The booking is saved but the event
  is not. Fix: transactional outbox table + background publisher.
- **A cancelled slot can't be rebooked.** Fix: partial unique index
  `ON bookings(slot_id) WHERE status = 'CONFIRMED'`.
- **Fixed 5 s retry delay.** Fix: several retry queues for exponential backoff.
- Real email/SMS is an external call that can't roll back; pass `message_id` to the
  provider as its idempotency key.
