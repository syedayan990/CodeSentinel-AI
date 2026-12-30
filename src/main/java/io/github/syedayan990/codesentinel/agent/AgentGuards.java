package io.github.syedayan990.codesentinel.agent;

import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure validation helpers for agent input. Nothing here performs I/O. */
public final class AgentGuards {

    public static final int MAX_PATH_CHARS = 300;

    /**
     * "PR 12", "PR #12", "PR#12", "pull request 12", "pull request #12" (any case). A bare number or "#12"
     * alone is not a PR reference. Numbers have no leading zero and at most 9 digits.
     */
    private static final Pattern PR_REFERENCE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(?:pr|pull\\s+request)\\s*#?\\s*([0-9]+)(?![A-Za-z0-9_]|[.,][0-9])");
    private static final Pattern PR_NUMBER = Pattern.compile("[1-9][0-9]{0,8}");

    /** GitHub owner (letters, digits, single hyphens, max 39) and repository name (max 100). */
    private static final Pattern REPO_FULL_NAME = Pattern.compile(
            "[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}/[A-Za-z0-9._-]{1,100}");
    private static final Pattern DRIVE_LETTER = Pattern.compile("[A-Za-z]:.*");

    private AgentGuards() {
    }

    /**
     * The PR number referenced by a goal. Empty when there is no reference, when a referenced number is not
     * a valid positive PR number, or when the goal references more than one different PR (ambiguous).
     */
    public static Optional<Integer> extractPrNumber(String goal) {
        if (goal == null) {
            return Optional.empty();
        }
        TreeSet<Integer> numbers = new TreeSet<>();
        Matcher m = PR_REFERENCE.matcher(goal);
        while (m.find()) {
            String digits = m.group(1);
            if (!PR_NUMBER.matcher(digits).matches()) {
                return Optional.empty();
            }
            numbers.add(Integer.parseInt(digits));
        }
        return numbers.size() == 1 ? Optional.of(numbers.first()) : Optional.empty();
    }

    /**
     * A repository-relative file path, returned unchanged when safe. Refuses (with {@code INVALID_PATH}) null
     * or blank paths, leading or trailing whitespace, absolute and drive-letter paths, backslashes, empty,
     * "." and ".." segments, trailing slashes, control and Unicode format characters, '?', '#', '%' (no
     * encoded paths) and paths longer than {@value #MAX_PATH_CHARS} characters.
     */
    public static String safePath(String path) {
        if (path == null || path.isBlank() || path.length() > MAX_PATH_CHARS || !path.equals(path.strip())) {
            throw new ToolInputException(AgentErrorCode.INVALID_PATH);
        }
        if (path.startsWith("/") || path.endsWith("/") || DRIVE_LETTER.matcher(path).matches()) {
            throw new ToolInputException(AgentErrorCode.INVALID_PATH);
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            int type = Character.getType(c);
            if (c == '\\' || c == '?' || c == '#' || c == '%' || Character.isISOControl(c)
                    || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE && !validSurrogate(path, i)) {
                throw new ToolInputException(AgentErrorCode.INVALID_PATH);
            }
            if (Character.isHighSurrogate(c)) {
                i++;   // the pair was checked by validSurrogate
            }
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new ToolInputException(AgentErrorCode.INVALID_PATH);
            }
        }
        return path;
    }

    private static boolean validSurrogate(String s, int i) {
        return Character.isHighSurrogate(s.charAt(i)) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
    }

    /** {@code owner/repository}; nothing else (no scheme, host, extra segments or "." / ".." names). */
    public static String safeRepoFullName(String fullName) {
        if (fullName == null || !REPO_FULL_NAME.matcher(fullName).matches()) {
            throw new ToolInputException(AgentErrorCode.INVALID_REPOSITORY);
        }
        String repo = fullName.substring(fullName.indexOf('/') + 1);
        if (repo.equals(".") || repo.equals("..")) {
            throw new ToolInputException(AgentErrorCode.INVALID_REPOSITORY);
        }
        return fullName;
    }
}
