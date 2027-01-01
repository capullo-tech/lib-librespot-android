package xyz.gianlu.librespot.crypto;

import xyz.gianlu.librespot.audio.decoders.NativeDecoders;

import java.nio.ByteBuffer;

/**
 * JNI bridge for hardware-accelerated AES-128-CTR, Login5 Hashcash SHA-1 solver,
 * PBKDF2-HMAC-SHA1/SHA256, and fused Base64 + zlib GZIP inflate backed by {@code librespot_decoders}.
 */
public final class NativeCrypto {
    public static final int AES128_KEY_BYTES = 192;
    public static final int PBKDF2_HMAC_SHA1 = 1;
    public static final int PBKDF2_HMAC_SHA256 = 256;

    private static final boolean AVAILABLE = NativeDecoders.isAvailable();
    private static final boolean HARDWARE_AES = AVAILABLE && nativeHasHardwareAes();

    private NativeCrypto() {
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    public static boolean hasHardwareAes() {
        return HARDWARE_AES;
    }

    public static native long nativeDirectAddress(ByteBuffer directBuf, int minCapacity);

    // --- AES-128-CTR ---

    private static native boolean nativeHasHardwareAes();

    public static native boolean nativeAesExpandKey(long keyAddr, byte[] rawKey);

    public static native boolean nativeAesCtrDecryptChunk(
            long keyAddr, int chunkIndex, byte[] src, byte[] dst, int len);

    public static native boolean nativeAesCtrDecryptDirect(
            long keyAddr, int chunkIndex, ByteBuffer src, ByteBuffer dst, int len);

    // --- Login5 Hashcash ---

    public static native int nativeSolveHashcash(byte[] prefix, int lengthBits, byte[] seed, byte[] outSuffix);

    // --- PBKDF2 ---

    public static native byte[] nativePbkdf2(int alg, byte[] pass, byte[] salt, int iterations, int dkLen);

    // --- Fused Base64 + GZIP inflate ---

    public static native byte[] nativeBase64Gunzip(String[] base64Parts);
}
