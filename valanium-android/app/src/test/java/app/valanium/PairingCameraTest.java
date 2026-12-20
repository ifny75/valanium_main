package app.valanium;

import static org.junit.Assert.*;
import com.google.zxing.qrcode.QRCodeWriter;
import org.junit.Test;

public class PairingCameraTest {
    @Test public void scansBothDesktopInvitationsRotatedInALandscapeFrame() throws Exception {
        for (boolean signedIn : new boolean[]{true, false}) {
            String prefix = signedIn ? "valanium-pair:v2:" : "valanium-pair:v2-offer:";
            String text = prefix + "{\"id\":\"0123456789abcdef0123456789abcdef\",\"port\":53762,"
                    + "\"addresses\":[\"192.168.10.152\",\"172.16.0.2\"],\"secret\":\""
                    + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}";
            var matrix = new QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 290, 290);
            byte[] frame = new byte[1280*720];
            java.util.Arrays.fill(frame, (byte)90);
            for (int x=0; x<290; x++) for (int y=0; y<290; y++)
                frame[(200+x)*1280+760-y] = (byte)(matrix.get(x,y) ? 18 : 232);
            String decoded = PairingCamera.decode(frame, 1280, 720);
            assertEquals(text, decoded);
            assertEquals(signedIn ? PairingDirection.TO_PC : PairingDirection.FROM_PC, PairingDirection.resolve(signedIn, decoded));
            assertNull(PairingDirection.resolve(!signedIn, decoded));
        }
    }

    @Test public void internetQrHasFixedLengthAndCannotChooseAnArbitraryEndpoint() {
        String body = "face".repeat(24);
        String receive = "valanium-pair:v3-receive:" + body;
        String offer = "valanium-pair:v3-offer:" + body;
        assertEquals(PairingDirection.TO_PC, PairingDirection.resolve(true, receive));
        assertEquals(PairingDirection.FROM_PC, PairingDirection.resolve(false, offer));
        assertNull(PairingDirection.resolve(true, offer));
        assertNull(PairingDirection.resolve(false, receive));
        assertNull(PairingDirection.resolve(true, receive+"?host=example.com"));
    }

    @Test public void codesAreRoleSpecificAndUnrelatedDataIsIgnored() {
        assertEquals(PairingDirection.TO_PC, PairingDirection.resolve(true, "RRXT-5351"));
        assertEquals(PairingDirection.FROM_PC, PairingDirection.resolve(false, "rrxt5351"));
        for (String invalid : new String[]{"", "1234-rrrr", "https://example.com", null})
            assertNull(PairingDirection.resolve(false, invalid));
    }
}
