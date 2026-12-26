CREATE TABLE customers(id uuid PRIMARY KEY, created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE restaurants(id uuid PRIMARY KEY, lat double precision NOT NULL, lng double precision NOT NULL);
-- load = pending offers + active assignments. The CHECK is the last line of defence against overbooking.
CREATE TABLE riders(
  id uuid PRIMARY KEY,
  capacity int NOT NULL CHECK (capacity BETWEEN 1 AND 10),
  load int NOT NULL DEFAULT 0,
  lat double precision, lng double precision,
  device_ts timestamptz, last_seen timestamptz,
  CHECK (load >= 0 AND load <= capacity));
CREATE TABLE orders(
  id uuid PRIMARY KEY,
  customer_id uuid NOT NULL REFERENCES customers,
  restaurant_id uuid NOT NULL REFERENCES restaurants,
  rider_id uuid REFERENCES riders,
  status text NOT NULL CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
  total bigint NOT NULL CHECK (total > 0),
  drop_lat double precision NOT NULL, drop_lng double precision NOT NULL,
  items jsonb NOT NULL DEFAULT '[]',
  paid_at timestamptz, accepted_at timestamptz, ready_at timestamptz, picked_up_at timestamptz,
  eta_at_pickup_s int,
  next_dispatch_at timestamptz, dispatch_attempts int NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX orders_waiting ON orders(next_dispatch_at) WHERE status='READY' AND rider_id IS NULL;
CREATE INDEX orders_rider ON orders(rider_id) WHERE status IN ('ACCEPTED','READY','PICKED_UP');
CREATE TABLE idempotency_keys(
  customer_id uuid NOT NULL, key text NOT NULL, body_hash text NOT NULL, order_id uuid NOT NULL,
  PRIMARY KEY (customer_id, key));
CREATE TABLE status_history(
  id bigserial PRIMARY KEY, order_id uuid NOT NULL REFERENCES orders,
  from_status text, to_status text NOT NULL, actor_role text NOT NULL, actor_id text NOT NULL,
  at timestamptz NOT NULL DEFAULT now());
CREATE TABLE offers(
  id uuid PRIMARY KEY, order_id uuid NOT NULL REFERENCES orders, rider_id uuid NOT NULL REFERENCES riders,
  status text NOT NULL CHECK (status IN ('PENDING','ACCEPTED','EXPIRED','CANCELLED')),
  expires_at timestamptz NOT NULL, created_at timestamptz NOT NULL DEFAULT clock_timestamp());
CREATE UNIQUE INDEX one_pending_offer_per_order ON offers(order_id) WHERE status='PENDING';
CREATE INDEX offers_rider ON offers(rider_id, status);
CREATE TABLE assignments(
  id bigserial PRIMARY KEY, order_id uuid NOT NULL REFERENCES orders, rider_id uuid NOT NULL REFERENCES riders,
  offer_id uuid NOT NULL UNIQUE REFERENCES offers, active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), released_at timestamptz);
CREATE UNIQUE INDEX one_active_assignment_per_order ON assignments(order_id) WHERE active;
CREATE TABLE payment_events(
  id text PRIMARY KEY, type text NOT NULL, body_hash text NOT NULL, order_id uuid,
  outcome text NOT NULL, received_at timestamptz NOT NULL DEFAULT now());
-- Transactional outbox and work queue in one table.
CREATE TABLE jobs(
  id bigserial PRIMARY KEY, kind text NOT NULL, ref uuid NOT NULL,
  run_at timestamptz NOT NULL DEFAULT now(), attempts int NOT NULL DEFAULT 0,
  failed boolean NOT NULL DEFAULT false, last_error text);
CREATE INDEX jobs_due ON jobs(run_at) WHERE NOT failed;
