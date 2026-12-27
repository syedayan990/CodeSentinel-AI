package in.CodeSentinel.CodeSentinel_AI.rag;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Deterministic detection (English and Hinglish) of an OVERVIEW question: one about the repository as a whole
 * (purpose, architecture, structure, overall flow, tech stack, dependencies, database, endpoints list, setup)
 * rather than about one named piece of code. No model call, no I/O.
 *
 * <p>An overview question gets the repository map and the key README / application / build / config excerpts
 * ({@link HybridRetriever}), and is never stopped by the not-found gate when the repository has chunks
 * ({@link NotFoundGate.Reason#OVERVIEW}). A question that names a code identifier (for example
 * {@code PetValidator} or {@code processFindForm}) is never an overview question: it is about that code.
 */
public final class QuestionIntent {

    /** What "the whole thing" is called. */
    private static final String SUBJECT =
            "(?:repo|repository|project|codebase|code base|app|application|system|software|source code|code)";

    private static final List<Pattern> OVERVIEW = List.of(
            // explain / describe / summarize this repo, give an overview of the codebase
            Pattern.compile("\\b(?:explain|describe|summari[sz]e|walk me through|tell me about|overview of|summary of)"
                    + "\\s+(?:me\\s+)?(?:this|the|your|my|ye|yeh|is|iss)\\s+" + SUBJECT + "\\b"),
            // what does this project do / what is this repo about / what is this app for
            // ("... for" only at the end: "what is this app for?", never "what does the app have for caching?")
            Pattern.compile("\\bwhat (?:does|is|'s) (?:this|the) " + SUBJECT
                    + "(?: \\w+){0,2} (?:(?:do|doing|about)\\b|for\\W*$)"),
            Pattern.compile("^what (?:is|'s) (?:this|the) " + SUBJECT + "\\W*$"),
            // how does this app work / how is the project structured
            Pattern.compile("\\bhow (?:does|is|do) (?:this|the) " + SUBJECT
                    + " (?:work|built|structured|organi[sz]ed|laid out|run)\\b"),
            // overview-only vocabulary
            Pattern.compile("\\b(?:overview|summary|summari[sz]e|architecture|architectural|high[- ]level"
                    + "|tech(?:nology)? stack|techstack|folder structure|project structure|code structure"
                    + "|directory structure|package structure|module structure|codebase structure"
                    + "|dependencies|dependency list|third[- ]party libraries|entry point)\\b"),
            // the database / frameworks / libraries in use
            Pattern.compile("\\b(?:which|what)\\s+(?:database|databases|db|frameworks?|libraries|technologies"
                    + "|build tool|language|languages)\\b"),
            Pattern.compile("\\bkaun(?:sa|si|se|sii)?\\s+(?:sa\\s+|si\\s+|se\\s+)?(?:database|db|frameworks?|libraries"
                    + "|library|technology|technologies|tech|language|build tool)\\b"),
            Pattern.compile("\\b(?:database|db)\\s+kaun(?:sa|si)?\\b"),
            // the list of endpoints / routes / APIs
            Pattern.compile("\\b(?:endpoints|routes|apis)\\b"),
            // setup / running it
            Pattern.compile("\\b(?:setup|set up|installation|install steps|getting started|how to run|how do i run"
                    + "|run (?:it|this|the project|this project|the app) locally)\\b"),
            // the overall flow, not one feature's flow
            Pattern.compile("\\b(?:overall|whole|complete|end[- ]to[- ]end|full|entire|project|app|application"
                    + "|system|request)\\s+(?:ka\\s+)?flow\\b"),
            Pattern.compile("\\bflow of (?:the|this) " + SUBJECT + "\\b"),
            // Hinglish: project kya karta hai, ye app kya karti hai
            Pattern.compile("\\b" + SUBJECT + "\\s+(?:kya|kia)\\s+(?:karta|karti|karte|krta|krti)\\s*(?:hai|h|he)?\\b"),
            // Hinglish: is repo ko samjhao, iss project ko explain karo, is project ke bare me batao
            Pattern.compile("\\b(?:is|iss|ye|yeh|pura|poora|puri|poori)\\s+" + SUBJECT
                    + "\\s+(?:ko\\s+|ke\\s+bare\\s+(?:me|mein|main)\\s+)?(?:samjhao|samjha|samjhaao|explain|batao|bata)\\b"),
            Pattern.compile("\\b" + SUBJECT + "\\s+(?:ke|ka)\\s+bare\\s+(?:me|mein|main)\\b"),
            // Hinglish: ye project kaise kaam karta hai (the whole project, not one feature)
            Pattern.compile("\\b(?:ye|yeh|is|iss|" + SUBJECT + ")\\s+(?:\\w+\\s+){0,2}kaise\\s+kaam\\s+(?:karta|karti|karte|krta)\\b"),
            // whole / entire / poora repository
            Pattern.compile("\\b(?:whole|entire|pura|poora|puri|poori)\\s+" + SUBJECT + "\\b"),
            // Phase H: what is in / inside this repo, what does this project contain. The whole question must be
            // this ("what is in the app config" or "what does the app have for caching" stay specific).
            Pattern.compile("^(?:so |ok |okay |and )?what(?: all)?(?: is|'s| exactly is| all is) (?:in|inside|there in)"
                    + " (?:this|the|your|my) " + SUBJECT + "(?: exactly)?\\W*$"),
            Pattern.compile("^(?:so |and )?what (?:does|do) (?:this|the|your|my) " + SUBJECT
                    + " (?:contain|have|include|consist of)\\W*$"),
            // Hinglish: is repo me kya hai, iss project mein kya kya hai, ye app me kya hai
            Pattern.compile("^(?:is|iss|ye|yeh|this|pure|poore) " + SUBJECT
                    + " (?:me|mein|mai|main|ke andar) (?:kya )?kya (?:hai|h|he|hain|hota hai)\\W*$"),
            // Hinglish, the whole question only: isme kya hai, isme kya kya hai
            Pattern.compile("^(?:isme|ismein|ismai|is me|is mein) (?:kya )?kya (?:hai|h|he|hain)\\W*$")
    );

    private static final Pattern SPACES = Pattern.compile("\\s+");

    // ------------------------------------------------------------------ Phase H: answer shape by question type

    /**
     * The shape the answer should take (Phase H). Decides presentation only: {@link #isOverview} alone still decides
     * overview retrieval and the not-found gate's overview reason.
     */
    public enum Type { OVERVIEW, FLOW, WHY, LIST, LOOKUP, GENERAL }

    /** Asking for ordered steps / how something works. */
    private static final List<Pattern> FLOW = List.of(
            Pattern.compile("\\bhow (?:does|do|is|are|did|will)\\b.*\\b(?:work|works|working|handled|processed"
                    + "|happen|happens|flow|flows|travel|travels|go|goes|get|gets|reach|reaches|call|calls|run|runs)\\b"),
            Pattern.compile("\\bkaise\\s+(?:\\w+\\s+){0,2}(?:kaam|kam|work|jaati|jaata|jati|jata|jaate|hota|hoti|hote"
                    + "|chalta|chalti|pahunchta|pahunchti|handle|process|banta|banti|aata|aati|milta|milti|karta|karti)\\b"),
            Pattern.compile("\\bflows?\\b"),
            Pattern.compile("\\bstep[- ]by[- ]step\\b|\\bsteps\\b|\\bsequence\\b|\\blifecycle\\b|\\blife cycle\\b"),
            Pattern.compile("\\bwhat happens (?:when|if|after|before)\\b"),
            Pattern.compile("\\bkya hota hai jab\\b|\\bjab\\b.*\\btab\\b")
    );

    /** Asking for a reason or purpose. */
    private static final List<Pattern> WHY = List.of(
            Pattern.compile("\\bwhy\\b"),
            Pattern.compile("\\b(?:kyu|kyun|kyon|kyoun|kiu)\\b"),
            Pattern.compile("\\b(?:purpose|reason|motivation|benefit|advantage)s? (?:of|for|behind)\\b"),
            Pattern.compile("\\bwhat (?:is|are|'s) (?:\\w+ ){0,4}(?:used for|needed for|for)\\W*$"),
            Pattern.compile("\\b(?:ka|ki|ke|se) kya (?:fayda|faida|fayada|labh|use|matlab)\\b"),
            Pattern.compile("\\b(?:fayda|faida|kis liye|kisliye|kis lie)\\b")
    );

    /** Asking for a list / count. Also the list vocabulary that turns an overview question into a LIST shape. */
    private static final List<Pattern> LIST = List.of(
            Pattern.compile("\\bkaun\\s*kaun\\b|\\bkon\\s*kon\\b"),
            Pattern.compile("\\b(?:kaunse|kaun se|konse|kon se|kaunsi|kaun si)\\b.*\\b(?:hai|hain|he|h)\\b"),
            Pattern.compile("\\blist\\b|\\benumerate\\b"),
            Pattern.compile("\\b(?:kitne|kitni|kitna|how many|count of|number of)\\b"),
            Pattern.compile("\\b(?:which|what)\\s+(?:all\\s+)?(?:\\w+\\s+)?(?:endpoints|routes|apis|services|dependencies"
                    + "|controllers|entities|tables|modules|containers|topics|classes|methods|tests|libraries|plugins"
                    + "|environment variables|env vars|ports|profiles|jobs|queues)\\b"),
            Pattern.compile("\\ball (?:the )?(?:endpoints|routes|apis|services|dependencies|controllers|entities|tables"
                    + "|modules|containers|topics|classes|libraries|plugins|ports)\\b")
    );

    /** List vocabulary: an overview question containing it is shaped as a LIST (approved Phase H decision 1). */
    private static final Pattern LIST_VOCABULARY = Pattern.compile(
            "\\b(?:endpoints|routes|apis|dependencies|dependency list|services|kaun\\s*kaun|kon\\s*kon|list|kitne|kitni)\\b");

    /** Asking where something is. */
    private static final List<Pattern> LOOKUP = List.of(
            Pattern.compile("\\bwhere\\b"),
            Pattern.compile("\\b(?:kahan|kahaan|kaha|kidhar|kaha pe|kahan pe)\\b"),
            Pattern.compile("\\b(?:which|what|kis|kaunsi|konsi)\\s+(?:file|files|class|folder|directory|package|module)\\b"),
            Pattern.compile("^(?:find|locate)\\b|\\blocation of\\b")
    );

    /** Hinglish marker words (Roman-script Hindi); one is enough. */
    private static final Pattern HINGLISH = Pattern.compile(
            "\\b(?:hai|hain|kya|kia|kaise|kese|kyu|kyun|kyon|kahan|kahaan|kidhar|kaun|kaunsa|kaunse|kaunsi|konsa|konse"
                    + "|kitne|kitni|batao|bata|samjhao|samjha|karta|karti|karte|krta|krti|hota|hoti|hote|isme|ismein"
                    + "|iska|iski|iske|mein|nahi|nahin|agar|agr|jaati|jaata|jati|jata|wala|wali|kar|karo|kro|liye"
                    + "|kyunki|ye|yeh|aur|bhi|tak|se|ko|ka|ki|ke)\\b");

    /**
     * The answer-shape type, by priority OVERVIEW > FLOW > WHY > LIST > LOOKUP > GENERAL, deterministic, English and
     * Hinglish. Two documented refinements of the overview rank (presentation only; retrieval keeps
     * {@link #isOverview}): an overview question with list vocabulary is a LIST, and one whose overview wording is a
     * flow ("request flow", "end-to-end flow") is a FLOW.
     */
    public static Type type(String question) {
        if (question == null || question.isBlank()) {
            return Type.GENERAL;
        }
        String q = normalize(question);
        if (isOverview(question)) {
            if (LIST_VOCABULARY.matcher(q).find()) {
                return Type.LIST;
            }
            if (q.matches(".*\\bflows?\\b.*")) {
                return Type.FLOW;
            }
            return Type.OVERVIEW;
        }
        if (any(FLOW, q)) {
            return Type.FLOW;
        }
        if (any(WHY, q)) {
            return Type.WHY;
        }
        if (any(LIST, q)) {
            return Type.LIST;
        }
        if (any(LOOKUP, q)) {
            return Type.LOOKUP;
        }
        return Type.GENERAL;
    }

    /** True when the question has a Hinglish marker word (used for the language of follow-up suggestions). */
    public static boolean isHinglish(String question) {
        return question != null && HINGLISH.matcher(normalize(question)).find();
    }

    private static boolean any(List<Pattern> patterns, String q) {
        for (Pattern p : patterns) {
            if (p.matcher(q).find()) {
                return true;
            }
        }
        return false;
    }

    private QuestionIntent() {
    }

    /** True when the question is about the repository as a whole (see the class comment). */
    public static boolean isOverview(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        // A named piece of code makes it a specific question, whatever words surround it.
        if (!QuestionIdentifiers.parse(question).symbols().isEmpty()) {
            return false;
        }
        String q = normalize(question);
        for (Pattern p : OVERVIEW) {
            if (p.matcher(q).find()) {
                return true;
            }
        }
        return false;
    }

    static String normalize(String question) {
        String s = Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replace('’', '\'');
        return SPACES.matcher(s).replaceAll(" ").strip();
    }
}
