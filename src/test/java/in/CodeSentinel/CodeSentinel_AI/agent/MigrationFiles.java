package in.CodeSentinel.CodeSentinel_AI.agent;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase O0: the Flyway migrations that ship with the application, read from the classpath
 * ({@code db/migration/V<n>__<name>.sql}). The disposable-database ITs used to assert a hard-coded count (10, when V10
 * was the newest); every new migration (V11 Phase J, V12 Phase J, V13 Phase K) then broke them. They now assert that
 * EVERY migration on the classpath was applied, so the check stays exactly as strict without going stale.
 */
public final class MigrationFiles {

    private static final Pattern VERSIONED = Pattern.compile("V(\\d+)__.+\\.sql");

    private MigrationFiles() {
    }

    /** The versions of every {@code V<n>__*.sql} on the classpath, ascending. */
    public static List<Integer> versions() {
        try {
            Resource[] found = new PathMatchingResourcePatternResolver().getResources("classpath*:db/migration/V*__*.sql");
            List<Integer> versions = Arrays.stream(found)
                    .map(Resource::getFilename)
                    .map(name -> {
                        Matcher m = VERSIONED.matcher(name == null ? "" : name);
                        if (!m.matches()) {
                            throw new IllegalStateException("not a versioned migration: " + name);
                        }
                        return Integer.parseInt(m.group(1));
                    })
                    .sorted()
                    .toList();
            if (versions.isEmpty()) {
                throw new IllegalStateException("no migrations found on the classpath");
            }
            return versions;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** How many versioned migrations ship with the application. */
    public static int count() {
        return versions().size();
    }

    /**
     * The bytes with every CRLF turned into LF, so a migration's checksum is the same on a Windows working copy (CRLF)
     * and on a Linux checkout (LF). Only "\r\n" changes: any other byte, including a lone '\r', is kept, so a real
     * content change still changes the hash.
     */
    public static byte[] lfBytes(byte[] raw) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(raw.length);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '\r' && i + 1 < raw.length && raw[i + 1] == '\n') {
                continue;
            }
            out.write(raw[i]);
        }
        return out.toByteArray();
    }

    /** The newest version, as Flyway reports it ("13"). */
    public static String latestVersion() {
        List<Integer> v = versions();
        return String.valueOf(v.get(v.size() - 1));
    }
}
