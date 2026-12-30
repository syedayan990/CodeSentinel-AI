package io.github.syedayan990.codesentinel.rag.trace;

/** Why a usage record does or does not carry token counts. Never implies zero. */
public enum UsageStatus {
    /** The provider reported the required counts. */
    REPORTED,
    /** The call happened but no usage arrived (null usage, cancelled or timed-out stream). */
    MISSING,
    /** Spring AI returned its "no usage" placeholder (EmptyUsage / all zeros). */
    EMPTY_USAGE,
    /** No provider call of this kind happened (for example the not-found gate stopped the request). */
    NOT_APPLICABLE
}
