/* Human-readable text for backend enum values. Shared by demo and authenticated mode. */

export const RISK_FLAG_TEXT = {
  EXTERNAL_LINK: 'Contains a link to an external site',
  IMAGE_EMBED: 'Embeds an image',
  MENTION: 'Mentions a GitHub user or team',
  INJECTION_TEXT: 'Contains instruction-like text aimed at an AI',
  HIDDEN_TEXT: 'Contained invisible characters',
};

export const TAINT_TEXT = {
  UNTRUSTED_REPO_CONTENT: 'Drafted from repository content',
  INJECTION_SUSPECTED: 'Repository content contained instruction-like text',
  SECRET_MASKED: 'A credential-like value was masked',
  HIDDEN_TEXT: 'Invisible characters were removed',
};

/** Outbox states (V7 chk_outbox_status): PENDING, IN_PROGRESS, DONE, FAILED. */
export const EXECUTION_TEXT = {
  PENDING: 'Queued to post',
  IN_PROGRESS: 'Posting to GitHub',
  DONE: 'Posted to GitHub',
  FAILED: 'Posting failed',
};

/** The same taint labels, worded for a review run (what the model saw while reviewing). */
export const REVIEW_TAINT_TEXT = {
  UNTRUSTED_REPO_CONTENT: 'Untrusted input handled',
  INJECTION_SUSPECTED: 'Instruction-like text detected',
  SECRET_MASKED: 'Credential-like value masked',
  HIDDEN_TEXT: 'Invisible characters removed',
};
