package io.github.syedayan990.codesentinel.agent.review;

import io.github.syedayan990.codesentinel.agent.AgentGuards;
import io.github.syedayan990.codesentinel.agent.ToolInputException;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport.Scope;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport.Severity;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport.ValidatedFinding;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Turns the model's untrusted {@link ReviewResult} into a {@link ReviewReport} that may be persisted.
 *
 * <p>A finding is kept only when all of these hold:
 * <ul>
 *   <li>it is not null and its title is not blank;</li>
 *   <li>its severity is exactly one of LOW, MEDIUM, HIGH, CRITICAL (case and surrounding spaces
 *       ignored); anything else is rejected, never mapped to a default;</li>
 *   <li>title ≤ {@value #MAX_TITLE}, explanation and suggestion ≤ {@value #MAX_TEXT} characters, and no
 *       field contains a NUL character (PostgreSQL JSONB cannot store it);</li>
 *   <li>its file is a safe path and is EXACTLY one of the PR's changed files (trusted list from GitHub);</li>
 *   <li>a non-null line is ≥ 1 and is one of the lines the PR's diff ADDED to that file; a line that cannot
 *       be verified (context line, removed line, file missing from the diff, truncated diff) is rejected,
 *       never stored as unverified. A null line is a file-level finding;</li>
 *   <li>it is not a duplicate (same file, line, severity and case-insensitive title) of a kept finding;</li>
 *   <li>fewer than {@value #MAX_FINDINGS} findings have been kept so far.</li>
 * </ul>
 * The summary is cut to {@value #MAX_TEXT} characters (recorded in the validation metadata).
 */
public final class FindingValidator {

    public static final int MAX_FINDINGS = 20;
    public static final int MAX_TITLE = 200;
    public static final int MAX_TEXT = 2_000;

    private FindingValidator() {
    }

    /**
     * @param changedFiles the PR's changed-file names as listed by GitHub (trusted)
     * @param diff         the parsed diff of the same PR snapshot (trusted); used for line verification
     */
    public static ReviewReport validate(ReviewResult result, Set<String> changedFiles, UnifiedDiff diff) {
        Set<String> files = Set.copyOf(changedFiles);
        List<ReviewResult.Finding> input = result == null ? List.of() : result.findings();
        Map<String, Integer> rejected = new TreeMap<>();
        List<ValidatedFinding> kept = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (ReviewResult.Finding f : input) {
            String reason = check(f, files, diff);
            if (reason == null) {
                ValidatedFinding v = new ValidatedFinding(f.file(), f.line(), f.line() == null ? Scope.FILE : Scope.LINE,
                        Severity.valueOf(f.severity().strip().toUpperCase(Locale.ROOT)), f.title().strip(),
                        blankToNull(f.explanation()), blankToNull(f.suggestion()));
                String key = v.file() + '\u0000' + v.line() + '\u0000' + v.severity() + '\u0000'
                        + v.title().toLowerCase(Locale.ROOT);
                if (!seen.add(key)) {
                    reason = "DUPLICATE";
                } else if (kept.size() >= MAX_FINDINGS) {
                    reason = "TOO_MANY_FINDINGS";
                } else {
                    kept.add(v);
                }
            }
            if (reason != null) {
                rejected.merge(reason, 1, Integer::sum);
            }
        }

        String summary = result == null || result.summary() == null ? "" : result.summary().replace("\u0000", "").strip();
        boolean truncated = summary.length() > MAX_TEXT;
        if (truncated) {
            summary = cut(summary, MAX_TEXT);
        }
        return new ReviewReport(summary, kept,
                new ReviewReport.Validation(input.size(), kept.size(), rejected, truncated));
    }

    /** The rejection reason, or null when the finding is acceptable. */
    private static String check(ReviewResult.Finding f, Set<String> files, UnifiedDiff diff) {
        if (f == null) {
            return "NULL_FINDING";
        }
        if (f.title() == null || f.title().isBlank()) {
            return "BLANK_TITLE";
        }
        if (f.title().strip().length() > MAX_TITLE || tooLong(f.explanation()) || tooLong(f.suggestion())) {
            return "FIELD_TOO_LONG";
        }
        if (hasNul(f.title()) || hasNul(f.explanation()) || hasNul(f.suggestion())) {
            return "INVALID_CHARACTERS";
        }
        if (!validSeverity(f.severity())) {
            return "INVALID_SEVERITY";
        }
        try {
            AgentGuards.safePath(f.file());
        } catch (ToolInputException e) {
            return "INVALID_PATH";
        }
        if (!files.contains(f.file())) {
            return "FILE_NOT_IN_PR";
        }
        if (f.line() != null) {
            if (f.line() < 1) {
                return "INVALID_LINE";
            }
            if (diff == null || !diff.addedLines(f.file()).contains(f.line())) {
                return "LINE_NOT_ADDED_IN_PR";
            }
        }
        return null;
    }

    private static boolean validSeverity(String s) {
        if (s == null) {
            return false;
        }
        String normalized = s.strip().toUpperCase(Locale.ROOT);
        for (Severity v : Severity.values()) {
            if (v.name().equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    private static boolean tooLong(String s) {
        return s != null && s.strip().length() > MAX_TEXT;
    }

    private static boolean hasNul(String s) {
        return s != null && s.indexOf('\u0000') >= 0;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String cut(String s, int max) {
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }
}
