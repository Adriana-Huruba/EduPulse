package com.edupulse.ingestdynamic.automation;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.edupulse.ingestdynamic.ingest.SourceType;

class DirectoryScannerTest {

	@TempDir
	Path dir;

	private DirectoryScanner scanner;

	@BeforeEach
	void setUp() {
		scanner = new DirectoryScanner(dir);
	}

	private Path write(String name, String content) throws IOException {
		Path file = dir.resolve(name);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
		return file;
	}

	/** Rewrites a file and moves its modification time on, as an editor or a copy would. */
	private void rewrite(Path file, String content, int secondsLater) throws IOException {
		FileTime before = Files.getLastModifiedTime(file);
		Files.writeString(file, content);
		Files.setLastModifiedTime(file, FileTime.fromMillis(before.toMillis() + secondsLater * 1000L));
	}

	@Test
	void aNewFileIsReportedOnceItHasStayedTheSameForTwoScans() throws IOException {
		Path file = write("policy.txt", "refunds in 30 days");

		assertThat(scanner.scan().isEmpty()).isTrue();
		DirectoryScanner.Changes second = scanner.scan();
		assertThat(second.added()).containsExactly(file.toAbsolutePath().normalize());
		assertThat(second.changed()).isEmpty();
		assertThat(second.deleted()).isEmpty();
		assertThat(scanner.scan().isEmpty()).isTrue();
	}

	@Test
	void aFileThatIsStillBeingWrittenIsNotReportedUntilItSettles() throws IOException {
		Path file = write("big.pdf", "part 1");
		assertThat(scanner.scan().isEmpty()).isTrue();

		rewrite(file, "part 1 and part 2", 2);
		assertThat(scanner.scan().isEmpty()).isTrue();
		rewrite(file, "part 1 and part 2 and part 3", 4);
		assertThat(scanner.scan().isEmpty()).isTrue();

		assertThat(scanner.scan().added()).containsExactly(file.toAbsolutePath().normalize());
	}

	@Test
	void aChangedFileIsReportedAsChanged() throws IOException {
		Path file = write("policy.txt", "refunds in 30 days");
		scanner.scan();
		scanner.scan();

		rewrite(file, "refunds in 14 days, changed", 2);
		assertThat(scanner.scan().isEmpty()).isTrue();
		DirectoryScanner.Changes changes = scanner.scan();

		assertThat(changes.changed()).containsExactly(file.toAbsolutePath().normalize());
		assertThat(changes.added()).isEmpty();
	}

	@Test
	void aDeletedFileIsReportedAtTheNextScan() throws IOException {
		Path file = write("policy.txt", "refunds in 30 days");
		scanner.scan();
		scanner.scan();

		Files.delete(file);
		DirectoryScanner.Changes changes = scanner.scan();

		assertThat(changes.deleted()).containsExactly(file.toAbsolutePath().normalize());
		assertThat(scanner.scan().isEmpty()).isTrue();
	}

	@Test
	void aFileDeletedBeforeItWasReportedIsNeverReported() throws IOException {
		Path file = write("short-lived.txt", "gone soon");
		scanner.scan();

		Files.delete(file);

		assertThat(scanner.scan().isEmpty()).isTrue();
		assertThat(scanner.scan().isEmpty()).isTrue();
	}

	@Test
	void nestedFilesAreFoundAndOtherTypesHiddenAndTemporaryFilesAreIgnored() throws IOException {
		Path nested = write("vendor/acme/guide.md", "# Guide");
		write("data.csv", "a,b");
		write("image.png", "x");
		write(".hidden.txt", "x");
		write("~lock.txt", "x");
		write("download.pdf.part", "x");
		write("upload.tmp", "x");
		Path html = write("page.HTML", "<p>x</p>");
		Path pdf = write("paper.pdf", "%PDF-");

		scanner.scan();
		DirectoryScanner.Changes changes = scanner.scan();

		assertThat(changes.added()).containsExactlyInAnyOrder(nested.toAbsolutePath().normalize(),
				html.toAbsolutePath().normalize(), pdf.toAbsolutePath().normalize());
	}

	@Test
	void anUnreadableDirectoryReportsNothingInsteadOfDeletingEverything() throws IOException {
		Path file = write("policy.txt", "refunds in 30 days");
		scanner.scan();
		scanner.scan();

		try (Stream<Path> walk = Files.walk(dir)) {
			walk.sorted(Comparator.reverseOrder()).filter(p -> !p.equals(dir)).forEach(p -> p.toFile().delete());
		}
		Files.delete(dir);

		assertThat(scanner.scan().isEmpty()).isTrue();
		assertThat(scanner.scan().isEmpty()).isTrue();
		assertThat(file).doesNotExist();
	}

	@Test
	void fileTypesAreMappedFromTheExtension() {
		assertThat(DirectoryScanner.typeOf(Path.of("a.PDF"))).isEqualTo(SourceType.PDF);
		assertThat(DirectoryScanner.typeOf(Path.of("a.htm"))).isEqualTo(SourceType.HTML);
		assertThat(DirectoryScanner.typeOf(Path.of("a.md"))).isEqualTo(SourceType.TEXT);
		assertThat(DirectoryScanner.typeOf(Path.of("a.exe"))).isNull();
		assertThat(DirectoryScanner.typeOf(Path.of("README"))).isNull();
	}

}
