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
