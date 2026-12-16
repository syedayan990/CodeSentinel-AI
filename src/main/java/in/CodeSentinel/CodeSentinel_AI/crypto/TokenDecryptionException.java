
package in.CodeSentinel.CodeSentinel_AI.crypto;

public class TokenDecryptionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TokenDecryptionException(String message) {
        super(message);
    }

    public TokenDecryptionException(String message,
                                    Throwable cause) {
        super(message, cause);
    }
}
