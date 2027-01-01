package io.github.syedayan990.codesentinel.rag;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Post-fusion excerpt selection, applied by {@link HybridRetriever} to the fused
 * candidate pool of both retrieval paths. Pure and deterministic: no I/O, no embedding or model call; the fused
 * (RRF) order stays the ranking.
 *
 * <ol>
 *   <li><b>Merge overlaps.</b> Chunks of the same file whose line ranges overlap or touch become one excerpt with the
 *       union range and the content rebuilt line by line (no duplicated lines). Only chunks with the same
 *       {@code symbolName} (or both without one) merge, and only chunks whose content IS the file's lines (one
 *       content line per line of the range): synthetic TYPE overviews and the repository map never merge. The
 *       merged excerpt takes the place and the id of its best-ranked chunk, and spans at most
 *       {@link #MAX_MERGED_LINES} lines.</li>
 *   <li><b>Diversity cap.</b> At most {@code maxPerFile} excerpts per file ({@code maxPerNamedFile} when the question
 *       names the file or its class). Pinned identifier hits are exempt and still count. Capped excerpts let the
 *       next-ranked candidates in; they are not added back.</li>
 *   <li><b>Housekeeping and examples.</b> At most one repository-housekeeping excerpt (GitHub templates and
 *       workflows, changelogs, contributor policies) unless the question names the file or asks about such things,
 *       and at most one {@code examples/} excerpt when an identifier of the question is pinned outside examples.
 *       They stay reachable, but cannot crowd code out of the context.</li>
 *   <li>The first {@code limit} excerpts are returned, in fused order.</li>
 * </ol>
 */
final class ExcerptSelection {

    /** Chunk types whose content is not the verbatim lines of their range. */
    private static final Set<String> SYNTHETIC = Set.of("TYPE", RepoMapBuilder.CHUNK_TYPE);

    /** Two line windows: a larger merge would let one file's neighbouring windows fill the context alone. */
    static final int MAX_MERGED_LINES = 160;

    static final int MAX_HOUSEKEEPING = 1;
    static final int MAX_EXAMPLES_WHEN_PINNED = 1;

    private static final String DOC_EXTENSION = "(?:[.](?:md|markdown|rst|txt|adoc))?";

    /** Files about running the repository rather than about its code. Matched against the lower-cased path. */
    private static final Pattern HOUSEKEEPING = Pattern.compile(
            "(?:^|.*/)(?:[.]github/.*|_themes/.*|[.]pre-commit-config[.]ya?ml"
                    + "|(?:changelog|history|changes|news|code_of_conduct|contributing|security|funding)"
                    + DOC_EXTENSION + ")");

    private static final Pattern EXAMPLE = Pattern.compile("(?:^|.*/)(?:examples?|samples?|demos?)/.*");

    /** A question about the repository's history, CI or policies wants those files. */
    private static final Pattern ASKS_FOR_HOUSEKEEPING = Pattern.compile(
            "\\b(?:changelogs?|history|releases?|versions?|changed|changes|news|workflows?|ci|github|security"
                    + "|contributing|contribute|templates?|dependabot|pre-?commit|themes?|breaking changes?"
                    + "|what['’]?s new)\\b");

    static boolean isHousekeeping(String path) {
        return path != null && HOUSEKEEPING.matcher(path.toLowerCase(Locale.ROOT)).matches();
    }

    static boolean isExample(String path) {
        return path != null && EXAMPLE.matcher(path.toLowerCase(Locale.ROOT)).matches();
    }

    static boolean asksForHousekeeping(String question) {
        return question != null && ASKS_FOR_HOUSEKEEPING.matcher(question.toLowerCase(Locale.ROOT)).find();
    }

    private ExcerptSelection() {
    }

    static List<ScoredChunk> select(List<ScoredChunk> ordered, Set<Long> pinned, int limit,
                                    RagProperties.Excerpts settings, String question) {
        if (ordered == null || ordered.isEmpty() || limit <= 0) {
            return List.of();
        }
        RagProperties.Excerpts s = settings == null ? RagProperties.Excerpts.NONE : settings;
        Set<Long> pins = pinned == null ? Set.of() : pinned;

        List<Excerpt> excerpts = s.mergeOverlaps() ? merged(ordered) : single(ordered);

        Set<String> named = s.maxPerFile() > 0 ? namedFiles(question, files(excerpts)) : Set.of();
        boolean capHousekeeping = s.maxPerFile() > 0 && !asksForHousekeeping(question);
        boolean capExamples = s.maxPerFile() > 0 && excerpts.stream()
                .anyMatch(e -> e.ids().stream().anyMatch(pins::contains) && !isExample(e.chunk().filePath()));
        Map<String, Integer> perFile = new HashMap<>();
        int housekeeping = 0;
        int examples = 0;
        List<ScoredChunk> out = new ArrayList<>(Math.min(limit, excerpts.size()));
        for (Excerpt e : excerpts) {
            if (out.size() == limit) {
                break;
            }
            String file = e.chunk().filePath();
            boolean isPinned = e.ids().stream().anyMatch(pins::contains);
            boolean isHousekeeping = capHousekeeping && !named.contains(file) && isHousekeeping(file);
            boolean isExample = capExamples && !named.contains(file) && isExample(file);
            if (s.maxPerFile() > 0 && !isPinned) {
                int cap = named.contains(file) ? s.maxPerNamedFile() : s.maxPerFile();
                if (perFile.getOrDefault(file, 0) >= cap
                        || (isHousekeeping && housekeeping >= MAX_HOUSEKEEPING)
                        || (isExample && examples >= MAX_EXAMPLES_WHEN_PINNED)) {
                    continue;
                }
            }
            perFile.merge(file, 1, Integer::sum);
            housekeeping += isHousekeeping ? 1 : 0;
            examples += isExample ? 1 : 0;
            out.add(e.toScored());
        }
        return out;
    }

    /** One output excerpt: a chunk (possibly rebuilt from several) and the ids of the chunks it contains. */
    private record Excerpt(RetrievedChunk chunk, double rrfScore, Double vectorDistance, Double keywordRank,
                           Set<Long> ids) {

        ScoredChunk toScored() {
            return new ScoredChunk(chunk, rrfScore, vectorDistance, keywordRank);
        }
    }

    private static List<Excerpt> single(List<ScoredChunk> ordered) {
        List<Excerpt> out = new ArrayList<>(ordered.size());
        for (ScoredChunk sc : ordered) {
            out.add(of(sc));
        }
        return out;
    }

    private static Excerpt of(ScoredChunk sc) {
        return new Excerpt(sc.chunk(), sc.rrfScore(), sc.vectorDistance(), sc.keywordRank(),
                new LinkedHashSet<>(Set.of(sc.chunk().id())));
    }

    /**
     * Merges in rank order. A new chunk absorbs every earlier excerpt it overlaps or touches (transitively, since the
     * merged range may now touch another one) and takes the position of the best-ranked of them.
     */
    private static List<Excerpt> merged(List<ScoredChunk> ordered) {
        List<Excerpt> out = new ArrayList<>(ordered.size());
        for (ScoredChunk sc : ordered) {
            Excerpt incoming = of(sc);
            int position = -1;
            boolean changed = true;
            while (changed) {
                changed = false;
                for (int i = 0; i < out.size(); i++) {
                    if (canMerge(out.get(i).chunk(), incoming.chunk())) {
                        Excerpt better = out.remove(i);       // placed earlier = better ranked
                        incoming = merge(better, incoming);
                        position = position < 0 ? i : Math.min(position, i);
                        changed = true;
                        break;
                    }
                }
            }
            out.add(position < 0 ? out.size() : Math.min(position, out.size()), incoming);
        }
        return out;
    }

    static boolean canMerge(RetrievedChunk a, RetrievedChunk b) {
        if (a == null || b == null || a.id() == b.id()) {
            return false;
        }
        if (!Objects.equals(a.filePath(), b.filePath()) || !Objects.equals(a.symbolName(), b.symbolName())) {
            return false;
        }
        if (SYNTHETIC.contains(a.chunkType()) || SYNTHETIC.contains(b.chunkType())
                || !Objects.equals(a.chunkType(), b.chunkType())) {
            return false;
        }
        if (!isVerbatim(a) || !isVerbatim(b)) {
            return false;
        }
        if (Math.max(a.endLine(), b.endLine()) - Math.min(a.startLine(), b.startLine()) + 1 > MAX_MERGED_LINES) {
            return false;
        }
        // overlapping or touching ranges
        return a.startLine() <= b.endLine() + 1 && b.startLine() <= a.endLine() + 1;
    }

    /** One content line per line of the range: the chunk is the file's text, so lines can be recombined. */
    private static boolean isVerbatim(RetrievedChunk c) {
        if (c.content() == null || c.startLine() < 1 || c.endLine() < c.startLine()) {
            return false;
        }
        return lines(c.content()).length == c.endLine() - c.startLine() + 1;
    }

    private static String[] lines(String content) {
        return content.split("\\R", -1);
    }

    private static Excerpt merge(Excerpt first, Excerpt second) {
        RetrievedChunk a = first.chunk();
        RetrievedChunk b = second.chunk();
        TreeMap<Integer, String> byLine = new TreeMap<>();
        put(byLine, a);
        put(byLine, b);   // lines already present (from the better-ranked part) are kept
        int start = Math.min(a.startLine(), b.startLine());
        int end = Math.max(a.endLine(), b.endLine());
        StringBuilder content = new StringBuilder();
        for (int line = start; line <= end; line++) {
            if (line > start) {
                content.append('\n');
            }
            content.append(byLine.getOrDefault(line, ""));
        }
        RetrievedChunk keep = a;
        RetrievedChunk mergedChunk = new RetrievedChunk(keep.id(), keep.filePath(), keep.symbolName(),
                keep.chunkType(), start, end, content.toString(), keep.commitSha());
        Set<Long> ids = new LinkedHashSet<>(first.ids());
        ids.addAll(second.ids());
        return new Excerpt(mergedChunk, Math.max(first.rrfScore(), second.rrfScore()),
                minOrNull(first.vectorDistance(), second.vectorDistance()),
                minOrNull(first.keywordRank(), second.keywordRank()), ids);
    }

    private static void put(TreeMap<Integer, String> byLine, RetrievedChunk c) {
        String[] lines = lines(c.content());
        for (int i = 0; i < lines.length; i++) {
            byLine.putIfAbsent(c.startLine() + i, lines[i]);
        }
    }

    private static Double minOrNull(Double x, Double y) {
        if (x == null) {
            return y;
        }
        if (y == null) {
            return x;
        }
        return Math.min(x, y);
    }

    private static Collection<String> files(List<Excerpt> excerpts) {
        Set<String> out = new LinkedHashSet<>();
        for (Excerpt e : excerpts) {
            if (e.chunk().filePath() != null) {
                out.add(e.chunk().filePath());
            }
        }
        return out;
    }

    /**
     * Files the question names: its file name ({@code pom.xml}, {@code OwnerController.java}, case-insensitive,
     * whole word), or the class it declares ({@code OwnerController}, case-sensitive, whole word, or as the first
     * part of an identifier such as {@code OwnerController.processFindForm}).
     */
    static Set<String> namedFiles(String question, Collection<String> files) {
        if (question == null || question.isBlank() || files.isEmpty()) {
            return Set.of();
        }
        Set<String> symbols = new HashSet<>(QuestionIdentifiers.parse(question).symbols());
        String lower = question.toLowerCase(Locale.ROOT);
        Set<String> out = new HashSet<>();
        for (String file : files) {
            String base = file.substring(file.lastIndexOf('/') + 1);
            int dot = base.indexOf('.');
            String stem = dot > 0 ? base.substring(0, dot) : base;
            if (stem.isEmpty()) {
                continue;
            }
            if (wholeWord(lower, base.toLowerCase(Locale.ROOT))) {
                out.add(file);
                continue;
            }
            // a class-like stem (has a capital) named as a whole word; "application" (application.yml) is just a word
            if (stem.length() >= 3 && !stem.equals(stem.toLowerCase(Locale.ROOT)) && wholeWord(question, stem)) {
                out.add(file);
                continue;
            }
            for (String s : symbols) {
                if (s.equals(stem) || s.startsWith(stem + ".")) {
                    out.add(file);
                    break;
                }
            }
        }
        return out;
    }

    private static boolean wholeWord(String haystack, String word) {
        return Pattern.compile("(?<![\\w$])" + Pattern.quote(word) + "(?![\\w$])").matcher(haystack).find();
    }
}
