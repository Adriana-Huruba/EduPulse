package com.edupulse.ingestdynamic.ingest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import com.edupulse.ingestdynamic.chunk.TextChunker;
import com.edupulse.ingestdynamic.config.IngestProperties;
import com.edupulse.ingestdynamic.extract.ContentSanitizer;
import com.edupulse.ingestdynamic.extract.ExtractedContent;
import com.edupulse.ingestdynamic.extract.HtmlExtractor;
import com.edupulse.ingestdynamic.extract.PdfExtractor;
import com.edupulse.ingestdynamic.extract.PlainTextExtractor;
import com.edupulse.ingestdynamic.fetch.FetchedResource;
import com.edupulse.ingestdynamic.fetch.SourceFetcher;

/**
 * Fetches sources from the internet, extracts clean text, chunks it, attaches metadata and
 * stores the chunks in the vector store. A batch never stops at a failing source: each
 * source is handled on its own and its outcome is reported.
 */
@Service
public class IngestionService {

	private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

	static final int INITIAL_VERSION = 1;

	/** What happened to one document: the version now stored, the chunks written and whether nothing changed. */
	private record DocumentOutcome(int version, int chunks, boolean unchanged) {
	}

	private final SourceFetcher fetcher;

	private final GitHubRepoResolver repoResolver;

	private final HtmlExtractor htmlExtractor;

	private final PdfExtractor pdfExtractor;

	private final PlainTextExtractor textExtractor;

	private final VectorStore vectorStore;

	private final DocumentVersions versions;

	private final TextChunker chunker;

	public IngestionService(SourceFetcher fetcher, GitHubRepoResolver repoResolver, HtmlExtractor htmlExtractor,
			PdfExtractor pdfExtractor, PlainTextExtractor textExtractor, VectorStore vectorStore,
			DocumentVersions versions, IngestProperties properties) {
		this.fetcher = fetcher;
		this.repoResolver = repoResolver;
		this.htmlExtractor = htmlExtractor;
		this.pdfExtractor = pdfExtractor;
		this.textExtractor = textExtractor;
		this.vectorStore = vectorStore;
		this.versions = versions;
		this.chunker = new TextChunker(properties.chunkSize(), properties.chunkOverlap());
	}

	public BatchResult ingestAll(List<SourceRequest> sources) {
		List<SourceResult> results = new ArrayList<>();
		for (SourceRequest source : sources) {
			results.add(ingestOne(source));
		}
		BatchResult batch = BatchResult.of(results);
		log.info("Ingestion batch finished: {} sources, {} ok, {} partial, {} failed", batch.total(), batch.ok(),
				batch.partial(), batch.failed());
		return batch;
	}

	/** Ingests one source and reports the outcome; never throws. */
	public SourceResult ingestOne(SourceRequest source) {
		String url = source.url();
		try {
			if (source.effectiveType() == SourceType.GITHUB_REPO) {
				return ingestRepo(url);
			}
			DocumentOutcome outcome = ingestDocument(url, url, source.effectiveType());
			return new SourceResult(url, SourceResult.Status.OK, outcome.unchanged() ? 0 : 1,
					outcome.unchanged() ? 1 : 0, outcome.chunks(), outcome.version(), null);
		}
		catch (Exception ex) {
			log.error("Ingestion failed for {}: {}", url, ex.getMessage(), ex);
			return SourceResult.failed(url, ex.getMessage());
		}
	}

	/**
	 * Ingests a document that was read from disk (the file watcher) instead of downloaded. It
	 * goes through the same extraction, chunking and versioning as a fetched page; never throws.
	 *
	 * @param fileUrl the {@code file:} URL of the file, the basis of the stable doc_id
	 * @param source the human-facing origin recorded in the {@code source} metadata
	 */
	public SourceResult ingestLocal(String fileUrl, String source, byte[] body, String contentType, SourceType type) {
		try {
			DocumentOutcome outcome = storeDocument(new FetchedResource(fileUrl, body, contentType, Instant.now()),
					fileUrl, source, type);
			return new SourceResult(fileUrl, SourceResult.Status.OK, outcome.unchanged() ? 0 : 1,
					outcome.unchanged() ? 1 : 0, outcome.chunks(), outcome.version(), null);
		}
		catch (Exception ex) {
			log.error("Ingestion failed for {}: {}", fileUrl, ex.getMessage(), ex);
			return SourceResult.failed(fileUrl, ex.getMessage());
		}
	}

	/**
	 * Retires the document of a source that no longer exists: its chunks are flagged
	 * {@code is_latest=false}, so default searches skip them, but every version is kept.
	 *
	 * @return the number of chunks flagged
	 */
	public int retire(String url) {
		String docId = DocIds.forUrl(url);
		int retired = versions.retireAll(docId, Instant.now().toString());
		log.info("Retired {} (doc_id {}): {} chunks are no longer latest", url, docId, retired);
		return retired;
	}

	private SourceResult ingestRepo(String repoUrl) {
		List<GitHubRepoResolver.RepoFile> files = repoResolver.resolve(repoUrl);
		int documents = 0;
		int unchanged = 0;
		int chunks = 0;
		List<String> errors = new ArrayList<>();
		for (GitHubRepoResolver.RepoFile file : files) {
			try {
				DocumentOutcome outcome = ingestDocument(file.rawUrl(), file.htmlUrl(), SourceType.TEXT);
				chunks += outcome.chunks();
				if (outcome.unchanged()) {
					unchanged++;
				}
				else {
					documents++;
				}
			}
			catch (Exception ex) {
				log.error("Ingestion failed for {} (file of {}): {}", file.path(), repoUrl, ex.getMessage(), ex);
				errors.add(file.path() + ": " + ex.getMessage());
			}
		}
		SourceResult.Status status = errors.isEmpty() ? SourceResult.Status.OK
				: documents + unchanged == 0 ? SourceResult.Status.FAILED : SourceResult.Status.PARTIAL;
		return new SourceResult(repoUrl, status, documents, unchanged, chunks, null,
				errors.isEmpty() ? null : String.join("; ", errors));
	}

	/**
	 * Fetches one document and stores it as a new version when its content changed.
	 *
	 * <p>The stored version is compared by a checksum of the extracted text, so a change in the
	 * navigation, footer or cookie banner (which is removed anyway) does not create a version.
	 * A new version is written first and the older ones are flagged {@code is_latest=false}
	 * afterwards, so a failure in between leaves the document findable, never missing. The next
	 * ingestion of the same content repairs the flags.
	 *
	 * @param fetchUrl what to download; also the basis of the stable doc_id
	 * @param source the human-facing origin recorded in the {@code source} metadata
	 */
	private DocumentOutcome ingestDocument(String fetchUrl, String source, SourceType type) {
		return storeDocument(fetcher.fetch(fetchUrl), fetchUrl, source, type);
	}

	private DocumentOutcome storeDocument(FetchedResource resource, String fetchUrl, String source, SourceType type) {
		ExtractedContent content = extract(resource, type);
		if (content.isEmpty()) {
			throw new IllegalStateException("No readable text found at " + fetchUrl);
		}

		String docId = DocIds.forUrl(fetchUrl);
		String checksum = DocIds.sha256(content.sections().stream()
				.map(ExtractedContent.Section::text)
				.collect(Collectors.joining("\n"))
				.getBytes(StandardCharsets.UTF_8));
		String fetchDate = resource.fetchedAt().toString();

		Optional<DocumentVersions.StoredVersion> stored = versions.findLatest(docId);
		boolean sameContent = stored.isPresent() && stored.get().checksum().equals(checksum);
		if (sameContent && stored.get().isComplete() && stored.get().live()) {
			int version = stored.get().version();
			int repaired = versions.supersedeOlderVersions(docId, version, fetchDate);
			if (repaired > 0) {
				log.warn("Repaired {} chunks of older versions of {} that were still flagged as latest", repaired,
						resource.url());
			}
			log.info("Skipped {} (doc_id {}): unchanged since version {}", resource.url(), docId, version);
			return new DocumentOutcome(version, 0, true);
		}
		int version = stored.isEmpty() ? INITIAL_VERSION
				: sameContent ? stored.get().version() : stored.get().version() + 1;
		if (sameContent && !stored.get().live()) {
			log.info("{} (doc_id {}) is back with the content of retired version {}, making it the latest again",
					resource.url(), docId, version);
		}
		else if (sameContent) {
			log.warn("Version {} of {} (doc_id {}) is incomplete ({} of {} chunks), writing it again", version,
					resource.url(), docId, stored.get().storedChunks(), stored.get().expectedChunks());
		}

		List<String> pieces = new ArrayList<>();
		List<Integer> pages = new ArrayList<>();
		for (ExtractedContent.Section section : content.sections()) {
			for (String text : chunker.chunk(section.text())) {
				pieces.add(text);
				pages.add(section.page());
			}
		}

		List<Document> documents = new ArrayList<>();
		for (int chunkIndex = 0; chunkIndex < pieces.size(); chunkIndex++) {
			Map<String, Object> metadata = new LinkedHashMap<>();
			metadata.put(MetadataKeys.DOC_ID, docId);
			metadata.put(MetadataKeys.VERSION, version);
			metadata.put(MetadataKeys.SOURCE, source);
			metadata.put(MetadataKeys.PAGE, pages.get(chunkIndex));
			metadata.put(MetadataKeys.CHUNK_INDEX, chunkIndex);
			metadata.put(MetadataKeys.CHECKSUM, checksum);
			metadata.put(MetadataKeys.SOURCE_URL, resource.url());
			metadata.put(MetadataKeys.FETCH_DATE, fetchDate);
			metadata.put(MetadataKeys.IS_LATEST, true);
			metadata.put(MetadataKeys.VALID_FROM, fetchDate);
			metadata.put(MetadataKeys.CHUNK_COUNT, pieces.size());
			documents.add(Document.builder()
					.id(DocIds.chunkId(docId, version, chunkIndex))
					.text(pieces.get(chunkIndex))
					.metadata(metadata)
					.build());
		}

		vectorStore.add(documents);
		int superseded;
		try {
			superseded = versions.supersedeOlderVersions(docId, version, fetchDate);
		}
		catch (RuntimeException ex) {
			throw new IllegalStateException("Version " + version + " of " + resource.url()
					+ " was stored, but flagging the older versions as superseded failed: " + ex.getMessage(), ex);
		}
		log.info("Ingested {} as version {} ({} chunks, {} chunks of older versions kept as not latest, doc_id {})",
				resource.url(), version, documents.size(), superseded, docId);
		return new DocumentOutcome(version, documents.size(), false);
	}

	private ExtractedContent extract(FetchedResource resource, SourceType requested) {
		SourceType type = resolveType(resource, requested);
		ExtractedContent extracted = switch (type) {
			case PDF -> pdfExtractor.extract(resource.body());
			case HTML -> htmlExtractor.extract(resource.body(), resource.contentType(), resource.url());
			case TEXT -> textExtractor.extract(resource.body(), "");
			default -> throw new IllegalStateException("Unsupported content type '" + resource.contentType()
					+ "' at " + resource.url());
		};
		// Whatever the source says, invisible characters never reach the store; raw HTML in text files loses its active parts.
		return ContentSanitizer.sanitize(extracted, type == SourceType.TEXT);
	}

	/** Decides the concrete type from the request, the Content-Type header, the URL and the bytes. */
	static SourceType resolveType(FetchedResource resource, SourceType requested) {
		if (requested == SourceType.PDF || requested == SourceType.HTML || requested == SourceType.TEXT) {
			return requested;
		}
		String contentType = resource.contentType().toLowerCase(Locale.ROOT);
		String path = pathOf(resource.url()).toLowerCase(Locale.ROOT);
		byte[] body = resource.body();
		boolean pdfMagic = body.length >= 5 && new String(body, 0, 5, StandardCharsets.ISO_8859_1).equals("%PDF-");

		if (contentType.contains("pdf") || pdfMagic) {
			return SourceType.PDF;
		}
		if (contentType.contains("html")) {
			return SourceType.HTML;
		}
		if (contentType.startsWith("text/") || path.endsWith(".md") || path.endsWith(".txt")
				|| path.endsWith(".rst") || path.endsWith(".adoc")) {
			return SourceType.TEXT;
		}
		return SourceType.AUTO;
	}

	private static String pathOf(String url) {
		try {
			String path = URI.create(url).getPath();
			return path == null ? "" : path;
		}
		catch (IllegalArgumentException ex) {
			return "";
		}
	}

}
