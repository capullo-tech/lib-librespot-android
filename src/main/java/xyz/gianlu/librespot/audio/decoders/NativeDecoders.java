package xyz.gianlu.librespot.audio.decoders;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;

/**
 * JNI bridge for native C/C++ audio decoders (Vorbis, MP3, FLAC), native MixingLine,
 * native mmap CacheJournal + POSIX file I/O, and native off-heap ChunkStore.
 */
public final class NativeDecoders {
    static final int CODEC_VORBIS = 0;
    static final int CODEC_MP3 = 1;
    static final int CODEC_FLAC = 2;
    static final int CODEC_AAC = 3;

    public static final int SHANNON_STATE_STRIDE = 256;

    public static final int CONV_NONE = 0;
    public static final int CONV_MONO_TO_STEREO_16 = 1;
    public static final int CONV_S8_TO_S16 = 2;
    public static final int CONV_S8_MONO_TO_S16_STEREO = 3;
    public static final int CONV_S16_TO_S8 = 4;

    private static final Logger LOGGER = LoggerFactory.getLogger(NativeDecoders.class);
    private static final boolean AVAILABLE;

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("librespot_decoders");
            loaded = true;
        } catch (UnsatisfiedLinkError | SecurityException ex) {
            LOGGER.warn("Native audio decoders unavailable; falling back to Java decoders.", ex);
        }
        AVAILABLE = loaded;
    }

    private NativeDecoders() {
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    // --- Decoder JNI ---

    static native long nativeOpen(
            int codecType,
            NativeDecoderBase decoder,
            long chunkStoreHandle,
            int baseOffset,
            int totalStreamSize,
            float normalizationFactor,
            int durationMs,
            int[] outFormatInfo
    );

    static native int nativeDecode(
            long handle,
            NativeDecoderBase decoder,
            byte[] outPcmBytes,
            int maxBytes
    );

    static native long nativeDecodePacked(
            long handle,
            NativeDecoderBase decoder,
            byte[] outPcmBytes,
            int maxBytes
    );

    public static native int nativeDecodeToMixer(
            long decoderHandle,
            Object javaDecoder,
            long mixerHandle,
            int channelIdx,
            int maxBytes
    );

    public static native long nativeDecodeToMixerPacked(
            long decoderHandle,
            Object javaDecoder,
            long mixerHandle,
            int channelIdx,
            int maxBytes
    );

    static native boolean nativeSeek(
            long handle,
            NativeDecoderBase decoder,
            int positionMs
    );

    static native int nativeGetTimeMs(long handle);

    static native void nativeClose(long handle);

    // --- MixingLine JNI ---

    public static native long nativeMixerCreate();

    public static native void nativeMixerOpenChannel(long mixerHandle, int ch);

    public static native void nativeMixerSetEnabled(long mixerHandle, int ch, boolean enabled, int conversionMode);

    public static native void nativeMixerSetChannelFormat(
            long mixerHandle, int ch, boolean enabled, int conversionMode, int inSampleRate, int outSampleRate
    );

    public static native void nativeMixerSetChannelGain(long mixerHandle, int ch, float gain);

    public static native void nativeMixerSetGlobalGain(long mixerHandle, float gain);

    public static native void nativeMixerEmptyChannel(long mixerHandle, int ch);

    public static native void nativeMixerClearChannel(long mixerHandle, int ch);

    public static native void nativeMixerWriteBytes(long mixerHandle, int ch, byte[] src, int off, int len);

    public static native int nativeMixerReadDirect(long mixerHandle, ByteBuffer directBuffer, int maxBytes, int frameSize);

    public static native int nativeMixerReadBytes(long mixerHandle, byte[] dst, int off, int len, int frameSize);

    public static native void nativeMixerShutdown(long mixerHandle);

    public static native void nativeMixerDestroy(long mixerHandle);

    // --- Native mmap CacheJournal JNI ---

    public static native long nativeJournalOpen(String journalPath);

    public static native void nativeJournalClose(long handle);

    public static native boolean nativeJournalCreateIfNeeded(long handle, String streamId);

    public static native int nativeJournalCreateOrGetSlot(long handle, String streamId);

    public static native int nativeJournalHasChunk(long handle, String streamId, int chunkIndex);

    public static native int nativeJournalHasChunkAtSlot(long handle, int slot, int chunkIndex);

    public static native boolean nativeJournalSetChunk(long handle, String streamId, int chunkIndex, boolean val);

    public static native boolean nativeJournalSetChunkAtSlot(long handle, int slot, int chunkIndex, boolean val);

    public static native String nativeJournalGetHeaderHex(long handle, String streamId, int headerId);

    public static native boolean nativeJournalSetHeaderHex(long handle, String streamId, int headerId, String hexValue);

    public static native String[] nativeJournalGetAllHeadersHex(long handle, String streamId);

    public static native String[] nativeJournalGetEntries(long handle);

    public static native boolean nativeJournalRemove(long handle, String streamId);

    // --- Native POSIX Cache File I/O + MD5 JNI ---

    public static native int nativeCacheFileOpen(String path);

    public static native void nativeCacheFileClose(int fd);

    public static native long nativeCacheFileLength(int fd);

    public static native int nativeCacheFileReadChunkDirect(
            int fd, int chunkIndex, int chunkSize, ByteBuffer directDst, int len, byte[] outMd5
    );

    public static native boolean nativeCacheFileWriteChunkDirect(
            int fd, int chunkIndex, int chunkSize, ByteBuffer directSrc, int len, byte[] outMd5
    );

    public static native int nativeCacheFileReadChunkBytes(
            int fd, int chunkIndex, int chunkSize, byte[] dst, int len, byte[] outMd5
    );

    public static native boolean nativeCacheFileWriteChunkBytes(
            int fd, int chunkIndex, int chunkSize, byte[] src, int len, byte[] outMd5
    );

    // --- Native Off-Heap ChunkStore JNI ---

    public static native long nativeChunkStoreCreate(int totalSize, int chunkSize, int maxResidentSlabs);

    public static native void nativeChunkStoreShutdown(long handle);

    public static native void nativeChunkStoreRelease(long handle);

    public static native int nativeChunkStoreAcquireSlab(long handle);

    public static native void nativeChunkStoreReleaseSlab(long handle, int slabId);

    public static native ByteBuffer nativeChunkStoreGetSlabBuffer(long handle, int slabId);

    public static native int nativeChunkStorePublishSlab(
            long handle, int chunkIndex, int slabId, int dataLen, boolean cachedOnDisk
    );

    public static native void nativeChunkStoreMarkCachedOnDisk(long handle, int chunkIndex);

    public static native boolean nativeChunkStoreIsAvailable(long handle, int chunkIndex);

    public static native boolean nativeChunkStoreTryMarkRequested(long handle, int chunkIndex);

    public static native int nativeChunkStoreTryMarkPrefetch(long handle, int startChunk, int maxAhead, int eligibleMask);

    public static native void nativeChunkStoreClearOnError(long handle, int chunkIndex);

    public static native void nativeChunkStoreSetWaitForChunk(long handle, int chunkIndex);

    public static native int nativeChunkStoreReadBytes(
            long handle, int chunkIndex, int chunkOffset, byte[] dst, int dstOff, int len
    );

    public static native int nativeChunkStoreResidentCount(long handle);

    // --- Native Shannon + CipherPair JNI ---

    public static native void nativeShannonKey(ByteBuffer stateBuf, int stateOffset, byte[] key);

    public static native void nativeShannonNonce(ByteBuffer stateBuf, int stateOffset, byte[] nonce);

    public static native void nativeShannonStream(ByteBuffer stateBuf, int stateOffset, byte[] buf, int len);

    public static native void nativeShannonMacOnly(ByteBuffer stateBuf, int stateOffset, byte[] buf, int len);

    public static native void nativeShannonEncrypt(ByteBuffer stateBuf, int stateOffset, byte[] buf, int len);

    public static native void nativeShannonDecrypt(ByteBuffer stateBuf, int stateOffset, byte[] buf, int len);

    public static native void nativeShannonFinish(ByteBuffer stateBuf, int stateOffset, byte[] macOut, int len);

    public static native boolean nativeCipherPairEncryptPacket(
            ByteBuffer stateBuf, int nonce, byte cmd, byte[] payload, int payloadLen, byte[] outFrame
    );

    public static native int nativeCipherPairDecryptHeader(
            ByteBuffer stateBuf, int nonce, byte[] header3
    );

    public static native boolean nativeCipherPairDecryptPayloadAndVerifyMac(
            ByteBuffer stateBuf, byte[] payload, int payloadLen, byte[] wireMac4
    );
}
