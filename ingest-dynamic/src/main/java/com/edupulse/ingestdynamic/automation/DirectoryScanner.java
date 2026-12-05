package com.edupulse.ingestdynamic.automation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.edupulse.ingestdynamic.ingest.SourceType;

/**
 * Finds added, changed and deleted files in a directory by comparing snapshots. It polls
 * instead of using the OS file-change events, because those are not delivered reliably for
 * folders mounted into a container from a Windows or macOS host.
 *
 * <p>A file is only reported once it looks the same in two consecutive scans, so a file that is
 * still being copied is not ingested half written. A deleted file is reported on the first
 * scan that no longer sees it. If the directory itself cannot be read (an unmounted volume, say)
 * the scan reports nothing, so a missing directory never looks like "every file was deleted".
 *
 * <p>Not thread safe: call {@link #scan()} from one thread.
 */
public final class DirectoryScanner {

	/** What a scan found. */
	public record Changes(List<Path> added, List<Path> changed, List<Path> deleted) {

		public boolean isEmpty() {
			return added.isEmpty() && changed.isEmpty() && deleted.isEmpty();
		}

	}

	private record FileState(long size, long modifiedMillis) {
	}

	private static final Logger log = LoggerFactory.getLogger(DirectoryScanner.class);

	private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "md", "markdown", "rst", "adoc", "asciidoc");

	private static final Set<String> TEMPORARY_SUFFIXES = Set.of(".tmp", ".part", ".crdownload", ".swp", ".temp");

	private static final int MAX_DEPTH = 8;

	private final Path root;

	/** Files already reported, with the state they were reported in. */
	private final Map<Path, FileState> reported = new HashMap<>();

	/** Files seen once in a state that has not been confirmed by a second scan yet. */
	private final Map<Path, FileState> unconfirmed = new HashMap<>();

	private boolean unreadableLogged;

	public DirectoryScanner(Path root) {
		this.root = root.toAbsolutePath().normalize();
	}

	public Path root() {
		return root;
	}

	public Changes scan() {
		Map<Path, FileState> current = new HashMap<>();
		try (Stream<Path> walk = Files.walk(root, MAX_DEPTH)) {
			walk.filter(DirectoryScanner::isCandidate).forEach(path -> current.put(path, stateOf(path)));
		}
		catch (IOException | UncheckedIOException ex) {
			if (!unreadableLogged) {
				log.warn("Cannot read watch directory {} ({}); will keep trying and report no changes meanwhile", root,
						ex.getMessage());
				unreadableLogged = true;
			}
			return new Changes(List.of(), List.of(), List.of());
		}
		unreadableLogged = false;

		List<Path> added = new ArrayList<>();
		List<Path> changed = new ArrayList<>();
		for (Map.Entry<Path, FileState> entry : current.entrySet()) {
			Path path = entry.getKey();
			FileState state = entry.getValue();
			FileState known = reported.get(path);
			if (state.equals(known)) {
				unconfirmed.remove(path);
			}
			else if (state.equals(unconfirmed.get(path))) {
				unconfirmed.remove(path);
				reported.put(path, state);
				(known == null ? added : changed).add(path);
			}
			else {
				unconfirmed.put(path, state);
			}
		}

		List<Path> deleted = new ArrayList<>();
		for (Path path : List.copyOf(reported.keySet())) {
			if (!current.containsKey(path)) {
				reported.remove(path);
				deleted.add(path);
			}
		}
		unconfirmed.keySet().removeIf(path -> !current.containsKey(path));

		added.sort(null);
		changed.sort(null);
		deleted.sort(null);
		return new Changes(added, changed, deleted);
	}

	/** True for a regular, visible file of a type the ingestion can read, and not a temporary file. */
	static boolean isCandidate(Path path) {
		if (!Files.isRegularFile(path)) {
			return false;
		}
		String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
		if (name.startsWith(".") || name.startsWith("~") || TEMPORARY_SUFFIXES.stream().anyMatch(name::endsWith)) {
			return false;
		}
		return typeOf(path) != null;
	}

	/** The source type for a file, from its extension; null if the file is not a supported type. */
	public static SourceType typeOf(Path path) {
		String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
		int dot = name.lastIndexOf('.');
		String extension = dot < 0 ? "" : name.substring(dot + 1);
		if (extension.equals("pdf")) {
			return SourceType.PDF;
		}
		if (extension.equals("html") || extension.equals("htm")) {
			return SourceType.HTML;
		}
		return TEXT_EXTENSIONS.contains(extension) ? SourceType.TEXT : null;
	}

	private static FileState stateOf(Path path) {
		try {
			BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
			return new FileState(attributes.size(), attributes.lastModifiedTime().toMillis());
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

}
