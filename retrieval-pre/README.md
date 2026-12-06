# Retrieval Pre

Story 3 prepares a query and returns up to 20 matching chunks from the shared PostgreSQL table.

1. **Filter by metadata.** Search by fields such as document, version or page.
2. **Clean the query.** `Could you, MFA enrollment??` becomes `MFA enrollment`. The original query stays in the application log.
3. **Expand terms.** The [editable dictionary](src/main/resources/acronyms.yml) lets `MFA` and `multi-factor authentication` match either form. It matches whole terms and leaves unknown terms alone.
4. **Try other wording.** Ollama suggests extra queries. The service uses the same filters for each one and combines rankings without duplicate chunks. On failure, timeout or budget exhaustion, it returns the original search results.

## Search API

Use `GET /search` directly or `GET /retrieval-pre/search` through the gateway. Pass the query as `q`. Repeat `filter=field:operator:value` for multiple conditions. The default `AND` requires all conditions, while `filterMode=OR` requires at least one. Use `expand=false` to skip the extra queries and keep dictionary expansion.

| Fields | Operators |
| --- | --- |
| `doc_id`, `source`, `checksum`, `source_url` | `eq`, `ne` |
| `version`, `page`, `chunk_index` | `eq`, `ne`, `gt`, `gte`, `lt`, `lte` |
| `is_latest` | `eq`, `ne` |

By default, the search skips archived versions and keeps documents without version markers. An explicit `version` or `is_latest` filter allows version history to be searched. To require a specific version alongside other filters, use `AND`. Invalid input returns HTTP 400. An empty result set returns HTTP 200.

```powershell
curl.exe --get http://localhost:8080/retrieval-pre/search --data-urlencode "q=Could you, MFA enrollment??" --data-urlencode "filter=version:eq:2" --data-urlencode "filter=page:gte:1"
```

The response contains `normalizedQuery` and `results`. More examples are in the [Postman collection](postman/retrieval-pre.postman_collection.json).

## Handoff to Story 4

`GET /retrieval-pre/search/candidates` uses the same search settings and returns `query` and `candidates`. Send that JSON directly to `POST /retrieval-post/api/v1/retrieval/rerank`. Skip the call if there are no candidates. Story 4's `/answer` still runs its own search.

```powershell
$gateway = "http://localhost:8080"
$payload = Invoke-RestMethod "$gateway/retrieval-pre/search/candidates?q=MFA%20enrollment"
if ($payload.candidates.Count -gt 0) {
    Invoke-RestMethod -Method Post "$gateway/retrieval-post/api/v1/retrieval/rerank" -ContentType "application/json" -Body ($payload | ConvertTo-Json -Depth 6)
}
```

## Run locally

Use Java 21+ and a PostgreSQL database populated by `ingest-static`. Set `POSTGRES_PASSWORD`. By default, the service uses `localhost:5432`, database and user `edupulse`, and HTTP port `8083`.

```powershell
$env:EUREKA_ENABLED = "false"
.\mvnw.cmd spring-boot:run
```

For multi-query search, run Ollama and make the configured model available. The service logs added time and token use when available.

| Setting | Default |
| --- | --- |
| `OLLAMA_BASE_URL` | `http://localhost:11434` locally, `http://host.docker.internal:11434` in Compose |
| `APP_QUERY_EXPANSION_MODEL` | `llama3.2` |
| `APP_QUERY_EXPANSION_ENABLED` | `true` |
| `APP_QUERY_EXPANSION_VARIANTS` | `3` (1–6) |
| `APP_QUERY_EXPANSION_MAX_ADDED_LATENCY` | `1500ms` |
| `APP_QUERY_EXPANSION_MAX_OUTPUT_TOKENS` | `96` |
| `APP_QUERY_EXPANSION_MAX_TOTAL_TOKENS` | `512` |
| `APP_QUERY_EXPANSION_DICTIONARY` | `classpath:acronyms.yml` |

Set `APP_QUERY_EXPANSION_DICTIONARY` to a file resource to use a custom dictionary, then restart the service. In Docker, make the file available inside the container.

## Run with Docker

Fill in `.env` using `.env.example`, then run `docker compose up --build -d retrieval-pre api-gateway` from the repository root. Start `retrieval-post` too if you want to try the handoff.

## Tests

Run `.\mvnw.cmd test` from this module. To include the PostgreSQL tests, set `RETRIEVAL_TEST_DB_URL` and `RETRIEVAL_TEST_DB_PASSWORD` for a test database. All 55 tests passed with PostgreSQL enabled. With fixed query variants and five test questions, Recall@5 went from **0.40** to **1.00**. The handoff JSON was also accepted by Story 4's reranking endpoint.
