package io.github.syedayan990.codesentinel.e2e;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

/**
 * Writes the secret hand-off files for the Node test runner: test JWTs, ports, the inspection URL and its per-run
 * secret. They live only in the run directory under %TEMP% (which the orchestrator already restricted to the current
 * user), are written atomically with an owner-only ACL that is read back and verified, are never logged, never passed
 * on a command line and never served over HTTP, and are deleted on shutdown and by the orchestrator's cleanup.
 */
public final class E2eHandoff {

    public static final String HANDOFF_FILE = "handoff.json";
    public static final String SHORT_TOKEN_FILE = "short-token.json";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private E2eHandoff() {
    }

    public static void write(Path runDir, String fileName, Map<String, Object> content) throws IOException {
        if (!HANDOFF_FILE.equals(fileName) && !SHORT_TOKEN_FILE.equals(fileName)) {
            throw new IllegalArgumentException("unknown hand-off file");
        }
        Path target = runDir.resolve(fileName);
        Path tmp = runDir.resolve(fileName + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        restrictToOwner(tmp);
        Files.write(tmp, JSON.writeValueAsString(content).getBytes(StandardCharsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING);
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        restrictToOwner(target);
    }

    /** Owner-only access: on Windows an ACL with a single ALLOW entry for the owner, verified by reading it back. */
    static void restrictToOwner(Path file) throws IOException {
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (acl != null) {
            UserPrincipal owner = acl.getOwner();
            AclEntry entry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA,
                            AclEntryPermission.APPEND_DATA, AclEntryPermission.READ_ATTRIBUTES, AclEntryPermission.WRITE_ATTRIBUTES,
                            AclEntryPermission.READ_NAMED_ATTRS, AclEntryPermission.WRITE_NAMED_ATTRS, AclEntryPermission.READ_ACL,
                            AclEntryPermission.WRITE_ACL, AclEntryPermission.DELETE, AclEntryPermission.SYNCHRONIZE))
                    .build();
            acl.setAcl(List.of(entry));
            List<AclEntry> after = acl.getAcl();
            if (after.isEmpty() || after.stream().anyMatch(e -> !e.principal().equals(owner) && e.type() == AclEntryType.ALLOW)) {
                throw new IOException("hand-off file ACL is not owner-only");
            }
            return;
        }
        // non-Windows: 0600
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }

    /** Deletes every secret file this run may have written. Safe to call repeatedly. */
    public static void deleteAll(Path runDir) {
        if (runDir == null) {
            return;
        }
        for (String name : new String[]{HANDOFF_FILE, SHORT_TOKEN_FILE, HANDOFF_FILE + ".tmp", SHORT_TOKEN_FILE + ".tmp"}) {
            try {
                Files.deleteIfExists(runDir.resolve(name));
            } catch (IOException ignored) {
                // the orchestrator's cleanup deletes it as well
            }
        }
    }
}
