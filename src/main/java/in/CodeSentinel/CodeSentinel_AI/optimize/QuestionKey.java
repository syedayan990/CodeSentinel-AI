package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.rag.QuestionIdentifiers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Part 10 Phase 1: keys for the (later) answer cache. A pure, deterministic utility: nothing here stores, logs or
 * returns the question text; only lower-case hex SHA-256 hashes leave this class (the format V9's
 * {@code answer_cache.question_hash} / {@code guard_hash} constraints require).
 *
 * <ul>
 *   <li>{@link #exactHash}: the question after Unicode NFKC, lower case, collapsed whitespace and without
 *       surrounding quotes / trailing punctuation, so "UserService kahan hai?" and "userservice  kahan hai" share
 *       one key.</li>
 *   <li>{@link #guardHash}: what MUST be equal for a similar-wording (semantic) hit: the code identifiers, numbers
 *       and polarity words of the question. "max length of a pet name" and "min length of a pet name" embed very
 *       close together but have different guards, so one never answers the other.</li>
 * </ul>
 *
 * <p>A null question, or one that is empty after normalization (blank, or only quotes and punctuation), has no key:
 * both hashes throw {@link IllegalArgumentException} (without echoing the input), so such questions can never share
 * one cache entry. Callers check the question before this (the chat API rejects blank questions).
 */
public final class QuestionKey {

    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern EDGE_PUNCT = Pattern.compile("^[\\s\"'`]+|[\\s\"'`?.!]+$");
    private static final Pattern NUMBER = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\b");
    private static final Pattern WORD = Pattern.compile("[a-z]+(?:'t)?");

    /**
     * Words that flip or narrow the meaning of an otherwise identical question, as inflection -> base form
     * ("allow", "allows", "allowed" are one guard token). Question words (where, which, how, kahan, ...) are
     * deliberately NOT here: paraphrases change them all the time.
     */
    static final Map<String, String> POLARITY = polarityForms();

    private static Map<String, String> polarityForms() {
        Map<String, String> m = new HashMap<>();
        for (String base : List.of("add", "remove", "delete", "create", "update", "insert", "allow", "disallow",
                "enable", "disable", "open", "close", "start", "end", "fail", "pass", "read", "write", "get", "set",
                "error", "accept", "reject", "include", "exclude", "lock", "unlock", "save", "load")) {
            for (String form : List.of(base, base + "s", base + "es", base + "d", base + "ed", base + "ing",
                    base.endsWith("e") ? base.substring(0, base.length() - 1) + "ing" : base + "ing")) {
                m.put(form, base);
            }
        }
        m.put("failure", "fail");
        m.put("failures", "fail");
        m.put("errors", "error");
        for (String w : List.of("min", "minimum", "least", "smallest", "lowest")) {
            m.put(w, "min");
        }
        for (String w : List.of("max", "maximum", "most", "largest", "highest")) {
            m.put(w, "max");
        }
        for (String w : List.of("not", "no", "never", "nahi", "nahin", "without", "cannot", "can't", "isn't",
                "doesn't", "don't")) {
            m.put(w, "not");
        }
        for (String w : List.of("first", "last", "before", "after", "public", "private", "true", "false", "null",
                "empty", "valid", "invalid", "success", "inside", "outside", "all", "any", "single", "multiple",
                "one", "many")) {
            m.put(w, w);
        }
        for (String w : List.of("except", "excluding", "unless", "only")) {
            m.put(w, w.equals("excluding") ? "except" : w);
        }
        return Map.copyOf(m);
    }

    /**
     * Part 10: roles and parties ("admin" vs "user", "caller" vs "callee", "parent" vs "child"): a question about one
     * never answers a question about the other. Plural forms map to the singular.
     */
    static final Map<String, String> ROLES = roleForms();

    private static Map<String, String> roleForms() {
        Map<String, String> m = new HashMap<>();
        for (String r : List.of("admin", "user", "owner", "guest", "manager", "moderator", "client", "server", "caller",
                "callee", "parent", "child", "source", "target", "sender", "receiver", "input", "output", "request",
                "response", "producer", "consumer", "superclass", "subclass", "interface", "implementation",
                "anonymous", "authenticated", "unauthenticated")) {
            m.put(r, r);
            m.put(r.endsWith("s") ? r + "es" : r + "s", r);
        }
        m.put("administrator", "admin");
        m.put("administrators", "admin");
        m.put("children", "child");
        m.put("recipient", "receiver");
        m.put("recipients", "receiver");
        m.put("callers", "caller");
        m.put("callees", "callee");
        return Map.copyOf(m);
    }

    /**
     * Part 10: relations whose direction matters ("who calls X" vs "what does X call", "A extends B" vs "B extends
     * A"), as inflection -> base. Together with {@link #DIRECTIONS} they make the guard order-sensitive.
     */
    static final Map<String, String> RELATIONS = relationForms();

    private static Map<String, String> relationForms() {
        Map<String, String> m = new HashMap<>();
        for (String base : List.of("call", "invoke", "use", "extend", "implement", "inherit", "override", "depend",
                "import", "reference", "return", "throw", "catch", "instantiate", "inject", "wrap", "delegate",
                "convert", "map", "send", "receive", "publish", "subscribe", "trigger", "contain", "belong", "own",
                "handle", "validate", "parse", "serialize", "deserialize", "encrypt", "decrypt", "encode", "decode")) {
            String stem = base.endsWith("e") ? base.substring(0, base.length() - 1) : base;
            for (String form : List.of(base, base + "s", base + "es", base + "d", base + "ed", stem + "ed",
                    stem + "ing", base + "ing", base + "er", base + "ers")) {
                m.putIfAbsent(form, base);
            }
        }
        m.put("threw", "throw");
        m.put("thrown", "throw");
        m.put("caught", "catch");
        m.put("sent", "send");
        m.put("calls", "call");
        m.put("called", "call");
        m.put("calling", "call");
        m.put("mapped", "map");
        m.put("mapping", "map");
        // the role words win over "<verb>er" forms (caller / owner / user are roles, not the relation)
        for (String roleWord : List.of("caller", "callers", "owner", "owners", "user", "users", "sender", "senders",
                "receiver", "receivers", "consumer", "consumers", "producer", "producers")) {
            m.remove(roleWord);
        }
        return Map.copyOf(m);
    }

    /** Part 10: direction words that flip who acts on whom ("called BY X", "convert A TO B", "FROM"). */
    static final Set<String> DIRECTIONS = Set.of("to", "from", "by", "into", "via", "onto");

    private static final Pattern GUARD_WORD = Pattern.compile("[a-z_$][\\w$]*(?:[.#][a-z_$][\\w$]*)*(?:'t)?|\\d+(?:\\.\\d+)?");

    /**
     * Part 10: phrases that only look like guard words. "according to PetValidator" names a source, not a
     * direction, so its "to" must not become {@code dir:to}.
     */
    private static final Pattern NOT_A_DIRECTION = Pattern.compile("\\baccording to\\b");

    /**
     * Part 10: qualifiers whose position relative to a single, once-mentioned anchor carries no meaning
     * ("maximum length ... PetValidator" = "PetValidator ... at most"). Every other token (scope, ordinal, temporal,
     * containment, action verbs, relations, directions and any future token) is order-sensitive: fail closed.
     */
    static final Set<String> FREE_QUALIFIERS = Set.of("w:max", "w:min", "w:all", "w:any", "w:valid", "w:invalid",
            "w:success", "w:error", "w:true", "w:false", "w:null", "w:empty", "w:public", "w:private", "w:single",
            "w:multiple", "w:one", "w:many");

    private QuestionKey() {
    }

    /** NFKC, lower case (Locale.ROOT), whitespace collapsed, surrounding quotes and trailing ?.! removed. */
    static String normalize(String question) {
        String s = Normalizer.normalize(question == null ? "" : question, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        s = SPACES.matcher(s).replaceAll(" ");
        return EDGE_PUNCT.matcher(s).replaceAll("");
    }

    /** SHA-256 (64 lower-case hex) of the normalized question. */
    public static String exactHash(String question) {
        return sha256(requireKeyable(question));
    }

    /** The normalized question without phrases that only look like guard words (see {@link #NOT_A_DIRECTION}). */
    private static String guardText(String question) {
        return NOT_A_DIRECTION.matcher(normalize(question)).replaceAll(" ");
    }

    private static boolean isAnchor(String token) {
        return token.startsWith("id:") || token.startsWith("r:");
    }

    /**
     * SHA-256 (64 lower-case hex) of the question's guard: the sorted guard tokens plus (Part 10) the ORDER in which
     * they occur, so a semantic hit needs the same identifiers, numbers, polarity, roles and relations in the same
     * direction.
     *
     * <p>One exception: when the sequence holds exactly ONE anchor occurrence (an {@code id:} or {@code r:} token,
     * counted per occurrence) and every other token is a number or a {@link #FREE_QUALIFIERS free qualifier}, the
     * anchor's position is left out of the order, so "maximum length ... according to PetValidator" and "According to
     * PetValidator ... at most" share a guard. The order of the remaining tokens is still kept (max before min, 3
     * before 30). A repeated anchor, a second anchor, or any other token (not, except, only, before, first, inside,
     * an action verb, a relation, a direction, or a token added later) keeps the complete order. Reordered
     * paraphrases outside that exception still miss; a miss only costs a normal answer, a false hit would serve a
     * wrong one.
     */
    public static String guardHash(String question) {
        requireKeyable(question);
        Set<String> tokens = guardTokens(question);
        List<String> sequence = new ArrayList<>(guardSequence(question));
        long anchorOccurrences = sequence.stream().filter(QuestionKey::isAnchor).count();
        boolean positionFree = sequence.stream()
                .allMatch(t -> isAnchor(t) || t.startsWith("n:") || FREE_QUALIFIERS.contains(t));
        if (anchorOccurrences == 1 && positionFree) {
            sequence.removeIf(QuestionKey::isAnchor);       // the one anchor's position carries no meaning
        }
        String guard = String.join("|", tokens);
        if (sequence.size() >= 2) {
            guard = guard + "#seq:" + String.join(">", sequence);
        }
        return sha256(guard);
    }

    /**
     * Part 10: whether a question may be matched by meaning (semantic cache) at all: it must name at least one code
     * identifier. Questions without one ("how does login work" vs "how does logout work") embed close together but
     * have no identifier that the guard can compare, so they only ever use the exact cache.
     */
    public static boolean semanticEligible(String question) {
        return question != null && !normalize(question).isEmpty()
                && !QuestionIdentifiers.parse(question).symbols().isEmpty();
    }

    /**
     * Guard-relevant words in question order: identifiers ({@code id:}), numbers ({@code n:}), polarity ({@code w:}),
     * roles ({@code r:}), relations ({@code rel:}) and direction words ({@code dir:}).
     */
    static List<String> guardSequence(String question) {
        List<String> out = new java.util.ArrayList<>();
        if (question == null) {
            return out;
        }
        Set<String> identifiers = new java.util.HashSet<>();
        for (String symbol : QuestionIdentifiers.parse(question).symbols()) {
            identifiers.add(symbol.toLowerCase(Locale.ROOT));
        }
        Matcher m = GUARD_WORD.matcher(guardText(question));
        while (m.find()) {
            String word = m.group();
            String token = classify(word, identifiers);
            if (token == null && word.contains(".")) {
                // "OwnerController.save" -> its parts may be identifiers on their own
                for (String part : word.split("[.#]")) {
                    String t = classify(part, identifiers);
                    if (t != null) {
                        out.add(t);
                    }
                }
            } else if (token != null) {
                out.add(token);
            }
        }
        return out;
    }

    private static String classify(String word, Set<String> identifiers) {
        if (identifiers.contains(word)) {
            return "id:" + word;
        }
        if (Character.isDigit(word.charAt(0))) {
            return "n:" + word;
        }
        if (ROLES.containsKey(word)) {
            return "r:" + ROLES.get(word);
        }
        if (RELATIONS.containsKey(word)) {
            return "rel:" + RELATIONS.get(word);
        }
        if (POLARITY.containsKey(word)) {
            return "w:" + POLARITY.get(word);
        }
        if (DIRECTIONS.contains(word)) {
            return "dir:" + word;
        }
        return null;
    }

    /** Sorted guard tokens: {@code id:<symbol>}, {@code n:<number>}, {@code w:<polarity base>}. Empty for null. */
    static Set<String> guardTokens(String question) {
        Set<String> out = new TreeSet<>();
        if (question == null) {
            return out;
        }
        for (String symbol : QuestionIdentifiers.parse(question).symbols()) {
            out.add("id:" + symbol.toLowerCase(Locale.ROOT));
        }
        String n = guardText(question);
        Matcher num = NUMBER.matcher(n);
        while (num.find()) {
            out.add("n:" + num.group());
        }
        Matcher w = WORD.matcher(n);
        while (w.find()) {
            String word = w.group();
            String base = POLARITY.get(word);
            if (base != null) {
                out.add("w:" + base);
            }
            if (ROLES.containsKey(word)) {
                out.add("r:" + ROLES.get(word));
            }
            if (RELATIONS.containsKey(word)) {
                out.add("rel:" + RELATIONS.get(word));
            }
            if (DIRECTIONS.contains(word)) {
                out.add("dir:" + word);
            }
        }
        return out;
    }

    private static String requireKeyable(String question) {
        String normalized = normalize(question);
        if (normalized.isEmpty()) {
            // never echo the input: it is user text
            throw new IllegalArgumentException("A question key needs a non-blank question.");
        }
        return normalized;
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
