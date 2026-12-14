CREATE EXTENSION IF NOT EXISTS vector;
CREATE TABLE IF NOT EXISTS policies (
  id uuid PRIMARY KEY,
  source text NOT NULL,
  section text NOT NULL,
  body text NOT NULL,
  embedding vector(768) NOT NULL,
  terms tsvector GENERATED ALWAYS AS
    (to_tsvector('english', section || ' ' || body)) STORED,
  UNIQUE(source, section)
);
CREATE INDEX IF NOT EXISTS semantic_idx ON policies USING hnsw(embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS keyword_idx ON policies USING gin(terms);
CREATE TABLE IF NOT EXISTS vendors (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  name text UNIQUE NOT NULL
);
CREATE TABLE IF NOT EXISTS events (
  id uuid PRIMARY KEY,
  vendor_id bigint NOT NULL REFERENCES vendors,
  amount numeric(16,2) NOT NULL CHECK (amount > 0),
  currency char(3) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  next_attempt timestamptz NOT NULL DEFAULT now(),
  attempts int NOT NULL DEFAULT 0,
  result jsonb,
  scored_at timestamptz
);
CREATE INDEX IF NOT EXISTS pending_idx ON events(next_attempt) WHERE result IS NULL;
CREATE TABLE IF NOT EXISTS invoices (
  event_id uuid PRIMARY KEY REFERENCES events,
  number text NOT NULL,
  issued date NOT NULL,
  purchase_order text,
  description text NOT NULL,
  pdf_sha256 text UNIQUE NOT NULL,
  findings jsonb NOT NULL
);
CREATE INDEX IF NOT EXISTS invoice_numbers ON invoices(number);
ALTER TABLE invoices ADD COLUMN IF NOT EXISTS checks jsonb;
ALTER TABLE invoices ADD COLUMN IF NOT EXISTS items jsonb;
ALTER TABLE invoices ADD COLUMN IF NOT EXISTS semantic vector(768);
CREATE INDEX IF NOT EXISTS invoice_dates ON invoices(issued);
CREATE INDEX IF NOT EXISTS order_ref ON invoices(purchase_order);
CREATE TABLE IF NOT EXISTS purchase_orders (
    number text PRIMARY KEY,
    vendor text NOT NULL,
    currency char(3) NOT NULL,
    items jsonb NOT NULL
);
CREATE TABLE IF NOT EXISTS goods_receipts (
    number text PRIMARY KEY,
    purchase_order text NOT NULL REFERENCES purchase_orders(number),
    items jsonb NOT NULL
);
CREATE INDEX IF NOT EXISTS grn_po ON goods_receipts(purchase_order);
CREATE INDEX IF NOT EXISTS vendor_history ON events(vendor_id,currency,created_at);

CREATE TABLE IF NOT EXISTS accounts (
  username text PRIMARY KEY,
  password_hash text NOT NULL,
  role text NOT NULL CHECK(role IN ('ADMIN','AUDITOR','VIEWER')),
  enabled boolean NOT NULL DEFAULT true,
  revision integer NOT NULL DEFAULT 1,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS activity (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  actor text NOT NULL,
  action text NOT NULL,
  subject text NOT NULL,
  recorded timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS reviews (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  event_id uuid REFERENCES events NOT NULL,
  actor text REFERENCES accounts NOT NULL,
  decision text NOT NULL CHECK(decision IN ('RESOLVED','OPEN')),
  note text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS reviews_by_event ON reviews(event_id,id DESC);
CREATE INDEX IF NOT EXISTS recent_events ON events(created_at DESC,id);
CREATE OR REPLACE VIEW audit_records AS
SELECT e.id,e.created_at,e.currency,e.amount,v.name AS vendor,i.number,
       coalesce((e.result->>'needsReview')::boolean,false) AS flagged,
       CASE WHEN e.result IS NULL THEN 'PENDING'
            WHEN last_review.decision IS NOT NULL THEN last_review.decision
            WHEN (e.result->>'needsReview')::boolean THEN 'OPEN'
            ELSE 'CLEAR' END AS state
FROM events e JOIN vendors v ON e.vendor_id=v.id LEFT JOIN invoices i ON i.event_id=e.id
LEFT JOIN LATERAL (SELECT decision FROM reviews WHERE event_id=e.id ORDER BY id DESC LIMIT 1) last_review ON true;
