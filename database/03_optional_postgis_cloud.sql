-- Optional script for cloud PostgreSQL deployments with PostGIS (Neon / Supabase / Aiven / Docker)
-- Run AFTER V1__init_schema.sql if you prefer PostGIS GEOGRAPHY(Point, 4326) in addition to earthdistance.
-- The Java backend auto-detects PostGIS via `pg_extension` at startup.

CREATE EXTENSION IF NOT EXISTS postgis;

ALTER TABLE restaurants
    ADD COLUMN IF NOT EXISTS location GEOGRAPHY(Point, 4326);

UPDATE restaurants
SET location = ST_SetSRID(ST_MakePoint(lng, lat), 4326)::geography
WHERE location IS NULL;

CREATE INDEX IF NOT EXISTS idx_restaurants_location_postgis_gist
    ON restaurants USING GIST (location);

ALTER TABLE riders
    ADD COLUMN IF NOT EXISTS location GEOGRAPHY(Point, 4326);

UPDATE riders
SET location = ST_SetSRID(ST_MakePoint(last_lng, last_lat), 4326)::geography
WHERE location IS NULL AND last_lat IS NOT NULL AND last_lng IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_riders_location_postgis_gist
    ON riders USING GIST (location)
    WHERE online = TRUE;
