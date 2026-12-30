
package io.github.syedayan990.codesentinel.crypto;

import java.util.Objects;

public record EncryptedValue(
        byte[] ciphertext,
        byte[] iv,
        int keyVersion
) {

    public EncryptedValue {
        ciphertext = Objects.requireNonNull(ciphertext).clone();
        iv = Objects.requireNonNull(iv).clone();

        if (keyVersion < 1) {
            throw new IllegalArgumentException(
                    "Key version must be at least 1"
            );
        }
    }

    @Override
    public byte[] ciphertext() {
        return ciphertext.clone();
    }

    @Override
    public byte[] iv() {
        return iv.clone();
    }
}
