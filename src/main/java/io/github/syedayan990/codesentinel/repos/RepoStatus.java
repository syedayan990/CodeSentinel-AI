package io.github.syedayan990.codesentinel.repos;

public enum RepoStatus {
    CONNECTED,
    INDEXING,
    READY,
    FAILED,
    /** Disconnected by the user; hidden, and every repository-scoped endpoint answers 404. */
    DISCONNECTED
}