package io.github.syedayan990.codesentinel.agent.review;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure parser for a GitHub unified diff: which new-side line numbers were ADDED in each changed file.
 *
 * <p>Hunk line counts are tracked, so a body line that happens to start with "+++" or "---" is counted as
 * content, and file headers ("--- a/...", "+++ b/...") are never counted as code. Context lines (' ')
 * advance the new-side line number without being "added"; removed lines ('-') do not advance it;
 * "\ No newline at end of file" markers are ignored. A deleted file ("+++ /dev/null") has no added lines.
 * Paths GitHub quotes (unusual characters) are recorded as unparseable rather than guessed.
 */
public final class UnifiedDiff {

    private static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*");

    private final Map<String, Set<Integer>> addedLines;
    private final Set<String> deletedFiles;
    private final boolean hasUnparseableSections;

    private UnifiedDiff(Map<String, Set<Integer>> addedLines, Set<String> deletedFiles, boolean unparseable) {
        this.addedLines = addedLines;
        this.deletedFiles = deletedFiles;
        this.hasUnparseableSections = unparseable;
    }

    /** New-side paths that appear in the diff, each with its (possibly empty) set of added line numbers. */
    public Map<String, Set<Integer>> addedLines() {
        return addedLines;
    }

    public Set<Integer> addedLines(String path) {
        return addedLines.getOrDefault(path, Set.of());
    }

    public boolean containsFile(String path) {
        return addedLines.containsKey(path);
    }

    public Set<String> deletedFiles() {
        return deletedFiles;
    }

    /** True when some section's path could not be parsed; lines in it can never be verified. */
    public boolean hasUnparseableSections() {
        return hasUnparseableSections;
    }

    public static UnifiedDiff parse(String diff) {
        Map<String, Set<Integer>> added = new LinkedHashMap<>();
        Set<String> deleted = new LinkedHashSet<>();
        boolean unparseable = false;
        if (diff == null || diff.isEmpty()) {
            return new UnifiedDiff(Map.of(), Set.of(), false);
        }

        String oldPath = null;
        String newPath = null;      // current new-side file, null when deleted or unparseable
        boolean inHunk = false;
        int newLine = 0;
        int oldRemaining = 0;
        int newRemaining = 0;

        for (String raw : diff.split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;

            if (inHunk) {
                if (line.startsWith("\\")) {
                    continue;                                     // "\ No newline at end of file"
                }
                char kind = line.isEmpty() ? ' ' : line.charAt(0); // an empty line is a context line whose space was trimmed
                switch (kind) {
                    case '+' -> {
                        if (newPath != null) {
                            added.get(newPath).add(newLine);
                        }
                        newLine++;
                        newRemaining--;
                    }
                    case '-' -> oldRemaining--;
                    case ' ' -> {
                        newLine++;
                        newRemaining--;
                        oldRemaining--;
                    }
                    default -> inHunk = false;                     // not a hunk body line: fall through to headers
                }
                if (inHunk) {
                    if (oldRemaining <= 0 && newRemaining <= 0) {
                        inHunk = false;
                    }
                    continue;
                }
            }

            if (line.startsWith("diff --git ")) {
                oldPath = null;
                newPath = null;
            } else if (line.startsWith("--- ")) {
                oldPath = path(line.substring(4), "a/");
            } else if (line.startsWith("+++ ")) {
                String target = line.substring(4);
                if (target.equals("/dev/null")) {
                    newPath = null;
                    if (oldPath != null) {
                        deleted.add(oldPath);
                    }
                } else {
                    newPath = path(target, "b/");
                    if (newPath == null) {
                        unparseable = true;
                    } else {
                        added.computeIfAbsent(newPath, p -> new TreeSet<>());
                    }
                }
            } else {
                Matcher h = HUNK.matcher(line);
                if (h.matches()) {
                    oldRemaining = h.group(2) == null ? 1 : Integer.parseInt(h.group(2));
                    newLine = Integer.parseInt(h.group(3));
                    newRemaining = h.group(4) == null ? 1 : Integer.parseInt(h.group(4));
                    inHunk = oldRemaining > 0 || newRemaining > 0;
                }
            }
        }

        Map<String, Set<Integer>> frozen = new LinkedHashMap<>();
        added.forEach((k, v) -> frozen.put(k, Collections.unmodifiableSet(v)));
        return new UnifiedDiff(Collections.unmodifiableMap(frozen), Collections.unmodifiableSet(deleted), unparseable);
    }

    /** "b/src/A.java" -> "src/A.java"; quoted or otherwise unexpected forms -> null (never guessed). */
    private static String path(String header, String prefix) {
        if (header.startsWith("\"") || !header.startsWith(prefix) || header.length() == prefix.length()) {
            return null;
        }
        int tab = header.indexOf('\t');
        return tab >= 0 ? header.substring(prefix.length(), tab) : header.substring(prefix.length());
    }
}
