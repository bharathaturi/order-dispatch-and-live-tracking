# Tomato — Order Dispatch & Live Tracking Backend

Backend service built with **Java 21**, **Spring Boot 3.5**, **PostgreSQL geospatial support** (`cube`/`earthdistance` by default, optional PostGIS), and **optional Redis GEO + Pub/Sub** (free-tier ready on **Upstash Redis**).

## Local Setup

### Requirements

- Java 21
- Maven 3.9 or newer
- PostgreSQL only if you choose the PostgreSQL profile; the default local `dev` profile uses an in-memory H2 database

### Run locally with H2

```bash
mvn spring-boot:run
```

The service starts at `http://localhost:8080`. The default `dev` profile creates an in-memory database, so its data is cleared when the process stops. OpenAPI is available at [`/docs`](http://localhost:8080/docs), and the health endpoint is [`/actuator/health`](http://localhost:8080/actuator/health).

### Run with PostgreSQL and Redis in Docker

```bash
docker compose up --build
```

This starts the app, PostgreSQL/PostGIS, and Redis using local-only credentials from `docker-compose.yml`. Stop the containers with `docker compose down`.

### Environment configuration

Use [`.env.example`](.env.example) as the configuration reference. Copy it to `.env` and replace the local database password, `JWT_SECRET`, and any provider credentials before using a PostgreSQL or hosted deployment. Spring Boot does not load `.env` files by itself; export the variables in your shell or IDE run configuration. Docker Compose reads `.env` for the variables referenced in `docker-compose.yml`.

For PostgreSQL, set `SPRING_PROFILES_ACTIVE=postgres` and provide `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD`. The Flyway migration expects PostgreSQL's `cube` and `earthdistance` extensions; PostGIS is detected when the optional PostGIS schema is installed. Keep `.env` out of Git; it is ignored by `.gitignore`.

## Test Accounts and Logins

There are no pre-seeded email/password accounts. In the default `dev` profile, `EVAL_ENABLED` is true. Create disposable actors and receive signed JWTs directly:

```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H 'Content-Type: application/json' \
  -d '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}'
```

Use the `token` returned for the chosen actor as `Authorization: Bearer <token>`. This endpoint is disabled unless `EVAL_ENABLED=true`; do not enable it for an untrusted production deployment.

For a normal login flow, register a local customer and then log in with the same credentials:

```bash
curl -X POST http://localhost:8080/api/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"email":"demo.customer@example.test","password":"local-demo-password","full_name":"Demo Customer","role":"CUSTOMER"}'

curl -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"demo.customer@example.test","password":"local-demo-password"}'
```

Registration returns a JWT immediately. The login response also includes a JWT; send it as a Bearer token on protected endpoints. These are example values, not accounts that already exist in a deployment.

## Feature Status

| Feature | Status | Notes |
| --- | --- | --- |
| JWT auth and role-based authorization | Implemented | Customer, restaurant, rider, and admin roles; no session state. |
| Order lifecycle and idempotent creation | Implemented | Payment-gated acceptance, transition history, and consistent API errors. |
| Payment webhook verification | Implemented | HMAC signature and replay-window checks; provider settlement integration is not included. |
| Asynchronous rider dispatch | Implemented | PostgreSQL outbox jobs, nearest eligible rider offers, expiration, and retry handling. |
| Rider location and order tracking | Implemented | Location ingestion, ETA estimates, and SSE; Redis GEO/Pub/Sub is optional. |
| AI support and operations delay classification | Implemented | Read-only database tools; external LLM calls are optional and require `AI_API_KEY`. |
| Browser customer/restaurant/rider application | Not included | This repository provides a backend API and interactive OpenAPI docs at `/docs`. |
| Live link works in an incognito window | Needs public access | The supplied Vercel URL redirects signed-out visitors to Vercel login. |
| Hosted backend API | Live | Render health, Swagger docs, and OpenAPI JSON return HTTP 200 without a token or cookie. |

The repository contains integration and dispatch-race tests under `src/test/java`; see [Running Tests & Simulator](#running-tests--simulator). No test run is recorded by this README update.

## Architecture Details

The service diagram above is a summary. See [`ARCHITECTURE.md`](ARCHITECTURE.md) for the entity relationships, request and dispatch flows, and implementation trade-offs.

## Repository and Submission Checks

- Repository: [public GitHub repository](https://github.com/bharathaturi/order-dispatch-and-live-tracking). Its initial commit is dated 2026-12-26; according to the assignment timeline, this is after the brief unlocked.
- Secret scan: no provider credential patterns were found in the tracked files or 126 reachable Git blobs. `.env` is ignored. `whsec_aiopen_r2_test` and the Docker JWT value are local/test placeholders only; replace them with generated secrets in any real deployment.
- Live link works in an incognito window: [Vercel deployment](https://order-dispach-and-live-tracker-g0wepilr2-bharathaturis-projects.vercel.app/). Checked in a fresh signed-out Chrome context on 2026-12-26; it redirects to Vercel login, so the link needs public access before this point can be marked complete.
- Backend API: [Swagger docs](https://tomato-dispatch-backend.onrender.com/docs), [health](https://tomato-dispatch-backend.onrender.com/actuator/health), and [OpenAPI JSON](https://tomato-dispatch-backend.onrender.com/v3/api-docs). Each returned HTTP 200 without authentication on 2026-12-26.

## AI Usage Log

| Date | Use | Data handling |
| --- | --- | --- |
| 2026-12-26 | An AI assistant reviewed the repository configuration and source to draft this README and `ARCHITECTURE.md`. | No external model API was called during this documentation pass; no credentials or customer data were supplied. |

The application also has an optional AI support mode. When `AI_API_KEY` is configured, it uses an OpenAI-compatible tool-calling endpoint. Without a key, it falls back to grounded deterministic tool calling. The exact read-only tool names are `get_order_status`, `get_delivery_tracking`, `get_dispatch_history`, and `get_order_timeline`.

## Architecture

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] --> API[Spring Boot REST API<br/>JWT Auth + Validation + Unified Errors]
    PG_PAY[Payment Provider] -->|HMAC-SHA256 X-Signature| API
    API -->|Transactional Write| DB[(PostgreSQL<br/>Orders, Offers, Riders, Outbox)]
    API -->|Optional GEO + 60s TTL| R[(Redis GEO + Pub/Sub)]
    DB -->|FOR UPDATE SKIP LOCKED| W[Async Dispatch Worker Pool]
    W -->|Nearest Rider + 30s Offer| DB
    API -->|AFTER_COMMIT Events| SSE[SSE Realtime Tracking Gateway]
    R -.->|Multi-replica Fan-out| SSE
    API --> AI[AI Support Tool-Calling Engine]
    AI -->|Read-only Tools| DB
```

### Modules (`src/main/java/com/tomato`)
| Package | Responsibility |
| --- | --- |
| `config` | SecurityConfig (stateless JWT), OpenAPI (`/docs`), RedisConfig (optional), AppProperties |
| `common` | Unified `ApiError` envelope, `GlobalExceptionHandler`, `GeoUtils` (Haversine, ETA), domain events |
| `auth` | `JwtService`, `JwtAuthFilter`, `Role` (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), `/api/auth/*` |
| `actor` | `users`, `customers`, `restaurants`, `riders` entities & repositories |
| `eval` | Test-hook `POST /api/eval/actors` (gated by `EVAL_ENABLED=true`) |
| `order` | Strict state machine (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` + `CANCELLED`), idempotent order creation, `EtaCalculator`, transactional outbox enqueue |
| `payment` | `PaymentSignatureVerifier` (HMAC-SHA256 constant-time + replay window), idempotent webhook event log, acceptance gating |
| `location` | High-frequency GPS ingestion (`POST /api/riders/:id/location`), PostGIS `GIST` index + optional Redis GEO + H2 dev fallback, 60s silent-rider offline sweep |
| `dispatch` | Durable outbox queue (`dispatch_jobs`), multi-threaded worker (`FOR UPDATE SKIP LOCKED`), canonical lock ordering (`orders → riders → dispatch_offers`), 30s offer timeout sweep |
| `tracking` | SSE stream (`GET /api/orders/:id/track`), live ETA updates, heartbeat keep-alives, in-memory or Redis Pub/Sub broadcaster |
| `support` | `POST /api/support/ask` with real read-only DB tool calls (OpenAI-compatible LLM loop when `AI_API_KEY` is set, grounded deterministic tool caller otherwise) + `GET /api/ops/delays` |

## Required API Contract

OpenAPI interactive docs: **`/docs`** (raw JSON at `/v3/api-docs`).

| Endpoint | Auth | Notes |
| --- | --- | --- |
| `POST /api/orders` | `CUSTOMER` / `ADMIN` | Requires `Idempotency-Key` header. Returns `id`, `status`, `total`, etc. Safe retries return `200 OK` (`Idempotent-Replayed: true`); changed payload with same key returns `409`. |
| `GET /api/orders/:id` | Owner / Restaurant / Assigned Rider / `ADMIN` | Returns full order JSON including `id`, `status`, `total`, `payment_status`, live rider summary, `eta_seconds`, `status_history`. |
| `POST /api/orders/:id/status` | Role-checked per transition | Enforces strict state machine & payment gating (`ACCEPTED` blocked until `payment_status == SUCCEEDED`). Moving to `READY` atomically enqueues a dispatch job (never runs inline in HTTP). |
| `POST /api/riders/:id/location` | `RIDER` (self) / `ADMIN` | High-frequency GPS ping (`{"lat", "lng"}`). Marks rider online, updates spatial index, recomputes ETA & broadcasts SSE `location` event. |
| `GET /api/riders/:id/offers` | `RIDER` (self) / `ADMIN` | Returns `{"offers": [{"offer_id", "order_id", ...}]}` for active unexpired pending offers. |
| `POST /api/riders/:id/offers/:offerId/accept` | `RIDER` (self) / `ADMIN` | Race-safe acceptance (`orders → riders → dispatch_offers` pessimistic locks + Postgres partial unique index + `CHECK (active_load <= capacity)`). |
| `POST /api/riders/:id/offers/:offerId/decline` | `RIDER` (self) / `ADMIN` | Immediately declines and queues next nearest rider without waiting 30s. |
| `GET /api/orders/:id/track` | Bearer JWT or `?token=<jwt>` | SSE stream (`text/event-stream`). Emits `snapshot`, `status`, `assignment`, and `location` events with live `eta_seconds`. |
| `POST /api/payments/webhook` | `X-Signature` HMAC-SHA256 | Body `{"id", "type": "payment.succeeded", "data": {"order_id", "amount"}}`, header `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`. Idempotent on `id`. |
| `POST /api/eval/actors` | Public when `EVAL_ENABLED=true` | Body `{"riders", "restaurants", "customers", "near": {"lat", "lng"}, "rider_capacity"}` → returns `{"riders": [{"id","token","capacity"}], "restaurants": [{"id","token"}], "customers": [{"id","token"}]}`. |
| `POST /api/support/ask` | Order participant / `ADMIN` | Answers `"where is my order?"` and `"why is it late?"` strictly via tool calls (`get_order_status`, `get_delivery_tracking`, `get_dispatch_history`, `get_order_timeline`). |
| `GET /api/ops/delays` | `ADMIN` | Active delayed orders classified by `DelayReason`. |

### Additional Auth Endpoints
- `POST /api/auth/register`
- `POST /api/auth/login`
- `GET /api/auth/me`

### State Machine Rules
- `PLACED → ACCEPTED` (`RESTAURANT`/`ADMIN`, **requires `payment_status == SUCCEEDED`**)
- `ACCEPTED → READY` (`RESTAURANT`/`ADMIN`, atomically enqueues async dispatch job)
- `READY → PICKED_UP` (assigned `RIDER`/`ADMIN`)
- `PICKED_UP → DELIVERED` (assigned `RIDER`/`ADMIN`, decrements `rider.active_load`)
- Cancellation:
  - `PLACED → CANCELLED`: `CUSTOMER`, `RESTAURANT`, or `ADMIN`
  - `ACCEPTED → CANCELLED`: `RESTAURANT` or `ADMIN`
  - `READY → CANCELLED`: `RESTAURANT` or `ADMIN` (releases rider load if assigned & cancels pending offers/jobs)
  - `PICKED_UP → CANCELLED`: `ADMIN` only (releases rider load)
- `DELIVERED` and `CANCELLED` are terminal.

### Consistent Error Format
```json
{
  "error": {
    "code": "PAYMENT_REQUIRED",
    "message": "Order cannot be accepted before payment succeeds (current payment_status: PENDING)",
    "status": 409,
    "path": "/api/orders/...",
    "timestamp": "2026-12-21T17:10:00Z",
    "details": []
  }
}
```

## Running Tests & Simulator

### Integration & Dispatch Race Tests
```bash
mvn test
```
Covers end-to-end lifecycle, `Idempotency-Key` retries/conflicts, HMAC-SHA256 webhook verification/idempotency/payment gating, strict state machine transitions, nearest-rider dispatch, 30s offer timeout fallback to next rider, 60s silent rider offline sweep, SSE snapshot streaming, grounded AI support + delay classification, and concurrent race tests (8 threads accepting same order, 6 threads racing capacity=2 rider, 8 threads racing duplicate order creation).

### 200-Order / 100-Rider Load Simulator
Start the backend locally (or point at your deployed URL), then run:
```bash
python scripts/simulate.py --base-url http://localhost:8080 --orders 200 --riders 100
```
