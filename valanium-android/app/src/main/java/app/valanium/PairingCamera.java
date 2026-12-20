package app.valanium;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

final class PairingCamera {
    static String decode(byte[] y, int width, int height) throws com.google.zxing.ReaderException {
        PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(y, width, height, 0, 0, width, height, false);
        String raw = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)),
                java.util.Collections.singletonMap(com.google.zxing.DecodeHintType.TRY_HARDER, Boolean.TRUE)).getText();
        return PairingDirection.isInvitation(raw) && !PairingDirection.shortCode(raw) ? raw : null;
    }
}
