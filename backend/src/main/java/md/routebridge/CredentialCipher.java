package md.routebridge;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

final class CredentialCipher {
    private static final int NONCE_BYTES = 12;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    CredentialCipher(String configuredKey) {
        byte[] decoded;
        try { decoded = Base64.getDecoder().decode(configuredKey); }
        catch (IllegalArgumentException error) { decoded = new byte[0]; }
        key = decoded.length == 32 ? new SecretKeySpec(decoded, "AES") : null;
    }

    boolean configured() {
        return key != null;
    }

    String seal(String context, byte[] value) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, context, nonce).doFinal(value);
            return Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array());
        } catch (GeneralSecurityException error) {
            throw Problem.unavailable("CREDENTIAL_ENCRYPTION_FAILED");
        }
    }

    byte[] open(String context, String value) {
        try {
            ByteBuffer envelope = ByteBuffer.wrap(Base64.getDecoder().decode(value));
            byte[] nonce = new byte[NONCE_BYTES];
            envelope.get(nonce);
            byte[] encrypted = new byte[envelope.remaining()];
            envelope.get(encrypted);
            return cipher(Cipher.DECRYPT_MODE, context, nonce).doFinal(encrypted);
        } catch (GeneralSecurityException | RuntimeException error) {
            throw Problem.unavailable("CREDENTIAL_DECRYPTION_FAILED");
        }
    }

    private Cipher cipher(int mode, String context, byte[] nonce) throws GeneralSecurityException {
        if (key == null) throw Problem.unavailable("CREDENTIAL_KEY_NOT_CONFIGURED");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
