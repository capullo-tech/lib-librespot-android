package xyz.gianlu.librespot;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.Debug;
import android.os.Process;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.protobuf.ByteString;
import com.spotify.context.ContextTrackOuterClass.ContextTrack;
import com.spotify.connectstate.Player.PlayerState;
import com.spotify.connectstate.Player.ProvidedTrack;

import org.jetbrains.annotations.NotNull;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import okio.Buffer;
import okhttp3.RequestBody;
import xyz.gianlu.librespot.audio.decoders.NativeFlacDecoder;
import xyz.gianlu.librespot.audio.decoders.NativeMp3Decoder;
import xyz.gianlu.librespot.audio.decoders.NativeVorbisDecoder;
import xyz.gianlu.librespot.audio.storage.ChannelManager;
import xyz.gianlu.librespot.cache.CacheManager;
import xyz.gianlu.librespot.common.Base62;
import xyz.gianlu.librespot.common.BytesArrayList;
import xyz.gianlu.librespot.common.FisherYatesShuffle;
import xyz.gianlu.librespot.common.ProtoUtils;
import xyz.gianlu.librespot.common.Utils;
import xyz.gianlu.librespot.core.Session;
import xyz.gianlu.librespot.core.TimeProvider;
import xyz.gianlu.librespot.crypto.CipherPair;
import xyz.gianlu.librespot.crypto.Packet;
import xyz.gianlu.librespot.dealer.ApiClient;
import xyz.gianlu.librespot.dealer.MessageType;
import xyz.gianlu.librespot.mercury.RawMercuryRequest;
import xyz.gianlu.librespot.metadata.PlayableId;
import xyz.gianlu.librespot.metadata.TrackId;
import xyz.gianlu.librespot.player.PlayerConfiguration;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;
import xyz.gianlu.librespot.player.mixing.AudioSink;
import xyz.gianlu.librespot.player.mixing.MixingLine;
import xyz.gianlu.librespot.player.mixing.output.OutputAudioFormat;
import xyz.gianlu.librespot.player.mixing.output.SinkOutput;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class JavaAuditBenchmarkTest {
    private static final String TAG = "JavaAuditBench";

    private interface BenchBody {
        long run() throws Exception;
    }

    private static void measure(String label, BenchBody body) throws Exception {
        body.run(); // warmup
        System.gc();
        long a0 = Long.parseLong(Debug.getRuntimeStat("art.gc.bytes-allocated"));
        long g0 = Long.parseLong(Debug.getRuntimeStat("art.gc.gc-count"));
        long t0 = System.nanoTime();
        long sink = body.run();
        long dtNs = System.nanoTime() - t0;
        long a1 = Long.parseLong(Debug.getRuntimeStat("art.gc.bytes-allocated"));
        long g1 = Long.parseLong(Debug.getRuntimeStat("art.gc.gc-count"));
        Log.i(TAG, String.format(Locale.US,
                "BENCH | %-44s | wall=%7.2fms | alloc=%9.1fKB | gcs=%2d | chk=%d",
                label, dtNs / 1e6, (a1 - a0) / 1024.0, (g1 - g0), sink & 0xFFFF));
    }

    public static class NoopDirectSink implements SinkOutput {
        @Override
        public boolean start(@NotNull OutputAudioFormat format) {
            return true;
        }

        @Override
        public boolean supportsDirectBuffer() {
            return true;
        }

        @Override
        public void write(@NotNull ByteBuffer buffer, int offset, int len) {
        }

        @Override
        public void write(byte[] buffer, int offset, int len) {
        }

        @Override
        public void close() {
        }
    }

    private static final class ArraySeekableStream extends SeekableInputStream {
        private final byte[] data;
        private int pos = 0;
        private int mark = 0;

        ArraySeekableStream(byte[] data) {
            this.data = data;
        }

        @Override
        public void seek(int where) {
            pos = where;
        }

        @Override
        public int position() {
            return pos;
        }

        @Override
        public int size() {
            return data.length;
        }

        @Override
        public int decodedLength() {
            return data.length;
        }

        @Override
        public int available() {
            return data.length - pos;
        }

        @Override
        public boolean markSupported() {
            return true;
        }

        @Override
        public void mark(int readlimit) {
            mark = pos;
        }

        @Override
        public void reset() {
            pos = mark;
        }

        @Override
        public int read() {
            return pos >= data.length ? -1 : (data[pos++] & 0xFF);
        }

        @Override
        public int read(@NotNull byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            int n = Math.min(len, data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public long skip(long n) {
            if (n <= 0) return 0;
            long s = Math.min(n, data.length - pos);
            pos += (int) s;
            return s;
        }

        @Override
        public void close() {
        }
    }

    private static byte[] readAsset(String path) throws IOException {
        AssetManager am = InstrumentationRegistry.getInstrumentation().getContext().getAssets();
        try (InputStream in = am.open(path)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) != -1) baos.write(buf, 0, r);
            return baos.toByteArray();
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    @Test
    public void runAllJavaAuditBenchmarks() throws Exception {
        Log.i(TAG, String.format(Locale.US, "DEVICE | model=%s | abi=%s | sdk=%d",
                Build.MODEL, Arrays.toString(Build.SUPPORTED_ABIS), Build.VERSION.SDK_INT));

        // =========================================================================
        // PHASE 1: AudioSink idle spin, CacheManager hasChunk/lastChunk, Decode->Mixer
        // =========================================================================
        benchPhase1AudioSinkIdleSpin();
        benchPhase1CacheHasChunkAndLastChunk();
        benchPhase1DecodeToMixer();

        // =========================================================================
        // PHASE 2: Packet.Type, CipherPair, TimeProvider, Dealer/Base64, ApiClient, Mercury
        // =========================================================================
        benchPhase2PacketType();
        benchPhase2CipherPair();
        benchPhase2TimeProvider();
        benchPhase2MessageTypeAndBase64();
        benchPhase2ApiProtoBody();
        benchPhase2MercuryAndBytesArrayList();

        // =========================================================================
        // PHASE 3: ProtoUtils exceptions, JSON->Tracks, PlayableId, Utils Hex/Split, Shuffle
        // =========================================================================
        benchPhase3ProtoUtilsExceptions();
        benchPhase3JsonToContextTracks();
        benchPhase3PlayableIdAndUtilsHex();
        benchPhase3FisherYatesShuffle();
    }

    private void benchPhase1AudioSinkIdleSpin() throws Exception {
        PlayerConfiguration conf = new PlayerConfiguration.Builder()
                .setOutput(PlayerConfiguration.AudioOutput.CUSTOM)
                .setOutputClass(NoopDirectSink.class.getName())
                .build();

        AudioSink sink = new AudioSink(conf, ex -> {
        });
        try {
            Thread.sleep(30); // let sink thread settle into paused wait
            System.gc();
            long cpu0 = Process.getElapsedCpuTime();
            long a0 = Long.parseLong(Debug.getRuntimeStat("art.gc.bytes-allocated"));
            long t0 = System.nanoTime();
            sink.resume(); // unpaused, but NO active mixer channel (loading/buffering window!)
            Thread.sleep(300);
            sink.pause(false);
            long dtNs = System.nanoTime() - t0;
            long cpu1 = Process.getElapsedCpuTime();
            long a1 = Long.parseLong(Debug.getRuntimeStat("art.gc.bytes-allocated"));
            Log.i(TAG, String.format(Locale.US,
                    "BENCH | %-44s | wall=%7.2fms | cpu=%5dms | alloc=%9.1fKB",
                    "P1 AudioSink idle-unpaused (300ms)", dtNs / 1e6, (cpu1 - cpu0), (a1 - a0) / 1024.0));
        } finally {
            sink.close();
        }
    }

    private void benchPhase1CacheHasChunkAndLastChunk() throws Exception {
        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File cacheDir = new File(ctx.getCacheDir(), "java_audit_bench_cache");
        deleteRecursive(cacheDir);
        Session.Configuration conf = new Session.Configuration.Builder()
                .setCacheEnabled(true)
                .setCacheDir(cacheDir)
                .build();

        CacheManager cm = new CacheManager(conf);
        try {
            String streamId = "0123456789abcdef0123456789abcdef01234567";
            CacheManager.Handler handler = cm.getHandler(streamId);
            assertNotNull(handler);
            byte[] fullChunk = new byte[ChannelManager.CHUNK_SIZE];
            Arrays.fill(fullChunk, (byte) 0x5A);
            ByteBuffer direct = ByteBuffer.allocateDirect(ChannelManager.CHUNK_SIZE);
            direct.put(fullChunk);
            direct.flip();

            // Write 10 full chunks + 1 final partial chunk (40 KB)
            int fullCount = 10;
            for (int i = 0; i < fullCount; i++) {
                direct.clear();
                direct.put(fullChunk);
                direct.flip();
                handler.writeChunkDirect(direct, ChannelManager.CHUNK_SIZE, i);
            }
            int partialLen = 40_000;
            direct.clear();
            direct.put(fullChunk, 0, partialLen);
            direct.flip();
            handler.writeChunkDirect(direct, partialLen, fullCount);

            boolean lastChunkHit = handler.hasChunk(fullCount);
            Log.i(TAG, String.format(Locale.US,
                    "BENCH | %-44s | hit=%b",
                    "P1 CacheManager last-partial-chunk hasChunk", lastChunkHit));

            measure("P1 CacheManager hasChunk HIT (x5000)", () -> {
                long acc = 0;
                for (int i = 0; i < 5000; i++) {
                    if (handler.hasChunk(i % fullCount)) acc++;
                }
                return acc;
            });

            measure("P1 CacheManager hasChunk MISS (x5000)", () -> {
                long acc = 0;
                for (int i = 0; i < 5000; i++) {
                    if (!handler.hasChunk(fullCount + 1 + (i % 20))) acc++;
                }
                return acc;
            });

            handler.close();
        } finally {
            cm.close();
            deleteRecursive(cacheDir);
        }
    }

    private void benchPhase1DecodeToMixer() throws Exception {
        byte[] ogg = readAsset("test/sample.ogg");
        byte[] mp3 = readAsset("test/sample.mp3");
        byte[] flac = readAsset("test/sample.flac");

        measure("P1 NativeVorbis -> MixingLine (x10)", () -> runDecodeToMixer(ogg, 0, 10));
        measure("P1 NativeMp3    -> MixingLine (x10)", () -> runDecodeToMixer(mp3, 1, 10));
        measure("P1 NativeFlac   -> MixingLine (x10)", () -> runDecodeToMixer(flac, 2, 10));
    }

    private long runDecodeToMixer(byte[] encoded, int kind, int reps) throws Exception {
        long totalBytes = 0;
        ByteBuffer outBuf = ByteBuffer.allocateDirect(Decoder.BUFFER_SIZE * 2);
        for (int r = 0; r < reps; r++) {
            final MixingLine line = new MixingLine();
            final MixingLine.MixingOutput ch = line.firstOut();
            final Decoder dec = kind == 0
                    ? new NativeVorbisDecoder(new ArraySeekableStream(encoded), 0.85f, 3000)
                    : kind == 1
                    ? new NativeMp3Decoder(new ArraySeekableStream(encoded), 0.85f, 3000)
                    : new NativeFlacDecoder(new ArraySeekableStream(encoded), 0.85f, 3000);
            final java.util.concurrent.atomic.AtomicBoolean prodDone = new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicReference<Throwable> prodErr = new java.util.concurrent.atomic.AtomicReference<>();
            ch.toggle(true, dec.getAudioFormat());
            Thread producer = new Thread(() -> {
                try {
                    while (dec.writeSomeTo(ch) >= 0) {
                        // keep pushing decoded PCM into MixingLine
                    }
                } catch (Throwable t) {
                    prodErr.set(t);
                } finally {
                    prodDone.set(true);
                    ch.toggle(false, null);
                    try {
                        dec.close();
                    } catch (IOException ignored) {
                    }
                }
            }, "bench-dec-prod");
            producer.start();
            try {
                while (true) {
                    int rd = line.readDirect(outBuf, outBuf.capacity());
                    if (rd > 0) {
                        totalBytes += rd;
                    } else if (prodDone.get()) {
                        break;
                    }
                }
            } finally {
                producer.join();
                line.close();
            }
            if (prodErr.get() != null) {
                throw new RuntimeException(prodErr.get());
            }
        }
        return totalBytes;
    }

    private void benchPhase2PacketType() throws Exception {
        final byte[] cmds = {
                Packet.Type.MercuryReq.val,
                Packet.Type.MercuryEvent.val,
                Packet.Type.StreamChunkRes.val,
                Packet.Type.Ping.val,
                Packet.Type.AesKey.val
        };
        measure("P2 Packet.Type.parse (x200k)", () -> {
            long acc = 0;
            for (int i = 0; i < 200_000; i++) {
                Packet.Type t = Packet.Type.parse(cmds[i % cmds.length]);
                if (t != null) acc += t.ordinal();
            }
            return acc;
        });
    }

    private void benchPhase2CipherPair() throws Exception {
        byte[] sendKey = new byte[32];
        byte[] recvKey = new byte[32];
        for (int i = 0; i < 32; i++) {
            sendKey[i] = (byte) (i * 7 + 1);
            recvKey[i] = (byte) (i * 13 + 3);
        }

        int[] sizes = {64, 1024, 16384};
        int[] counts = {10_000, 5_000, 1_500};
        for (int s = 0; s < sizes.length; s++) {
            final int sz = sizes[s];
            final int cnt = counts[s];
            final byte[] payload = new byte[sz];
            new Random(42 + sz).nextBytes(payload);
            measure("P2 CipherPair roundtrip (" + sz + "B x" + cnt + ")", () -> {
                CipherPair tx = new CipherPair(sendKey, recvKey);
                CipherPair rx = new CipherPair(recvKey, sendKey);
                ByteArrayOutputStream wire = new ByteArrayOutputStream(cnt * (sz + 8));
                for (int i = 0; i < cnt; i++) {
                    tx.sendEncoded(wire, Packet.Type.StreamChunkRes.val, payload);
                }
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));
                long acc = 0;
                for (int i = 0; i < cnt; i++) {
                    Packet p = rx.receiveEncoded(in);
                    acc += p.payload.length;
                }
                return acc;
            });
        }
    }

    private void benchPhase2TimeProvider() throws Exception {
        measure("P2 TimeProvider.currentTimeMillis (x500k)", () -> {
            long acc = 0;
            for (int i = 0; i < 500_000; i++) {
                acc += TimeProvider.currentTimeMillis();
            }
            return acc;
        });

        measure("P2 TimeProvider 4-thread contend (4x100k)", () -> {
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(4);
            AtomicLong acc = new AtomicLong();
            for (int t = 0; t < 4; t++) {
                new Thread(() -> {
                    try {
                        start.await();
                        long local = 0;
                        for (int i = 0; i < 100_000; i++) {
                            local += TimeProvider.currentTimeMillis();
                        }
                        acc.addAndGet(local);
                    } catch (InterruptedException ignored) {
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            start.countDown();
            done.await();
            return acc.get();
        });
    }

    private void benchPhase2MessageTypeAndBase64() throws Exception {
        final String[] types = {"message", "pong", "request", "ping"};
        measure("P2 MessageType.parse (x200k)", () -> {
            long acc = 0;
            for (int i = 0; i < 200_000; i++) {
                acc += MessageType.parse(types[i & 3]).ordinal();
            }
            return acc;
        });

        final byte[] raw = new byte[1024];
        new Random(7).nextBytes(raw);
        final String b64 = Utils.toBase64(raw);
        measure("P2 Utils.toBase64+fromBase64 (1KB x10k)", () -> {
            long acc = 0;
            for (int i = 0; i < 10_000; i++) {
                String enc = Utils.toBase64(raw);
                byte[] dec = Utils.fromBase64(b64);
                acc += enc.length() + dec.length;
            }
            return acc;
        });
    }

    private void benchPhase2ApiProtoBody() throws Exception {
        PlayerState.Builder ps = PlayerState.newBuilder()
                .setContextUri("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M")
                .setTimestamp(1700000000000L)
                .setPositionAsOfTimestamp(42000L)
                .setIsPlaying(true);
        for (int i = 0; i < 64; i++) {
            ps.addNextTracks(ProvidedTrack.newBuilder()
                    .setUri("spotify:track:4cOdK2wGLETKBW3PvgPWqT")
                    .setUid("uid-" + i)
                    .setProvider("context")
                    .putMetadata("iteration", "0")
                    .build());
        }
        final PlayerState msg = ps.build();
        final Buffer sink = new Buffer();

        measure("P2 ApiClient.protoBody writeTo (x10k)", () -> {
            long acc = 0;
            for (int i = 0; i < 10_000; i++) {
                RequestBody body = ApiClient.protoBody(msg);
                acc += body.contentType().toString().length();
                body.writeTo(sink);
                acc += sink.size();
                sink.clear();
            }
            return acc;
        });
    }

    private void benchPhase2MercuryAndBytesArrayList() throws Exception {
        measure("P2 RawMercuryRequest.get (x50k)", () -> {
            long acc = 0;
            for (int i = 0; i < 50_000; i++) {
                RawMercuryRequest req = RawMercuryRequest.get("hm://context-resolve/v1/spotify:playlist:37i9dQZF1DXcBWIGoYBM5M");
                acc += System.identityHashCode(req);
            }
            return acc;
        });
    }

    private void benchPhase3ProtoUtilsExceptions() throws Exception {
        final List<ContextTrack> tracks = new ArrayList<>(100);
        for (int i = 0; i < 100; i++) {
            tracks.add(ContextTrack.newBuilder()
                    .setUri("spotify:track:4cOdK2wGLETKBW3PvgPWqT")
                    .setUid("u" + i)
                    .putMetadata("iteration", "0")
                    .build());
        }
        final String ctxUri = "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M";

        measure("P3 ProtoUtils.toProvidedTrack+isQueued (2k)", () -> {
            long acc = 0;
            for (int r = 0; r < 20; r++) {
                for (int i = 0; i < tracks.size(); i++) {
                    ContextTrack t = tracks.get(i);
                    if (ProtoUtils.isQueued(t)) acc++;
                    ProvidedTrack pt = ProtoUtils.toProvidedTrack(t, ctxUri);
                    if (pt != null) acc += pt.getUri().length();
                }
            }
            return acc;
        });
    }

    private void benchPhase3JsonToContextTracks() throws Exception {
        final JsonArray array = new JsonArray();
        String[] sampleIds = {
                "4cOdK2wGLETKBW3PvgPWqT",
                "0VjIjW4GlUZAMYd2vXMi3b",
                "7qiZfU4dY1lWllzX7mPBI3",
                "3n3Ppam7vgaVa1iaRUc9Lp",
                "6habFhsOp2NvshLv26DqMb"
        };
        for (int i = 0; i < 1000; i++) {
            JsonObject obj = new JsonObject();
            obj.addProperty("uri", "spotify:track:" + sampleIds[i % sampleIds.length]);
            obj.addProperty("uid", "uid" + i);
            JsonObject meta = new JsonObject();
            meta.addProperty("context_index", String.valueOf(i));
            meta.addProperty("iteration", "0");
            obj.add("metadata", meta);
            array.add(obj);
        }

        measure("P3 ProtoUtils.jsonToContextTracks (1k x5)", () -> {
            long acc = 0;
            for (int r = 0; r < 5; r++) {
                List<ContextTrack> list = ProtoUtils.jsonToContextTracks(array);
                acc += list.size();
            }
            return acc;
        });
    }

    private void benchPhase3PlayableIdAndUtilsHex() throws Exception {
        final String[] uris = {
                "spotify:track:4cOdK2wGLETKBW3PvgPWqT",
                "spotify:episode:512ojhOuo1ktJprKbVcKyQ",
                "spotify:track:0VjIjW4GlUZAMYd2vXMi3b",
                "spotify:track:7qiZfU4dY1lWllzX7mPBI3"
        };
        final ContextTrack matchTrack = ContextTrack.newBuilder()
                .setUri(uris[0])
                .setGid(ByteString.copyFrom(PlayableId.fromUri(uris[0]).getGid()))
                .build();

        measure("P3 PlayableId fromUri+uri+gid+match (x5k)", () -> {
            long acc = 0;
            for (int i = 0; i < 5_000; i++) {
                PlayableId id = PlayableId.fromUri(uris[i & 3]);
                acc += id.toSpotifyUri().length();
                acc += id.toSpotifyUri().length(); // repeat access (cacheable)
                acc += id.getGid().length;
                if (id.matches(matchTrack)) acc++;
            }
            return acc;
        });

        final ByteString gidBs = matchTrack.getGid();
        final String hexStr = Utils.bytesToHex(gidBs).toLowerCase(Locale.ROOT);
        measure("P3 Utils bytesToHex(BS)+hexToBytes (x50k)", () -> {
            long acc = 0;
            for (int i = 0; i < 50_000; i++) {
                String h = Utils.bytesToHex(gidBs);
                byte[] b = Utils.hexToBytes(hexStr);
                acc += h.length() + b.length;
            }
            return acc;
        });

        final String rangeStr = "bytes 0-131071/4829104";
        measure("P3 Utils.split (x100k)", () -> {
            long acc = 0;
            for (int i = 0; i < 100_000; i++) {
                String[] parts = Utils.split(rangeStr, '/');
                acc += parts[1].length();
            }
            return acc;
        });
    }

    private void benchPhase3FisherYatesShuffle() throws Exception {
        final List<Integer> list = new ArrayList<>(5_000);
        for (int i = 0; i < 5_000; i++) list.add(i);
        final FisherYatesShuffle<Integer> shuffler = new FisherYatesShuffle<>(new Random(12345));

        measure("P3 FisherYatesShuffle.shuffle (5k x50)", () -> {
            long acc = 0;
            for (int i = 0; i < 50; i++) {
                shuffler.shuffle(list, 0, list.size(), false);
                acc += list.get(0);
            }
            return acc;
        });
    }
}
