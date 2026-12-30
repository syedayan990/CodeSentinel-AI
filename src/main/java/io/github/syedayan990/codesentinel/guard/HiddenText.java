package io.github.syedayan990.codesentinel.guard;

/**
 * Invisible Unicode that can carry instructions a human reviewer cannot see.
 *
 * <ul>
 *   <li>Tag characters U+E0000..U+E007F ("ASCII smuggling": each mirrors an ASCII letter, rendered as
 *       nothing, but read by language models);</li>
 *   <li>bidirectional controls U+061C, U+200E..U+200F, U+202A..U+202E and U+2066..U+2069
 *       (reorder what is displayed);</li>
 *   <li>zero-width and invisible formatting: U+200B..U+200D, U+2060, U+FEFF, U+00AD
 *       (split words so keyword filters miss them).</li>
 * </ul>
 */
public final class HiddenText {

    public static final String REMOVED_MARKER = "[hidden text removed]";

    private HiddenText() {
    }

    /**
     * True for a tag character or a bidi control: never legitimate in a question, goal or issue.
     */
    public static boolean containsDangerous(String s) {
        if (s == null) {
            return false;
        }

        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);

            if (isTag(cp) || isBidi(cp)) {
                return true;
            }

            i += Character.charCount(cp);
        }

        return false;
    }

    /**
     * True when any invisible character listed above is present.
     */
    public static boolean containsAny(String s) {
        if (s == null) {
            return false;
        }

        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);

            if (isTag(cp) || isBidi(cp) || isZeroWidth(cp)) {
                return true;
            }

            i += Character.charCount(cp);
        }

        return false;
    }

    /**
     * Removes zero-width and bidi formatting characters for keyword matching.
     */
    public static String withoutZeroWidth(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }

        StringBuilder out = new StringBuilder(s.length());

        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);

            if (!isZeroWidth(cp) && !isBidi(cp)) {
                out.appendCodePoint(cp);
            }

            i += Character.charCount(cp);
        }

        return out.toString();
    }

    /**
     * Repository text for a model: each run of tag characters becomes {@link #REMOVED_MARKER} (so the model
     * and a reviewer can see something was there), bidi controls and zero-width characters are dropped.
     */
    public static String strip(String s) {
        if (s == null || !containsAny(s)) {
            return s;
        }

        StringBuilder out = new StringBuilder(s.length());
        boolean inTagRun = false;

        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);

            if (isTag(cp)) {
                if (!inTagRun) {
                    out.append(REMOVED_MARKER);
                    inTagRun = true;
                }
                continue;
            }

            if (isBidi(cp) || isZeroWidth(cp)) {
                continue;
            }

            inTagRun = false;
            out.appendCodePoint(cp);
        }

        return out.toString();
    }

    static boolean isTag(int cp) {
        return cp >= 0xE0000 && cp <= 0xE007F;
    }

    static boolean isBidi(int cp) {
        return cp == 0x061C
                || cp >= 0x200E && cp <= 0x200F
                || cp >= 0x202A && cp <= 0x202E
                || cp >= 0x2066 && cp <= 0x2069;
    }

    static boolean isZeroWidth(int cp) {
        return cp >= 0x200B && cp <= 0x200D
                || cp == 0x2060
                || cp == 0xFEFF
                || cp == 0x00AD;
    }
}