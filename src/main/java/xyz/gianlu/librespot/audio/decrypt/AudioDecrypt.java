/*
 * Copyright 2021 devgianlu
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package xyz.gianlu.librespot.audio.decrypt;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * @author Gianlu
 */
public interface AudioDecrypt {
    void decryptChunk(int chunkIndex, byte[] buffer) throws IOException;

    default void decryptChunk(int chunkIndex, byte[] src, byte[] dst) throws IOException {
        if (src != dst) {
            System.arraycopy(src, 0, dst, 0, src.length);
        }
        decryptChunk(chunkIndex, dst);
    }

    /**
     * Decrypts {@code len} bytes from 0-based direct/heap {@code src} into 0-based {@code dst}.
     * {@code src} and {@code dst} may reference the same buffer for in-place decryption.
     */
    default void decryptChunkDirect(int chunkIndex, ByteBuffer src, ByteBuffer dst, int len) throws IOException {
        if (len <= 0) return;
        byte[] tmp = new byte[len];
        ByteBuffer inView = src.duplicate();
        inView.position(0);
        inView.limit(len);
        inView.get(tmp);
        decryptChunk(chunkIndex, tmp);
        dst.position(0);
        dst.limit(len);
        dst.put(tmp);
        dst.flip();
    }

    int decryptTimeMs();
}
