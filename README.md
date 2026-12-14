# AuditStream AI

A Java 21 and Spring Boot 4 backend for invoice review and asynchronous payment risk scoring. A PDF or invoice photo becomes a normalized invoice, a set of policy findings with verbatim source sections, and a tracked risk event. Direct payments enter the same scoring pipeline without invoking an LLM.

## Run locally

Install Docker with Compose v2 and Python 3 for the demo. Allocate enough memory for local text and vision models alongside the database, Kafka and Java (start with 16 GB available to Docker). The first start downloads Qwen 2.5 7B, Qwen 2.5 VL 7B and nomic-embed-text. The default setup runs on CPU.

```sh
git clone https://github.com/raoankit72005/AuditStream-AI.git
cd AuditStream-AI
python demo/setup.py
docker compose up -d --build
docker compose logs -f app
```

For an existing clone, run `git pull --ff-only` and then the setup and Compose commands above. Setup preserves existing database credentials and prints a randomly generated initial password only when it adds AUDIT_ADMIN_PASSWORD. Keep .env private. Never publish it.

Open [AuditStream](http://127.0.0.1:8080/) and sign in as **admin** with the first-start password. Change it under **Account settings**. The bootstrap value only initializes a new admin. Changing .env cannot reset an existing password. You can remove AUDIT_ADMIN_PASSWORD from the environment after initialization. Keep DB_PASSWORD for your database. The first start requires an admin password of 12 or more characters, at most 72 UTF-8 bytes.

### Access and dashboard

| Capability | Viewer | Auditor | Admin |
| --- | --- | --- | --- |
| Browse records, model outputs, policy text and reviews, export the current page | Yes | Yes | Yes |
| Upload invoices, POs and receipts, submit payments | No | Yes | Yes |
| Resolve or reopen a flagged record with a note | No | Yes | Yes |
| Publish policy sections and PDF manuals | No | No | Yes |
| Create and disable accounts, view activity | No | No | Yes |

- Overview shows real database counts and UTC trends over 7, 30 or 90 calendar days. The orange series includes all originally flagged events, including resolved reviews. The queue badge includes open records of any age. Amounts retain their original currencies. The app does not insert sample activity automatically.
- Transactions supports search by vendor, UUID or invoice number. Open a row for evidence, explanations, and review history. Review decisions do not rewrite model outputs or authorize payments.
- Use **Team access** to provision auditors and viewers. Send the initial password privately and have users change it. Disabling an account or changing a password invalidates existing access on the next request. All accounts share a single organization.
- Login uses Spring Security, BCrypt cost 12, server sessions, HttpOnly SameSite=Strict cookies and CSRF tokens. The login limit is 12 submissions per minute per source IP via Redis. Browser sessions time out after 30 minutes of inactivity. Web clients should sign out explicitly on shared devices.

When the app has started, leave the logs with Ctrl+C and run the following from the repository root. On Windows use `py` if Python is installed through the Windows launcher.

```sh
curl http://127.0.0.1:8080/actuator/health
python demo/run.py
```

The script indexes clause 4.2 of a fictional procurement manual and uploads [INV-042](demo/invoice.pdf). Expect an INR 120,000 invoice without a purchase order, a cited violation, and the deterministic HIGH_VALUE_INR flag. The script then submits five payments for a new vendor. The final INR 1,800 payment should trigger HIGH_VELOCITY and AMOUNT_SPIKE. It prints the actual responses and fails if the expected findings are missing. Local model output can vary.

Use `docker compose logs pull-models ollama` for model downloads, `docker compose ps -a` for startup failures, and `docker compose down` to stop. The one-shot model puller should exit with status 0. Keep the same .env password for existing database volumes. To restart, use `docker compose up -d`. Only the API port is published, on loopback.

## Try three-way matching and duplicate detection

Use [the local browser form](http://127.0.0.1:8080/) with a fresh demo database. Sign in as admin and open **Procurement**. All sample records below are fictional.

1. Select **Policy manual**, enter a source name and upload [policy.pdf](demo/policy.pdf). Verify the two page references. Reimporting the same source atomically replaces its previously imported sections.
2. Choose **Purchase order** and read [order.pdf](demo/order.pdf). Review and save PO-701 for Greenline Interiors, INR, SKU SEAT-20, 8 units at 8000 each. Enter the values by hand if needed.
3. Choose **Goods receipt** and read [receipt.pdf](demo/receipt.pdf). Save GRN-038 against PO-701 with 8 units of SEAT-20.
4. Choose **Upload invoice** and upload [first.pdf](demo/first.pdf) in the invoice form. Check INV-701, the PO, vendor, date, amount of 64000 and all line items before confirming. Expect MATCHED.
5. Upload [repeat.pdf](demo/repeat.pdf). It references the same delivery with invoice number INV-702. Expect OVER_ORDER and OVER_RECEIPT. If description similarity is at least 0.90, expect POSSIBLE_DUPLICATE with the first invoice ID and cosine similarity. Open the full response for item comparisons and citations. Reuploading identical bytes returns the original event.

### Matching and retrieval rules

- Save the PO before receipts and invoices. Document numbers are unique within each document type. PO numbers and SKU names are case-insensitive. Use one line per SKU and whole positive quantities. Partial deliveries accumulate. Only prior MATCHED invoices consume available units. An order row lock serializes simultaneous matches. These are historical checks, not accounting postings. A later receipt does not rewrite past results.
- The invoice vendor, currency, unit prices and sum of line totals must match. Taxes, freight and discounts need explicit corresponding lines, otherwise differences require review. A missing PO, receipt or invoice item list yields INCOMPLETE. No automatic payment approval occurs.
- An invoice description is embedded with nomic-embed-text. PostgreSQL compares earlier records with the same normalized vendor and currency, within 14 days and 2% of the incoming amount. Up to five candidates are returned. The thresholds are demo settings. Recurring purchases can look similar. Invoices stored before this upgrade lack embeddings and are excluded from semantic comparison.
- Policy import accepts an unencrypted PDF up to 5 MB, 100 pages and 300 chunks. Text is split by page, numbered headings and sentence boundaries. Empty text pages use English OCR. Check OCR pages and headings before relying on citations. Source names identify manuals. Reserve section names beginning with `PDF p.` for imports. Only the top five retrieved passages are audited.
- The API stores checked invoice values supplied by the user. Keep original files separately for verification. Files are not retained. Review flags include policy violations, uncertain findings, incomplete or mismatched documents, potential duplicates, rule hits and model alerts.

### Authenticated API examples

Use the same cookie jar for all requests. Fetch a fresh CSRF token after signing in. The following Bash helper requires Python 3 and curl. It reads a password interactively. For a complete Python client see [demo/run.py](demo/run.py).

```bash
base=http://127.0.0.1:8080/api
jar=$(mktemp)
trap 'rm -f "$jar"' EXIT
get_token() {
  curl -fsS -c "$jar" -b "$jar" "$base/session" | python -c 'import sys,json; print(json.load(sys.stdin)["csrf"])'
}
token=$(get_token)
read -rsp 'Admin password: ' password
printf %s "$password" | curl -fsS -c "$jar" -b "$jar" -H "X-CSRF-TOKEN: $token" --data-urlencode username=admin --data-urlencode password@- "$base/login"
unset password
token=$(get_token)
audit_request() {
  curl -fsS -c "$jar" -b "$jar" -H "X-CSRF-TOKEN: $token" "$@"
}
# When finished, run audit_request -X POST "$base/logout"
```

Example API inputs for order and receipt creation

```sh
audit_request -F 'source=Office procurement' -F file=@demo/policy.pdf http://127.0.0.1:8080/api/policies/import
audit_request -H 'Content-Type: application/json' -d '{"number":"PO-701","vendor":"Greenline Interiors","currency":"INR","items":[{"sku":"SEAT-20","quantity":8,"unitPrice":8000}]}' http://127.0.0.1:8080/api/orders
audit_request -H 'Content-Type: application/json' -d '{"number":"GRN-038","purchaseOrder":"PO-701","items":[{"sku":"SEAT-20","quantity":8}]}' http://127.0.0.1:8080/api/receipts
```

## Upload scans, photos and handwriting

Open [the local upload page](http://127.0.0.1:8080/) after startup. Open **Upload invoice**. On a fresh installation expand **First run** and click **Index sample policy**. Use fictional or redacted documents.

1. Choose one upright JPG, PNG or PDF. Use clear images, even lighting and one invoice per upload. Select **Handwritten or mixed handwriting** for handwritten content, even if the PDF has a text layer.
2. Click **Read invoice**. The app reads embedded PDF text and uses local English Tesseract OCR for printed images or pages with fewer than 40 text characters. Handwriting mode sends page images directly to local Qwen 2.5 VL instead. Handwriting recognition is best effort. Use this mode for unreliable PDF text layers too.
3. For all browser uploads, compare the draft against the original. Check vendor, total, date, currency, invoice and PO numbers carefully. Correct mistakes before clicking **Confirm and audit**. The first draft creates no event. Text-only PDFs continue straight to audit.
4. Inspect the returned policy findings and risk flags. Repeat uploads of an already saved file return the existing result.

For API clients send multipart field `file` with optional `handwritten=true`. Send `review=true` on both requests to review a searchable PDF too. HTTP 200 with `status=REVIEW_REQUIRED` contains a draft. Resend the identical file and mode with an additional `reviewed` part of type `application/json` containing the checked draft fields (vendor, number, date, amount, currency, purchaseOrder, description and items with sku, quantity and unitPrice). HTTP 202 includes the event ID.

```sh
audit_request -F file=@receipt.jpg -F handwritten=true http://127.0.0.1:8080/api/invoices
# Save only the corrected draft object in checked.json
audit_request -F file=@receipt.jpg -F handwritten=true -F 'reviewed=@checked.json;type=application/json' http://127.0.0.1:8080/api/invoices
```

## HTTP API

| Method | Route | Body and behavior |
| --- | --- | --- |
| GET | /api/session | Current identity and CSRF token. Also works before login. |
| POST | /api/login, /api/logout | Login uses form parameters username and password. Send X-CSRF-TOKEN on every POST. |
| GET | /api/overview?days=30 | Totals, queue size and UTC daily counts. |
| GET | /api/records | Optional q, state, days, page and limit. Page starts at zero. |
| GET / POST | /api/events/{id}/reviews | Review history or a new decision (OPEN or RESOLVED) and note. |
| GET | /api/manuals | Indexed policy passages. |
| GET / POST | /api/team | Admin account listing and creation. |
| POST | /api/team/{name} | Admin can set enabled on non-admin users. |
| GET | /api/activity | Latest 100 account and review actions. |
| POST | /api/password | Change own password with current and replacement. |
| POST | /api/policies | JSON source, section and body. Upserts one section with up to 1,000 characters. |
| POST | /api/policies/import | Multipart PDF file and source. Returns sections and OCR page numbers. |
| POST | /api/procurement/draft | Multipart file and type (orders or receipts). Returns an editable draft without saving. |
| POST | /api/orders | Reviewed order JSON with prices. |
| POST | /api/receipts | Reviewed goods receipt JSON linked by purchaseOrder. |
| POST | /api/invoices | Multipart file. Extraction and review run synchronously. Returns 200 for review or 202 with event ID and findings. |
| POST | /api/events | JSON payment with client UUID. Returns 202. Reuse the UUID for retries. |
| GET | /api/events/{id} | Poll for PENDING or SCORED. Includes risk and optional invoice. |
| GET | /actuator/health | Basic service health. Run the demo to exercise model inference. |

Example requests using the authenticated Bash helper

```sh
audit_request -H 'Content-Type: application/json' -d '{"source":"Demo procurement manual","section":"4.2","body":"Every invoice above INR 50000 must display a purchase order number."}' http://127.0.0.1:8080/api/policies
audit_request -F file=@demo/invoice.pdf http://127.0.0.1:8080/api/invoices
audit_request -H 'Content-Type: application/json' -d '{"id":"22b34cc6-5b6b-409f-bf6f-81f12949ece8","vendor":"Acme","amount":7900.50,"currency":"INR"}' http://127.0.0.1:8080/api/events
audit_request http://127.0.0.1:8080/api/events/22b34cc6-5b6b-409f-bf6f-81f12949ece8
```

Amounts must be positive with at most two decimal places. Currency uses three uppercase letters. A conflicting retry returns 409. An identical PDF returns its original event and policy snapshot even if policies subsequently change. Maximum file size is 5 MB. PDFs must be unencrypted with up to 10 pages. Extracted text is limited to 6,000 characters. JPEG and PNG images must be at most 25 megapixels and 12,000 pixels on either side. Index at least one policy before uploading.

## How it works

1. **Document intelligence** — PDFBox extracts text. Spring AI sends the invoice record's JSON schema to Qwen 2.5 7B via Ollama. Java validates the result. The application stores the PDF digest and extracted data, without retaining a copy of the PDF.
2. **Retrieval** — nomic-embed-text creates 768-dimensional embeddings. PostgreSQL 16 combines pgvector cosine search (HNSW) with English full-text search (GIN). Reciprocal rank fusion sums 1/(60 + rank) across two top-12 lists and passes up to five sections to Qwen. The server validates one verdict per index and attaches the original source, section and text. A citation verifies the excerpt, while the interpretation still requires human review.
3. **Delivery** — the database transaction writes the event with the invoice. A 200 ms poller publishes pending UUIDs to Kafka keyed by vendor. Outstanding rows become eligible again after 30 seconds. Consumers lock the event and skip completed IDs. Redis Lua updates a 60-second processing-time window and the previous running mean per normalized vendor and currency. Statistics expire after 30 idle days. Redis caches each feature snapshot for 24 hours to limit duplicate updates during retries. Redis loss or delayed retries beyond the TTL can change these statistics.
4. **Supplier screening** — XGBoost uses Mexican procurement records and retrospective sanction labels. The model scores a proxy for supplier risk. TreeSHAP decomposes its log-odds. It does not establish invoice fraud.
5. **Anomaly detection** — a PyTorch VAE exported to ONNX scores unusual vendor history and amount patterns relative to Cook County payments. The app uses prior calendar days for both models. The Redis velocity and amount spike rules stay separate. The inference timer covers both models and SHAP.

## Build and test

Use Java 21, Maven 3.9, the native OpenMP runtime (libgomp1 on Debian Linux) and Tesseract with English language data on PATH. Docker installs OCR dependencies automatically. Run `mvn clean package` for the executable JAR and offline unit tests once dependencies are cached. The optional integration test uses an embedded Kafka broker and an HTTP test double for Ollama. It requires **dedicated disposable** PostgreSQL 16 with pgvector and Redis instances. It writes data and processes pending rows. Never point it at a live database. Use a fresh database for each test run. The suite creates a test admin with a random password.

```sh
docker run -d --name audit-test-db -p 127.0.0.1:5432:5432 -e POSTGRES_USER=audit -e POSTGRES_PASSWORD=test -e POSTGRES_DB=audit pgvector/pgvector:pg16
docker run -d --name audit-test-redis -p 127.0.0.1:6379:6379 redis:7.4-alpine
# Wait for database readiness
docker exec audit-test-db pg_isready -U audit
DB_PASSWORD=test PIPELINE_TEST=true mvn clean package
docker rm -f audit-test-db audit-test-redis
```

The integration test exercises HTTP requests, real PDF parsing, Tesseract OCR, scan confirmation, structured text and vision model calls against a stub, both retrieval paths, Kafka consumption, Redis features, embedded ONNX inference, and replay handling. Run the Compose demo separately to evaluate real model output.

## Real-data models

The application loads the bundled XGBoost and ONNX models automatically. Existing installations can rebuild with `docker compose up -d --build`. Submit a new event to see `modelVersion=mx-cook-v1`. Identical files return the original saved result.

| Model | Later-period result | Interpretation |
| --- | --- | --- |
| XGBoost | ROC AUC 0.705, precision 12.61%, recall 25.88% | Mexican supplier-sanction proxy. Precision drops to 2.13% for previously unseen suppliers. |
| VAE | 1,237 alerts among 108,229 checks (1.14%) | Unlabeled payments. Fraud accuracy is unknown. |

Read the [model card](ml/MODEL_CARD.md) for dataset links, split dates, feature formulas, limitations and retraining commands. [Training metrics](ml/metrics.json) include input fingerprints and thresholds. Review all flags manually.

## Deployment boundaries

This single-node project is intended for local development with fictional invoices. It has one shared workspace, no tenant isolation, no MFA and no email password recovery. Before accepting sensitive records, terminate TLS, set SECURE_COOKIES=true behind HTTPS, verify rate limiting for the proxy topology and add upload isolation, retention and redaction controls, managed secrets and restricted database roles. Treat PDFs and policy text as untrusted. LLM outputs can be wrong or manipulated, and retrieval can miss applicable sections. Require human approval. For production operations add migrations, durable replicated infrastructure, bounded retries with dead-letter handling, monitoring and load tests. The Compose broker is ephemeral. PostgreSQL preserves outstanding events across broker restarts.

## Interface assets

The dashboard serves Inter and Lucide icons locally. See the [Inter license](src/main/resources/static/assets/Inter-LICENSE.txt) and [Lucide license](src/main/resources/static/assets/Lucide-LICENSE.txt).
