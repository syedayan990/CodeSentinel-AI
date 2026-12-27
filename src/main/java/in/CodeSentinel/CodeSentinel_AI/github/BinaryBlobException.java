package in.CodeSentinel.CodeSentinel_AI.github;

/**
 * Phase J5: the blob's bytes are binary (NUL bytes or mostly control characters), so it has no text to index. The
 * indexers skip the file and count it ({@code index_jobs.skipped_binary}). Carries no content.
 */
public class BinaryBlobException extends RuntimeException {

    public BinaryBlobException() {
        super("binary content", null, false, false);
    }
}
