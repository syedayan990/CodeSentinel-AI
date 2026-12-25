package in.CodeSentinel.CodeSentinel_AI.action;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Part 8 Step 10: the exact payload a human approves (offline). */
class ActionDraftTest {

    private static final UUID ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Test
    void bodyGetsFooterAndHiddenMarker() {
        ActionDraft d = ActionDraft.of(ID, ActionType.CREATE_ISSUE, "  Null check missing  ", null,
                "\n  The handler dereferences `user` before checking it.  \n");

        assertThat(d.title()).isEqualTo("Null check missing");
        assertThat(ActionDraft.marker(ID)).isEqualTo("<!-- codesentinel-approval:" + ID + " -->");
        assertThat(d.body()).isEqualTo("The handler dereferences `user` before checking it."
                + ActionDraft.FOOTER + ActionDraft.marker(ID));
        assertThat(d.body()).startsWith("The handler").endsWith(" -->");
        assertThat(ActionDraft.FOOTER).contains("approved by a human");

        ActionDraft c = ActionDraft.of(ID, ActionType.COMMENT_ON_PR, null, 7, "Looks risky.");
        assertThat(c.title()).isNull();
        assertThat(c.prNumber()).isEqualTo(7);
        assertThat(c.body()).isEqualTo("Looks risky." + ActionDraft.FOOTER + ActionDraft.marker(ID));
    }

    @Test
    void hashIsStableAndChangesWithEveryField() throws Exception {
        ActionDraft d = ActionDraft.of(ID, ActionType.CREATE_ISSUE, "Title", null, "Body");
        String h = d.sha256();

        assertThat(h).matches("[0-9a-f]{64}");
        assertThat(ActionDraft.of(ID, ActionType.CREATE_ISSUE, "Title", null, "Body").sha256()).isEqualTo(h);
        assertThat(ActionDraft.sha256(d.type(), d.title(), d.prNumber(), d.body())).isEqualTo(h);

        // canonical form: TYPE NUL title NUL pr NUL body, UTF-8, SHA-256 hex
        String canonical = "CREATE_ISSUE\u0000Title\u0000\u0000" + d.body();
        String expected = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        assertThat(h).isEqualTo(expected);

        assertThat(ActionDraft.sha256(ActionType.CREATE_ISSUE, "Title2", null, d.body())).isNotEqualTo(h);
        assertThat(ActionDraft.sha256(ActionType.CREATE_ISSUE, "Title", null, d.body() + " ")).isNotEqualTo(h);
        assertThat(ActionDraft.sha256(ActionType.COMMENT_ON_PR, "Title", null, d.body())).isNotEqualTo(h);
        assertThat(ActionDraft.sha256(ActionType.COMMENT_ON_PR, null, 7, "b"))
                .isNotEqualTo(ActionDraft.sha256(ActionType.COMMENT_ON_PR, null, 8, "b"));
        // a different approval id changes the marker, hence the body, hence the hash
        assertThat(ActionDraft.of(UUID.randomUUID(), ActionType.CREATE_ISSUE, "Title", null, "Body").sha256())
                .isNotEqualTo(h);

        // NUL separators keep field boundaries: moving text between fields changes the hash
        assertThat(ActionDraft.sha256(ActionType.CREATE_ISSUE, "ab", null, "c"))
                .isNotEqualTo(ActionDraft.sha256(ActionType.CREATE_ISSUE, "a", null, "bc"));
        assertThat(ActionDraft.sha256(ActionType.COMMENT_ON_PR, null, 1, "2x"))
                .isNotEqualTo(ActionDraft.sha256(ActionType.COMMENT_ON_PR, null, 12, "x"));
        // a NUL inside a field could forge a boundary, so it is refused
        assertThatThrownBy(() -> ActionDraft.sha256(ActionType.CREATE_ISSUE, "a\u0000", null, "c"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActionDraft.sha256(ActionType.CREATE_ISSUE, "a", null, "\u0000c"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shapeIsEnforced() {
        String suffix = ActionDraft.FOOTER + ActionDraft.marker(ID);

        // valid shapes through the canonical constructor
        assertThat(new ActionDraft(ID, ActionType.CREATE_ISSUE, "T", null, "b" + suffix).title()).isEqualTo("T");
        assertThat(new ActionDraft(ID, ActionType.COMMENT_ON_PR, null, 3, "b" + suffix).prNumber()).isEqualTo(3);

        // an issue needs a title and no PR number
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.CREATE_ISSUE, null, null, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.CREATE_ISSUE, "   ", null, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.CREATE_ISSUE, "T", 3, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        // a PR comment needs a positive PR number and no title
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.COMMENT_ON_PR, "T", 3, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.COMMENT_ON_PR, null, null, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.COMMENT_ON_PR, null, 0, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        // body: required, no NUL, must carry this approval's footer and marker and real content
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.CREATE_ISSUE, "T", null, "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.CREATE_ISSUE, "T", null, "a\u0000b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActionDraft.of(ID, ActionType.CREATE_ISSUE, "T\u0000", null, "b"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ActionDraft(ID, ActionType.CREATE_ISSUE, "T", null, "no footer"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ActionDraft(ID, ActionType.CREATE_ISSUE, "T", null,
                "b" + ActionDraft.FOOTER + ActionDraft.marker(UUID.randomUUID())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ActionDraft(ID, ActionType.CREATE_ISSUE, "T", null, "  " + suffix))
                .isInstanceOf(IllegalArgumentException.class);
        // required fields
        assertThatThrownBy(() -> ActionDraft.of(null, ActionType.CREATE_ISSUE, "T", null, "b"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ActionDraft.of(ID, null, "T", null, "b")).isInstanceOf(NullPointerException.class);
    }

    @Test
    void toStringNeverPrintsTheBody() {
        ActionDraft d = ActionDraft.of(ID, ActionType.CREATE_ISSUE, "SecretTitleText", null, "VeryPrivateBodyText");
        String s = d.toString();

        assertThat(s).doesNotContain("VeryPrivateBodyText", "SecretTitleText", "codesentinel-approval:", "Drafted by");
        assertThat(s).contains(ID.toString(), "CREATE_ISSUE", "bodyChars=" + d.body().length());
    }
}
