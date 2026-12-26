# Architecture

Tomato is a Spring Boot API with stateless JWT authentication. PostgreSQL is the durable source of truth for orders, actors, payments, dispatch, and audit history. Redis is optional and provides a location hot path and cross-instance tracking fan-out.

## Service diagram

```mermaid
flowchart LR
    ACTORS[Customer, restaurant, rider, admin] -->|HTTPS + JWT| API[Spring Boot REST API]
    PROVIDER[Payment webhook sender] -->|HMAC signed request| API
    API -->|JPA transactions| PG[(PostgreSQL<br/>orders, actors, outbox, history)]
    API -->|rider coordinates| GEO[Spatial index<br/>PostGIS or earthdistance]
    API -.->|optional GEO| REDIS[(Redis GEO)]
    API -->|commit dispatch job| JOBS[(dispatch_jobs)]
    JOBS -->|poll and claim| WORKER[Dispatch worker pool]
    WORKER -->|nearest eligible rider offer| PG
    API -->|after-commit events| SSE[SSE tracking]
    REDIS -.->|optional Pub/Sub fan-out| SSE
    API --> SUPPORT[AI support service]
    SUPPORT -->|read-only tool calls| PG
    SUPPORT -.->|optional OpenAI-compatible request| LLM[Configured LLM provider]
    H2[(H2 dev/test database)] -.->|local profile| API
```

## Data model

```mermaid
erDiagram
    USERS ||--o| CUSTOMERS : has
    USERS ||--o| RESTAURANTS : has
    USERS ||--o| RIDERS : has
    CUSTOMERS ||--o{ ORDERS : places
    RESTAURANTS ||--o{ ORDERS : prepares
    RIDERS o|--o{ ORDERS : assigned_to
    ORDERS ||--o{ ORDER_ITEMS : contains
    ORDERS ||--o{ ORDER_STATUS_HISTORY : records
    USERS o|--o{ ORDER_STATUS_HISTORY : changes
    ORDERS o|--o{ PAYMENT_EVENTS : receives
    ORDERS ||--o{ DISPATCH_JOBS : queues
    ORDERS ||--o{ DISPATCH_OFFERS : offers
    RIDERS ||--o{ DISPATCH_OFFERS : receives
    RIDERS ||--o{ RIDER_LOCATION_HISTORY : reports
    ORDERS ||--o{ SUPPORT_LOGS : audits
    USERS o|--o{ SUPPORT_LOGS : asks

    USERS {
        uuid id PK
        string email UK
        string password_hash
        string role
    }
    CUSTOMERS {
        uuid id PK
        uuid user_id FK
        double default_lat
        double default_lng
    }
    RESTAURANTS {
        uuid id PK
        uuid user_id FK
        string name
        double lat
        double lng
    }
    RIDERS {
        uuid id PK
        uuid user_id FK
        int capacity
        int active_load
        boolean online
        double last_lat
        double last_lng
        timestamp last_seen_at
    }
    ORDERS {
        uuid id PK
        uuid customer_id FK
        uuid restaurant_id FK
        uuid assigned_rider_id FK
        string status
        string payment_status
        decimal total
        string idempotency_key
        string request_hash
    }
    ORDER_ITEMS {
        uuid id PK
        uuid order_id FK
        string name
        int quantity
        decimal unit_price
    }
    ORDER_STATUS_HISTORY {
        uuid id PK
        uuid order_id FK
        uuid changed_by_user_id FK
        string from_status
        string to_status
        timestamp created_at
    }
    PAYMENT_EVENTS {
        uuid id PK
        string external_event_id UK
        uuid order_id FK
        string event_type
        timestamp received_at
    }
    DISPATCH_JOBS {
        uuid id PK
        uuid order_id FK
        string status
        timestamp next_run_at
        timestamp locked_at
    }
    DISPATCH_OFFERS {
        uuid id PK
        uuid order_id FK
        uuid rider_id FK
        string status
        int round_number
        timestamp expires_at
    }
    RIDER_LOCATION_HISTORY {
        uuid id PK
        uuid rider_id FK
        double lat
        double lng
        timestamp recorded_at
    }
    SUPPORT_LOGS {
        uuid id PK
        uuid order_id FK
        uuid asked_by_user_id FK
        string mode
        string tool_calls_json
        timestamp created_at
    }
```

`src/main/resources/db/migration/V1__init_schema.sql` defines the PostgreSQL tables, constraints, indexes, and the operational views `v_online_riders`, `v_active_orders_live`, and `v_ops_delayed_orders`. Actor profile tables are one-to-one extensions of `users`. An order always belongs to one customer and restaurant; its rider assignment is nullable until dispatch succeeds.

## Request and event flows

### Order and payment

1. A customer submits `POST /api/orders` with an `Idempotency-Key`. The API stores a request hash and enforces uniqueness per customer. Retrying the same payload replays the order; reusing the key with a different payload conflicts.
2. The payment webhook is checked for an HMAC signature and timestamp tolerance. `payment_events` makes event handling idempotent. Restaurant acceptance remains blocked until payment is `SUCCEEDED`.
3. Status transitions and `order_status_history` are written transactionally. Moving an accepted order to `READY` also creates a `dispatch_jobs` row in the same database transaction.

### Dispatch and tracking

1. An after-commit event wakes the dispatch worker, and scheduled polling also drains pending jobs after a restart. PostgreSQL workers claim rows with `FOR UPDATE SKIP LOCKED` so separate workers do not process the same job concurrently.
2. Rider candidates come from Redis GEO when enabled, otherwise from PostGIS, PostgreSQL `cube`/`earthdistance`, or a bounding-box plus Haversine fallback. Database state is checked for online status, recent heartbeat, and free capacity.
3. Dispatch offers expire or can be declined, then the worker proceeds to another eligible rider. Acceptance uses a consistent lock order and database constraints to protect assignments and rider capacity under concurrent requests.
4. Rider location updates persist to the database and update optional Redis GEO. After-commit status, assignment, and location events feed the order's SSE stream. Redis Pub/Sub fans events across app instances when configured; the in-memory broadcaster is local to one process.

### Support questions

`POST /api/support/ask` runs the same read-only database tools in either mode. With `AI_API_KEY`, an OpenAI-compatible provider can select and summarize tool results. Without it, deterministic tool calling provides grounded answers. Tool activity and responses are recorded in `support_logs`; the tool layer does not mutate orders or dispatch.

## Trade-offs and limits

| Choice | Reason | Cost or limit |
| --- | --- | --- |
| PostgreSQL stores domain state and the dispatch queue | Transactions, uniqueness constraints, and row locks keep order and capacity changes consistent. | The PostgreSQL migration uses `cube` and `earthdistance`; managed database extension permissions must allow them. |
| Database outbox with polling | A committed `READY` transition cannot lose its dispatch job if the process restarts; no separate broker is required. | Polling adds database reads and the implementation must handle retries and stale worker claims. |
| H2 for local development and tests | Fast startup without an external service. | H2 is not a production database and its locking/spatial behavior is not identical to PostgreSQL. |
| Optional Redis GEO and Pub/Sub | Improves nearby-rider lookup and enables tracking fan-out across replicas when configured. | Redis is not required for correctness; the in-memory broadcaster cannot fan out between replicas. |
| SSE for live order updates | Tracking is a one-way server-to-client stream and fits status/location events. | Clients reconnect to receive a new snapshot; this is not a bidirectional socket protocol. |
| Heuristic ETA | Gives a useful estimate from distance, configured average speed, and buffers without a maps provider. | It does not account for live road routing, traffic, or weather. |
| Optional LLM for support | Natural-language answers can be grounded in current read-only tool results. | Provider availability and credentials are external dependencies; deterministic tool calling is the fallback. |

The repository is a backend API and does not include a customer, restaurant, rider, or operations web application. `POST /api/eval/actors` is intended for test actor provisioning and should remain disabled in deployments where public actor creation is not wanted.
