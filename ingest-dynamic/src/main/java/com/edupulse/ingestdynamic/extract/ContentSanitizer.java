package com.edupulse.ingestdynamic.extract;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes what must not end up in stored chunks, whatever the source says.
 *
 * <ul>
 * <li>{@link #clean}: control characters and invisible characters that hide text from a human
 * reader but not from the model (zero-width spaces, bidirectional overrides, the Unicode "tag"
 * characters, the byte-order mark, soft hyphens). The zero-width joiner and non-joiner are kept,
 * because Persian, Indic scripts and emoji need them.</li>
 * <li>{@link #stripActiveMarkup}, for text and Markdown files only: raw HTML that is active when
 * rendered. {@code <script>}, {@code <style>}, {@code <iframe>} and similar elements are removed
 * with their content, event-handler attributes are removed from the remaining tags, and
 * {@code javascript:} and {@code vbscript:} link targets are neutralised. This also removes such
 * elements when a file shows them as an example. Extracted HTML pages need none of this: the
 * extractor keeps only text, so scripts, handlers and links never reach the output.</li>
 * </ul>
 */
public final class ContentSanitizer {

	private static final Pattern INVISIBLE = Pattern.compile("[[\\p{Cc}&&[^\\n\\t\\r]]\\u00AD\\u180E\\u200B\\u200E\\u200F"
			+ "\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u2069\\uFEFF\\x{E0000}-\\x{E007F}]");

	private static final List<String> ACTIVE_ELEMENTS = List.of("script", "style", "iframe", "frame", "frameset",
			"object", "embed", "applet", "template");

	private static final Pattern STRAY_CLOSING_TAG = Pattern
			.compile("(?i)</(?:" + String.join("|", ACTIVE_ELEMENTS) + ")\\s*>");

	private static final Pattern TAG = Pattern.compile("<[a-zA-Z][^<>]{0,2000}>");

	private static final Pattern EVENT_HANDLER = Pattern
			.compile("(?i)\\s+on[a-z]+\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s>]+)");

	private static final Pattern SCRIPT_URL = Pattern
			.compile("(?i)(?<=[(\"'=\\s])(?:javascript|vbscript)\\s*:(?=\\S)|(?i)data:text/html");

	private ContentSanitizer() {
	}

	/** Sanitizes every section of extracted content; sections left empty are dropped. */
	public static ExtractedContent sanitize(ExtractedContent content, boolean rawMarkup) {
		List<ExtractedContent.Section> sections = new ArrayList<>();
		for (ExtractedContent.Section section : content.sections()) {
			String text = rawMarkup ? stripActiveMarkup(section.text()) : section.text();
			text = TextNormalizer.normalize(clean(text));
			if (!text.isBlank()) {
				sections.add(new ExtractedContent.Section(section.page(), text));
			}
		}
		return new ExtractedContent(clean(content.title()), List.copyOf(sections));
	}

	/** Removes control characters and invisible characters; line and paragraph separators become newlines. */
	public static String clean(String text) {
		return INVISIBLE.matcher(text.replace('\u2028', '\n').replace('\u2029', '\n')).replaceAll("");
	}

	/** Removes active HTML (scripts, frames, plugins, handlers, script URLs) from a text or Markdown file. */
	public static String stripActiveMarkup(String text) {
		String result = text;
		for (String element : ACTIVE_ELEMENTS) {
			result = removeElements(result, element);
		}
		result = STRAY_CLOSING_TAG.matcher(result).replaceAll("");
		result = TAG.matcher(result).replaceAll(match -> Matcher.quoteReplacement(
				EVENT_HANDLER.matcher(match.group()).replaceAll("")));
		return SCRIPT_URL.matcher(result).replaceAll("blocked:");
	}

	/**
	 * Removes every {@code <name ...>...</name>} block. An opening tag with no closing tag is
	 * removed on its own. Linear in the text length: once a closing tag is known to be missing it
	 * is not searched for again.
	 */
	private static String removeElements(String text, String name) {
		StringBuilder out = new StringBuilder(text.length());
		String open = "<" + name;
		String close = "</" + name;
		boolean closeMissing = false;
		int position = 0;
		while (true) {
			int start = indexOfTag(text, open, position);
			if (start < 0) {
				break;
			}
			out.append(text, position, start);
			int tagEnd = text.indexOf('>', start);
			if (tagEnd < 0) {
				position = text.length();
				break;
			}
			position = tagEnd + 1;
			if (text.charAt(tagEnd - 1) == '/' || closeMissing) {
				continue;
			}
			int closeStart = indexOfIgnoreCase(text, close, position);
			if (closeStart < 0) {
				closeMissing = true;
				continue;
			}
			int closeEnd = text.indexOf('>', closeStart);
			position = closeEnd < 0 ? text.length() : closeEnd + 1;
		}
		return out.append(text, position, text.length()).toString();
	}

	/** Index of {@code <name} followed by whitespace, {@code /} or {@code >}, ignoring case. */
	private static int indexOfTag(String text, String open, int from) {
		int index = from;
		while ((index = indexOfIgnoreCase(text, open, index)) >= 0) {
			int after = index + open.length();
			if (after >= text.length() || Character.isWhitespace(text.charAt(after)) || text.charAt(after) == '/'
					|| text.charAt(after) == '>') {
				return index;
			}
			index = after;
		}
		return -1;
	}

	private static int indexOfIgnoreCase(String text, String needle, int from) {
		int last = text.length() - needle.length();
		for (int i = from; i <= last; i++) {
			if (text.charAt(i) == needle.charAt(0) && text.regionMatches(true, i, needle, 0, needle.length())) {
				return i;
			}
		}
		return -1;
	}

}
