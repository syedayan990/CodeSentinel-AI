package io.github.syedayan990.codesentinel.eval.answer.dataset;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The 50-question answer-quality dataset, separate from the retrieval benchmark. */
public record AnswerDataset(
        String version,
        String sourceRepository,
        String commitSha,
        String sha256,
        List<Question> questions
) {

    public enum Category { LOOKUP, CONCEPT, FLOW, HINGLISH, UNANSWERABLE }

    public enum Split { TUNE, HOLDOUT }

    public enum UnanswerableKind { NEAR_MISS, OFF_TOPIC }

    public record Question(
            String id,
            Category category,
            String language,
            String question,
            boolean answerable,
            UnanswerableKind unanswerableKind,
            List<String> expectedFiles,
            List<String> acceptableFiles,
            List<String> mustMention,
            List<String> expectedFacts,
            Split split
    ) {
        public Set<String> expectedOrAcceptable() {
            Set<String> s = new HashSet<>(expectedFiles);
            s.addAll(acceptableFiles);
            return Set.copyOf(s);
        }
    }

    /** Parses the file and records the SHA-256 of its exact bytes. */
    public static AnswerDataset parse(byte[] fileBytes) {
        Map<String, Object> root = MiniJson.parseObject(new String(fileBytes, StandardCharsets.UTF_8));
        List<Question> qs = new ArrayList<>();
        Object raw = root.get("questions");
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("questions must be an array");
        }
        for (Object o : list) {
            @SuppressWarnings("unchecked")
            Map<String, Object> q = (Map<String, Object>) o;
            String kind = MiniJson.str(q, "unanswerableKind");
            qs.add(new Question(
                    MiniJson.requireStr(q, "id"),
                    Category.valueOf(MiniJson.requireStr(q, "category")),
                    MiniJson.requireStr(q, "language"),
                    MiniJson.requireStr(q, "question"),
                    Boolean.TRUE.equals(MiniJson.bool(q, "answerable")),
                    kind == null ? null : UnanswerableKind.valueOf(kind),
                    MiniJson.strList(q, "expectedFiles"),
                    MiniJson.strList(q, "acceptableFiles"),
                    MiniJson.strList(q, "mustMention"),
                    MiniJson.strList(q, "expectedFacts"),
                    Split.valueOf(MiniJson.requireStr(q, "split"))));
        }
        return new AnswerDataset(
                MiniJson.requireStr(root, "version"),
                MiniJson.requireStr(root, "sourceRepository"),
                MiniJson.requireStr(root, "commitSha"),
                sha256(fileBytes),
                List.copyOf(qs));
    }

    /**
     * Structural rule violations; empty means valid. Does not check placeholders or identity
     * (see validateForRun). indexedPaths may be null (offline check);
     * when given, every expected/acceptable file must be in it.
     */
    public List<String> validate(Set<String> indexedPaths) {
        List<String> errors = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Map<Category, Integer> counts = new EnumMap<>(Category.class);
        int nearMiss = 0;
        int holdout = 0;
        for (Question q : questions) {
            String p = q.id() + ": ";
            if (!ids.add(q.id())) {
                errors.add(p + "duplicate id");
            }
            counts.merge(q.category(), 1, Integer::sum);
            if (q.split() == Split.HOLDOUT) {
                holdout++;
            }
            boolean unanswerableCat = q.category() == Category.UNANSWERABLE;
            if (q.answerable() == unanswerableCat) {
                errors.add(p + "answerable must be false exactly for UNANSWERABLE");
            }
            if (q.answerable()) {
                if (q.expectedFiles().isEmpty()) errors.add(p + "answerable needs expectedFiles");
                if (q.mustMention().isEmpty() || q.mustMention().size() > 2) errors.add(p + "mustMention needs 1-2 identifiers");
                if (q.expectedFacts().isEmpty()) errors.add(p + "answerable needs expectedFacts");
                if (q.unanswerableKind() != null) errors.add(p + "answerable must not have unanswerableKind");
            } else {
                if (!q.expectedFiles().isEmpty() || !q.acceptableFiles().isEmpty()) errors.add(p + "unanswerable must have no files");
                if (!q.mustMention().isEmpty()) errors.add(p + "unanswerable must have no mustMention");
                if (q.unanswerableKind() == null) errors.add(p + "unanswerable needs unanswerableKind");
                if (q.unanswerableKind() == UnanswerableKind.NEAR_MISS) nearMiss++;
            }
            for (String f : q.expectedFiles()) {
                if (q.acceptableFiles().contains(f)) errors.add(p + f + " is both expected and acceptable");
            }
            if (indexedPaths != null) {
                for (String f : q.expectedOrAcceptable()) {
                    if (!indexedPaths.contains(f)) errors.add(p + "file not indexed at this commit: " + f);
                }
            }
        }
        Map<Category, Integer> want = Map.of(Category.LOOKUP, 10, Category.CONCEPT, 12, Category.FLOW, 8,
                Category.HINGLISH, 6, Category.UNANSWERABLE, 14);
        for (Map.Entry<Category, Integer> w : want.entrySet()) {
            int got = counts.getOrDefault(w.getKey(), 0);
            if (got != w.getValue()) errors.add(w.getKey() + ": expected " + w.getValue() + " questions, found " + got);
        }
        if (nearMiss < 10) errors.add("need at least 10 NEAR_MISS unanswerable questions, found " + nearMiss);
        if (holdout < 8 || holdout > 12) errors.add("need about 10 HOLDOUT questions (8-12), found " + holdout);
        if (!commitSha.matches("[0-9a-f]{40}")) errors.add("commitSha must be a full 40-character SHA");
        return errors;
    }

    private static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("<[^<>]+>|YOUR[-_]|FILL[-_]|TODO|CHANGEME", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Unresolved placeholders anywhere in identity fields or questions. */
    public List<String> placeholderErrors() {
        List<String> errors = new ArrayList<>();
        check(errors, "sourceRepository", sourceRepository);
        check(errors, "commitSha", commitSha);
        check(errors, "version", version);
        for (Question q : questions) {
            check(errors, q.id() + ".question", q.question());
            for (String f : q.expectedOrAcceptable()) check(errors, q.id() + ".file", f);
            for (String m : q.mustMention()) check(errors, q.id() + ".mustMention", m);
        }
        return errors;
    }

    private static void check(List<String> errors, String field, String value) {
        if (value != null && PLACEHOLDER.matcher(value).find()) {
            errors.add(field + " contains an unresolved placeholder: " + value);
        }
    }

    /**
     * Full pre-run validation: structure, placeholders, and identity against the actual indexed
     * repository. {@code configuredRepoFullName} is what the operator passed explicitly
     * (-Deval.repoFullName); {@code actualRepoFullName} / {@code actualCommitSha} come from the
     * repos row (full_name, last_indexed_sha). Never guesses the fork: an unset or different name fails.
     */
    public List<String> validateForRun(Set<String> indexedPaths, String configuredRepoFullName,
                                       String actualRepoFullName, String actualCommitSha) {
        if (indexedPaths == null) {
            throw new IllegalArgumentException("indexedPaths is required for a run");
        }
        List<String> errors = new ArrayList<>(placeholderErrors());
        if (configuredRepoFullName == null || !configuredRepoFullName.matches("[A-Za-z0-9-]+/[A-Za-z0-9._-]+")) {
            errors.add("eval.repoFullName must be set explicitly and look like owner/name: " + configuredRepoFullName);
        } else if (!configuredRepoFullName.equals(actualRepoFullName)) {
            errors.add("configured repoFullName " + configuredRepoFullName + " != indexed repository " + actualRepoFullName);
        }
        if (!commitSha.equals(actualCommitSha)) {
            errors.add("dataset commitSha " + commitSha + " != indexed commit " + actualCommitSha);
        }
        errors.addAll(validate(indexedPaths));
        return errors;
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
