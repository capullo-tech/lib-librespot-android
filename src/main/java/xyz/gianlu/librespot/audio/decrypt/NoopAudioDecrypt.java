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

import java.nio.ByteBuffer;

/**
 * @author Gianlu
 */
public final class NoopAudioDecrypt implements AudioDecrypt {
    @Override
    public void decryptChunk(int chunkIndex, byte[] buffer) {
    }

    @Override
    public void decryptChunk(int chunkIndex, byte[] src, byte[] dst) {
        if (src != dst) {
            System.arraycopy(src, 0, dst, 0, src.length);
        }
    }

    @Override
    public void decryptChunkDirect(int chunkIndex, ByteBuffer src, ByteBuffer dst, int len) {
        if (len <= 0) return;
        if (src != dst) {
            ByteBuffer inView = src.duplicate();
            inView.position(0);
            inView.limit(len);
            dst.position(0);
            dst.limit(len);
            dst.put(inView);
            dst.flip();
        } else {
            dst.position(0);
            dst.limit(len);
        }
    }

    @Override
    public int decryptTimeMs() {
        return 0;
    }
}
