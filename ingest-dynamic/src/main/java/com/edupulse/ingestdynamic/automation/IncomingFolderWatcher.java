package com.edupulse.ingestdynamic.automation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.edupulse.ingestdynamic.config.AutomationProperties;
import com.edupulse.ingestdynamic.config.IngestProperties;
import com.edupulse.ingestdynamic.ingest.IngestionService;
import com.edupulse.ingestdynamic.ingest.SourceResult;
import com.edupulse.ingestdynamic.ingest.SourceType;

/**
 * Watches a directory and turns file changes into ingestion jobs: a new or changed file is
 * ingested (a changed file becomes a new version), a deleted file is retired.
 */
@Component
public class IncomingFolderWatcher {

	private static final Logger log = LoggerFactory.getLogger(IncomingFolderWatcher.class);

	private final DirectoryScanner scanner;

	private final RetryingJobQueue queue;

	private final IngestionService ingestion;

	private final long maxBytes;

	public IncomingFolderWatcher(AutomationProperties automation, IngestProperties ingest, RetryingJobQueue queue,
			IngestionService ingestion) {
		this.queue = queue;
		this.ingestion = ingestion;
		this.maxBytes = ingest.maxBytes();
		if (automation.watcherEnabled()) {
			this.scanner = new DirectoryScanner(Path.of(automation.watchDir()));
			log.info("File watcher on {} every {}", scanner.root(), automation.watchInterval());
		}
		else {
			this.scanner = null;
			log.info("File watcher is off (set app.automation.watch-dir to turn it on)");
		}
	}

	@Scheduled(fixedDelayString = "${app.automation.watch-interval:5s}",
			initialDelayString = "${app.automation.watch-interval:5s}")
	public void scanOnce() {
		if (scanner == null) {
			return;
		}
		try {
			DirectoryScanner.Changes changes = scanner.scan();
			if (changes.isEmpty()) {
				return;
			}
			log.info("Watch directory changes: {} added, {} changed, {} deleted", changes.added().size(),
					changes.changed().size(), changes.deleted().size());
			submitIngest(changes.added(), "added");
			submitIngest(changes.changed(), "changed");
			for (Path path : changes.deleted()) {
				queue.submit(new FileJob("retire:" + urlOf(path), "retire deleted file " + path, () -> {
					ingestion.retire(urlOf(path));
				}));
			}
		}
		catch (RuntimeException ex) {
			// A scan problem must not cancel the schedule.
			log.error("Scanning {} failed: {}", scanner.root(), ex.getMessage(), ex);
		}
	}

	private void submitIngest(List<Path> paths, String what) {
		for (Path path : paths) {
			queue.submit(new FileJob("ingest:" + urlOf(path), "ingest " + what + " file " + path, () -> ingestFile(path)));
		}
	}

	private void ingestFile(Path path) throws IOException {
		byte[] body;
		try {
			long size = Files.size(path);
			if (size > maxBytes) {
				throw new IOException("File " + path + " is " + size + " bytes, larger than the limit of " + maxBytes);
			}
			body = Files.readAllBytes(path);
		}
		catch (NoSuchFileException gone) {
			log.info("Skipped {}: it was deleted before it could be read", path);
			return;
		}
		SourceType type = DirectoryScanner.typeOf(path);
		String relative = scanner.root().relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
		SourceResult result = ingestion.ingestLocal(urlOf(path), relative, body, contentTypeOf(type), type);
		if (result.status() != SourceResult.Status.OK) {
			throw new IllegalStateException(result.error());
		}
	}

	private static String urlOf(Path path) {
		return path.toAbsolutePath().normalize().toUri().toString();
	}

	private static String contentTypeOf(SourceType type) {
		return switch (type) {
			case PDF -> "application/pdf";
			case HTML -> "text/html";
			default -> "text/plain";
		};
	}

	private interface FileAction {

		void run() throws IOException;

	}

	private record FileJob(String key, String description, FileAction action) implements RetryingJobQueue.Job {

		@Override
		public void run() throws IOException {
			action.run();
		}

	}

}
