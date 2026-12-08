# EduPulse

A RAG (retrieval-augmented generation) system split into Spring Boot microservices. The goal is to improve the quality of an intelligent application while reducing its operating costs.

**Epic 1: RAG, deadline December 7.** Each story has its own microservice.

> **Current state:** Story 1, Tasks 1–4 (all static ingestion tasks in `ingest-static`), Story 2, Tasks 1–4 (internet ingestion, versioning, automation, and security in `ingest-dynamic`), Story 3, Tasks 1–4 (`retrieval-pre`), and Story 4, Tasks 1–4 (cross-encoder reranking, neighbor stitching, grounded citations/refusal, and evaluation harness in `retrieval-post`) are implemented with automated tests. See [Story status](#story-status).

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

The `ingest-dynamic` variables below are bound to `IngestProperties` (`app.ingest.*`). The URL rules, size limit, timeout and content-type check are all applied by `HttpSourceFetcher` and `UrlPolicy` (Story 2, Task 4). The `retrieval-post` variables are bound to `RerankProperties`, `StitchProperties`, and `GroundingProperties` (Story 4). For `retrieval-pre`, `APP_QUERY_EXPANSION_VARIANTS` is still a placeholder until Task 4 is implemented.

| Variable | Default | Service |
|---|---|---|
| `APP_CHUNK_SIZE`, `APP_CHUNK_OVERLAP` | 800, 100 | `ingest-static` (bound), `ingest-dynamic` (bound) |
| `APP_INGEST_BLOCK_PRIVATE_NETWORKS` | `true` | `ingest-dynamic` (blocks localhost, internal names and private, link-local and cloud metadata addresses) |
| `APP_INGEST_REQUIRE_HTTPS` | `true` | `ingest-dynamic` (refuses plain `http://` URLs, also on redirects) |
| `APP_INGEST_ALLOWED_DOMAINS` | empty | `ingest-dynamic` (comma-separated; a domain also allows its subdomains; empty means any public host, with a startup warning) |
| `APP_INGEST_ALLOWED_CONTENT_TYPES` | empty (`text/html`, `application/xhtml+xml`, `application/pdf`, `text/plain`, `text/markdown`, `text/x-markdown`) | `ingest-dynamic` (comma-separated media types accepted in a response) |
| `APP_INGEST_MAX_BYTES` | 10485760 | `ingest-dynamic` (largest response accepted) |
| `APP_INGEST_TIMEOUT_SECONDS` | 15 | `ingest-dynamic` (one deadline for the whole fetch, body included) |
| `VENDOR_WEBHOOK_SECRET` | none, required | `ingest-dynamic` (HMAC key of `POST /webhooks/vendor`; blank refuses every webhook) |
| `APP_WATCH_DIR` | `/incoming` (Compose) | `ingest-dynamic` (folder the watcher scans; blank turns it off) |
| `APP_WATCH_INTERVAL_SECONDS` | 5 | `ingest-dynamic` (time between scans) |
| `APP_JOB_MAX_ATTEMPTS`, `APP_JOB_INITIAL_BACKOFF_SECONDS` | 4, 2 | `ingest-dynamic` (retry queue: runs per job, wait before the first retry; doubles each time up to 5 minutes) |
| `APP_QUERY_EXPANSION_VARIANTS` | 3 | `retrieval-pre` (placeholder) |
| `APP_RERANK_ENABLED`, `APP_RERANK_TOP_N`, `APP_RERANK_TOP_K` | `true`, 20, 5 | `retrieval-post` (bound to `app.rerank.*`) |
| `APP_STITCH_ENABLED`, `APP_STITCH_MAX_TOKEN_BUDGET` | `true`, 2000 | `retrieval-post` (bound to `app.stitch.*`) |
| `APP_SIMILARITY_THRESHOLD`, `APP_CHAT_MODEL`, `APP_GROUNDING_CHAT_ENABLED` | `0.5`, `llama3.2`, `true` | `retrieval-post` (bound to `app.grounding.*` / `spring.ai.ollama.chat.options.model`) |

> **Local runs:** with the defaults, `ingest-dynamic` refuses `http://localhost/...`. To ingest from a server on your own machine, set `APP_INGEST_REQUIRE_HTTPS=false` and `APP_INGEST_BLOCK_PRIVATE_NETWORKS=false` (each logs a startup warning). Never do that on a deployment that others can reach.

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

### Postman collection (full workflow)

`postman/edupulse-workflow.postman_collection.json` walks through the whole app with five requests, all through the gateway at `http://localhost:8080`. Import it, start the stack, wait about 30 s for the gateway to learn the routes, put the PDFs in `./resources` and run it top to bottom (Runner):

1. `POST /ingest-static/api/v1/ingest/directory`: ingest the PDFs.
2. `POST /ingest-dynamic/ingest/urls`: ingest a web page.
3. `GET /retrieval-pre/search/candidates`: normalized, acronym-expanded search; saves the candidates.
4. `POST /retrieval-post/api/v1/retrieval/rerank`: reranks the candidates from step 3 (the one place where the two retrieval services are chained).
5. `POST /retrieval-post/api/v1/retrieval/answer`: retrieve, rerank, stitch, ground and generate a cited answer.

Change the collection variable `question` to ask something else. Generation needs Ollama.

`postman/edupulse-tasks.postman_collection.json` is organized as in the assignment, Story > Task (53 requests), and holds only successful requests (every one expects a 2xx answer), covering each task's acceptance criteria that can be shown that way: for example Story 1 Task 3 deletes a document and checks the orphan count, Story 2 Task 3 sends a signed webhook and then the same event again (deduplicated), and Story 3 Task 1 sends AND and OR filters. Run the stories in order. The upload request sends `resources/zero-trust-architecture-twocolumn.pdf`, so in Postman set Settings > Working directory to the repository root. From the command line: `npx newman run postman/edupulse-tasks.postman_collection.json --working-dir . --env-var "webhookSecret=<your secret>"`. Set the collection variable `webhookSecret` to your `VENDOR_WEBHOOK_SECRET` before Story 2 Task 3 (it is empty on purpose so no secret is committed). Criteria that only show up as a rejection (Story 2 Task 4 security, 400/401 answers, delete of a missing document) are proven by the negative tests, not by this collection. The folder watcher (Story 2 Task 3) and the evaluation harness (Story 4 Task 4) are not HTTP endpoints; their folders explain how to run them. The older per-service collections (`ingest-static/postman`, `retrieval-pre/postman`) are unchanged.

**Bruno:** `bruno/edupulse-tasks` is the same collection (53 requests, same folders, same tests) in Bruno's format. In Bruno choose *Open Collection* and select that folder, select the `local` environment and type your `VENDOR_WEBHOOK_SECRET` into its secret variable `webhookSecret` (secret variables are stored outside the repository), then *Run*. From the command line: `cd bruno/edupulse-tasks; npx @usebruno/cli run --env local --env-var "webhookSecret=<your secret>"`. The upload request reads `resources/zero-trust-architecture-twocolumn.pdf` relative to the collection. Keep the two collections in step when you change a request. `bruno/edupulse-workflow` is the Bruno version of the five-request workflow collection; it needs no secret, so open it, select `local` and run.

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
- `GET /api/v1/ingest/manifest` — lists all entries in `ingestion_manifest` (`doc_id`, `source`, `checksum`, `version`, `timestamp`, `embedding_model`, `chunk_count`)
- `GET /api/v1/ingest/manifest/{docId}` — returns the manifest entry for one `doc_id`
- `GET /api/v1/ingest/manifest/reconcile` — reconciles `ingestion_manifest` against static documents in `vector_store` and reports any drift
- `POST /api/v1/ingest/reindex` (optional `?embeddingModel=<model>`) — forces a full re-index of all PDFs in `app.ingest.pdf-dir`, updates the manifest, and verifies zero drift
- `GET /api/v1/ingest/chunks/sample?size=20` — returns a random sample of chunks for manual quality inspection
- `GET /api/v1/ingest/config` — returns active chunking and embedding configuration

**Atomic update process (Task 2):**
- **Checksum comparison & idempotency:** Computes SHA-256 of the PDF bytes before parsing or embedding. If the stored latest version has the same checksum and is complete, the file is skipped (`SKIPPED_UNCHANGED`) with zero embedding calls and zero DB writes.
- **Atomic replacement:** When the checksum changes, PDF extraction and chunking run outside the database transaction (so corrupt/blank files fail fast without touching existing data). Inserting the new version's chunks (`vectorStore.add`) and deleting the previous version's chunks (`ChunkRepository.deleteOtherVersions`) execute inside a single Spring `TransactionOperations` transaction guarded by a PostgreSQL transaction-scoped advisory lock (`pg_advisory_xact_lock`). Under PostgreSQL MVCC, concurrent queries see either the complete old version or the complete new version—never a mix and never an empty result.
- **Failure safety:** Any error mid-update (embedding failure, partial batch insert failure, or delete failure) rolls back the entire transaction, leaving the previous version intact.
- **Incomplete-version repair:** If a previous version has fewer stored chunks than its recorded `chunk_count`, re-ingesting the same checksum repairs it atomically under the same version number without creating duplicates.
- **Automated tests:** `AtomicUpdateProcessTest` (8 tests), `DeleteProcessTest` (6 tests), `ManifestAndReindexTest` (5 tests covering manifest schema on ingest/update/delete, zero-drift reconciliation, drift detection, full re-index with a different embedding model, rollback safety, and corrupt-file isolation), `PdfIngestionServiceTest` (7 tests), `PdfIngestionControllerTest` (7 tests), `StructureAwareChunkerTest` (3 tests), `PdfTextExtractorTest` (3 tests), and `TextCleanerTest` (3 tests) — **42 tests total**.

**Delete process & orphan check (Task 3):**
- `DELETE /api/v1/ingest/documents/{docId}` deletes every chunk matching `metadata->>'doc_id'` inside a single transaction guarded by `pg_advisory_xact_lock`, removes the matching `ingestion_manifest` entry, verifies `countByDocId(docId) == 0`, and runs an orphan check.
- Deleting a non-existent `doc_id` is safe and returns HTTP `200` with `status: "NOT_FOUND"`, `deletedChunks: 0`, and a clear message.
- `GET /api/v1/ingest/orphans` scans `vector_store` for rows with missing/blank `doc_id`, `NULL` embeddings, or stale older versions of static documents (ignoring `ingest-dynamic` rows that intentionally keep version history via `is_latest`).

**Ingestion manifest & full re-index (Task 4):**
- Table `public.ingestion_manifest` (auto-created on startup by `ManifestRepository`) records `doc_id`, `source`, `checksum`, `version`, `ingested_at` (`timestamp`), `embedding_model`, and `chunk_count` inside the same PostgreSQL transaction as every ingest, update, delete, and re-index.
- Reconciliation scripts (`ingest-static/scripts/reconcile.ps1` and `ingest-static/scripts/reconcile.sh`) call `GET /api/v1/ingest/manifest/reconcile` and exit `0` on zero drift or `1` if any missing/mismatched entry is found.
- `POST /api/v1/ingest/reindex` re-embeds and atomically replaces every PDF in `app.ingest.pdf-dir` (even when checksums are unchanged), updates the manifest with the new `embedding_model`, and runs reconciliation automatically. When switching to a model with different vector dimensions (e.g., `nomic-embed-text` 768 → `all-minilm` 384 or `mxbai-embed-large` 1024), update `APP_EMBEDDING_MODEL` and `EMBEDDING_DIMENSIONS` in `.env`, drop `vector_store`, restart `ingest-static` (which recreates `vector_store` with the new dimensions), and call `POST /api/v1/ingest/reindex`.
- Ready-to-import Postman collection: `ingest-static/postman/ingest-static.postman_collection.json`.

| Task | Status |
|---|---|
| 1. PDF ingestion: parse, structure-aware chunking with overlap, embed, store with metadata schema and stable `doc_id` | **Done** |
| 2. Update process: checksum comparison, idempotent re-ingest, atomic replacement of old chunks | **Done** |
| 3. Delete process: remove all chunks by `doc_id`, with a check for orphaned vectors | **Done** |
| 4. Ingestion manifest and re-index support | **Done** |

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
| Fetch | `HttpSourceFetcher` | The only place that makes outbound HTTP. Asks `UrlPolicy` before the first request and before every redirect hop (followed by hand, max 5), and applies the timeout, size limit and content-type check ([Task 4](#task-4-security)). |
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
- The endpoint itself has no authentication. The fetch controls of [Task 4](#task-4-security) limit what it can reach, but do not expose it publicly; in Compose only the gateway is public.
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
- A signed webhook makes the service fetch the URLs in it. Those fetches go through the same [Task 4](#task-4-security) controls as any other URL, but only give the secret to vendors you trust, and set `APP_INGEST_ALLOWED_DOMAINS` to their domains.
- Jobs run one at a time, so a slow source delays the ones behind it.

Checked against a real database (December 5): `ingest-dynamic` ran locally against a throwaway `pgvector/pgvector:pg17` container with real `nomic-embed-text` embeddings, a local stub web server and a watched folder. Results:
- A correctly signed webhook returned `202` and the page was stored as version 1. The same event again returned `200 duplicate`. A wrong secret, a missing signature and a body changed after signing each returned `401` and ingested nothing.
- A source that answered `503` was retried after 1 s and 2 s (the log lines show attempt, reason and wait) and was stored on the third attempt once it recovered. While Ollama was not running, a job went through 4 attempts and was logged `Job failed permanently`.
- A text file dropped in the watched folder was stored 9 s later, an edit became version 2 after 9 s, and deleting the file flagged both versions `is_latest=false` after 6 s. Putting the same content back made version 2 the latest again after 9 s, with no version 3.
- Starting the service for this found two defects that the unit tests could not (a bean name clash with Spring Boot's own `fileWatcher`, and a missing `@Autowired` on a two-constructor class). Both are fixed.

Not checked: running through the gateway and Eureka under Docker Compose, a PDF dropped in the folder, and the `./incoming` bind mount on Windows.

Tests: `HmacVerifierTest` (RFC 4231 vector, wrong secret, tampered body, malformed headers, no secret), `EventDeduplicatorTest`, `RetryingJobQueueTest` (retry with doubling backoff and log lines, give-up after the maximum, duplicate keys), `DirectoryScannerTest` (stable-file rule, change, delete, nested and ignored files, unreadable folder), `VendorWebhookControllerTest` (valid, wrong, missing and tampered signatures give `401`, no secret gives `503`, duplicate events, malformed bodies, oversized body) and `AutomationFlowTest` (a signed notification and a dropped file lead to ingestion with no manual step, a failing source is retried until it works, the file lifecycle add, change, delete and re-add keeps history).

#### Task 4: Security

Every outbound request of `ingest-dynamic` goes through `HttpSourceFetcher`, which asks `UrlPolicy` before the first request and again before **every redirect hop**, so a redirect cannot lead somewhere the first URL could not. This includes the GitHub API calls. A refused request is a normal `FAILED` result with the reason, and a `WARN` log line `Blocked outbound request to <url without credentials or query>: <reason>`; the rest of the batch continues.

| Control | Rule | Setting |
|---|---|---|
| Private networks (SSRF) | Refused: `localhost`, names ending `.localhost`, `.local`, `.internal`, `.localdomain`, `.home.arpa`, single-label names, and any name or IP literal that resolves (**all** its addresses are checked) to loopback, `10/8`, `172.16/12`, `192.168/16`, link-local `169.254/16` (cloud metadata `169.254.169.254`), `100.64/10`, `0/8`, `198.18/15`, test and reserved ranges, multicast, and the IPv6 equivalents (`::1`, `fc00::/7` including `fd00:ec2::254`, `fe80::/10`, IPv4-mapped `::ffff:a.b.c.d`, NAT64, 6to4) | `APP_INGEST_BLOCK_PRIVATE_NETWORKS` |
| HTTPS only | `http://` is refused, as is every scheme other than `https` (`file:`, `ftp:`, `gopher:`, `jar:`, `data:` ...) | `APP_INGEST_REQUIRE_HTTPS` |
| Credentials in URLs | `https://user:pass@host/` is refused | always |
| Domain allowlist | When set, the host must equal an entry or be a subdomain of it (`notexample.com`, `example.com.evil.net` and `example.com@evil.net` do not match `example.com`). The allowlist does **not** lift the private-network block | `APP_INGEST_ALLOWED_DOMAINS` |
| Timeout | One deadline covers the whole fetch, headers **and body**, so a server that drips its body cannot hold the worker | `APP_INGEST_TIMEOUT_SECONDS` |
| Size limit | Refused at once if `Content-Length` is over the limit; otherwise reading stops and fails as soon as the body crosses it (no more than the limit is held in memory). Redirect and error bodies are not read | `APP_INGEST_MAX_BYTES` |
| Content type | Only the allowed media types are accepted. A missing `Content-Type` is refused. `application/octet-stream` is accepted only if the bytes start with `%PDF-`. The GitHub API calls accept only `application/json` | `APP_INGEST_ALLOWED_CONTENT_TYPES` |
| Scripts and active content | `HtmlExtractor` keeps only text: scripts, styles, frames, objects, SVG, templates, event handlers and links never reach the output, and text hidden with `display:none`, `visibility:hidden`, `font-size:0`, `opacity:0`, `hidden` or `aria-hidden` is dropped (a common way to hide instructions for the model). For text and Markdown files `ContentSanitizer` also removes raw `<script>`, `<style>`, `<iframe>`, `<object>`, `<embed>` and similar elements with their content, `on...=` attributes, and `javascript:`, `vbscript:` and `data:text/html` targets. For every source it removes control characters and invisible characters (zero-width, bidirectional overrides, Unicode tag characters, BOM, soft hyphen) | always |

**Negative tests, one or more per control** (all in `ingest-dynamic/src/test`, no database or Ollama needed; the network ones use real HTTP against a local stub server):

| Control | Test class and cases |
|---|---|
| Localhost, private ranges, metadata | `UrlPolicyTest`: loopback, `10/8`, `172.16/12`, `192.168/16`, `169.254.169.254`, `100.64/10`, multicast and broadcast; IPv6 `::1`, `fd00:ec2::254`, `fe80::1`, IPv4-mapped, NAT64 and 6to4; `localhost`, `*.localhost`, `*.internal`, single-label and numeric hosts; a name that resolves to a private address, to one private address among public ones, or does not resolve. `FetcherSecurityTest`: a loopback URL is refused and the server never receives a request; redirects to `169.254.169.254`, `localhost`, `10.0.0.5` and `[::1]` are refused |
| HTTPS only, schemes | `UrlPolicyTest` (`http`, `ftp`, `file`, `gopher`, `jar`, `data`, `javascript`, credentials, no host), `FetcherSecurityTest` (plain http never contacted, redirect to `file:` and `ftp:` refused) |
| Allowlist | `UrlPolicyTest` (outside host, look-alike hosts, subdomains, wildcard and case, allowlist does not lift the network block), `FetcherSecurityTest` (outside host never contacted, redirect out of the allowlist refused, allowed host fetched) |
| Timeout | `FetcherSecurityTest`: a server that never answers and a server that sends headers then stalls the body are both cut off at the deadline; a response inside it succeeds |
| Size | `FetcherSecurityTest`: announced oversize, oversize without `Content-Length` (chunked), exactly at the limit is accepted |
| Content type | `FetcherSecurityTest`: image, JavaScript, executable, zip and JSON refused; octet-stream refused unless it is a PDF; missing type refused; parameters and case accepted; configurable list; JSON-only for the GitHub API |
| Scripts, active content, hidden text | `ContentSanitizerTest`: script, iframe, style, object, embed, applet and template removed in any case and with attributes, unclosed tags, event handlers, script URLs, invisible characters, ordinary `a < b` text and non-Latin scripts left alone, linear time on hostile input; HTML pages with scripts, frames, handlers and CSS-hidden text |
| Whole pipeline | `IngestionSecurityTest`: eight forbidden sources fail with reasons, are logged and write nothing to the vector store; a blocked source does not stop the batch; a redirect into the internal network, oversize, wrong type and slow sources fail and store nothing; hostile page and Markdown file are stored without script, hidden text or handlers |

Checked against the real service (December 6): `ingest-dynamic` ran against a throwaway `pgvector/pgvector:pg17` container with real `nomic-embed-text` embeddings and a hostile stub web server.
- With the default settings, `http://127.0.0.1:9102/...`, `https://localhost/`, `https://169.254.169.254/latest/meta-data/`, `https://10.0.0.5/`, `https://[::1]/`, `file:///etc/passwd` and `http://example.com/` were all `FAILED` with the reason, each logged as `Blocked outbound request`, and the stub server received no request.
- With the stub allowlisted (`APP_INGEST_ALLOWED_DOMAINS=127.0.0.1`, 50 000 byte limit, 3 s timeout): a 200 KB text file, an `image/png`, and a page that answers after 15 s each failed with the matching reason, and a redirect to `169.254.169.254` was refused. The page with a script, CSS-hidden instructions and an `onclick` handler, and a Markdown file with `<script>`, `onerror=` and a `javascript:` link, were stored; a query on the stored text found none of `steal`, `IGNORE ALL`, `onerror`, `javascript:`, `<script` or zero-width characters.

Known limits of Task 4:
- **DNS rebinding.** The name is resolved to check it, and the HTTP client resolves it again when it connects. A DNS server that answers differently the second time could get past the check. Closing this needs the connection pinned to the checked address (a different HTTP client). The allowlist narrows the risk, so set it in production.
- **An empty allowlist means any public host**, and logs a warning at startup. GitHub repositories are read through `api.github.com` and `raw.githubusercontent.com`, so both must be in the allowlist when one is set.
- **Text and Markdown files lose example code.** The sanitizer cannot tell a `<script>` that is an example in documentation from a real one, so it removes both.
- Hidden text is detected from inline `style` attributes, `hidden` and `aria-hidden` only, not from CSS classes or external stylesheets.
- Single-label hostnames (`http://intranet/`) are refused, which also refuses legitimate internal names; that is intended.
- The fetch controls apply to URLs. Files dropped in the watched folder are local and trusted, but still go through the sanitizer.

| Task | Status |
|---|---|
| 1. Internet ingestion (pages, files, third-party repos) with boilerplate cleanup | Implemented and unit/integration tested. **Not yet run against a real database and real websites.** |
| 2. Versioning with `version` / `is_latest` metadata, retrieval defaults to latest | Implemented, unit tested with two (and three) versions of one document, and run once end to end against a real pgvector database and Ollama (see [Task 2](#task-2-versioning)). |
| 3. Automation: file watcher and signed vendor webhook receiver with a retry queue | Implemented, unit tested, and run once end to end against a real pgvector database and Ollama (see [Task 3](#task-3-automation)). |
| 4. Security: SSRF protection, domain allowlist, size and content-type limits, sanitization | Implemented, covered by a documented negative test per control, and run once against the real service (see [Task 4](#task-4-security)). |

### Story 3: Pre-retrieval pipeline (`retrieval-pre`, port 8083)

**Present now:** `retrieval-pre` prepares a question and returns up to 20 matching chunks from the shared PostgreSQL table. It searches content loaded by Stories 1 and 2 and can package the results for Story 4.

| Task | Status |
| --- | --- |
| 1. Safe metadata filtering | **Done** |
| 2. Query normalization | **Done** |
| 3. Acronym and synonym expansion | **Done** |
| 4. Multi-query expansion and result fusion | **Done** |

#### Task 1: Safe metadata filtering

`GET /retrieval-pre/search` takes the question as `q`. Add one `filter=field:operator:value` parameter per condition. By default, every condition must match (`AND`). Use `filterMode=OR` to accept chunks that match any condition.

| Fields | Allowed operators |
| --- | --- |
| `doc_id`, `source`, `checksum`, `source_url` | `eq`, `ne` |
| `version`, `page`, `chunk_index` | `eq`, `ne`, `gt`, `gte`, `lt`, `lte` |
| `is_latest` | `eq`, `ne` |

The service validates field names, operators, and value types before running the PostgreSQL search. It allows up to 16 filters and up to 512 characters per value. PostgreSQL applies the conditions using bound values. A malformed filter returns HTTP 400 with a readable error. A valid search with zero matches returns HTTP 200 and an empty result list.

The default search excludes archived versions and still includes documents without version markers. An explicit `version` or `is_latest` filter lets users search historical records. For example, the following request searches version 1 from page 2 onward.

```powershell
curl.exe --get http://localhost:8080/retrieval-pre/search --data-urlencode "q=access control" --data-urlencode "filter=version:eq:1" --data-urlencode "filter=page:gte:2" --data-urlencode "expand=false"
```

#### Task 2: Query normalization

Before searching, the service cleans the incoming text using precompiled regular expressions in a fixed order. The rules remove common polite prefixes and extra question punctuation and tidy whitespace. For example, `Please, access control??` becomes `access control`. Applying normalization again produces the same result.

The regular expressions have a bounded input. The API rejects missing queries, queries longer than 4,096 characters, and queries that become empty after normalization. The original query is recorded in the application log, and the response exposes `normalizedQuery` alongside `results`. In Postman, compare a request containing the polite prefix with a second request using the cleaned query.

#### Task 3: Acronym and synonym expansion

The service loads equivalent terms from [the YAML dictionary](retrieval-pre/src/main/resources/acronyms.yml). An entry can group an acronym, its full form, and additional spellings. For example, `MFA`, `multi-factor authentication`, and `multifactor authentication` belong to the same group.

Matching is case-insensitive and works in both directions at whole-word or phrase boundaries. Searching for `MFA enrollment` can match the full phrase for MFA while keeping `enrollment` as a separate search requirement. A query without a dictionary match keeps its original terms. To demonstrate dictionary matching by itself, send `q=MFA` and `q=multi-factor authentication` with `expand=false`.

The default dictionary ships with the service. Set `APP_QUERY_EXPANSION_DICTIONARY` to a custom file resource and restart the service to use a different dictionary.

#### Task 4: Multi-query expansion and result fusion

The service runs a baseline search and can ask Ollama to suggest alternative phrasings. It searches the valid variants with the same metadata filters and combines the rankings using reciprocal rank fusion. A chunk can receive contributions from several ranked lists and appears once in the final response.

| Setting | Default |
| --- | --- |
| `APP_QUERY_EXPANSION_ENABLED` | `true` |
| `APP_QUERY_EXPANSION_MODEL` | `llama3.2` |
| `APP_QUERY_EXPANSION_VARIANTS` | `3` |
| `APP_QUERY_EXPANSION_MAX_ADDED_LATENCY` | `1500ms` |
| `APP_QUERY_EXPANSION_MAX_OUTPUT_TOKENS` | `96` |
| `APP_QUERY_EXPANSION_MAX_TOTAL_TOKENS` | `512` |

If expansion fails, times out, or exceeds its budget, the service returns the baseline results. Compare the same question with `expand=false` and `expand=true`. The logs show the expansion status, number of variants, elapsed time, and token counts when available. Dictionary expansion is available in both requests.

#### Handoff to Story 4

`GET /retrieval-pre/search/candidates` accepts the same parameters as `/search`. It returns the normalized question as `query` and the ranked chunks as `candidates`, with the original passage text and metadata such as document ID, version, page, and chunk index. This JSON matches the input expected by `POST /retrieval-post/api/v1/retrieval/rerank` and can be passed as the request body in Postman. Call the reranker when the list contains candidates. Story 4's `/answer` endpoint runs its own search.

#### Tests and demo

The Story 3 suite covers query and filter validation, dictionary matching, expansion and fallback, and PostgreSQL search with versioned documents. All 55 tests passed with PostgreSQL enabled. In a separate five-question test using fixed query variants, Recall@5 increased from 0.40 to 1.00 on that fixture. The handoff payload was also verified against Story 4's reranking endpoint.

See the [module README](retrieval-pre/README.md) for test setup and the [shared Postman collection](postman/edupulse-tasks.postman_collection.json) for the demo requests.

### Story 4: Post-retrieval and grounding (`retrieval-post`, port 8084)

**Present now:** full Story 4 implementation — pinned in-process ONNX cross-encoder reranker (`cross-encoder/ms-marco-MiniLM-L6-v2` at commit `233902d25c440f23af6f7d6e94d2946bac0bee0a` with SHA-256 verification and resilient fallback to original order), same-document/same-version neighbor stitching with overlap deduplication and strict token budget, `[SOURCE N | source | version | page]` citation headers with grounded prompting and a `0.50` similarity-threshold `"I don't know."` refusal gate, and a 36-question evaluation harness with committed baseline report and pre-merge CI regression gate. It does **not** create the `vector_store` table.

**Endpoints (via gateway `http://localhost:8080/retrieval-post` or directly on port `8084`):**
- `POST /api/v1/retrieval/retrieve` — retrieves a wider `topN` candidate pool from `pgvector` (optional `filterExpression`) and reranks down to `topK`
- `POST /api/v1/retrieval/rerank` — reranks caller-supplied candidate chunks directly without querying `pgvector` (used to chain with `retrieval-pre`'s `/search/candidates`)
- `POST /api/v1/retrieval/stitch` — expands supplied anchor chunks with surrounding neighbors from `pgvector` (or from an optional inline `neighborPool` for standalone demos) under a strict token budget
- `POST /api/v1/retrieval/retrieve-and-stitch` — runs Task 1 (retrieve `topN` + rerank to `topK`) followed by Task 2 (neighbor stitching)
- `POST /api/v1/retrieval/ground` — applies the similarity-threshold refusal gate, formats `[SOURCE N | source | version | page]` citation headers, builds the grounded prompt, and optionally invokes Ollama on caller-supplied blocks
- `POST /api/v1/retrieval/answer` — runs the full end-to-end Story 4 pipeline (Task 1 rerank -> Task 2 neighbor stitch -> Task 3 citation headers, threshold gate, and grounded LLM answer)
- `GET /api/v1/retrieval/config` — returns active reranker, stitcher, and grounding settings plus pinned model metadata

Error handling (`GlobalExceptionHandler`): invalid request payloads (`@Valid` or `IllegalArgumentException`) return `400` with structured `details`/`error`; LLM generation failures (`GroundingException`, e.g. Ollama unreachable) are logged and mapped to `503 Service Unavailable`.

#### Task 1: Cross-encoder reranker

First-stage bi-encoder vector search retrieves a wider candidate pool (`topN`, default `20`) and scores each `(query, candidate)` pair jointly in-process using ONNX Runtime (`com.microsoft.onnxruntime:onnxruntime:1.32.0`) before truncating to `topK` (default `5`).

| Step | Class | Notes |
|---|---|---|
| Retrieve | `VectorStoreCandidateRetriever` | Fetches `topN` candidates from `pgvector` via Spring AI `VectorStore.similaritySearch(...)`, optionally applying a metadata filter expression. |
| Model pinning | `PinnedModelManager` | Lazily downloads `cross-encoder/ms-marco-MiniLM-L6-v2` at pinned commit `233902d25c440f23af6f7d6e94d2946bac0bee0a` (`onnx/model.onnx` FP32 + `vocab.txt`, 30,522 BERT uncased tokens) to `app.rerank.model-cache-dir` (`models/reranker`, git-ignored) and verifies SHA-256 `5d3e70fd0c9ff14b9b5169a51e957b7a9c74897afd0a35ce4bd318150c1d4d4a` before loading. |
| Tokenize & score | `WordPieceTokenizer`, `OnnxCrossEncoderReranker` | Pure-Java BERT uncased WordPiece tokenizer (`maxSequenceLength=512`) feeds ONNX Runtime; raw logits are normalized via sigmoid into `(0, 1)`. |
| Truncate & fallback | `PostRetrievalRerankService` | Sorts descending by `rerankScore` (tie-breaking by `originalRank`), truncates to `topK`, attaches `rerank_score` and `original_rank` metadata, and logs latency and top score. On any error (missing/corrupted artifact, ONNX failure, non-finite scores, count mismatch), logs the error and returns the top-k candidates in **original vector-retrieval order** with `fallbackUsed=true` and `fallbackReason` populated. |

```powershell
curl.exe -X POST http://localhost:8080/retrieval-post/api/v1/retrieval/retrieve -H "Content-Type: application/json" -d '{
  "query": "How quickly must a personal data breach be reported?",
  "topN": 20, "topK": 5, "rerank": true
}'
```

**Measured quality & CPU latency** (`OnnxCrossEncoderGoldenSetBenchmarkTest`, 24 answerable compliance questions over 40 chunks, `topN=20 -> topK=5`):

| Metric | Baseline (No Reranking) | With Cross-Encoder Reranking | Delta |
|---|---:|---:|---:|
| **MRR@5** | `0.8264` | **`0.9375`** | **+0.1111 (+13.4%)** |
| **Recall@1** | `0.6667` | **`0.8750`** | **+0.2083 (+31.2%)** |
| **Recall@5** | `1.0000` | `1.0000` | `0.0000` |
| **CPU latency** | `0 ms` | cold load `~450 ms`, steady-state mean **`~186 ms`**, p50 **`~194 ms`**, p95 **`~224 ms`** | well within `< 2.0 s` NFR |

Configuration (`RerankProperties`, `app.rerank.*`): `APP_RERANK_ENABLED` (`true`), `APP_RERANK_TOP_N` (`20`, `1..200`), `APP_RERANK_TOP_K` (`5`, `1..100`), `APP_RERANK_MODEL_ID`, `APP_RERANK_MODEL_REVISION`, `APP_RERANK_ONNX_FILE`, `APP_RERANK_ONNX_SHA256`, `APP_RERANK_VOCAB_FILE`, `APP_RERANK_MODEL_CACHE_DIR` (`models/reranker`), `APP_RERANK_AUTO_DOWNLOAD` (`true`), `APP_RERANK_MAX_SEQUENCE_LENGTH` (`512`), `APP_RERANK_DOWNLOAD_TIMEOUT_SECONDS` (`60`).

#### Task 2: Neighbor stitching

Expands top reranked anchor chunks with adjacent chunks from the same document so answers never lose sentences cut across chunk boundaries, while strictly respecting document/version isolation and a token budget.

- **Same-document & version isolation (`JdbcNeighborChunkRepository`, `NeighborStitchingService`):** queries PostgreSQL `vector_store` filtered strictly by `metadata->>'doc_id' = ?` (and `(metadata->>'version')::int = ?` when present) and `(metadata->>'chunk_index')::int BETWEEN max(0, chunk_index - windowBefore) AND (chunk_index + windowAfter)`. Groups and coalesces touching or overlapping windows per `(doc_id, version)` key and re-validates every neighbor in memory as defense-in-depth so stitching **never crosses document or version boundaries**.
- **Overlap deduplication (`OverlapDeduplicator`):** merges adjacent chunks in `chunk_index` order by stripping the longest matching suffix/prefix overlap (exact or whitespace-normalized) within `[minOverlapChars, maxOverlapChars]`.
- **Strict token budget (`TokenEstimator`):** allocates tokens in descending anchor-relevance order, expanding outward (`-1`, `+1`, `-2`, `+2`, ...) only while the merged block fits in the remaining budget, guaranteeing `totalEstimatedTokens <= tokenBudget`.
- **Failure safety:** if PostgreSQL neighbor lookup fails, the error is logged and the service falls back to emitting the anchor chunks unmodified (`fallbackUsed=true`, `fallbackReason` populated).

Configuration (`StitchProperties`, `app.stitch.*`): `APP_STITCH_ENABLED` (`true`), `APP_STITCH_WINDOW_BEFORE` (`1`, `0..5`), `APP_STITCH_WINDOW_AFTER` (`1`, `0..5`), `APP_STITCH_MAX_TOKEN_BUDGET` (`2000`, `50..32000`), `APP_STITCH_MIN_OVERLAP_CHARS` (`15`), `APP_STITCH_MAX_OVERLAP_CHARS` (`400`), `APP_VECTOR_TABLE_NAME` (`vector_store`).

#### Task 3: Citations, grounded prompt, and similarity-threshold refusal

Formats every stitched context block with verifiable provenance, builds a strict grounded prompt, and refuses out-of-scope queries before calling the LLM.

- **Citation headers (`CitationHeaderFormatter`):** prefixes each context block with `[SOURCE N | source: <filename> | version: <v> | page: <page or startPage-endPage>]` and returns structured `Citation` records (`index`, `docId`, `source`, `version`, `page`, `score`, `header`, `snippet`).
- **Grounded prompt (`GroundedPromptBuilder`):** instructs the LLM to answer **only** from the provided context blocks, cite every factual statement inline with `[SOURCE N]`, and reply with exactly `"I don't know."` if the context does not contain the answer.
- **Similarity-threshold refusal gate (`GroundedAnswerService`):** checks the top relevance score against `app.grounding.similarity-threshold` (`0.50`). If no blocks are retrieved or `maxScore < threshold`, the service short-circuits without calling Ollama and returns `"I don't know."` (`refused=true`, `citations=[]`). Only blocks meeting the threshold enter the prompt.
- **LLM generation (`SpringAiAnswerGenerator`):** calls Spring AI `ChatClient` backed by Ollama (`APP_CHAT_MODEL`, default `llama3.2`). Setting `APP_GROUNDING_CHAT_ENABLED=false` (or `generate=false` per request) returns the grounded prompt and citations without invoking Ollama.

```powershell
curl.exe -X POST http://localhost:8080/retrieval-post/api/v1/retrieval/answer -H "Content-Type: application/json" -d '{
  "query": "What encryption is required for PostgreSQL at rest?",
  "topN": 20, "topK": 5, "windowBefore": 1, "windowAfter": 1, "tokenBudget": 2000
}'
```

**Threshold justification (`GroundingThresholdEvalTest`):** evaluated with the pinned ONNX cross-encoder across 24 in-scope compliance questions (`golden-set.json`) and 10 out-of-scope questions (`out-of-scope.json`):

| Question Set | Count | Min Top-1 Score | Mean Top-1 Score | Max Top-1 Score | Outcome at `threshold = 0.50` |
|---|---:|---:|---:|---:|---|
| In-scope compliance (`golden-set.json`) | 24 | `0.9812` | `0.9988` | `1.0000` | **24/24 accepted** (100%) |
| Out-of-scope (`out-of-scope.json`) | 10 | `0.0000` | `0.0000` | `0.0000` | **10/10 refused** with `"I don't know."` (100%) |

Sigmoid scores separate relevant from irrelevant passages by a `0.9812` margin (`0.0000` vs. `0.9812`), placing `threshold = 0.50` (raw cross-encoder logit `0.0`) symmetrically in the middle of the margin.

Configuration (`GroundingProperties`, `app.grounding.*`): `APP_SIMILARITY_THRESHOLD` (`0.5`), `APP_GROUNDING_REFUSAL_MESSAGE` (`I don't know.`), `APP_CHAT_MODEL` (`llama3.2`), `APP_GROUNDING_CHAT_ENABLED` (`true`).

#### Task 4: Evaluation harness and pre-merge regression gate

Provides a reproducible, offline-capable evaluation suite and automated regression gate over the full Story 4 pipeline.

- **Golden Q&A set (`retrieval-post/src/main/resources/eval/golden-set.json`):** 36 question-and-source pairs — 24 answerable compliance questions spanning all three PDFs (`cybersecurity-policy-iso27001.pdf`, `security-controls-audit-tables.pdf`, `zero-trust-architecture-twocolumn.pdf`) and 12 unanswerable/out-of-scope questions (including near-domain unanswerables) evaluated over 40 compliance chunks (`eval/corpus/compliance-chunks.json`).
- **End-to-end harness (`EvaluationHarness`, `FaithfulnessChecker`, `RegressionGate`, `EvalCliMain`):** runs all 36 questions through reranking, neighbor stitching, citation/threshold gating, and faithfulness verification. For refused questions it verifies exact `"I don't know."` and zero citations; for answerable questions it verifies valid inline `[SOURCE N]` indices (`1..citations.size()`) and lexical claim grounding (`supportRatio >= app.eval.min-support-ratio`, default `0.70`).
- **Committed baseline & CI gate:** every run is compared against `retrieval-post/eval/reports/baseline-report.json` (and human-readable `baseline-report.md`), enforcing both absolute quality floors (`Recall@k >= 0.90`, `MRR@k >= 0.85`, `faithfulnessRate >= 0.90`, `refusalAccuracy >= 1.00`) and a maximum allowed drop of `0.02` (`APP_EVAL_MAX_METRIC_DROP`). Runs automatically in `mvn test` (`EvaluationRegressionTest`) and on every PR to `main` via `.github/workflows/story4-eval-regression.yml`.

| Metric (36 questions: 24 answerable, 12 unanswerable) | Baseline (No Rerank) | Full Pipeline (Committed Baseline) |
|---|---:|---:|
| **Recall@5** | `1.0000` | **`1.0000`** |
| **MRR@5** | `0.8264` | **`0.9375`** |
| **Recall@1** | `0.6667` | **`0.8750`** |
| **Faithfulness Rate** | — | **`1.0000`** (mean score `1.0000`) |
| **Unanswerable Refusal Accuracy** | — | **`1.0000`** (12/12 refused) |
| **False Refusal Rate** | — | **`0.0000`** |
| **Added Rerank Latency (CPU)** | `0 ms` | mean **`196.5 ms`**, p50 **`189 ms`**, p95 **`298 ms`** |

One-command pre-merge regression check (must exit `0`; pass `-WriteBaseline` to intentionally refresh the committed baseline):

```powershell
.\retrieval-post\scripts\run-eval.ps1          # Windows
./retrieval-post/scripts/run-eval.sh           # Linux / macOS / CI
```

**Automated tests (55 tests across 15 classes):** `PostRetrievalRerankServiceTest` (5), `WordPieceTokenizerTest` (4), `PinnedModelManagerTest` (3), `OnnxCrossEncoderGoldenSetBenchmarkTest` (1), `NeighborStitchingServiceTest` (8), `OverlapDeduplicatorTest` (5), `TokenEstimatorTest` (3), `CitationHeaderFormatterTest` (2), `GroundedAnswerServiceTest` (4), `GroundingThresholdEvalTest` (1), `FaithfulnessCheckerTest` (5), `RegressionGateTest` (3), `EvaluationRegressionTest` (1), `PostRetrievalControllerTest` (9), and `RetrievalPostApplicationTests` (1). Run all 54 offline tests (no Postgres or Ollama required) with `mvn -f retrieval-post/pom.xml test "-Dtest=!RetrievalPostApplicationTests"`.

| Task | Status |
|---|---|
| 1. Reranker (cross-encoder): retrieve wider top-k, rerank to a few | **Done** (`MRR@5` `0.8264 -> 0.9375`, `Recall@1` `0.6667 -> 0.8750`, ~190 ms CPU latency, fallback tested) |
| 2. Neighbor stitching using `chunk_index`, with overlap deduplication and a token budget | **Done** (same-doc/version isolation, overlap dedup, token budget, first/last/single-chunk tests) |
| 3. Citation headers and a grounded prompt with the similarity-threshold "I don't know" fallback | **Done** (`source`/`version`/`page` headers, grounded prompt, `24/24` in-scope accepted, `10/10` out-of-scope refused) |
| 4. Evaluation harness: golden Q&A set, recall@k, MRR, faithfulness, regression run before merge | **Done** (36-question golden set, `run-eval.ps1`/`run-eval.sh`, committed baseline report, CI regression workflow) |

See the [module README](retrieval-post/README.md) for the complete `app.eval.*` property table and additional JSON request payloads.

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
