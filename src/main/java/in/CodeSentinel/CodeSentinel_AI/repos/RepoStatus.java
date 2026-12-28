package in.CodeSentinel.CodeSentinel_AI.repos;

public enum RepoStatus {
    CONNECTED,
    INDEXING,
    READY,
    FAILED,
    /** Phase K (V13): disconnected by the user; hidden, and every repository-scoped endpoint answers 404. */
    DISCONNECTED
}