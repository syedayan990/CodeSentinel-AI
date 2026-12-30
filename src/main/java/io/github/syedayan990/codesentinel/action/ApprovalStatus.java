package io.github.syedayan990.codesentinel.action;

/**
 * Lifecycle of an approval.
 * Values match chk_approvals_status in V7.
 * Only PENDING approvals can transition to another status.
 */
public enum ApprovalStatus {
    PENDING,
    APPROVED,
    REJECTED,
    EXPIRED
}