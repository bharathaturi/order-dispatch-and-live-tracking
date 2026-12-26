-- =====================================================================
-- Tomato Order Dispatch & Live Tracking — Complete PostgreSQL Schema
-- Compatible with:
--   - Local PostgreSQL 17 / 18 / 19 (pgAdmin) — ZERO external PostGIS required!
--   - Free cloud PostgreSQL (Neon, Supabase, Aiven, Railway, Docker)
--
-- How to run in pgAdmin:
--   1. Create database `tomato_dispatch` using `01_create_database.sql` (or right-click Databases -> Create).
--   2. Right-click `tomato_dispatch` -> Query Tool.
--   3. Open this file and click Execute (F5).
-- =====================================================================

-- Built-in PostgreSQL geospatial extensions (ships standard with PostgreSQL 19 & cloud Postgres)
CREATE EXTENSION IF NOT EXISTS cube;
CREATE EXTENSION IF NOT EXISTS earthdistance;

-- ---------------------------------------------------------------------
-- Shared trigger function to automatically maintain `updated_at`
-- ---------------------------------------------------------------------
CREATE OR REPLACE FUNCTION set_updated_at()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- ---------------------------------------------------------------------
-- 1. USERS (authentication & RBAC identity)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS users (
    id              UUID         PRIMARY KEY,
    email           VARCHAR(255) NOT NULL UNIQUE,
    password_hash   VARCHAR(255) NOT NULL,
    role            VARCHAR(32)  NOT NULL,
    full_name       VARCHAR(255) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_users_email_valid
        CHECK (char_length(trim(email)) >= 5 AND email = lower(email) AND position('@' IN email) > 1),
    CONSTRAINT chk_users_password_nonempty
        CHECK (char_length(trim(password_hash)) > 0),
    CONSTRAINT chk_users_role_valid
        CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    CONSTRAINT chk_users_full_name_nonempty
        CHECK (char_length(trim(full_name)) > 0)
);

COMMENT ON TABLE  users IS 'Authenticated accounts for customers, restaurants, riders, and admins.';
COMMENT ON COLUMN users.role IS 'Allowed roles: CUSTOMER, RESTAURANT, RIDER, ADMIN.';

-- ---------------------------------------------------------------------
-- 2. CUSTOMERS
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS customers (
    id              UUID             PRIMARY KEY,
    user_id         UUID             NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    default_lat     DOUBLE PRECISION,
    default_lng     DOUBLE PRECISION,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_customers_lat_range
        CHECK (default_lat IS NULL OR (default_lat >= -90.0 AND default_lat <= 90.0)),
    CONSTRAINT chk_customers_lng_range
        CHECK (default_lng IS NULL OR (default_lng >= -180.0 AND default_lng <= 180.0)),
    CONSTRAINT chk_customers_coords_pair
        CHECK ((default_lat IS NULL) = (default_lng IS NULL))
);

COMMENT ON TABLE customers IS 'Customer actor profiles linked 1:1 to users.';

-- ---------------------------------------------------------------------
-- 3. RESTAURANTS
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS restaurants (
    id              UUID             PRIMARY KEY,
    user_id         UUID             NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    name            VARCHAR(255)     NOT NULL,
    lat             DOUBLE PRECISION NOT NULL,
    lng             DOUBLE PRECISION NOT NULL,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_restaurants_name_nonempty
        CHECK (char_length(trim(name)) > 0),
    CONSTRAINT chk_restaurants_lat_range
        CHECK (lat >= -90.0 AND lat <= 90.0),
    CONSTRAINT chk_restaurants_lng_range
        CHECK (lng >= -180.0 AND lng <= 180.0)
);

CREATE INDEX IF NOT EXISTS idx_restaurants_earth_gist
    ON restaurants USING GIST (ll_to_earth(lat, lng));

COMMENT ON TABLE restaurants IS 'Restaurant locations with GiST earthdistance index for pickup routing.';

-- ---------------------------------------------------------------------
-- 4. RIDERS (capacity, active load, online heartbeat, latest coordinates)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS riders (
    id              UUID             PRIMARY KEY,
    user_id         UUID             NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    capacity        INT              NOT NULL,
    active_load     INT              NOT NULL DEFAULT 0,
    online          BOOLEAN          NOT NULL DEFAULT FALSE,
    last_lat        DOUBLE PRECISION,
    last_lng        DOUBLE PRECISION,
    heading         DOUBLE PRECISION,
    speed_mps       DOUBLE PRECISION,
    last_seen_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_riders_capacity_range
        CHECK (capacity >= 1 AND capacity <= 50),
    CONSTRAINT chk_riders_active_load_bounds
        CHECK (active_load >= 0 AND active_load <= capacity),
    CONSTRAINT chk_riders_lat_range
        CHECK (last_lat IS NULL OR (last_lat >= -90.0 AND last_lat <= 90.0)),
    CONSTRAINT chk_riders_lng_range
        CHECK (last_lng IS NULL OR (last_lng >= -180.0 AND last_lng <= 180.0)),
    CONSTRAINT chk_riders_coords_pair
        CHECK ((last_lat IS NULL) = (last_lng IS NULL)),
    CONSTRAINT chk_riders_heading_range
        CHECK (heading IS NULL OR (heading >= 0.0 AND heading <= 360.0)),
    CONSTRAINT chk_riders_speed_nonneg
        CHECK (speed_mps IS NULL OR speed_mps >= 0.0),
    CONSTRAINT chk_riders_online_has_location_and_heartbeat
        CHECK (online = FALSE OR (last_lat IS NOT NULL AND last_lng IS NOT NULL AND last_seen_at IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_riders_earth_gist_online
    ON riders USING GIST (ll_to_earth(last_lat, last_lng))
    WHERE online = TRUE AND last_lat IS NOT NULL AND last_lng IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_riders_online_last_seen
    ON riders (online, last_seen_at)
    WHERE online = TRUE;

CREATE INDEX IF NOT EXISTS idx_riders_dispatch_available
    ON riders (online, last_seen_at, last_lat, last_lng)
    WHERE online = TRUE AND active_load < capacity;

DROP TRIGGER IF EXISTS trg_riders_updated_at ON riders;
CREATE TRIGGER trg_riders_updated_at
    BEFORE UPDATE ON riders
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

COMMENT ON TABLE  riders IS 'Delivery riders. Hard DB constraint prevents active_load > capacity.';
COMMENT ON COLUMN riders.last_seen_at IS 'Last 5s GPS ping timestamp; riders silent for >60s are marked offline.';

-- ---------------------------------------------------------------------
-- 5. ORDERS (idempotent creation + strict lifecycle & payment invariants)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orders (
    id                  UUID             PRIMARY KEY,
    customer_id         UUID             NOT NULL REFERENCES customers(id) ON DELETE RESTRICT,
    restaurant_id       UUID             NOT NULL REFERENCES restaurants(id) ON DELETE RESTRICT,
    assigned_rider_id   UUID             REFERENCES riders(id) ON DELETE RESTRICT,
    status              VARCHAR(32)      NOT NULL DEFAULT 'PLACED',
    payment_status      VARCHAR(32)      NOT NULL DEFAULT 'PENDING',
    total               NUMERIC(12, 2)   NOT NULL,
    pickup_lat          DOUBLE PRECISION NOT NULL,
    pickup_lng          DOUBLE PRECISION NOT NULL,
    dropoff_lat         DOUBLE PRECISION NOT NULL,
    dropoff_lng         DOUBLE PRECISION NOT NULL,
    idempotency_key     VARCHAR(255)     NOT NULL,
    request_hash        VARCHAR(64)      NOT NULL,
    payment_event_id    VARCHAR(255),
    paid_at             TIMESTAMPTZ,
    accepted_at         TIMESTAMPTZ,
    ready_at            TIMESTAMPTZ,
    assigned_at         TIMESTAMPTZ,
    picked_up_at        TIMESTAMPTZ,
    delivered_at        TIMESTAMPTZ,
    cancelled_at        TIMESTAMPTZ,
    cancellation_reason VARCHAR(500),
    delay_reason        VARCHAR(64),
    created_at          TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ      NOT NULL DEFAULT NOW(),

    CONSTRAINT ux_orders_customer_idempotency
        UNIQUE (customer_id, idempotency_key),
    CONSTRAINT chk_orders_status_valid
        CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT chk_orders_payment_status_valid
        CHECK (payment_status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT chk_orders_total_positive
        CHECK (total > 0),
    CONSTRAINT chk_orders_pickup_lat
        CHECK (pickup_lat >= -90.0 AND pickup_lat <= 90.0),
    CONSTRAINT chk_orders_pickup_lng
        CHECK (pickup_lng >= -180.0 AND pickup_lng <= 180.0),
    CONSTRAINT chk_orders_dropoff_lat
        CHECK (dropoff_lat >= -90.0 AND dropoff_lat <= 90.0),
    CONSTRAINT chk_orders_dropoff_lng
        CHECK (dropoff_lng >= -180.0 AND dropoff_lng <= 180.0),
    CONSTRAINT chk_orders_idempotency_nonempty
        CHECK (char_length(trim(idempotency_key)) > 0),
    CONSTRAINT chk_orders_request_hash_sha256
        CHECK (char_length(request_hash) = 64),
    -- Workflow invariant: order can only be accepted/progressed after payment succeeds
    CONSTRAINT chk_orders_paid_before_accept
        CHECK (status NOT IN ('ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED') OR payment_status = 'SUCCEEDED'),
    CONSTRAINT chk_orders_paid_at_when_succeeded
        CHECK (payment_status <> 'SUCCEEDED' OR paid_at IS NOT NULL),
    -- Workflow invariant: pickup/delivery require an assigned rider
    CONSTRAINT chk_orders_rider_before_pickup
        CHECK (status NOT IN ('PICKED_UP', 'DELIVERED') OR assigned_rider_id IS NOT NULL),
    -- Timestamp integrity constraints
    CONSTRAINT chk_orders_accepted_at
        CHECK (status <> 'ACCEPTED' OR accepted_at IS NOT NULL),
    CONSTRAINT chk_orders_ready_at
        CHECK (status <> 'READY' OR ready_at IS NOT NULL),
    CONSTRAINT chk_orders_picked_up_at
        CHECK (status <> 'PICKED_UP' OR picked_up_at IS NOT NULL),
    CONSTRAINT chk_orders_delivered_at
        CHECK (status <> 'DELIVERED' OR delivered_at IS NOT NULL),
    CONSTRAINT chk_orders_cancelled_at
        CHECK (status <> 'CANCELLED' OR cancelled_at IS NOT NULL),
    CONSTRAINT chk_orders_delay_reason_valid
        CHECK (delay_reason IS NULL OR delay_reason IN (
            'PAYMENT_PENDING',
            'RESTAURANT_PREP_DELAY',
            'NO_RIDER_AVAILABLE',
            'DISPATCH_OFFER_TIMEOUT',
            'RIDER_OFFLINE',
            'RIDER_EN_ROUTE_TO_PICKUP_DELAY',
            'TRANSIT_DELAY',
            'ORDER_CANCELLED'
        ))
);

CREATE INDEX IF NOT EXISTS idx_orders_status ON orders (status);
CREATE INDEX IF NOT EXISTS idx_orders_payment_status ON orders (payment_status);
CREATE INDEX IF NOT EXISTS idx_orders_assigned_rider_status ON orders (assigned_rider_id, status);
CREATE INDEX IF NOT EXISTS idx_orders_customer_created ON orders (customer_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_orders_restaurant_created ON orders (restaurant_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_orders_active_delays
    ON orders (status, delay_reason)
    WHERE status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP');

DROP TRIGGER IF EXISTS trg_orders_updated_at ON orders;
CREATE TRIGGER trg_orders_updated_at
    BEFORE UPDATE ON orders
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

COMMENT ON TABLE orders IS 'Core order entity enforcing idempotency, payment gating, and lifecycle invariants.';

-- ---------------------------------------------------------------------
-- 6. ORDER ITEMS
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS order_items (
    id          UUID           PRIMARY KEY,
    order_id    UUID           NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    name        VARCHAR(255)   NOT NULL,
    quantity    INT            NOT NULL,
    unit_price  NUMERIC(12, 2) NOT NULL,

    CONSTRAINT chk_order_items_name_nonempty
        CHECK (char_length(trim(name)) > 0),
    CONSTRAINT chk_order_items_quantity_range
        CHECK (quantity >= 1 AND quantity <= 1000),
    CONSTRAINT chk_order_items_price_nonneg
        CHECK (unit_price >= 0)
);

CREATE INDEX IF NOT EXISTS idx_order_items_order_id ON order_items (order_id);

COMMENT ON TABLE order_items IS 'Line items belonging to an order.';

-- ---------------------------------------------------------------------
-- 7. ORDER STATUS HISTORY (audit trail for state machine & AI timeline tool)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS order_status_history (
    id                  UUID         PRIMARY KEY,
    order_id            UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    from_status         VARCHAR(32),
    to_status           VARCHAR(32)  NOT NULL,
    changed_by_user_id  UUID         REFERENCES users(id) ON DELETE SET NULL,
    changed_by_role     VARCHAR(32),
    reason              VARCHAR(500),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_history_from_status
        CHECK (from_status IS NULL OR from_status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT chk_history_to_status
        CHECK (to_status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT chk_history_role
        CHECK (changed_by_role IS NULL OR changed_by_role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN', 'SYSTEM'))
);

CREATE INDEX IF NOT EXISTS idx_order_status_history_order_created
    ON order_status_history (order_id, created_at ASC);

COMMENT ON TABLE order_status_history IS 'Immutable transition log powering audits and AI support timeline tool.';

-- ---------------------------------------------------------------------
-- 8. PAYMENT EVENTS (idempotent HMAC-verified webhook log)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS payment_events (
    id                  UUID           PRIMARY KEY,
    external_event_id   VARCHAR(255)   NOT NULL UNIQUE,
    event_type          VARCHAR(64)    NOT NULL,
    order_id            UUID           REFERENCES orders(id) ON DELETE SET NULL,
    amount              NUMERIC(12, 2),
    raw_payload         TEXT           NOT NULL,
    signature_header    VARCHAR(512),
    processing_status   VARCHAR(32)    NOT NULL,
    error_message       VARCHAR(500),
    received_at         TIMESTAMPTZ    NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_payment_events_ext_id_nonempty
        CHECK (char_length(trim(external_event_id)) > 0),
    CONSTRAINT chk_payment_events_type_nonempty
        CHECK (char_length(trim(event_type)) > 0),
    CONSTRAINT chk_payment_events_amount_positive
        CHECK (amount IS NULL OR amount > 0),
    CONSTRAINT chk_payment_events_status_valid
        CHECK (processing_status IN ('RECEIVED', 'PROCESSED', 'FAILED', 'IGNORED'))
);

CREATE INDEX IF NOT EXISTS idx_payment_events_order_id ON payment_events (order_id);
CREATE INDEX IF NOT EXISTS idx_payment_events_received ON payment_events (received_at DESC);

COMMENT ON TABLE payment_events IS 'Idempotent webhook event store keyed uniquely by external_event_id.';

-- ---------------------------------------------------------------------
-- 9. DISPATCH OFFERS (30s timeout, never 2 riders for 1 order)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS dispatch_offers (
    id              UUID             PRIMARY KEY,
    order_id        UUID             NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id        UUID             NOT NULL REFERENCES riders(id) ON DELETE RESTRICT,
    status          VARCHAR(32)      NOT NULL DEFAULT 'PENDING',
    distance_meters DOUBLE PRECISION,
    round_number    INT              NOT NULL DEFAULT 1,
    offered_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    expires_at      TIMESTAMPTZ      NOT NULL,
    responded_at    TIMESTAMPTZ,

    CONSTRAINT ux_dispatch_offers_order_rider_round
        UNIQUE (order_id, rider_id, round_number),
    CONSTRAINT chk_dispatch_offers_status_valid
        CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT chk_dispatch_offers_dist_nonneg
        CHECK (distance_meters IS NULL OR distance_meters >= 0.0),
    CONSTRAINT chk_dispatch_offers_round_pos
        CHECK (round_number >= 1),
    CONSTRAINT chk_dispatch_offers_expiry_after_offer
        CHECK (expires_at > offered_at),
    CONSTRAINT chk_dispatch_offers_responded_at
        CHECK (status = 'PENDING' OR responded_at IS NOT NULL)
);

-- Critical DB-level concurrency guards:
-- 1. At most ONE accepted offer per order (impossible to assign two riders to one order)
CREATE UNIQUE INDEX IF NOT EXISTS ux_dispatch_offers_order_accepted
    ON dispatch_offers (order_id)
    WHERE status = 'ACCEPTED';

-- 2. At most ONE active pending offer per order at a time
CREATE UNIQUE INDEX IF NOT EXISTS ux_dispatch_offers_order_pending
    ON dispatch_offers (order_id)
    WHERE status = 'PENDING';

CREATE INDEX IF NOT EXISTS idx_dispatch_offers_rider_pending
    ON dispatch_offers (rider_id, status, expires_at)
    WHERE status = 'PENDING';

CREATE INDEX IF NOT EXISTS idx_dispatch_offers_pending_expiry
    ON dispatch_offers (expires_at)
    WHERE status = 'PENDING';

COMMENT ON TABLE dispatch_offers IS 'Dispatch offers sent to nearest riders with 30s acceptance deadline and single-winner unique guards.';

-- ---------------------------------------------------------------------
-- 10. DISPATCH JOBS (durable transactional outbox queue for async worker)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS dispatch_jobs (
    id              UUID         PRIMARY KEY,
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    status          VARCHAR(32)  NOT NULL DEFAULT 'PENDING',
    current_round   INT          NOT NULL DEFAULT 1,
    attempt_count   INT          NOT NULL DEFAULT 0,
    next_run_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    locked_at       TIMESTAMPTZ,
    locked_by       VARCHAR(128),
    last_error      VARCHAR(500),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_dispatch_jobs_status_valid
        CHECK (status IN ('PENDING', 'PROCESSING', 'DONE', 'CANCELLED', 'FAILED')),
    CONSTRAINT chk_dispatch_jobs_round_pos
        CHECK (current_round >= 1),
    CONSTRAINT chk_dispatch_jobs_attempts_nonneg
        CHECK (attempt_count >= 0)
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_dispatch_jobs_order_active
    ON dispatch_jobs (order_id)
    WHERE status IN ('PENDING', 'PROCESSING');

CREATE INDEX IF NOT EXISTS idx_dispatch_jobs_poll
    ON dispatch_jobs (status, next_run_at)
    WHERE status = 'PENDING';

DROP TRIGGER IF EXISTS trg_dispatch_jobs_updated_at ON dispatch_jobs;
CREATE TRIGGER trg_dispatch_jobs_updated_at
    BEFORE UPDATE ON dispatch_jobs
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

COMMENT ON TABLE dispatch_jobs IS 'Durable transactional outbox queue claimed by async dispatch workers using FOR UPDATE SKIP LOCKED.';

-- ---------------------------------------------------------------------
-- 11. RIDER LOCATION HISTORY (throttled GPS telemetry)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rider_location_history (
    id              UUID             PRIMARY KEY,
    rider_id        UUID             NOT NULL REFERENCES riders(id) ON DELETE CASCADE,
    lat             DOUBLE PRECISION NOT NULL,
    lng             DOUBLE PRECISION NOT NULL,
    heading         DOUBLE PRECISION,
    speed_mps       DOUBLE PRECISION,
    recorded_at     TIMESTAMPTZ      NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_rider_loc_lat_range
        CHECK (lat >= -90.0 AND lat <= 90.0),
    CONSTRAINT chk_rider_loc_lng_range
        CHECK (lng >= -180.0 AND lng <= 180.0),
    CONSTRAINT chk_rider_loc_heading_range
        CHECK (heading IS NULL OR (heading >= 0.0 AND heading <= 360.0)),
    CONSTRAINT chk_rider_loc_speed_nonneg
        CHECK (speed_mps IS NULL OR speed_mps >= 0.0)
);

CREATE INDEX IF NOT EXISTS idx_rider_loc_history_rider_time
    ON rider_location_history (rider_id, recorded_at DESC);

COMMENT ON TABLE rider_location_history IS 'Throttled historical rider breadcrumbs (every 30s or >=50m move).';

-- ---------------------------------------------------------------------
-- 12. SUPPORT LOGS (grounded AI support Q&A + tool-call audit log)
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS support_logs (
    id                UUID         PRIMARY KEY,
    order_id          UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    asked_by_user_id  UUID         REFERENCES users(id) ON DELETE SET NULL,
    asked_by_role     VARCHAR(32)  NOT NULL,
    question          TEXT         NOT NULL,
    answer            TEXT         NOT NULL,
    status_snapshot   VARCHAR(32)  NOT NULL,
    delay_reason      VARCHAR(64)  NOT NULL,
    mode              VARCHAR(64)  NOT NULL,
    tool_calls_json   TEXT         NOT NULL,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_support_logs_role
        CHECK (asked_by_role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    CONSTRAINT chk_support_logs_question_nonempty
        CHECK (char_length(trim(question)) > 0),
    CONSTRAINT chk_support_logs_status_snapshot
        CHECK (status_snapshot IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT chk_support_logs_delay_reason
        CHECK (delay_reason IN (
            'NONE',
            'PAYMENT_PENDING',
            'RESTAURANT_PREP_DELAY',
            'NO_RIDER_AVAILABLE',
            'DISPATCH_OFFER_TIMEOUT',
            'RIDER_OFFLINE',
            'RIDER_EN_ROUTE_TO_PICKUP_DELAY',
            'TRANSIT_DELAY',
            'ORDER_CANCELLED'
        )),
    CONSTRAINT chk_support_logs_mode
        CHECK (mode IN ('llm_tool_calling', 'deterministic_tool_calling'))
);

CREATE INDEX IF NOT EXISTS idx_support_logs_order_created
    ON support_logs (order_id, created_at DESC);

COMMENT ON TABLE support_logs IS 'Audit trail of every /api/support/ask response and the exact DB tool calls backing it.';

-- ---------------------------------------------------------------------
-- OPERATIONAL VIEWS (easy inspection right inside pgAdmin!)
-- ---------------------------------------------------------------------
CREATE OR REPLACE VIEW v_online_riders AS
SELECT
    r.id,
    u.full_name,
    u.email,
    r.capacity,
    r.active_load,
    (r.capacity - r.active_load) AS free_slots,
    r.last_lat,
    r.last_lng,
    r.last_seen_at,
    EXTRACT(EPOCH FROM (NOW() - r.last_seen_at))::INT AS silent_seconds
FROM riders r
JOIN users u ON u.id = r.user_id
WHERE r.online = TRUE
  AND r.last_seen_at >= NOW() - INTERVAL '60 seconds'
ORDER BY r.last_seen_at DESC;

CREATE OR REPLACE VIEW v_active_orders_live AS
SELECT
    o.id,
    o.status,
    o.payment_status,
    o.total,
    rest.name AS restaurant_name,
    o.assigned_rider_id,
    r.online AS rider_online,
    r.last_lat AS rider_lat,
    r.last_lng AS rider_lng,
    o.delay_reason,
    o.created_at,
    o.accepted_at,
    o.ready_at,
    o.assigned_at,
    o.picked_up_at,
    EXTRACT(EPOCH FROM (NOW() - o.created_at))::INT AS age_seconds
FROM orders o
JOIN restaurants rest ON rest.id = o.restaurant_id
LEFT JOIN riders r ON r.id = o.assigned_rider_id
WHERE o.status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP')
ORDER BY o.created_at ASC;

CREATE OR REPLACE VIEW v_ops_delayed_orders AS
SELECT
    o.id AS order_id,
    o.status,
    o.payment_status,
    o.delay_reason,
    o.assigned_rider_id,
    COUNT(off.id) AS total_offers,
    COUNT(off.id) FILTER (WHERE off.status = 'EXPIRED') AS expired_offers,
    COUNT(off.id) FILTER (WHERE off.status = 'DECLINED') AS declined_offers,
    o.created_at,
    o.updated_at
FROM orders o
LEFT JOIN dispatch_offers off ON off.order_id = o.id
WHERE o.status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP')
  AND o.delay_reason IS NOT NULL
GROUP BY o.id
ORDER BY o.created_at ASC;
