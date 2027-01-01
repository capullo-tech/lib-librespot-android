package xyz.gianlu.librespot.dealer;

import android.os.Build;
import android.os.Debug;
import android.util.Base64;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import xyz.gianlu.librespot.common.BytesArrayList;
import xyz.gianlu.librespot.crypto.NativeCrypto;

import static org.junit.Assert.assertArrayEquals;

@RunWith(AndroidJUnit4.class)
public class DealerGzipBenchmarkTest {
    private static final String TAG = "DealerGzipBench";

    private interface BenchBody { long run() throws Exception; }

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
                "BENCH | %-38s | wall=%7.2fms | alloc=%8.1fKB | gcs=%d | chk=%d",
                label, dtNs / 1e6, (a1 - a0) / 1024.0, (g1 - g0), sink & 0xFFFF));
    }

    private static byte[] gzip(byte[] raw) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(baos)) {
            gos.write(raw);
        }
        return baos.toByteArray();
    }

    private static byte[] origDealerDecode(String[] parts) throws Exception {
        InputStream in = new GZIPInputStream(BytesArrayList.streamBase64(parts));
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(in.available());
            byte[] buffer = new byte[1024];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static byte[] fastJavaDecode(String[] parts) throws Exception {
        byte[] gz;
        if (parts.length == 1) {
            gz = Base64.decode(parts[0], Base64.DEFAULT);
        } else {
            ByteArrayOutputStream joined = new ByteArrayOutputStream();
            for (String p : parts) joined.write(Base64.decode(p, Base64.DEFAULT));
            gz = joined.toByteArray();
        }
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(gz.length * 3);
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
            return out.toByteArray();
        }
    }

    @Test
    public void benchmarkDealerBase64GunzipThreeWay() throws Exception {
        Log.i(TAG, String.format(Locale.US, "DEVICE | model=%s | abi=%s | sdk=%d",
                Build.MODEL, Arrays.toString(Build.SUPPORTED_ABIS), Build.VERSION.SDK_INT));

        int[] sizes = {512, 4096, 24576};
        int[] iters = {400, 300, 150};

        for (int s = 0; s < sizes.length; s++) {
            final int sz = sizes[s];
            final int cnt = iters[s];
            StringBuilder sb = new StringBuilder(sz);
            while (sb.length() < sz) {
                sb.append("{\"uri\":\"spotify:track:4cOdK2wGLETKBW3PvgPWqT\",\"position_ms\":12345,\"is_playing\":true,\"context_uri\":\"spotify:playlist:37i9dQZF1DXcBWIGoYBM5M\"},");
            }
            final byte[] plain = sb.substring(0, sz).getBytes(StandardCharsets.UTF_8);
            final byte[] gz = gzip(plain);
            final String[] parts;
            if (sz >= 4096) {
                int mid = gz.length / 2;
                parts = new String[]{
                        Base64.encodeToString(Arrays.copyOfRange(gz, 0, mid), Base64.NO_WRAP),
                        Base64.encodeToString(Arrays.copyOfRange(gz, mid, gz.length), Base64.NO_WRAP)
                };
            } else {
                parts = new String[]{Base64.encodeToString(gz, Base64.NO_WRAP)};
            }

            // Parity check
            assertArrayEquals("Orig parity sz=" + sz, plain, origDealerDecode(parts));
            assertArrayEquals("FastJava parity sz=" + sz, plain, fastJavaDecode(parts));
            assertArrayEquals("Native parity sz=" + sz, plain, NativeCrypto.nativeBase64Gunzip(parts));

            measure("Orig Java   B64+Gunzip (" + sz + "B x" + cnt + ")", () -> {
                long acc = 0;
                for (int i = 0; i < cnt; i++) acc += origDealerDecode(parts).length;
                return acc;
            });
            measure("Fast Java   B64+Gunzip (" + sz + "B x" + cnt + ")", () -> {
                long acc = 0;
                for (int i = 0; i < cnt; i++) acc += fastJavaDecode(parts).length;
                return acc;
            });
            measure("Native C++  B64+Gunzip (" + sz + "B x" + cnt + ")", () -> {
                long acc = 0;
                for (int i = 0; i < cnt; i++) acc += NativeCrypto.nativeBase64Gunzip(parts).length;
                return acc;
            });
        }
    }
}
