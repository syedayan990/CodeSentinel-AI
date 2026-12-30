package io.github.syedayan990.codesentinel.e2e;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Per-run state shared between {@link E2eBackendApplication} and the test-only beans. Holds no JWT signing secret or
 * token key (those exist only in the Spring property source). {@link #toString()} never prints the inspection secret.
 */
public final class E2eRuntime {

    private final String runId;
    private final Path runDir;
    private final E2eSafetyGuards.DatabaseTarget database;
    private final String redisRunId;
    private final E2eFakeGitHub gitHub;
    private final E2eFakeOpenAi openAi;
    private final Map<String, String> selfTest;
    private final String inspectionSecret;
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    E2eRuntime(String runId, Path runDir, E2eSafetyGuards.DatabaseTarget database, String redisRunId, E2eFakeGitHub gitHub,
               E2eFakeOpenAi openAi, Map<String, String> selfTest, String inspectionSecret) {
        this.runId = runId;
        this.runDir = runDir;
        this.database = database;
        this.redisRunId = redisRunId;
        this.gitHub = gitHub;
        this.openAi = openAi;
        this.selfTest = Map.copyOf(selfTest);
        this.inspectionSecret = inspectionSecret;
    }

    public String runId() { return runId; }
    public Path runDir() { return runDir; }
    public E2eSafetyGuards.DatabaseTarget database() { return database; }
    public String redisRunId() { return redisRunId; }
    public E2eFakeGitHub gitHub() { return gitHub; }
    public E2eFakeOpenAi openAi() { return openAi; }
    public Map<String, String> selfTest() { return selfTest; }
    String inspectionSecret() { return inspectionSecret; }

    void onClose(AutoCloseable c) {
        closeables.add(c);
    }

    void closeAll() {
        for (AutoCloseable c : closeables) {
            try {
                c.close();
            } catch (Exception ignored) {
                // best effort at shutdown
            }
        }
        gitHub.close();
        openAi.close();
    }

    @Override
    public String toString() {
        return "E2eRuntime[run=" + runId + ", db=" + database.database() + "]";
    }
}
