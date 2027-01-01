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

package xyz.gianlu.librespot.player.crossfade;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Range;

import java.util.Arrays;

/**
 * Lookup interpolator based on <a href="https://www.embeddedrelated.com/showcode/345.php>this snippet</a>.
 */
class LookupInterpolator implements GainInterpolator {
    private final float[] tx;
    private final float[] ty;
    private final float[] slopes;
    private int lastIndex = 0;

    private LookupInterpolator(float[] x, float[] y) {
        this.tx = x;
        this.ty = y;
        int segs = Math.max(0, x.length - 1);
        this.slopes = new float[segs];
        for (int i = 0; i < segs; i++) {
            float dy = y[i + 1] - y[i];
            float dx = x[i + 1] - x[i];
            this.slopes[i] = (dy == 0f || dx == 0f) ? 0f : (dy / dx);
        }
    }

    /**
     * Used to parse the 'fade_curve' JSON array
     */
    @NotNull
    static LookupInterpolator fromJson(@NotNull JsonArray curve) {
        float[] x = new float[curve.size()];
        float[] y = new float[curve.size()];
        for (int i = 0; i < curve.size(); i++) {
            JsonObject obj = curve.get(i).getAsJsonObject();
            x[i] = obj.get("x").getAsFloat();
            y[i] = obj.get("y").getAsFloat();
        }

        return new LookupInterpolator(x, y);
    }

    @Override
    public String toString() {
        return "LookupInterpolator{" +
                "tx=" + Arrays.toString(tx) +
                ", ty=" + Arrays.toString(ty) +
                '}';
    }

    @Override
    public float interpolate(@Range(from = 0, to = 1) float ix) {
        int last = tx.length - 1;
        if (ix >= tx[last]) return ty[last];
        else if (ix <= tx[0]) return ty[0];

        int idx = lastIndex;
        if (idx < last && ix >= tx[idx] && ix <= tx[idx + 1]) {
            float slope = slopes[idx];
            return slope == 0f ? ty[idx] : ty[idx] + (ix - tx[idx]) * slope;
        }
        int next = idx + 1;
        if (next < last && ix >= tx[next] && ix <= tx[next + 1]) {
            lastIndex = next;
            float slope = slopes[next];
            return slope == 0f ? ty[next] : ty[next] + (ix - tx[next]) * slope;
        }

        for (int i = 0; i < last; i++) {
            if (ix >= tx[i] && ix <= tx[i + 1]) {
                lastIndex = i;
                float slope = slopes[i];
                return slope == 0f ? ty[i] : ty[i] + (ix - tx[i]) * slope;
            }
        }

        throw new IllegalArgumentException(String.format("Could not interpolate! {ix: %f, tx: %s, ty: %s}", ix, Arrays.toString(tx), Arrays.toString(ty)));
    }

    @Override
    public float last() {
        return ty[tx.length - 1];
    }
}
