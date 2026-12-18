import com.lanremote.agent.RcProto;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

/**
 * Standalone desktop-JVM test verifying byte-for-byte rc-proto v1 parity
 * against all 26 binary golden vectors in protocol/golden/*.bin.
 */
public final class GoldenVectorTest {
    public static void main(String[] args) throws Exception {
        File goldenDir = new File(args.length > 0 ? args[0] : "../../protocol/golden");
        if (!goldenDir.isDirectory()) {
            throw new IllegalStateException("Golden directory not found: " + goldenDir.getAbsolutePath());
        }

        File[] files = goldenDir.listFiles((dir, name) -> name.endsWith(".bin"));
        if (files == null || files.length == 0) {
            throw new IllegalStateException("No .bin files found in " + goldenDir.getAbsolutePath());
        }
        Arrays.sort(files);

        if (files.length != 26) {
            throw new AssertionError("Expected 26 golden vector files, found " + files.length);
        }

        int passed = 0;
        for (File f : files) {
            byte[] original = Files.readAllBytes(f.toPath());

            // 1. Decode via decodeFrame(byte[])
            RcProto.Frame frame = RcProto.decodeFrame(original);
            byte[] reencoded = RcProto.encodeFrame(frame);
            if (!Arrays.equals(original, reencoded)) {
                throw new AssertionError(
                        "Byte-for-byte mismatch for "
                                + f.getName()
                                + " (orig len="
                                + original.length
                                + ", reencoded len="
                                + reencoded.length
                                + ")");
            }

            // 2. Decode via readFrame(InputStream)
            RcProto.Frame streamFrame = RcProto.readFrame(new ByteArrayInputStream(original));
            byte[] streamReencoded = RcProto.encodeFrame(streamFrame);
            if (!Arrays.equals(original, streamReencoded)) {
                throw new AssertionError("InputStream readFrame mismatch for " + f.getName());
            }

            passed++;
            System.out.println(
                    "  [PASS] "
                            + f.getName()
                            + " ("
                            + original.length
                            + " bytes, type=0x"
                            + Integer.toHexString(frame.message.msgType())
                            + ", prio=P"
                            + frame.message.priority()
                            + ", seq="
                            + frame.seq
                            + ")");
        }

        // 3. Verify HMAC-SHA256 with empty key (RFC 2104 zero-padded block) and non-empty key
        byte[] nonce = new byte[32];
        for (int i = 0; i < 32; i++) nonce[i] = (byte) i;
        byte[] emptyHmac = RcProto.hmacSha256(new byte[0], nonce);
        byte[] zero64Hmac = RcProto.hmacSha256(new byte[64], nonce);
        if (emptyHmac.length != 32 || !RcProto.constantTimeEquals(emptyHmac, zero64Hmac)) {
            throw new AssertionError("Empty-key HMAC-SHA256 mismatch");
        }

        // 4. Verify keycode mapping sanity
        if (RcProto.hidToAndroidKeyCode(0x04) != 29
                || RcProto.hidToAndroidKeyCode(0x28) != 66
                || RcProto.hidToAndroidKeyCode(0x2A) != 67
                || RcProto.hidToAndroidKeyCode(0x4F) != 22
                || RcProto.hidToAndroidKeyCode(0xE0) != 113) {
            throw new AssertionError("HID -> Android keycode mapping failed");
        }

        System.out.println("ALL " + passed + "/26 GOLDEN VECTORS + CRYPTO/KEYCODE CHECKS PASSED!");
    }
}
