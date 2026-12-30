package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.guard.OutputGuard.RiskFlag;
import io.github.syedayan990.codesentinel.guard.TaintLabel;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The proposal is based on repository text that tried to instruct the model, or the proposed text
 * itself carries risks (external links, images, @mentions, instruction-like text, invisible characters).
 *
 * <p>Rendered as HTTP 409 with {@code taintLabels} and {@code riskFlags}. The human must read the
 * proposal and send APPROVE again with {@code "acknowledgeRisks": true}.
 *
 * <p>This exception does not change the approval state or create an outbox action.
 */
public class RiskAcknowledgementRequiredException extends ApiException {

    public static final String CODE = "RISK_ACKNOWLEDGEMENT_REQUIRED";

    private final List<String> taintLabels;
    private final List<String> riskFlags;

    public RiskAcknowledgementRequiredException(
            Set<TaintLabel> taint,
            Set<RiskFlag> flags
    ) {
        super(
                HttpStatus.CONFLICT,
                CODE,
                "This proposal is based on suspicious repository content or contains "
                        + "risky text. Review it, then approve with \"acknowledgeRisks\": true."
        );

        Objects.requireNonNull(taint, "taint labels must not be null");
        Objects.requireNonNull(flags, "risk flags must not be null");

        this.taintLabels = taint.stream()
                .map(Enum::name)
                .sorted()
                .toList();

        this.riskFlags = flags.stream()
                .map(Enum::name)
                .sorted()
                .toList();
    }

    public List<String> getTaintLabels() {
        return taintLabels;
    }

    public List<String> getRiskFlags() {
        return riskFlags;
    }
}