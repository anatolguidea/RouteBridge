package md.routebridge;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class AuthenticatorCodesTest {
    @Test
    void matchesTheRfc6238Sha1VectorAndDisallowsAcceptedSteps() {
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        // The RFC uses eight digits. This application uses the final six digits.
        assertEquals(1, AuthenticatorCodes.match(secret, "287082", -1, Instant.ofEpochSecond(59)));
        assertEquals(1, AuthenticatorCodes.match(secret, "287082", -1, Instant.ofEpochSecond(60)));
        assertEquals(-1, AuthenticatorCodes.match(secret, "287082", 1, Instant.ofEpochSecond(60)));
        assertEquals(-1, AuthenticatorCodes.match(secret, "287082", -1, Instant.ofEpochSecond(90)));
    }

    @Test
    void qrCodeContainsTheSameKeyAsManualEnrollment() throws Exception {
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        var provision = AuthenticatorCodes.provision(secret, "owner+ops@example.test");
        var data = Base64.getDecoder().decode(provision.qr_image().substring("data:image/png;base64,".length()));
        var image = ImageIO.read(new ByteArrayInputStream(data));
        int width = image.getWidth(), height = image.getHeight();
        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        var qr = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(width, height, pixels)));
        assertEquals("otpauth://totp/RouteBridge:owner%2Bops%40example.test?secret=" + provision.secret()
            + "&issuer=RouteBridge&algorithm=SHA1&digits=6&period=30", new QRCodeReader().decode(qr).getText());
    }
}
