package xyz.gianlu.librespot.metadata;

import com.google.protobuf.ByteString;
import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.common.Base62;

/**
 * Zero-allocation helpers for 128-bit Spotify GIDs stored as {@code (long hi, long lo)}.
 */
final class GidUtils {
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
    private static final byte[] HEX_DECODE = new byte[128];

    static {
        java.util.Arrays.fill(HEX_DECODE, (byte) -1);
        for (int i = '0'; i <= '9'; i++) HEX_DECODE[i] = (byte) (i - '0');
        for (int i = 'A'; i <= 'F'; i++) HEX_DECODE[i] = (byte) (i - 'A' + 10);
        for (int i = 'a'; i <= 'f'; i++) HEX_DECODE[i] = (byte) (i - 'a' + 10);
    }

    private GidUtils() {
    }

    static long parseHexLong(@NotNull String hex, int offset) {
        long v = 0L;
        for (int i = 0; i < 16; i++) {
            char c = hex.charAt(offset + i);
            int nib = c < 128 ? HEX_DECODE[c] : -1;
            if (nib < 0) nib = Character.digit(c, 16);
            v = (v << 4) | (nib & 0xFL);
        }
        return v;
    }

    static long readLongBe(@NotNull ByteString bs, int offset) {
        return ((bs.byteAt(offset) & 0xFFL) << 56)
                | ((bs.byteAt(offset + 1) & 0xFFL) << 48)
                | ((bs.byteAt(offset + 2) & 0xFFL) << 40)
                | ((bs.byteAt(offset + 3) & 0xFFL) << 32)
                | ((bs.byteAt(offset + 4) & 0xFFL) << 24)
                | ((bs.byteAt(offset + 5) & 0xFFL) << 16)
                | ((bs.byteAt(offset + 6) & 0xFFL) << 8)
                | (bs.byteAt(offset + 7) & 0xFFL);
    }

    static boolean matchesByteString(long hi, long lo, @NotNull ByteString bs) {
        return bs.size() == 16 && readLongBe(bs, 0) == hi && readLongBe(bs, 8) == lo;
    }

    @NotNull
    static byte[] toBytes(long hi, long lo) {
        return new byte[]{
                (byte) (hi >>> 56), (byte) (hi >>> 48), (byte) (hi >>> 40), (byte) (hi >>> 32),
                (byte) (hi >>> 24), (byte) (hi >>> 16), (byte) (hi >>> 8), (byte) hi,
                (byte) (lo >>> 56), (byte) (lo >>> 48), (byte) (lo >>> 40), (byte) (lo >>> 32),
                (byte) (lo >>> 24), (byte) (lo >>> 16), (byte) (lo >>> 8), (byte) lo
        };
    }

    @NotNull
    static String toHexLower(long hi, long lo) {
        char[] out = new char[32];
        for (int i = 15; i >= 0; i--) {
            out[i] = HEX_LOWER[(int) (hi & 0xFL)];
            hi >>>= 4;
        }
        for (int i = 31; i >= 16; i--) {
            out[i] = HEX_LOWER[(int) (lo & 0xFL)];
            lo >>>= 4;
        }
        return new String(out);
    }

    @NotNull
    static String toSpotifyUri(@NotNull String prefix, long hi, long lo, @NotNull Base62 base62) {
        int pLen = prefix.length();
        char[] out = new char[pLen + 22];
        prefix.getChars(0, pLen, out, 0);
        base62.encode128ToChars(hi, lo, 22, out, pLen);
        return new String(out);
    }

    static int hash(long hi, long lo) {
        return Long.hashCode(hi) * 31 + Long.hashCode(lo);
    }
}
