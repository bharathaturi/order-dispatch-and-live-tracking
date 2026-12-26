# Tomato — Order Dispatch & Live Tracking Backend

Backend service built with **Java 21**, **Spring Boot 3.5**, **PostgreSQL + PostGIS** (free-tier ready on **Neon** / **Supabase** / **Aiven**), and **optional Redis GEO + Pub/Sub** (free-tier ready on **Upstash Redis**).

## Architecture

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] --> API[Spring Boot REST API<br/>JWT Auth + Validation + Unified Errors]
    PG_PAY[Payment Provider] -->|HMAC-SHA256 X-Signature| API
    API -->|Transactional Write| DB[(PostgreSQL + PostGIS<br/>Orders, Offers, Riders, Outbox)]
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

## Free Cloud Deployment (Recommended Stack)

Use the included [`render.yaml`](render.yaml) to deploy the backend as a Render Docker service. Neon is used for persistent PostgreSQL because Render's free Postgres databases expire after 30 days. Neon Free currently includes 1 GB of storage and 100 compute hours per month; idle compute suspends after five minutes. Render's free backend sleeps after 15 minutes without traffic and takes about a minute to wake.

1. **Create a Neon PostgreSQL project** at [Neon](https://neon.com) and copy the connection details into the Render Blueprint prompts:
   - `SPRING_DATASOURCE_URL=jdbc:postgresql://<endpoint>/<database>?sslmode=require`
   - `SPRING_DATASOURCE_USERNAME=<user>`
   - `SPRING_DATASOURCE_PASSWORD=<password>`
   - Flyway validates the schema and applies migrations at startup. The default PostgreSQL path uses built-in `cube` and `earthdistance`; PostGIS is optional.
2. **Deploy the backend on Render Free** by creating a Blueprint from this repository. The Blueprint generates `JWT_SECRET` and enables `EVAL_ENABLED` so the public demo sandbox works.
3. **Deploy the frontend on Render Free** from its separate GitHub repository and Blueprint. Set `VITE_API_BASE_URL` to the backend's HTTPS URL.
4. **Optional Redis** for Redis GEO and multi-instance SSE Pub/Sub: set `REDIS_ENABLED=true` and `REDIS_URL=rediss://default:<password>@<endpoint>.upstash.io:6379`.
5. **Optional LLM for AI Support**: leave `AI_API_KEY` empty to use grounded deterministic tool calling, or set `AI_API_KEY`, `AI_BASE_URL`, and `AI_MODEL` for an OpenAI-compatible provider.

This is a public demo deployment: the browser uses a simulated payment webhook key and `EVAL_ENABLED=true` exposes test actor provisioning. Do not use it for real payments or sensitive customer data. Free hosting can sleep or suspend when idle or when monthly quotas are exhausted.

## Local Development

### Option 1: Zero-dependency local run (H2 PostgreSQL-mode)
Requires Java 21 and Maven 3.9+.
```bash
mvn spring-boot:run
```
API runs at `http://localhost:8080`, Swagger UI at `http://localhost:8080/docs`.

> **Note (Windows):** If `JAVA_HOME` is misconfigured, point it at JDK 21 in your shell before running Maven:
> ```powershell
> $env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
> mvn spring-boot:run
> ```

### Option 2: Local PostgreSQL 17/18/19 (pgAdmin)
1. In **pgAdmin**, run [`database/01_create_database.sql`](database/01_create_database.sql) against the default `postgres` database to create `tomato_dispatch`.
2. Right-click `tomato_dispatch` → **Query Tool**, open [`database/02_tomato_schema_pgadmin.sql`](database/02_tomato_schema_pgadmin.sql), and execute (`F5`).
   - Uses built-in PostgreSQL **`cube` + `earthdistance`** `GIST` geospatial indexes (no external PostGIS installer needed!).
   - Optional: for Neon/Supabase cloud PostGIS, also run [`database/03_optional_postgis_cloud.sql`](database/03_optional_postgis_cloud.sql).
3. Start the backend pointing at `tomato_dispatch`:
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
   $env:SPRING_PROFILES_ACTIVE = "postgres"
   $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://localhost:5432/tomato_dispatch"
   $env:SPRING_DATASOURCE_USERNAME = "postgres"
   $env:SPRING_DATASOURCE_PASSWORD = "<your_postgres_password>"
   mvn spring-boot:run
   ```

### Option 3: Full PostGIS + Redis stack via Docker Compose
```bash
docker compose up --build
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
