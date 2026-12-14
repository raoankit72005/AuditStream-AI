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
