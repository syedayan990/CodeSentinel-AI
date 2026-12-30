package io.github.syedayan990.codesentinel.action;

/**
 * The only GitHub write actions an agent may propose.
 * Values match chk_approvals_action_type in V7.
 */
public enum ActionType {
    CREATE_ISSUE,
    COMMENT_ON_PR
}