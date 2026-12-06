package com.edupulse.retrievalpre;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.YamlMapFactoryBean;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

@Component
class TermDictionary {

    private static final int MAX_EXPANDED_OCCURRENCES = 24;
    private static final int MAX_ALIASES = 256;
    private final Map<String, List<String>> alternatives;
    private final Pattern terms;

    TermDictionary(@Value("${app.query-expansion.dictionary}") Resource resource) {
        var yaml = new YamlMapFactoryBean();
        yaml.setResources(resource);
        Map<String, Object> entries = yaml.getObject();
        var byTerm = new LinkedHashMap<String, List<String>>();
        if (entries != null) {
            entries.forEach((head, tail) -> addEntry(byTerm, head, tail));
        }
        if (byTerm.size() > MAX_ALIASES) {
            throw new IllegalArgumentException("The dictionary supports up to " + MAX_ALIASES + " terms.");
        }
        alternatives = Map.copyOf(byTerm);
        String alternativesPattern = alternatives.keySet().stream()
                .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()))
                .map(Pattern::quote)
                .collect(Collectors.joining("|"));
        terms = alternatives.isEmpty() ? null : Pattern.compile(
                "(?<![\\p{L}\\p{M}\\p{N}_])(?:" + alternativesPattern + ")(?![\\p{L}\\p{M}\\p{N}_])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    List<List<String>> expand(String query) {
        if (terms == null) {
            return List.of(List.of(query));
        }
        var matcher = terms.matcher(query);
        var groups = new ArrayList<List<String>>();
        int offset = 0;
        int matches = 0;
        while (matches < MAX_EXPANDED_OCCURRENCES && matcher.find()) {
            List<String> group = alternatives.get(key(matcher.group()));
            if (group == null) {
                continue;
            }
            addPlainText(groups, query.substring(offset, matcher.start()));
            groups.add(group);
            offset = matcher.end();
            matches++;
        }
        if (offset == 0) {
            return List.of(List.of(query));
        }
        addPlainText(groups, query.substring(offset));
        return groups.stream().distinct().toList();
    }

    private static void addEntry(Map<String, List<String>> byTerm, String head, Object tail) {
        if (!(tail instanceof List<?> values) || values.isEmpty() || values.size() >= 8) {
            throw new IllegalArgumentException("Each dictionary key needs one to seven alternatives: " + head);
        }
        var keys = new ArrayList<String>();
        keys.add(validTerm(head));
        values.forEach(value -> keys.add(validTerm(value)));
        List<String> group = keys.stream().distinct().toList();
        if (group.size() < 2) {
            throw new IllegalArgumentException("A dictionary entry needs two distinct terms: " + head);
        }
        for (String term : group) {
            if (byTerm.putIfAbsent(term, group) != null) {
                throw new IllegalArgumentException("A dictionary term may appear in only one entry: " + term);
            }
        }
    }

    private static String validTerm(Object value) {
        if (!(value instanceof String text) || text.length() > 100
                || !text.codePoints().anyMatch(Character::isLetterOrDigit)
                || text.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Dictionary terms must be short, non-blank text.");
        }
        return key(text);
    }

    private static String key(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    private static void addPlainText(List<List<String>> groups, String text) {
        if (text.codePoints().anyMatch(Character::isLetterOrDigit)) {
            groups.add(List.of(text.strip()));
        }
    }
}
