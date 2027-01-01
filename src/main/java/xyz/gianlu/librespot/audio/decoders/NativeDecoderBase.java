package xyz.gianlu.librespot.audio.decoders;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.audio.AbsChunkedInputStream;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;
import xyz.gianlu.librespot.player.mixing.MixingLine;
import xyz.gianlu.librespot.player.mixing.output.OutputAudioFormat;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Shared base class for JNI-backed decoders.
 * <p>
 * Guarantees:
 * - Zero steady-state heap allocations during {@link #readInternal(OutputStream)}.
 * - Direct zero-upcall reads from native off-heap {@code NativeChunkStore} when backed by
 *   a native-enabled {@link AbsChunkedInputStream}.
 * - Direct native-to-native handoff into {@link MixingLine} when backed by the native mixer
 *   (zero Java PCM {@code byte[]} copy).
 * - Output chunks are capped at {@code Decoder.BUFFER_SIZE * 2} (4096 bytes), staying
 *   safely below {@code MixingLine}'s circular buffer capacity.
 * - Thread-safe {@link #close()} unblocks any in-flight stream read before freeing native state.
 * - Lock-free {@link #time()} for UI / crossfade polling.
 */
abstract class NativeDecoderBase extends Decoder {
    private static final Logger LOGGER = LoggerFactory.getLogger(NativeDecoderBase.class);
    private static final int PCM_BUFFER_BYTES = Decoder.BUFFER_SIZE * 4; // 8192 bytes (half of NativeRingBuffer 16 KB)

    private final Object nativeLock = new Object();
    private final AbsChunkedInputStream chunkedStream;
    private byte[] pcmBuffer;
    private long nativeHandle;
    private volatile int currentTimeMs = 0;

    NativeDecoderBase(
            int codecType,
            @NotNull SeekableInputStream audioIn,
            float normalizationFactor,
            int duration
    ) throws IOException, DecoderException {
        super(audioIn, normalizationFactor, duration);

        if (!NativeDecoders.isAvailable()) {
            throw new DecoderException("Native decoder library is not loaded");
        }

        this.chunkedStream = (audioIn instanceof AbsChunkedInputStream) ? (AbsChunkedInputStream) audioIn : null;

        seekZero = audioIn.position();
        int totalSize = audioIn.size();
        int[] formatInfo = new int[2];

        long chunkStoreHandle = (chunkedStream != null) ? chunkedStream.acquireNativeChunkStoreForDecoder() : 0;
        long handle;
        try {
            handle = NativeDecoders.nativeOpen(
                    codecType, this, chunkStoreHandle, seekZero, totalSize, normalizationFactor, duration, formatInfo
            );
        } finally {
            if (chunkedStream != null && chunkStoreHandle != 0) {
                chunkedStream.releaseNativeChunkStoreForDecoder(chunkStoreHandle);
            }
        }
        if (handle == 0) {
            throw new DecoderException("Failed opening native decoder (codec=" + codecType + ")");
        }

        this.nativeHandle = handle;
        int sampleRate = formatInfo[0];
        int channels = formatInfo[1];
        setAudioFormat(new OutputAudioFormat(sampleRate, 16, channels, true, false));
    }

    /**
     * Called from native {@code StreamReader} to refill its 16 KB input buffer (fallback path).
     */
    @SuppressWarnings("unused")
    int jniRead(byte[] buf, int maxLen) {
        if (closed) return -1;
        try {
            int n = audioIn.read(buf, 0, maxLen);
            return n <= 0 ? 0 : n;
        } catch (IOException ex) {
            if (!closed) {
                LOGGER.debug("Stream read failed in native decoder", ex);
            }
            return -1;
        }
    }

    /**
     * Called from native {@code StreamReader} when executing a lazy seek (fallback path).
     */
    @SuppressWarnings("unused")
    boolean jniSeek(int absoluteOffset) {
        if (closed) return false;
        try {
            audioIn.seek(absoluteOffset);
            return true;
        } catch (IOException ex) {
            if (!closed) {
                LOGGER.debug("Stream seek failed in native decoder (offset={})", absoluteOffset, ex);
            }
            return false;
        }
    }

    /**
     * Called from native {@code StreamReader} ONLY when a chunk is not yet resident in
     * {@code NativeChunkStore}. Runs Java's fetch, cache-read, retry, and HaltListener flow.
     */
    @SuppressWarnings("unused")
    boolean jniEnsureChunk(int chunkIndex) {
        if (closed || chunkedStream == null) return false;
        try {
            return chunkedStream.ensureChunkAvailable(chunkIndex);
        } catch (IOException ex) {
            if (!closed) {
                LOGGER.debug("Chunk fetch failed in native decoder (chunk={})", chunkIndex, ex);
            }
            return false;
        }
    }

    /**
     * Called from native {@code StreamReader} at most once per 128 KB chunk to trigger
     * non-blocking lookahead prefetching when ahead chunks are not yet requested.
     */
    @SuppressWarnings("unused")
    void jniTriggerPrefetch(int chunkIndex) {
        if (!closed && chunkedStream != null) {
            chunkedStream.prefetchFromChunk(chunkIndex);
        }
    }

    @Override
    protected int readInternal(@NotNull OutputStream out) throws IOException, DecoderException {
        if (closed) return -1;

        // Fast path: decode directly into native MixingLine ring buffer (zero Java byte[] copy).
        if (out instanceof MixingLine.MixingOutput) {
            MixingLine.MixingOutput mixOut = (MixingLine.MixingOutput) out;
            if (mixOut.isNativeDirectEligible()) {
                long packed;
                synchronized (nativeLock) {
                    if (closed || nativeHandle == 0) return -1;
                    packed = mixOut.decodeDirectlyFromPacked(nativeHandle, this, PCM_BUFFER_BYTES);
                    if (packed > 0) {
                        currentTimeMs = (int) (packed >>> 32);
                    }
                }
                if (packed == 0) return -1;
                if (packed < 0) {
                    if (closed) return -1;
                    throw new IOException("Native decoder failed reading stream");
                }
                return (int) (packed & 0xFFFFFFFFL);
            }
        }

        if (pcmBuffer == null) {
            pcmBuffer = new byte[PCM_BUFFER_BYTES];
        }

        long packed;
        synchronized (nativeLock) {
            if (closed || nativeHandle == 0) return -1;
            packed = NativeDecoders.nativeDecodePacked(nativeHandle, this, pcmBuffer, pcmBuffer.length);
            if (packed > 0) {
                currentTimeMs = (int) (packed >>> 32);
            }
        }

        if (packed == 0) {
            return -1;
        }
        if (packed < 0) {
            if (closed) return -1;
            throw new IOException("Native decoder failed reading stream");
        }

        int bytesProduced = (int) (packed & 0xFFFFFFFFL);
        out.write(pcmBuffer, 0, bytesProduced);
        return bytesProduced;
    }

    @Override
    public void seek(int positionMs) {
        if (positionMs < 0) positionMs = 0;
        synchronized (nativeLock) {
            if (closed || nativeHandle == 0) return;
            if (NativeDecoders.nativeSeek(nativeHandle, this, positionMs)) {
                currentTimeMs = NativeDecoders.nativeGetTimeMs(nativeHandle);
            }
        }
    }

    @Override
    public int time() {
        return currentTimeMs;
    }

    @Override
    public void close() throws IOException {
        // Close audioIn first so any in-flight jniRead()/jniEnsureChunk() unblocks before acquiring nativeLock.
        super.close();
        synchronized (nativeLock) {
            if (nativeHandle != 0) {
                NativeDecoders.nativeClose(nativeHandle);
                nativeHandle = 0;
            }
        }
    }
}
