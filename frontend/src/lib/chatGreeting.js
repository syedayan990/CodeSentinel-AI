/**
 * The first name for the chat greeting, from the signed-in user's GET /api/me profile:
 * the first word of the GitHub display name, else the GitHub login, else null (no greeting).
 */
export function greetingName(identity) {
  const name = typeof identity?.name === 'string' ? identity.name.trim() : '';
  if (name) return name.split(/\s+/)[0];
  const login = typeof identity?.login === 'string' ? identity.login.trim() : '';
  return login || null;
}

/** "Hi Syed, what would you like to know about spring-petclinic?"; the plain form in demo mode or without a name. */
export function chatWelcomeHeading({ mode, identity, repoName }) {
  const first = mode === 'session' ? greetingName(identity) : null;
  return first ? `Hi ${first}, what would you like to know about ${repoName}?` : `What would you like to know about ${repoName}?`;
}
