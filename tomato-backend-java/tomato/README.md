# Tomato dispatch backend (Java 21)

One application, run as two processes (`api`, `worker`). Dependencies: PostgreSQL JDBC and Jackson.

## Architecture
```
 clients --HTTP/SSE--> API ----------> PostgreSQL (truth: orders, offers, capacity, jobs)
                        |  ^                 ^
                 GEOADD |  | Pub/Sub         | claim jobs (SKIP LOCKED)
                        v  |                 |
                        Redis <--GEOSEARCH-- Worker
```
| Module (src/main/java/tomato) | Purpose |
|---|---|
| Server, Auth | routes, JWT, rate limits, errors, health, metrics |
| Orders, Payments | state machine, idempotency, signed webhooks |
| Riders, Dispatch, Worker | location pings, offers, acceptance, expiry, recovery |
| Tracking, Support, Eval | SSE, support tools, evaluation actors |
| Simulator, Db, Redis, Migrate | load simulation and infrastructure |

Choices: the JDK HTTP server with virtual threads instead of a framework; a PostgreSQL job table instead of BullMQ (Java has no BullMQ; the state change and the job commit together); a small built-in Redis client.

## Run with Docker Compose
Prerequisite: Docker with Compose v2.
```sh
cp .env.example .env      # set JWT_SECRET and POSTGRES_PASSWORD
docker compose up --build -d
curl localhost:3000/readyz
docker compose run --rm migrate          # migrations (also run automatically)
docker compose logs -f api worker
```
## Run without Docker
Needs JDK 21, PostgreSQL 16, Redis 7, and Maven (`mvn package`, then `CP='target/app.jar:target/lib/*'`), or on Ubuntu the packages `libpostgresql-jdbc-java libjackson2-databind-java` with `sh scripts/build.sh` and `CP=out:/usr/share/java/postgresql.jar:/usr/share/java/jackson-databind.jar:/usr/share/java/jackson-core.jar:/usr/share/java/jackson-annotations.jar`.
Export the variables from `.env`, then:
```sh
java -cp "$CP" tomato.Main migrate
java -cp "$CP" tomato.Main api      # terminal 1
java -cp "$CP" tomato.Main worker   # terminal 2
```
## Environment variables
| Name | Default | Meaning |
|---|---|---|
| DATABASE_URL, DATABASE_USER, DATABASE_PASSWORD | required (password may be empty) | PostgreSQL |
| DB_POOL | 20 | connections per process |
| REDIS_HOST, REDIS_PORT | localhost, 6379 | Redis |
| JWT_SECRET (32+ chars), WEBHOOK_SECRET | required | secrets |
| WEBHOOK_TOLERANCE_S | 300 | signature age limit |
| ENABLE_EVAL_ACTORS | false | evaluation hook |
| PORT | 3000 | API port |
| DISPATCH_RADIUS_KM | 5 | search radius |
| OFFER_TTL_MS, RIDER_STALE_MS | 30000, 60000 | offer expiry, offline threshold |
| WORKER_TICK_MS | 500 | sweep is every 2 ticks |
| REOFFER_COOLDOWN_MS | 120000 | before the same rider is asked again |
| RETRY_BASE_MS, RETRY_MAX_MS | 2000, 30000 | no-rider backoff |
| SPEED_KMH, PREP_MS | 20, 900000 | ETA and delay estimates |
| MAX_BATCH, BATCH_PICKUP_KM, BATCH_DROP_KM | 2, 2, 4 | batching |
| SURGE_WEIGHT | 0 | 0 = pure nearest rider |
| RATE_LIMIT_PER_MIN, PING_LIMIT_PER_MIN | 1200, 240 | rate limits |
| ANTHROPIC_API_KEY, LLM_MODEL | empty | optional support LLM |

## Authentication
`Authorization: Bearer <JWT>` (HS256, 24 h). Roles: customer, restaurant, rider, admin. Get customer, restaurant and rider tokens from the evaluation hook. Admin: `java -cp "$CP" tomato.Main token admin` (Docker: `docker compose run --rm api token admin`).

## API examples (bash + jq)
```sh
A=$(curl -s localhost:3000/api/eval/actors -d '{"riders":10,"restaurants":2,"customers":20,"near":{"lat":19.076,"lng":72.8777},"rider_capacity":2}')
CT=$(echo $A|jq -r .customers[0].token); ST=$(echo $A|jq -r .restaurants[0].token); SID=$(echo $A|jq -r .restaurants[0].id)
RT=$(echo $A|jq -r .riders[0].token); RID=$(echo $A|jq -r .riders[0].id)
OID=$(curl -s localhost:3000/api/orders -H "Authorization: Bearer $CT" -H "Idempotency-Key: demo-1" \
  -d "{\"restaurant_id\":\"$SID\",\"total\":499,\"delivery\":{\"lat\":19.08,\"lng\":72.88}}" | jq -r .id)
java -cp "$CP" tomato.Main pay $OID 499        # signs and sends a webhook (needs WEBHOOK_SECRET)
for S in ACCEPTED READY; do curl -s localhost:3000/api/orders/$OID/status -H "Authorization: Bearer $ST" -d "{\"status\":\"$S\"}"; done
curl -s localhost:3000/api/riders/$RID/location -H "Authorization: Bearer $RT" -d '{"lat":19.076,"lng":72.8777}'
curl -s localhost:3000/api/riders/$RID/offers -H "Authorization: Bearer $RT"   # the offer may belong to another rider
curl -s -X POST localhost:3000/api/riders/$RID/offers/OFFER_ID/accept -H "Authorization: Bearer $RT"
curl -N localhost:3000/api/orders/$OID/track -H "Authorization: Bearer $CT"
curl -s localhost:3000/api/support/ask -H "Authorization: Bearer $CT" -d "{\"order_id\":\"$OID\",\"question\":\"Where is my order?\"}"
```
Actors go offline after 60 s unless they ping.

Manual webhook signature:
```sh
T=$(date +%s); BODY='{"id":"evt_123","type":"payment.succeeded","data":{"order_id":"'$OID'","amount":499}}'
SIG=$(printf '%s.%s' "$T" "$BODY" | openssl dgst -sha256 -hmac "$WEBHOOK_SECRET" | sed 's/^.* //')
curl -s localhost:3000/api/payments/webhook -H "X-Signature: t=$T,v1=$SIG" --data-raw "$BODY"
```
## SSE
```
event: location
data: {"order_id":"…","status":"PICKED_UP","rider_id":"…","rider_location":{"lat":19.077,"lng":72.878,"last_seen":"…","stale":false},"rider_offline":false,"eta_seconds":240,"eta_basis":"estimate_straight_line_distance","timestamp":"…"}
```
Events: `snapshot`, `status`, `assignment`, `location`, `end`; comment heartbeats every 5 s. Reconnecting returns a fresh snapshot (no replay). ETA = distance × 1.3 / SPEED_KMH (plus remaining preparation before pickup); null when data is missing or stale.

## Rules and guarantees
- Amounts are integer paise everywhere. Creation returns 201, including identical retries (`Idempotent-Replayed: true`).
- Payment is required before ACCEPTED. A payment for a cancelled order is recorded and flagged for refund, never applied. Unsupported event types are recorded and ignored. A wrong amount gets 422 and is not recorded.
- Cancel: customer while PLACED; restaurant before PICKED_UP; admin before DELIVERED.
- **Reservation:** a PENDING offer uses one capacity slot; accepting converts it, so load does not change. Expiry, cancellation and delivery free it once, tied to the row's state change.
- **Locking:** order, then offer, then rider. Capacity is rechecked under the rider lock.
- **Database backstops:** `CHECK (load <= capacity)`, one pending offer per order, one active assignment per order.
- **Workers:** job claim and effects share one transaction, so a crash rolls both back. After 5 failures a job is marked failed: `GET /api/admin/jobs/failed`, `POST /api/admin/jobs/{id}/retry`.
- **Offline riders:** their pending offers and unpicked assignments are released. An order already picked up stays with its rider for an operator to handle.
- A rider who moves out of the radius keeps an existing offer.
- **Batching:** at most min(capacity, MAX_BATCH) orders; pickups and drop-offs must be close and nothing already on board. This approximates added travel time.
- **Surge:** score = km + SURGE_WEIGHT × (waiting orders nearby / candidate riders) × rider load; ties break by rider id.
- **Support:** tools are bound to one authorised order. The LLM only picks tools; answers are templates filled from tool results. Without it, keyword selection is used.

## Failures
PostgreSQL down: requests and jobs fail, `/readyz` returns 503, work resumes on return. Redis down: rate limiting fails open, dispatch scans PostgreSQL, SSE refreshes every 5 s; the GEO index is rebuilt on return. Worker down: jobs accumulate and run on restart.

`GET /healthz`, `/readyz`; `GET /metrics` (admin). Logs are JSON with request ids.

## Tests
Use a disposable database and Redis (both are wiped): `sh scripts/test.sh`. It starts two competing workers and covers lifecycle, idempotency, webhooks, expiry, offline riders, capacity, races, SSE and support.

## Simulator
Start API (with ENABLE_EVAL_ACTORS=true) and worker, export WEBHOOK_SECRET and JWT_SECRET (for metrics), then:
```sh
java -cp "$CP" tomato.Simulator --orders 200 --riders 100 --seed 42                  # 5 s pings
java -cp "$CP" tomato.Simulator --ping-ms 1000 --step-ms 1500                       # faster; use OFFER_TTL_MS=3000
```
Options: `--ignore 0.1 --offline 0.05 --timeout-s 900`.

## Deployment
Deploy the Docker image as two services (`api`, `worker`) with managed PostgreSQL and Redis; run `migrate` first. Put TLS and a proxy in front with response buffering off for SSE. For evaluation set ENABLE_EVAL_ACTORS=true and WEBHOOK_SECRET=whsec_aiopen_r2_test; disable the hook afterwards (it is unauthenticated).

## Scale and limitations
50,000 orders/day averages 0.6/s. 100 riders pinging every 5 s is 20 writes/s; thousands of riders would call for batched location writes.
- One worker thread per process; add worker processes for throughput.
- The sweep scans riders every second: fine for thousands, not millions.
- Straight-line ETA, no maps or traffic. Fixed-window rate limits.
- No refunds, token revocation, or real payment provider. Redis client has no TLS or password support, so keep Redis on a private network.

## Requirement checklist
| Brief section | Status |
|---|---|
| 2-3 API contract, auth, errors | Done; main paths tested |
| 4 Lifecycle | Done, tested |
| 5 Dispatch and concurrency | Done, tested (invariants asserted after each test) |
| 6 Locations | Done; out-of-order pings not covered by a test |
| 7 Tracking | Done, tested; reconnect and Redis outage not covered by a test |
| 8 Payments | Done, tested |
| 9 AI support | Done; fallback tested, LLM path not exercised |
| 10 Batching, surge, rate limits | Basic versions; no dedicated surge, route-compatibility or rate-limit tests |
| 11 Edge cases | Handled in code; not every listed case has its own test |
| 12-13 Tests, simulator | Done and run (simulator with 1 s pings) |
| 14-15 Operations, documentation | Done |
| 16 Docker Compose, deployment | Files written, not built or deployed |
| 17 Public GitHub repository | Not done: must be published by the repository owner |
