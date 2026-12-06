# EduPulse

A RAG (retrieval-augmented generation) system split into Spring Boot microservices. The goal is to improve the quality of an intelligent application while reducing its operating costs.

**Epic 1: RAG, deadline December 7.** Each story has its own microservice.

> **Current state:** Story 1, Tasks 1–3 (PDF ingestion, atomic update process, and delete with orphan check in `ingest-static`), Story 2, Tasks 1–3 (internet ingestion, versioning, and automation in `ingest-dynamic`), and Story 3, Tasks 1 and 2 (`retrieval-pre`) are implemented with automated tests. See [Story status](#story-status).

---

## Architecture

| Module | Role | Port | Public? |
|---|---|---|---|
| `eureka-server` | Service discovery (infrastructure) | 8761 | localhost only |
| `api-gateway` | Single entry point, routes to services via Eureka | 8080 | yes |
| `ingest-static` | **Story 1**: static ingestion resources | 8081 | via gateway |
| `ingest-dynamic` | **Story 2**: dynamic ingestion resources | 8082 | via gateway |
| `retrieval-pre` | **Story 3**: pre-retrieval pipeline | 8083 | via gateway |
| `retrieval-post` | **Story 4**: post-retrieval and grounding | 8084 | via gateway |
| `pgvector` (container) | PostgreSQL with the pgvector extension | 5432 | localhost only |

Under Docker Compose only the gateway (8080) is published. Eureka (8761) and Postgres are bound to `127.0.0.1`, and the four services are reachable only through the gateway.

### Gateway routes

The gateway builds routes from Eureka (discovery locator, lower-case service IDs):

```
/ingest-static/**   -> ingest-static
/ingest-dynamic/**  -> ingest-dynamic
/retrieval-pre/**   -> retrieval-pre
/retrieval-post/**  -> retrieval-post
```

The prefix is stripped before forwarding, so `GET /ingest-static/actuator/health` reaches the service's `/actuator/health`. Every registered service is exposed this way. That is fine for coursework but needs explicit routes in production.

> The gateway refreshes its copy of the Eureka registry about every 30 seconds, so it can return `404` for a short while after services start.

### Stack

| Component | Version |
|---|---|
| Java | 21 |
| Spring Boot | 4.0.10 |
| Spring Cloud | 2025.1.4 |
| Spring AI | 2.0.1 |

These differ slightly from the versions named in the assignment PDF (Boot 4.0.7, Cloud 2025.1.2, AI 2.0.0). The Spring Initializr no longer offers 4.0.7, so the nearest available patch releases were used.

---

## Prerequisites

- **JDK 21** (the POMs set `java.version` to 21)
- **Docker Desktop**, for the Compose stack and the database
- Maven is not required: use `mvn` if installed, or the included `mvnw` wrapper in each module

---

## Configuration

Copy `.env.example` to `.env` and fill in the two required values. `.env` is git-ignored: **never commit real secrets.**

```powershell
Copy-Item .env.example .env
```

| Variable | Required | Default | Used by |
|---|---|---|---|
| `POSTGRES_PASSWORD` | **yes** | none | all four services, pgvector |
| `VENDOR_WEBHOOK_SECRET` | **yes** | none | `ingest-dynamic` |
| `POSTGRES_DB` | no | `edupulse` | services, pgvector |
| `POSTGRES_USER` | no | `edupulse` | services, pgvector |
| `POSTGRES_HOST_PORT` | no | `5432` | host port for Postgres (use `5433` if 5432 is taken) |
| `OLLAMA_BASE_URL` | no | `http://host.docker.internal:11434` (Compose), `http://localhost:11434` (local) | all four services |
| `APP_EMBEDDING_MODEL` | no | `nomic-embed-text` | all four services |
| `EMBEDDING_DIMENSIONS` | no | `768` | all four services |

Docker Compose **refuses to start** if either required value is empty.

Embeddings come from [Ollama](https://ollama.com), which must be running on the host with the model pulled (`ollama pull nomic-embed-text`). Containers reach it through `host.docker.internal`. If they get connection refused, set `OLLAMA_HOST=0.0.0.0` in the Windows environment and restart Ollama.

`EMBEDDING_DIMENSIONS` must match the embedding model (768 for `nomic-embed-text`, 1024 for `mxbai-embed-large`). Changing the model later means re-indexing.

### `ingest-static` configuration (Story 1, Task 1)

Bound via `IngestProperties` (`app.ingest.*`):

| Variable | Property | Default | Description |
|---|---|---|---|
| `APP_CHUNK_SIZE` | `app.ingest.chunk-size` | `800` | Maximum chunk length in characters (200–8000, overlap included) |
| `APP_CHUNK_OVERLAP` | `app.ingest.chunk-overlap` | `100` | Characters overlapped from the previous chunk (0 to half of `chunk-size`) |
| `APP_PDF_DIR` | `app.ingest.pdf-dir` | `../resources` (local), `/resources` (Compose) | Directory scanned by directory/file ingestion endpoints |
| `APP_EMBEDDING_MODEL` | `app.ingest.embedding-model` | `nomic-embed-text` | Embedding model name (also sets `spring.ai.ollama.embedding.model`) |
| `APP_MAX_FILE_SIZE_BYTES` | `app.ingest.max-file-size-bytes` | `52428800` (50 MB) | Maximum PDF file size accepted |

### `ingest-dynamic` and placeholder variables

The `ingest-dynamic` variables below are bound to `IngestProperties` (`app.ingest.*`). The size limit and timeout are already applied by `HttpSourceFetcher`; the allowlist and private-network block are only enforced in Story 2, Task 4. For `retrieval-pre` and `retrieval-post`, **no code reads the variables yet**. Map them to your own properties when you implement the remaining stories.

| Variable | Default | Service |
|---|---|---|
| `APP_CHUNK_SIZE`, `APP_CHUNK_OVERLAP` | 800, 100 | `ingest-static` (bound), `ingest-dynamic` (bound) |
| `APP_INGEST_BLOCK_PRIVATE_NETWORKS` | `true` | `ingest-dynamic` (bound, not enforced until Task 4) |
| `APP_INGEST_ALLOWED_DOMAINS` | empty | `ingest-dynamic` (bound, not enforced until Task 4) |
| `APP_INGEST_MAX_BYTES` | 10485760 | `ingest-dynamic` (enforced by the fetcher) |
| `APP_INGEST_TIMEOUT_SECONDS` | 15 | `ingest-dynamic` (enforced by the fetcher) |
| `VENDOR_WEBHOOK_SECRET` | none, required | `ingest-dynamic` (HMAC key of `POST /webhooks/vendor`; blank refuses every webhook) |
| `APP_WATCH_DIR` | `/incoming` (Compose) | `ingest-dynamic` (folder the watcher scans; blank turns it off) |
| `APP_WATCH_INTERVAL_SECONDS` | 5 | `ingest-dynamic` (time between scans) |
| `APP_JOB_MAX_ATTEMPTS`, `APP_JOB_INITIAL_BACKOFF_SECONDS` | 4, 2 | `ingest-dynamic` (retry queue: runs per job, wait before the first retry; doubles each time up to 5 minutes) |
| `APP_QUERY_EXPANSION_VARIANTS` | 3 | `retrieval-pre` |
| `APP_RERANK_TOP_N`, `APP_RERANK_TOP_K` | 20, 5 | `retrieval-post` |
| `APP_SIMILARITY_THRESHOLD` | 0.5 | `retrieval-post` |

> **SSRF warning:** `APP_INGEST_BLOCK_PRIVATE_NETWORKS` only signals the setting. Compose cannot enforce it. The actual block on localhost, private IP ranges and cloud metadata addresses must be implemented in `ingest-dynamic` (Story 2, Task 4).

---

## Running

### With Docker Compose

1. Create `.env` as described above.
2. Put the PDFs to ingest in `./resources`. It is mounted read-only into `ingest-static` and `ingest-dynamic` at `/resources`. Files dropped into `./incoming` are picked up automatically by the `ingest-dynamic` watcher (Story 2, Task 3).
3. Start everything:

```powershell
docker compose up --build -d
```

Startup order:

1. `pgvector` and `eureka-server` start first and must report healthy.
2. `ingest-static` follows. It is the **only** service that creates the `vector_store` table (`initialize-schema=true`), which avoids four services racing to create it.
3. `ingest-dynamic`, `retrieval-pre` and `retrieval-post` wait for `ingest-static`.
4. `api-gateway` starts after Eureka.

Check it through the gateway:

```powershell
curl.exe http://localhost:8080/ingest-static/actuator/health
```

> **Verification status:** all six images build and the full Compose stack has been started end to end (see [Verification](#verification)).
>
> **Changing the password later:** Postgres keeps the password from its first start in the `pgdata` volume. If you change `POSTGRES_PASSWORD` in `.env` afterwards, run `docker compose down -v` first (this deletes the database), or the services will fail to log in.

### Locally, without Compose

Start a pgvector database and the services from your IDE or the command line. Example with a throwaway container on port 5433:

```powershell
docker run -d --name edupulse-pg -e POSTGRES_USER=edupulse -e POSTGRES_PASSWORD=<password> -e POSTGRES_DB=edupulse -p 127.0.0.1:5433:5432 pgvector/pgvector:pg17
```

Then set the environment variables for the shell that runs the services, and start them in this order: `eureka-server`, `ingest-static`, then the rest.

```powershell
$env:POSTGRES_PASSWORD = "<password>"; $env:POSTGRES_PORT = "5433"
cd eureka-server; .\mvnw spring-boot:run
```

Without Compose, the services default to `localhost` for the database and for Eureka.

### Tests

The generated `contextLoads` tests start the full Spring context, so they need a reachable Postgres and `POSTGRES_PASSWORD` set and Ollama reachable. Without them `mvnw package` fails. Use `-DskipTests` to build without a database. The Dockerfiles skip tests for the same reason.

---

## Baseline for every task

The assignment defines a definition of done that every task must meet in addition to its own criteria. Status of each item for the project today:

| Baseline item | Status |
|---|---|
| Code is peer-reviewed and merged to the main branch | **Not started.** Nothing from this baseline is committed yet. |
| Automated tests pass, with at least one success-path and one failure-path test | **Partial.** Only the generated `contextLoads` test exists per module (it passes against a real database). No success/failure-path tests for features yet. |
| No secrets in the repository, configuration documented | **Done for the baseline.** `.env` is git-ignored, `.env.example` documents every variable, and the properties files have no default for the password or API key. |
| Errors and key events are logged | **Not started.** Only Spring's default logging. No feature code to log. |
| README or docs are updated, and the result is demonstrated to the product owner | **In progress.** This README is the first version. No demo yet. |

---

## Story status

Legend: **Done** / **Skeleton** (the module exists and runs but has no feature code) / **Not started**.

### Infrastructure: `eureka-server` and `api-gateway`

| Item | Status |
|---|---|
| Eureka server (`@EnableEurekaServer`, no self-registration) | Done |
| Gateway with Eureka discovery routing | Done |
| Actuator health for Compose healthchecks | Done |
| Verified running together | Yes. The gateway registers as `UP` and routes to all four services. |

### Story 1: Static ingestion resources (`ingest-static`, port 8081)

**Present now:** PDF ingestion and atomic update pipeline (`PdfTextExtractor` with two-column layout detection and table preservation, `TextCleaner` for ligatures/hyphenation/running headers & footers, `StructureAwareChunker` with configurable size/overlap and section tracking, `PdfIngestionService` with stable `doc_id`, SHA-256 checksum idempotency, transactional atomic chunk replacement with PostgreSQL advisory locking and rollback on mid-update failure, full metadata schema, and REST endpoints under `/api/v1/ingest/*`). Cybersecurity sample PDFs (ISO 27001 policy, audit controls tables, and two-column Zero-Trust paper) are in `resources/`.

**Endpoints (via gateway `http://localhost:8080/ingest-static`):**
- `POST /api/v1/ingest/directory` — ingests/updates all PDFs in `app.ingest.pdf-dir` (skips unchanged files, atomically replaces changed ones, isolates failing files)
- `POST /api/v1/ingest/file?path=<relative-path>` — ingests or updates a single PDF from `app.ingest.pdf-dir`
- `POST /api/v1/ingest/upload` (`multipart/form-data`, part `file`) — ingests or updates an uploaded PDF
- `GET /api/v1/ingest/documents/{docId}/status` — returns current version, checksum, stored/expected chunk counts, and completeness for a `doc_id`
- `GET /api/v1/ingest/documents/{docId}/chunks` — lists stored chunks for a `doc_id`
- `DELETE /api/v1/ingest/documents/{docId}` — atomically deletes all chunks for a `doc_id`, verifies 0 remaining chunks, and runs an orphan check (safe `NOT_FOUND` message if the document does not exist)
- `GET /api/v1/ingest/orphans` — checks `vector_store` for orphaned vectors (missing `doc_id`, `NULL` embeddings, or stale older static versions)
- `GET /api/v1/ingest/search?q=<query>&topK=5` — runs similarity search over stored chunks (useful for verifying deleted content is no longer returned)
- `GET /api/v1/ingest/chunks/sample?size=20` — returns a random sample of chunks for manual quality inspection
- `GET /api/v1/ingest/config` — returns active chunking and embedding configuration

**Atomic update process (Task 2):**
- **Checksum comparison & idempotency:** Computes SHA-256 of the PDF bytes before parsing or embedding. If the stored latest version has the same checksum and is complete, the file is skipped (`SKIPPED_UNCHANGED`) with zero embedding calls and zero DB writes.
- **Atomic replacement:** When the checksum changes, PDF extraction and chunking run outside the database transaction (so corrupt/blank files fail fast without touching existing data). Inserting the new version's chunks (`vectorStore.add`) and deleting the previous version's chunks (`ChunkRepository.deleteOtherVersions`) execute inside a single Spring `TransactionOperations` transaction guarded by a PostgreSQL transaction-scoped advisory lock (`pg_advisory_xact_lock`). Under PostgreSQL MVCC, concurrent queries see either the complete old version or the complete new version—never a mix and never an empty result.
- **Failure safety:** Any error mid-update (embedding failure, partial batch insert failure, or delete failure) rolls back the entire transaction, leaving the previous version intact.
- **Incomplete-version repair:** If a previous version has fewer stored chunks than its recorded `chunk_count`, re-ingesting the same checksum repairs it atomically under the same version number without creating duplicates.
- **Automated tests:** `AtomicUpdateProcessTest` (8 tests), `DeleteProcessTest` (6 tests covering delete by `doc_id`, query exclusion after delete, orphan check detection, safe delete of non-existent documents, transaction rollback on failure, and input validation), `PdfIngestionServiceTest`, `PdfIngestionControllerTest`, `StructureAwareChunkerTest`, `PdfTextExtractorTest`, and `TextCleanerTest` (36 tests total).

**Delete process & orphan check (Task 3):**
- `DELETE /api/v1/ingest/documents/{docId}` deletes every chunk matching `metadata->>'doc_id'` inside a single transaction guarded by `pg_advisory_xact_lock`, verifies `countByDocId(docId) == 0`, and runs an orphan check.
- Deleting a non-existent `doc_id` is safe and returns HTTP `200` with `status: "NOT_FOUND"`, `deletedChunks: 0`, and a clear message.
- `GET /api/v1/ingest/orphans` scans `vector_store` for rows with missing/blank `doc_id`, `NULL` embeddings, or stale older versions of static documents (ignoring `ingest-dynamic` rows that intentionally keep version history via `is_latest`).
- Ready-to-import Postman collection: `ingest-static/postman/ingest-static.postman_collection.json`.

| Task | Status |
|---|---|
| 1. PDF ingestion: parse, structure-aware chunking with overlap, embed, store with metadata schema and stable `doc_id` | **Done** |
| 2. Update process: checksum comparison, idempotent re-ingest, atomic replacement of old chunks | **Done** |
| 3. Delete process: remove all chunks by `doc_id`, with a check for orphaned vectors | **Done** |
| 4. Ingestion manifest and re-index support | Not started |

### Story 2: Dynamic ingestion resources (`ingest-dynamic`, port 8082)

**Present now:** internet ingestion (Task 1), versioning (Task 2) and automation (Task 3), all below, plus Eureka registration and datasource and embedding configuration. It does **not** create the vector table.

#### Task 1: Internet ingestion

`POST /ingest/urls` (through the gateway: `POST http://localhost:8080/ingest-dynamic/ingest/urls`) takes a batch of sources, fetches each one, removes boilerplate, chunks the text, adds metadata and stores the chunks in the vector store.

```powershell
curl.exe -X POST http://localhost:8080/ingest-dynamic/ingest/urls -H "Content-Type: application/json" -d '{
  "sources": [
    { "url": "https://docs.spring.io/spring-ai/reference/index.html" },
    { "url": "https://example.org/some-paper.pdf" },
    { "url": "https://github.com/spring-projects/spring-ai", "type": "GITHUB_REPO" }
  ]
}'
```

`type` is optional: `AUTO` (default, decided from the Content-Type, the URL and the file contents), `HTML`, `PDF`, `TEXT` or `GITHUB_REPO`. The answer is always `200` with one result per source, so a failing source never hides the others (a malformed request body is a `400`):

```json
{ "total": 3, "ok": 2, "partial": 0, "failed": 1,
  "results": [
    { "url": "...", "status": "OK", "documents": 1, "unchanged": 0, "chunks": 12, "version": 1, "error": null },
    { "url": "...", "status": "FAILED", "documents": 0, "unchanged": 0, "chunks": 0, "version": null, "error": "HTTP 404 from ..." } ] }
```

`PARTIAL` means some files of a repository failed while others were stored. Each failure is logged with its URL and reason. `documents` counts new versions written and `unchanged` counts documents skipped because their content is the same as the stored version (`version` is `null` for repositories, where every file has its own).

How it works:

| Step | Class | Notes |
|---|---|---|
| Fetch | `HttpSourceFetcher` | The only place that makes outbound HTTP. Applies the timeout and size limit. Redirects are followed by hand (max 5) so Task 4 can check every hop. |
| Extract | `HtmlExtractor`, `PdfExtractor`, `PlainTextExtractor` | HTML: picks `<main>`/`<article>`, removes `nav`, `footer`, `aside`, scripts, styles, forms controls, dialogs and elements named like cookie/consent/GDPR banners. PDF: one section per page. |
| Repository docs | `GitHubRepoResolver` | github.com only. Ingests the top-level `README*` and every `.md`, `.markdown`, `.txt`, `.rst`, `.adoc` file under `docs/`, up to `app.ingest.repo-max-files` (25). Uses the git tree API and `raw.githubusercontent.com`. |
| Chunk | `TextChunker` | Keeps paragraphs together, splits long ones at whitespace, repeats `APP_CHUNK_OVERLAP` characters at the start of each next chunk. Sizes are in **characters**, not tokens. |
| Store | `IngestionService` | Calls `VectorStore.add`. Chunk ids are deterministic (hash of `doc_id`, version, `chunk_index`). Re-ingesting a URL stores a new version only if its content changed (Task 2). |

Metadata on every chunk (the names are in `MetadataKeys` and must stay the same across services):

| Key | Value |
|---|---|
| `doc_id` | Stable hash of the normalized URL |
| `version` | `1` for the first ingestion, then `+1` each time the content changes (Task 2) |
| `source` | The URL asked for (for repositories, the GitHub page of the file) |
| `page` | Page number for PDFs, `1` otherwise |
| `chunk_index` | 0-based position within the document |
| `checksum` | SHA-256 of the **extracted text**, not of the downloaded bytes, so a changed menu or banner does not count as a new version |
| `source_url` | The URL actually fetched, after redirects |
| `fetch_date` | ISO-8601 time of the download |
| `is_latest` | `true` on the newest version, `false` on older ones (Task 2) |
| `valid_from` | ISO-8601 time this version became the valid one (its fetch date) |
| `valid_to` | ISO-8601 time a newer version replaced it. Only on older versions |
| `chunk_count` | Chunks in this version; detects a version that was only partly written |

Known limits of Task 1:
- The allowlist, HTTPS-only rule, private-network (SSRF) block and content-type allowlist are **not enforced yet** (Task 4). Until then this endpoint will fetch any URL it is given, so do not expose it publicly.
- Pages that need JavaScript to render are not supported, and neither are scanned PDFs without a text layer.
- Request handling is synchronous and one source at a time; keep batches small (at most 50 sources are accepted).

Tests (no database or Ollama needed): `TextChunkerTest`, `HtmlExtractorTest`, `PdfExtractorTest`, `HttpSourceFetcherTest`, `DocIdsTest`, `IngestionServiceTest` (real HTTP against a local stub server and a mocked vector store: web page, remote PDF, GitHub repository, partial failure, a batch with several failing sources) and `IngestControllerTest`. The Spring context test needs a database, as for the other services.

#### Task 2: Versioning

Ingesting a URL again compares the **extracted text** with the stored latest version (by checksum):

- **Unchanged:** nothing is embedded or written; the result reports `unchanged: 1` and the current `version`.
- **Changed:** the new content is stored as version `n+1` with `is_latest=true` and `valid_from`. Only after that are all older chunks of the document updated to `is_latest=false` with `valid_to` set to the new `valid_from`. The old chunks stay in the store. Chunk ids include the version, so versions never overwrite each other.
- **Failure safety:** the new version is written before the old one is flagged, so a failure in between never leaves the document missing from search. It can leave two versions flagged latest until the same content is ingested again, which repairs the flags (and is logged). A version with fewer chunks than its `chunk_count` (an interrupted write) is written again under the same number instead of creating a new version.

Search that respects versions: `GET /ingest-dynamic/documents/search` (gateway) / `GET /documents/search`.

| Parameter | Meaning |
|---|---|
| `q` | The query (required, at most 1000 characters) |
| `version` | Optional. Without it only chunks with `is_latest=true` are searched. With it, only chunks of that exact version, so older content comes back |
| `docId` | Optional. Restricts the search to one document (32 hex characters, the `doc_id` of the hits) |
| `topK` | Optional, 1 to 50, default 5 |

```powershell
curl.exe "http://localhost:8080/ingest-dynamic/documents/search?q=refund+policy"
curl.exe "http://localhost:8080/ingest-dynamic/documents/search?q=refund+policy&version=1&docId=<doc_id>"
```

Each hit carries `docId`, `version`, `isLatest`, `validFrom`, `validTo` and `sourceUrl`. Bad parameters are a `400` with an `error` message.

Known limits of Task 2:
- Only this service's search defaults to the latest version. `retrieval-pre` and `retrieval-post` do not add an `is_latest` filter themselves (`retrieval-pre` already accepts `is_latest:eq:true` as an explicit filter). Chunks written by `ingest-static` have no `is_latest` key, so a blanket `is_latest = true` filter there would hide them.
- Documents ingested before this change have no `chunk_count` and a checksum of the downloaded bytes, so their first re-ingestion creates version 2.
- Two simultaneous ingestions of the same URL are not serialized.

Checked against a real database (December 5): `ingest-dynamic` ran locally against a throwaway `pgvector/pgvector:pg17` container with real `nomic-embed-text` embeddings, ingesting a page served by a local stub server that was changed between ingests. Results:
- The first ingest gave version 1, and re-ingesting the same page gave `unchanged: 1` with nothing written.
- After the page changed, version 2 was stored. All six chunks of the old version were flagged `is_latest=false` with `valid_to` equal to the new `valid_from`, and the six chunks of version 2 were `is_latest=true`.
- `GET /documents/search` returned only the 14-day text by default, `version=1` returned the 30-day text, `version=3` returned `[]`, and `version=0` was a `400`.
- After one chunk of version 2 was deleted, the next ingest logged "incomplete (5 of 6 chunks)" and rewrote it as version 2 again, with no version 3.
- The `metadata` column is `json`, so the `::jsonb` update is needed.

Not checked: the repair after a failed flagging (covered only by `VersioningTest`), a GitHub repository, and running through the gateway and Eureka.

Tests (`VersioningTest`, `DocumentSearchControllerTest`, run against `InMemoryChunkStore`, a test double that evaluates the same metadata filters): first version, unchanged content, changed menu only, two versions of one document (old chunks kept and flagged, default search returns only the latest, explicit `version=1` returns the old text), three versions, a failed write, a failed flagging that the next ingestion repairs, a partly written version, per-file versions in a repository, and request validation.

#### Task 3: Automation

Two triggers feed one in-memory **retry queue**. A single worker thread runs the jobs one after another. A job that throws is retried after 2 s, 4 s, 8 s ... (capped at 5 minutes) up to 4 runs in total (`APP_JOB_*`), then given up. Every queueing, failure, retry (with the reason and the wait) and give-up is a log line from `RetryingJobQueue`, for example `Job failed: ingest <url> (attempt 1/4): HTTP 503 ... Retrying in 2000 ms`. A job whose key (`ingest:<url>`) is already waiting is not queued a second time, so repeated triggers for the same source collapse into one run.

**Vendor webhook:** `POST /webhooks/vendor` (gateway: `POST http://localhost:8080/ingest-dynamic/webhooks/vendor`)

```json
{ "eventId": "evt-2026-12-05-001", "sources": [ { "url": "https://vendor.example/docs/guide.html" }, { "url": "https://vendor.example/docs/manual.pdf", "type": "PDF" } ] }
```

The sender signs the **raw body** with HMAC-SHA256 and the shared secret `VENDOR_WEBHOOK_SECRET`, and sends it as `X-Signature: sha256=<hex>`:

```powershell
$secret = "your VENDOR_WEBHOOK_SECRET"
$body = '{"eventId":"evt-1","sources":[{"url":"https://example.org/a.html"}]}'
$hmac = [System.Security.Cryptography.HMACSHA256]::new([Text.Encoding]::UTF8.GetBytes($secret))
$sig = -join ($hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes($body)) | ForEach-Object { $_.ToString("x2") })
curl.exe -X POST http://localhost:8080/ingest-dynamic/webhooks/vendor -H "Content-Type: application/json" -H "X-Signature: sha256=$sig" -d $body
```

| Answer | When |
|---|---|
| `202` `{"status":"accepted","queued":n}` | Valid signature and body; one job per source is queued and runs in the background |
| `200` `{"status":"duplicate"}` | The same `eventId` was already received in the last 24 h; nothing is queued |
| `401` (empty body) | Signature missing, malformed or wrong. Nothing is parsed or ingested. The check is constant-time |
| `400` | Signed but not the expected shape (no `eventId`, no sources, more than 50 sources, a blank url, an unknown `type`) |
| `413` | Body over 1 MiB |
| `503` | `VENDOR_WEBHOOK_SECRET` is not set. A receiver without a secret never accepts anything |

**File watcher:** scans `APP_WATCH_DIR` (Compose: the host folder `./incoming`, mounted read-only at `/incoming`) every 5 s, recursively, for `.pdf`, `.html`/`.htm`, `.txt`, `.md`, `.markdown`, `.rst`, `.adoc` files. Hidden files and temporary files (`~...`, `.tmp`, `.part`, `.crdownload`) are ignored.
- **Added or changed file:** ingested through the same extraction, chunking and versioning as a URL. A changed file becomes the next version, with the old one kept.
- **Deleted file:** its chunks are flagged `is_latest=false` with `valid_to` (the same flagging as a superseded version), so default searches no longer return it, while `version=N` searches still can. If the same content comes back, the document is the latest again and keeps its version number.
- **Timing:** a file is reported once it looks the same in two consecutive scans, so a half-copied file is not ingested. That makes detection take at most two intervals (10 s by default), well inside the 30 s requirement. A deletion is picked up on the next scan. If the folder cannot be read, the scan reports nothing, so an unmounted volume never looks like "every file was deleted".
- The watcher polls on purpose: file-change events from the OS are not delivered reliably for folders mounted into a container from a Windows or macOS host.
- It uses its own folder (`incoming`), not `resources`, because `ingest-static` walks `/resources` and would ingest the same files again under different ids.

Known limits of Task 3:
- The queue is in memory. Jobs still waiting are lost when the service stops. The watcher re-reads the folder at startup, and unchanged files are skipped, so added and changed files recover. A file deleted while the service was down stays searchable until it is re-added and deleted again. A webhook event that was lost this way has to be re-sent.
- A webhook event id is remembered as soon as the event is accepted. If its jobs then fail permanently (after all retries), re-sending the same `eventId` is answered `duplicate`; send it under a new `eventId`.
- There is no timestamp check, so a captured signed request can be replayed after the 24 h memory of event ids expires. Add a signed timestamp if that matters.
- A signed webhook makes the service fetch the URLs in it, and the SSRF, allowlist and HTTPS-only controls are Task 4. Until then only give the secret to vendors you trust.
- Jobs run one at a time, so a slow source delays the ones behind it.

Checked against a real database (December 5): `ingest-dynamic` ran locally against a throwaway `pgvector/pgvector:pg17` container with real `nomic-embed-text` embeddings, a local stub web server and a watched folder. Results:
- A correctly signed webhook returned `202` and the page was stored as version 1. The same event again returned `200 duplicate`. A wrong secret, a missing signature and a body changed after signing each returned `401` and ingested nothing.
- A source that answered `503` was retried after 1 s and 2 s (the log lines show attempt, reason and wait) and was stored on the third attempt once it recovered. While Ollama was not running, a job went through 4 attempts and was logged `Job failed permanently`.
- A text file dropped in the watched folder was stored 9 s later, an edit became version 2 after 9 s, and deleting the file flagged both versions `is_latest=false` after 6 s. Putting the same content back made version 2 the latest again after 9 s, with no version 3.
- Starting the service for this found two defects that the unit tests could not (a bean name clash with Spring Boot's own `fileWatcher`, and a missing `@Autowired` on a two-constructor class). Both are fixed.

Not checked: running through the gateway and Eureka under Docker Compose, a PDF dropped in the folder, and the `./incoming` bind mount on Windows.

Tests: `HmacVerifierTest` (RFC 4231 vector, wrong secret, tampered body, malformed headers, no secret), `EventDeduplicatorTest`, `RetryingJobQueueTest` (retry with doubling backoff and log lines, give-up after the maximum, duplicate keys), `DirectoryScannerTest` (stable-file rule, change, delete, nested and ignored files, unreadable folder), `VendorWebhookControllerTest` (valid, wrong, missing and tampered signatures give `401`, no secret gives `503`, duplicate events, malformed bodies, oversized body) and `AutomationFlowTest` (a signed notification and a dropped file lead to ingestion with no manual step, a failing source is retried until it works, the file lifecycle add, change, delete and re-add keeps history).

| Task | Status |
|---|---|
| 1. Internet ingestion (pages, files, third-party repos) with boilerplate cleanup | Implemented and unit/integration tested. **Not yet run against a real database and real websites.** |
| 2. Versioning with `version` / `is_latest` metadata, retrieval defaults to latest | Implemented, unit tested with two (and three) versions of one document, and run once end to end against a real pgvector database and Ollama (see [Task 2](#task-2-versioning)). |
| 3. Automation: file watcher and signed vendor webhook receiver with a retry queue | Implemented, unit tested, and run once end to end against a real pgvector database and Ollama (see [Task 3](#task-3-automation)). |
| 4. Security: SSRF protection, domain allowlist, size and content-type limits, sanitization | Not started |

### Story 3: Pre-retrieval pipeline (`retrieval-pre`, port 8083)

**Present now:** the Spring Boot service validates metadata filters, normalizes queries, and runs full-text search against the shared PostgreSQL `vector_store` table. It registers with Eureka and is reachable through the gateway.

| Task | Status |
|---|---|
| 1. Safe metadata filtering (validated filter object, whitelisted fields, explicit errors) | **Done** |
| 2. Query normalization (ordered, precompiled, ReDoS-safe regex rules) | **Done** |
| 3. Acronym and synonym expansion | Not started |
| 4. Multi-query expander with result fusion and a cost/latency cap | Not started |

`GET /retrieval-pre/search` takes a query and optional `field:operator:value` filters. The service validates allowed fields, operators, and value types before running SQL. Filter values are bound as SQL parameters. Conditions combine with `AND` by default or with `OR` on request. Without filters, the service runs the standard text search and returns up to 20 ranked chunks with source metadata. Invalid filters return HTTP 400 with the list of allowed fields.

Query normalization removes leading polite phrases and trailing question marks using ordered, precompiled rules. The same input can be normalized repeatedly without changing the result. The original query is logged with control characters escaped, and a query that becomes empty returns HTTP 400. All 42 tests passed with the PostgreSQL integration test enabled. The [module README](retrieval-pre/README.md) includes API examples, Docker instructions, and the Postman collection.

### Story 4: Post-retrieval and grounding (`retrieval-post`, port 8084)

**Present now:** the Spring Boot module with embedding and pgvector dependencies, Eureka registration, and datasource and embedding configuration. The assignment expects `classpath:eval/golden-set.json`, which **does not exist yet**. No cross-encoder reranker library has been chosen or added.

| Task | Status |
|---|---|
| 1. Reranker (cross-encoder): retrieve wider top-k, rerank to a few | Not started |
| 2. Neighbor stitching using `chunk_index`, with overlap deduplication and a token budget | Not started |
| 3. Citation headers and a grounded prompt with the similarity-threshold "I don't know" fallback | Not started |
| 4. Evaluation harness: golden Q&A set, recall@k, MRR, faithfulness, regression run before merge | Not started |

---

## Verification

What has actually been checked on this baseline:

- All six modules build with Maven, and the `contextLoads` tests of the four services pass against a real pgvector database.
- All six services start and report healthy against a real pgvector (PostgreSQL 17) container.
- `ingest-static` creates the `vector_store` table. The other three do not.
- The four services register with Eureka as `UP`, and the gateway routes `/<service>/...` to each of them.
- All six Docker images build, and `docker compose config` validates, including the required-secret checks.
- `docker compose up -d` starts the full stack: all seven containers report healthy, in the documented order (Eureka and pgvector, then `ingest-static`, then the other three, with the gateway after Eureka).
- Inside Docker the four services and the gateway register with Eureka as `UP`, `vector_store` is created, and the gateway returns 200 for `/<service>/actuator/health` for all four services. Registration and routing were ready within seconds of the containers becoming healthy.
- From the host only 8080 (gateway), 8761 (Eureka) and the Postgres port are reachable; 8081-8084 are closed. No `ERROR` lines in any service log.

What has **not** been checked:

- No real Ollama call has been made, so embeddings are untested.
- No ingestion, retrieval or webhook flow exists yet, so none of them have been exercised.

---

## Known issues and notes

- **Port 5432 clash:** if another Postgres already uses 5432 on your machine, set `POSTGRES_HOST_PORT=5433` in `.env`. The services reach the database over Docker's internal network, so this only changes the host port.
- **Gateway startup delay:** about 30 seconds before newly registered services are routable.
- **`APP_*` placeholders** are not bound to any properties yet (see above).
- **Vector dimensions:** the table is created with the dimension from `EMBEDDING_DIMENSIONS` at first start. Changing the embedding model afterwards means re-indexing, and the existing table must be recreated.
- **Spring AI 2.0 / Boot 4 names:** starter and property names were checked against the real 2.0.1 jars, but Spring AI 2.0 changed some provider options, so the `spring.ai.ollama.*` properties may need small adjustments when real calls are added.

---

## Project layout

```
EduPulse/
├── docker-compose.yml     # full stack
├── .env.example           # copy to .env and fill in
├── resources/             # PDFs to ingest, mounted read-only (/resources)
├── incoming/              # watched by ingest-dynamic, mounted read-only (/incoming)
├── eureka-server/         # service discovery
├── api-gateway/           # public entry point
├── ingest-static/         # Story 1
├── ingest-dynamic/        # Story 2
├── retrieval-pre/         # Story 3
└── retrieval-post/        # Story 4
```

Each module is a standalone Maven project with its own `pom.xml`, `Dockerfile` and `src/`. There is no root parent POM.
