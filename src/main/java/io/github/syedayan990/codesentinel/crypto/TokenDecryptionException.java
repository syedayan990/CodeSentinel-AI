
package io.github.syedayan990.codesentinel.crypto;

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
