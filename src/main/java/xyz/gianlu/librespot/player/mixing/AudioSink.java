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

package xyz.gianlu.librespot.player.mixing;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.gianlu.librespot.player.Player;
import xyz.gianlu.librespot.player.PlayerConfiguration;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.mixing.output.*;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * @author devgianlu
 */
public final class AudioSink implements Runnable, Closeable {
    private final Object pauseLock = new Object();
    private final SinkOutput output;
    private final MixingLine mixing = new MixingLine();
    private final Thread thread;
    private final Listener listener;
    private volatile boolean closed = false;
    private volatile boolean paused = true;

    /**
     * Creates a new sink from the current {@param conf}. Also sets the initial volume.
     */
    public AudioSink(@NotNull PlayerConfiguration conf, @NotNull Listener listener) {
        this.listener = listener;
        switch (conf.output) {
            case CUSTOM:
                if (conf.outputClass == null || conf.outputClass.isEmpty())
                    throw new IllegalArgumentException("Custom output sink class not configured!");

                Object[] params = conf.outputClassParams;
                if (params == null) params = new Object[0];
                output = initCustomOutputSink(conf.outputClass, params);
                break;
            default:
                throw new IllegalArgumentException("Unknown output: " + conf.output);
        }

        if (conf.bypassSinkVolume) setVolume(Player.VOLUME_MAX);
        else setVolume(conf.initialVolume);

        thread = new Thread(this, "player-audio-sink");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    @NotNull
    private static SinkOutput initCustomOutputSink(@NotNull String className, Object... params) {
        try {
            Class<?>[] parameterTypes = new Class<?>[params.length];
            for (int i = 0; i < params.length; i++)
                parameterTypes[i] = params[i].getClass();

            Class<?> clazz = Class.forName(className);
            return (SinkOutput) clazz.getConstructor(parameterTypes).newInstance(params);
        } catch (ReflectiveOperationException | ClassCastException ex) {
            throw new IllegalArgumentException("Invalid custom output sink class: " + className, ex);
        }
    }

    public void clearOutputs() {
        mixing.firstOut().clear();
        mixing.secondOut().clear();
    }

    /**
     * @return A free output stream or {@code null} if both are in use.
     */
    @Nullable
    public MixingLine.MixingOutput someOutput() {
        return mixing.someOut();
    }

    /**
     * Resumes the sink.
     */
    public void resume() {
        synchronized (pauseLock) {
            paused = false;
            pauseLock.notifyAll();
        }
        mixing.wakeReaders();
    }

    /**
     * Pauses the sink and then releases the underling output if specified by {@param release}.
     */
    public void pause(boolean release) {
        synchronized (pauseLock) {
            paused = true;
        }
        mixing.wakeReaders();
        if (release) output.release();
    }

    /**
     * Flushes the sink.
     */
    public void flush() {
        output.flush();
    }

    /**
     * Sets the volume accordingly.
     *
     * @param volume The volume value from 0 to {@link Player#VOLUME_MAX}, inclusive.
     */
    public void setVolume(int volume) {
        if (volume < 0 || volume > Player.VOLUME_MAX)
            throw new IllegalArgumentException("Invalid volume: " + volume);

        float volumeNorm = ((float) volume) / Player.VOLUME_MAX;
        if (output.setVolume(volumeNorm)) mixing.setGlobalGain(1);
        else mixing.setGlobalGain(volumeNorm);
    }

    @Override
    public void close() {
        closed = true;
        synchronized (pauseLock) {
            pauseLock.notifyAll();
        }
        mixing.wakeReaders();
        thread.interrupt();

        clearOutputs();
        mixing.close();
    }

    @Override
    public void run() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
            // Host JVM or restricted environment without Android Process API
        }

        final boolean useDirect = output.supportsDirectBuffer();
        final ByteBuffer directBuffer = useDirect ? ByteBuffer.allocateDirect(Decoder.BUFFER_SIZE * 4) : null;
        final byte[] buffer = useDirect ? null : new byte[Decoder.BUFFER_SIZE * 4];

        boolean started = false;
        while (!closed) {
            if (paused) {
                output.stop();
                started = false;

                synchronized (pauseLock) {
                    while (paused && !closed) {
                        try {
                            pauseLock.wait();
                        } catch (InterruptedException ex) {
                            break;
                        }
                    }
                }
            } else {
                try {
                    if (!started || mixing.switchFormat) {
                        OutputAudioFormat format = mixing.getFormat();
                        if (format != null) started = output.start(format);
                        mixing.switchFormat = false;
                    }

                    int count;
                    if (useDirect) {
                        count = mixing.readDirect(directBuffer, directBuffer.capacity());
                        if (count > 0) {
                            directBuffer.position(0);
                            directBuffer.limit(count);
                            output.write(directBuffer, 0, count);
                        }
                    } else {
                        count = mixing.read(buffer);
                        if (count > 0) output.write(buffer, 0, count);
                    }

                    if (count == 0 && !paused && !closed) {
                        if (!mixing.awaitActiveOrWake()) {
                            break;
                        }
                    } else if (count < 0) {
                        break;
                    }
                } catch (IOException | SinkException ex) {
                    if (closed) break;

                    pause(true);
                    listener.sinkError(ex);
                }
            }
        }

        try {
            output.drain();
            output.close();
        } catch (IOException ignored) {
        }
    }

    public interface Listener {
        void sinkError(@NotNull Exception ex);
    }
}
