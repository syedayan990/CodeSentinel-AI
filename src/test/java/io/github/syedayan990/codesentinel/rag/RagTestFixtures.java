package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.repos.Repo;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Shared in-memory fixtures for isolated RAG tests.
 * Nothing here touches PostgreSQL, Redis, GitHub or OpenAI.
 */
final class RagTestFixtures {

    static final String SHA = "0123456789abcdef0123456789abcdef01234567";

    private RagTestFixtures() {
    }

    static RagProperties props(int maxContextChars) {
        return new RagProperties(20, 20, 8, 60, 0.6, maxContextChars);
    }

    static RetrievedChunk chunk(long id, String path, String symbol, String content) {
        return new RetrievedChunk(id, path, symbol, "METHOD", 10, 20, content, SHA);
    }

    static ScoredChunk scored(RetrievedChunk chunk) {
        return new ScoredChunk(chunk, 0.03, 0.2, 1.0);
    }

    static Repo repo(long id, long ownerUserId, String fullName, String lastIndexedSha) {
        Repo repo = new Repo(ownerUserId, 555L, fullName, "main", false);
        ReflectionTestUtils.setField(repo, "id", id);
        if (lastIndexedSha != null) {
            repo.markReady(lastIndexedSha);
        }
        return repo;
    }
}
