package md.routebridge;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.qrcode.QRCodeWriter;
import org.apache.commons.codec.binary.Base32;

import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

final class AuthenticatorCodes {
    private static final TimeBasedOneTimePasswordGenerator GENERATOR = new TimeBasedOneTimePasswordGenerator();
    private static final long STEP_SECONDS = GENERATOR.getTimeStep().toSeconds();
    private static final SecureRandom RANDOM = new SecureRandom();

    record Provision(String secret, String qr_image) {}

    private AuthenticatorCodes() {}

    static byte[] newSecret() {
        byte[] secret = new byte[20];
        RANDOM.nextBytes(secret);
        return secret;
    }

    static long match(byte[] secret, String code, long lastStep, Instant now) {
        long currentStep = Math.floorDiv(now.getEpochSecond(), STEP_SECONDS);
        long match = -1;
        var key = new SecretKeySpec(secret, GENERATOR.getAlgorithm());
        byte[] input = code.getBytes(StandardCharsets.US_ASCII);
        try {
            for (long step = currentStep - 1; step <= currentStep + 1; step++) {
                var timestamp = Instant.ofEpochSecond(step * STEP_SECONDS);
                var expected = GENERATOR.generateOneTimePasswordString(key, timestamp).getBytes(StandardCharsets.US_ASCII);
                if (MessageDigest.isEqual(expected, input) && step > lastStep) match = step;
            }
            return match;
        } catch (java.security.InvalidKeyException error) {
            throw Problem.unavailable("MFA_UNAVAILABLE");
        }
    }

    static Provision provision(byte[] secret, String email) {
        String base32 = new Base32().encodeAsString(secret);
        String account = URLEncoder.encode(email, StandardCharsets.UTF_8).replace("+", "%20");
        String uri = "otpauth://totp/RouteBridge:" + account + "?secret=" + base32
            + "&issuer=RouteBridge&algorithm=SHA1&digits=6&period=" + STEP_SECONDS;
        try {
            var matrix = new QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, 240, 240);
            var image = new BufferedImage(matrix.getWidth(), matrix.getHeight(), BufferedImage.TYPE_BYTE_BINARY);
            for (int y = 0; y < matrix.getHeight(); y++) {
                for (int x = 0; x < matrix.getWidth(); x++) {
                    image.setRGB(x, y, matrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                }
            }
            var png = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "png", png)) throw new IOException("PNG unavailable");
            return new Provision(base32, "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray()));
        } catch (IOException | WriterException error) {
            throw Problem.unavailable("MFA_PROVISIONING_FAILED");
        }
    }
}
