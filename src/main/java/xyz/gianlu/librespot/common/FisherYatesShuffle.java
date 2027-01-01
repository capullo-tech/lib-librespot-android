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

package xyz.gianlu.librespot.common;

import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * @author Gianlu
 */
public final class FisherYatesShuffle<I> {
    private static final long LCG_MULT = 0x5DEECE66DL;
    private static final long LCG_ADD = 0xBL;
    private static final long LCG_MASK = (1L << 48) - 1;

    private final Random random;
    private volatile long currentSeed;
    private volatile int sizeForSeed = -1;

    public FisherYatesShuffle(@NotNull Random random) {
        this.random = random;
    }

    /**
     * Local non-atomic LCG bit-identical to {@link java.util.Random#nextInt(int)} (zero AtomicLong CAS ops).
     */
    private static final class FastLcg {
        private long seed;

        FastLcg(long seed) {
            this.seed = (seed ^ LCG_MULT) & LCG_MASK;
        }

        private int next31() {
            seed = (seed * LCG_MULT + LCG_ADD) & LCG_MASK;
            return (int) (seed >>> 17);
        }

        int nextInt(int bound) {
            int r = next31();
            int m = bound - 1;
            if ((bound & m) == 0) {
                return (int) ((bound * (long) r) >> 31);
            }
            int u = r;
            while (u - (r = u % bound) + m < 0) {
                u = next31();
            }
            return r;
        }
    }

    private static int[] getShuffleExchanges(int size, long seed) {
        int[] exchanges = new int[size - 1];
        FastLcg rand = new FastLcg(seed);
        for (int i = size - 1; i > 0; i--) {
            exchanges[size - 1 - i] = rand.nextInt(i + 1);
        }
        return exchanges;
    }

    public void shuffle(@NotNull List<I> list, boolean saveSeed) {
        shuffle(list, 0, list.size(), saveSeed);
    }

    /**
     * Shuffle the given list inline with zero temporary array allocation.
     *
     * @param list     the list.
     * @param from     lower bound index (inclusive).
     * @param to       top bound index (exclusive).
     * @param saveSeed whether the seed should be saved.
     */
    public void shuffle(@NotNull List<I> list, int from, int to, boolean saveSeed) {
        int size = to - from;
        if (size <= 1) {
            if (saveSeed) {
                currentSeed = random.nextLong();
                sizeForSeed = size;
            }
            return;
        }

        long seed = random.nextLong();
        if (saveSeed) {
            currentSeed = seed;
            sizeForSeed = size;
        }

        FastLcg rand = new FastLcg(seed);
        for (int i = size - 1; i > 0; i--) {
            int n = rand.nextInt(i + 1);
            if (n != i) {
                Collections.swap(list, from + n, from + i);
            }
        }
    }

    public void unshuffle(@NotNull List<I> list) {
        unshuffle(list, 0, list.size());
    }

    /**
     * Unshuffle the give list. The seed will be zeroed after this call.
     *
     * @param list the list.
     * @param from lower bound index (inclusive).
     * @param to   top bound index (exclusive).
     */
    public void unshuffle(@NotNull List<I> list, int from, int to) {
        if (currentSeed == 0) throw new IllegalStateException("Current seed is zero!");
        int size = to - from;
        if (sizeForSeed != size) throw new IllegalStateException("Size mismatch! Cannot unshuffle.");

        if (size > 1) {
            int[] exchanges = getShuffleExchanges(size, currentSeed);
            for (int i = 1; i < size; i++) {
                int n = exchanges[size - i - 1];
                if (n != i) {
                    Collections.swap(list, from + n, from + i);
                }
            }
        }

        currentSeed = 0;
        sizeForSeed = -1;
    }

    public boolean canUnshuffle(int size) {
        return currentSeed != 0 && sizeForSeed == size;
    }
}
