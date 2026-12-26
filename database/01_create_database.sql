-- =====================================================================
-- Tomato Order Dispatch & Live Tracking — Step 1: Create Database
-- Run this in pgAdmin Query Tool while connected to the default `postgres` database.
-- =====================================================================

CREATE DATABASE tomato_dispatch
    WITH
    OWNER = postgres
    ENCODING = 'UTF8'
    CONNECTION LIMIT = -1;

COMMENT ON DATABASE tomato_dispatch IS
    'Tomato Order Dispatch & Live Tracking backend database (orders, payments, riders, async dispatch queue, live tracking, AI support audit).';
