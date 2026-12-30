package io.github.syedayan990.codesentinel.eval.answer.checkpoint;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;

import java.io.Closeable;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Append-only JSONL checkpoint of one run, with a single writer.
 *
 * <pre>
 * runDir/
 *   manifest.json   written once, atomically (tmp + force + atomic move)
 *   events.jsonl    one JSON object per line, appended and force(true)-ed per event
 *   .lock           held with an exclusive FileLock while the store is open
 * </pre>
 *
 * <p><b>Recovery.</b> On open, a torn last line (process died mid-write) is cut back to the
 * last complete line and reported via {@link #recoveredTornBytes()}. A malformed complete line
 * is corruption and stops the run. Nothing is ever rewritten or deleted otherwise.
 *
 * <p><b>Lifecycle</b> (validated on load and enforced while writing):
 * <pre>
 *   (empty) --RUN_STARTED--> ACTIVE --unit events--> ACTIVE --RUN_STOPPED--> STOPPED
 *   ACTIVE  --RUN_RESUMED--> ACTIVE     (the previous session crashed without RUN_STOPPED)
 *   STOPPED --RUN_RESUMED--> ACTIVE
 * </pre>
 * RUN_STARTED anywhere but first, a second RUN_STOPPED, or any event after RUN_STOPPED other
 * than RUN_RESUMED is corruption. Unit-level ordering is validated by {@link ResumePlanner}.
 *
 * <p>Limitation: if the process dies after a provider call returns but before its result is
 * durably written, the call may be billed twice when the unit is retried. There is no
 * exactly-once guarantee; the budget charges such attempts at their worst case.
 */
public final class CheckpointStore implements Closeable {

    public enum EventType {
        RUN_STARTED, RUN_RESUMED, RUN_STOPPED, STARTED, COMPLETED, FAILED, INTERRUPTED;

        public boolean runLevel() {
            return this == RUN_STARTED || this == RUN_RESUMED || this == RUN_STOPPED;
        }
    }

    private enum State { EMPTY, ACTIVE, STOPPED }

    private final Path runDir;
    private final RunManifest manifest;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final FileChannel events;
    private final List<Map<String, Object>> loaded;
    private final List<Map<String, Object>> all;
    private final int recoveredTornBytes;
    private final Clock clock;
    private boolean closed;
    private State state;
    private boolean sessionBegun;

    private CheckpointStore(Path runDir, RunManifest manifest, FileChannel lockChannel, FileLock lock,
                            FileChannel events, List<Map<String, Object>> loaded, int recoveredTornBytes,
                            Clock clock, State state) {
        this.runDir = runDir;
        this.manifest = manifest;
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.events = events;
        this.loaded = loaded;
        this.all = new ArrayList<>(loaded);
        this.recoveredTornBytes = recoveredTornBytes;
        this.clock = clock;
        this.state = state;
    }

    public static CheckpointStore open(Path runDir, RunManifest expected) throws IOException {
        return open(runDir, expected, Clock.systemUTC());
    }

    public static CheckpointStore open(Path runDir, RunManifest expected, Clock clock) throws IOException {
        Files.createDirectories(runDir);
        FileChannel lockChannel = FileChannel.open(runDir.resolve(".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = lockChannel.tryLock();
        } catch (IOException | RuntimeException e) {
            lockChannel.close();
            throw e;
        }
        if (lock == null) {
            lockChannel.close();
            throw new IllegalStateException("Another process holds the checkpoint lock for " + runDir);
        }
        FileChannel events = null;
        try {
            Path manifestFile = runDir.resolve("manifest.json");
            if (Files.exists(manifestFile)) {
                RunManifest existing = RunManifest.fromMap(MiniJson.parseObject(
                        Files.readString(manifestFile, StandardCharsets.UTF_8)));
                List<String> diff = existing.mismatchesForResume(expected);
                if (!diff.isEmpty()) {
                    throw new IllegalStateException("Cannot resume run " + existing.runId()
                            + ": manifest differs in " + diff + ". Start a new runId.");
                }
            } else {
                if (Files.exists(runDir.resolve("events.jsonl"))) {
                    throw new IllegalStateException("events.jsonl exists without manifest.json in " + runDir);
                }
                Path tmp = runDir.resolve("manifest.json.tmp");
                Files.deleteIfExists(tmp);
                try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    ch.write(ByteBuffer.wrap(MiniJson.write(expected.toMap()).getBytes(StandardCharsets.UTF_8)));
                    ch.force(true);
                }
                Files.move(tmp, manifestFile, StandardCopyOption.ATOMIC_MOVE);
            }

            Path eventsFile = runDir.resolve("events.jsonl");
            events = FileChannel.open(eventsFile,
                    StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            byte[] bytes = Files.readAllBytes(eventsFile);
            int lastNewline = -1;
            for (int i = bytes.length - 1; i >= 0; i--) {
                if (bytes[i] == '\n') {
                    lastNewline = i;
                    break;
                }
            }
            int keep = lastNewline + 1;
            int torn = bytes.length - keep;
            if (torn > 0) {
                events.truncate(keep);
                events.force(true);
            }
            List<Map<String, Object>> loaded = new ArrayList<>();
            String complete = new String(bytes, 0, keep, StandardCharsets.UTF_8);
            int lineNo = 0;
            for (String line : complete.split("\n", -1)) {
                if (line.isEmpty()) {
                    continue;
                }
                lineNo++;
                Map<String, Object> e;
                try {
                    e = MiniJson.parseObject(line);
                } catch (IllegalArgumentException ex) {
                    throw new IllegalStateException("Corrupt checkpoint line " + lineNo + " in " + eventsFile
                            + " (not a torn tail). Stopping; inspect the file manually.", ex);
                }
                if (!expected.runId().equals(e.get("runId"))
                        || !expected.datasetSha256().equals(e.get("datasetSha256"))
                        || !BigDecimal.valueOf(RunManifest.SCHEMA_VERSION).equals(e.get("schemaVersion"))) {
                    throw new IllegalStateException("Checkpoint line " + lineNo
                            + " belongs to another run, dataset or schema version");
                }
                loaded.add(Collections.unmodifiableMap(e));
            }
            State state = validateLifecycle(loaded);
            events.position(events.size());
            return new CheckpointStore(runDir, expected, lockChannel, lock, events,
                    Collections.unmodifiableList(loaded), torn, clock, state);
        } catch (IOException | RuntimeException e) {
            if (events != null) {
                events.close();
            }
            lock.release();
            lockChannel.close();
            throw e;
        }
    }

    /** Validates run-level ordering of a history; returns the state after its last event. */
    private static State validateLifecycle(List<Map<String, Object>> history) {
        State s = State.EMPTY;
        int i = 0;
        for (Map<String, Object> e : history) {
            i++;
            EventType type;
            try {
                type = EventType.valueOf(String.valueOf(e.get("type")));
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("Event " + i + " has an unknown type");
            }
            switch (s) {
                case EMPTY -> {
                    if (type != EventType.RUN_STARTED) {
                        throw new IllegalStateException("Checkpoint history does not begin with RUN_STARTED");
                    }
                    s = State.ACTIVE;
                }
                case ACTIVE -> {
                    if (type == EventType.RUN_STARTED) {
                        throw new IllegalStateException("Event " + i + ": second RUN_STARTED");
                    }
                    if (type == EventType.RUN_STOPPED) {
                        s = State.STOPPED;
                    }
                }
                case STOPPED -> {
                    if (type == EventType.RUN_STOPPED) {
                        throw new IllegalStateException("Event " + i + ": duplicate RUN_STOPPED");
                    }
                    if (type != EventType.RUN_RESUMED) {
                        throw new IllegalStateException("Event " + i + ": " + type + " after a stopped session");
                    }
                    s = State.ACTIVE;
                }
            }
        }
        return s;
    }

    public RunManifest manifest() {
        return manifest;
    }

    /** Events found on disk when the store was opened. */
    public List<Map<String, Object>> loadedEvents() {
        return loaded;
    }

    /** Full history: loaded events plus everything written in this session. */
    public synchronized List<Map<String, Object>> events() {
        return List.copyOf(all);
    }

    public int recoveredTornBytes() {
        return recoveredTornBytes;
    }

    public Path runDir() {
        return runDir;
    }

    /**
     * Writes RUN_STARTED for a fresh run or RUN_RESUMED for a continued one. Must be called
     * once per session before any unit event.
     */
    public synchronized void beginSession() throws IOException {
        if (closed) {
            throw new IllegalStateException("Checkpoint store is closed");
        }
        if (sessionBegun) {
            throw new IllegalStateException("Session already begun");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        if (state == State.EMPTY) {
            write(EventType.RUN_STARTED, null, details);
        } else {
            details.put("previousEvents", loaded.size());
            details.put("previousSessionStopped", state == State.STOPPED);
            details.put("recoveredTornBytes", recoveredTornBytes);
            write(EventType.RUN_RESUMED, null, details);
        }
        state = State.ACTIVE;
        sessionBegun = true;
    }

    /** Writes RUN_STOPPED with a fixed reason code (for example COMPLETED, STOP_COST_BUDGET). Once per session. */
    public synchronized void stopSession(String reasonCode, Map<String, Object> details) throws IOException {
        requireActive();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("reason", reasonCode);
        if (details != null) {
            d.putAll(details);
        }
        write(EventType.RUN_STOPPED, null, d);
        state = State.STOPPED;
    }

    /** Appends one unit event and forces it to disk before returning. */
    public synchronized void append(EventType type, EvalKey key, Map<String, Object> payload) throws IOException {
        if (type.runLevel()) {
            throw new IllegalArgumentException("Use beginSession/stopSession for " + type);
        }
        if (key == null) {
            throw new IllegalArgumentException("Unit events need a key");
        }
        if (!manifest.mode().equals(key.mode())) {
            throw new IllegalArgumentException("Event mode " + key.mode() + " != run mode " + manifest.mode());
        }
        requireActive();
        write(type, key, payload);
    }

    private void requireActive() {
        if (!sessionBegun) {
            throw new IllegalStateException("Call beginSession() first");
        }
        if (state == State.STOPPED) {
            throw new IllegalStateException("Session already stopped; no further events are allowed");
        }
    }

    private void write(EventType type, EvalKey key, Map<String, Object> payload) throws IOException {
        if (closed) {
            throw new IllegalStateException("Checkpoint store is closed");
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("schemaVersion", RunManifest.SCHEMA_VERSION);
        e.put("runId", manifest.runId());
        e.put("datasetSha256", manifest.datasetSha256());
        e.put("type", type);
        if (key != null) {
            e.put("questionId", key.questionId());
            e.put("repetition", key.repetition());
            e.put("mode", key.mode());
            e.put("attempt", key.attempt());
        }
        e.put("at", clock.instant().toString());
        if (payload != null) {
            e.put(type.runLevel() ? "details" : "result", payload);
        }
        String json = MiniJson.write(e);
        byte[] line = (json + "\n").getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.wrap(line);
        while (buf.hasRemaining()) {
            events.write(buf);
        }
        events.force(true);
        // Keep the in-memory history identical to what a reload would see.
        all.add(Collections.unmodifiableMap(MiniJson.parseObject(json)));
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            events.close();
        } finally {
            try {
                lock.release();
            } finally {
                lockChannel.close();
            }
        }
    }
}
