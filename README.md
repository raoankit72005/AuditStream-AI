# AuditStream AI

A Java 21 and Spring Boot 4 backend for invoice review and asynchronous payment risk scoring. A PDF or invoice photo becomes a normalized invoice, a set of policy findings with verbatim source sections, and a tracked risk event. Direct payments enter the same scoring pipeline without invoking an LLM.

## Run locally

Install Docker with Compose v2 and Python 3 for the demo. Allocate enough memory for local text and vision models alongside the database, Kafka and Java (start with 16 GB available to Docker). The first start downloads Qwen 2.5 7B, Qwen 2.5 VL 7B and nomic-embed-text. The default setup runs on CPU.

```sh
git clone https://github.com/raoankit72005/AuditStream-AI.git
cd AuditStream-AI
python -c "import secrets; open('.env','x').write('DB_PASSWORD='+secrets.token_hex(24))"
docker compose up -d --build
docker compose logs -f app
```

When the app has started, leave the logs with Ctrl+C and run the following from the repository root. On Windows use `py` if Python is installed through the Windows launcher.

```sh
curl http://127.0.0.1:8080/actuator/health
python demo/run.py
```

The script indexes clause 4.2 of a fictional procurement manual and uploads [INV-042](demo/invoice.pdf). Expect an INR 120,000 invoice without a purchase order, a cited violation, and the deterministic HIGH_VALUE_INR flag. The script then submits five payments for a new vendor. The final INR 1,800 payment should trigger HIGH_VELOCITY and AMOUNT_SPIKE. It prints the actual responses and fails if the expected findings are missing. Local model output can vary.

Use `docker compose logs pull-models ollama` for model downloads, `docker compose ps -a` for startup failures, and `docker compose down` to stop. The one-shot model puller should exit with status 0. Keep the same .env password for existing database volumes. To restart, use `docker compose up -d`. Only the API port is published, on loopback.

## Upload scans, photos and handwriting

Open [the local upload page](http://127.0.0.1:8080/) after startup. On a fresh installation expand **First run** and click **Index sample policy**. Use fictional or redacted documents.

1. Choose one upright JPG, PNG or PDF. Use clear images, even lighting and one invoice per upload. Select **Handwritten or mixed handwriting** for handwritten content, even if the PDF has a text layer.
2. Click **Read invoice**. The app reads embedded PDF text and uses local English Tesseract OCR for printed images or pages with fewer than 40 text characters. Handwriting mode sends page images directly to local Qwen 2.5 VL instead. Handwriting recognition is best effort. Use this mode for unreliable PDF text layers too.
3. For images, OCR pages and handwriting, compare the draft against the original. Check vendor, total, date, currency, invoice and PO numbers carefully. Correct mistakes before clicking **Confirm and audit**. The first draft creates no event. Text-only PDFs continue straight to audit.
4. Inspect the returned policy findings and risk flags. Repeat uploads of an already saved file return the existing result.

For API clients send multipart field `file` with optional `handwritten=true`. HTTP 200 with `status=REVIEW_REQUIRED` contains a draft. Resend the identical file and mode with an additional `reviewed` part of type `application/json` containing the checked draft fields (vendor, number, date, amount, currency, purchaseOrder and description). HTTP 202 includes the event ID.

```sh
curl -F file=@receipt.jpg -F handwritten=true http://localhost:8080/api/invoices
# Save only the corrected draft object in checked.json
curl -F file=@receipt.jpg -F handwritten=true -F 'reviewed=@checked.json;type=application/json' http://localhost:8080/api/invoices
```

## HTTP API

| Method | Route | Body and behavior |
| --- | --- | --- |
| POST | /api/policies | JSON source, section and body. Upserts one section with up to 1,000 characters. |
| POST | /api/invoices | Multipart file. Extraction and review run synchronously. Returns 200 for review or 202 with event ID and findings. |
| POST | /api/events | JSON payment with client UUID. Returns 202. Reuse the UUID for retries. |
| GET | /api/events/{id} | Poll for PENDING or SCORED. Includes risk and optional invoice. |
| GET | /actuator/health | Basic service health. Run the demo to exercise model inference. |

Example requests for a POSIX shell

```sh
curl -H 'Content-Type: application/json' -d '{"source":"Demo procurement manual","section":"4.2","body":"Every invoice above INR 50000 must display a purchase order number."}' http://localhost:8080/api/policies
curl -F file=@demo/invoice.pdf http://localhost:8080/api/invoices
curl -H 'Content-Type: application/json' -d '{"id":"22b34cc6-5b6b-409f-bf6f-81f12949ece8","vendor":"Acme","amount":7900.50,"currency":"INR"}' http://localhost:8080/api/events
curl http://localhost:8080/api/events/22b34cc6-5b6b-409f-bf6f-81f12949ece8
```

Amounts must be positive with at most two decimal places. Currency uses three uppercase letters. A conflicting retry returns 409. An identical PDF returns its original event and policy snapshot even if policies subsequently change. Maximum file size is 5 MB. PDFs must be unencrypted with up to 10 pages. Extracted text is limited to 6,000 characters. JPEG and PNG images must be at most 25 megapixels and 12,000 pixels on either side. Index at least one policy before uploading.

## How it works

1. **Document intelligence** — PDFBox extracts text. Spring AI sends the invoice record's JSON schema to Qwen 2.5 7B via Ollama. Java validates the result. The application stores the PDF digest and extracted data, without retaining a copy of the PDF.
2. **Retrieval** — nomic-embed-text creates 768-dimensional embeddings. PostgreSQL 16 combines pgvector cosine search (HNSW) with English full-text search (GIN). Reciprocal rank fusion sums 1/(60 + rank) across two top-12 lists and passes up to five sections to Qwen. The server validates one verdict per index and attaches the original source, section and text. A citation verifies the excerpt, while the interpretation still requires human review.
3. **Delivery** — the database transaction writes the event with the invoice. A 200 ms poller publishes pending UUIDs to Kafka keyed by vendor. Outstanding rows become eligible again after 30 seconds. Consumers lock the event and skip completed IDs. Redis Lua updates a 60-second processing-time window and the previous running mean per normalized vendor and currency. Statistics expire after 30 idle days. Redis caches each feature snapshot for 24 hours to limit duplicate updates during retries. Redis loss or delayed retries beyond the TTL can change these statistics.
4. **Scoring** — one shared ONNX Runtime session scores velocity, amount relative to prior mean, and cold start. A score of at least 0.70 or any rule flag requests risk review. Rules cover five payments within 60 seconds, at least 4× the previous mean after three prior payments, duplicate invoice numbers for the same vendor, and INR amounts of 100,000 or more. Policy findings are separate from risk flags. Inspect both. The response measures model inference in microseconds. Compare createdAt and scoredAt for processing latency including queues. No latency SLA has been established.

## Build and test

Use Java 21, Maven 3.9 and Tesseract with English language data on PATH. Docker installs OCR dependencies automatically. Run `mvn clean package` for the executable JAR and offline unit tests once dependencies are cached. The optional integration test uses an embedded Kafka broker and an HTTP test double for Ollama. It requires **dedicated disposable** PostgreSQL 16 with pgvector and Redis instances. It writes data and processes pending rows. Never point it at a live database.

```sh
docker run -d --name audit-test-db -p 127.0.0.1:5432:5432 -e POSTGRES_USER=audit -e POSTGRES_PASSWORD=test -e POSTGRES_DB=audit pgvector/pgvector:pg16
docker run -d --name audit-test-redis -p 127.0.0.1:6379:6379 redis:7.4-alpine
# Wait for database readiness
docker exec audit-test-db pg_isready -U audit
DB_PASSWORD=test PIPELINE_TEST=true mvn clean package
docker rm -f audit-test-db audit-test-redis
```

The integration test exercises HTTP requests, real PDF parsing, Tesseract OCR, scan confirmation, structured text and vision model calls against a stub, both retrieval paths, Kafka consumption, Redis features, embedded ONNX inference, and replay handling. Run the Compose demo separately to evaluate real model output.

## Rebuild the demo model

The bundled base64-encoded ONNX file runs directly in Java. Python is only needed for retraining or the optional demo client. Use Python 3.11 or 3.12 in a virtual environment.

```sh
python -m pip install -r ml/requirements.txt
python ml/train.py
mvn test
```

The trainer fits logistic regression on 10,000 seeded synthetic examples, compares native and ONNX predictions, and prints the Brier score on 2,000 held-out synthetic examples. Labels come from an artificial formula. These scores have no demonstrated predictive validity for real fraud. Replace the generator with reviewed historical labels and use temporal validation, calibration and cost-based thresholds before evaluating financial decisions.

## Deployment boundaries

This single-node project is intended for local development with fictional invoices. There is no user authentication or tenant isolation. Before accepting sensitive records, add access control, TLS, upload isolation, retention and redaction controls, managed secrets and restricted database roles. Treat PDFs and policy text as untrusted. LLM outputs can be wrong or manipulated, and retrieval can miss applicable sections. Require human approval. For production operations add migrations, durable replicated infrastructure, bounded retries with dead-letter handling, monitoring and load tests. The Compose broker is ephemeral. PostgreSQL preserves outstanding events across broker restarts.
