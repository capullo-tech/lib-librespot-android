package xyz.gianlu.librespot.cache;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.Arrays;

import xyz.gianlu.librespot.core.Session;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

@RunWith(AndroidJUnit4.class)
public class CacheManagerTest {

    @Test
    public void sharedHandlerSurvivesRepeatOneCloseAndDoubleClose() throws Exception {
        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File cacheDir = new File(ctx.getCacheDir(), "cache_manager_refcount_test_" + System.nanoTime());
        assertTrue(cacheDir.mkdirs());

        Session.Configuration conf = new Session.Configuration.Builder()
                .setCacheEnabled(true)
                .setDoCacheCleanUp(false)
                .setCacheDir(cacheDir)
                .build();

        String streamId = "3aeaea2d9e177c0b48a438515be3883887142524";
        byte[] chunk0 = new byte[CHUNK_SIZE];
        Arrays.fill(chunk0, (byte) 0x42);

        try (CacheManager manager = new CacheManager(conf)) {
            CacheManager.Handler first = manager.getHandler(streamId);
            CacheManager.Handler second = manager.getHandler(streamId);
            assertNotNull(first);
            assertNotNull(second);

            first.writeChunk(chunk0, 0);

            // Simulate finishing entry closing (including idempotent double-close)
            // while preloaded Repeat-One entry still holds its lease.
            first.close();
            first.close();

            assertTrue("Second handler must still see cached chunk without EBADF", second.hasChunk(0));
            byte[] readBack = second.readChunk(0);
            assertArrayEquals(chunk0, readBack);

            second.close();

            // Re-opening after all leases released must open a fresh file handle cleanly.
            try (CacheManager.Handler third = manager.getHandler(streamId)) {
                assertNotNull(third);
                assertTrue(third.hasChunk(0));
                assertArrayEquals(chunk0, third.readChunk(0));
            }
        } finally {
            deleteRecursively(cacheDir);
        }
    }

    private static void deleteRecursively(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
