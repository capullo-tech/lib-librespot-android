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


import java.util.Arrays;

/**
 * A Base62 encoder/decoder with allocation-free 128-bit/160-bit fast paths for
 * Spotify GIDs (16 bytes <-> 22 Base62 chars) and an in-place fallback for arbitrary lengths.
 *
 * @author Sebastian Ruhleder, sebastian@seruco.io
 */
public final class Base62 {
    private static final int STANDARD_BASE = 256;
    private static final int TARGET_BASE = 62;
    private static final long BASE62_POW5 = 916_132_832L; // 62^5 < 2^30 (overflow-free with 32-bit limbs in signed long)
    private static final double LOG_256_OVER_62 = Math.log(STANDARD_BASE) / Math.log(TARGET_BASE);
    private static final double LOG_62_OVER_256 = Math.log(TARGET_BASE) / Math.log(STANDARD_BASE);

    private static final Base62 GMP_INSTANCE = new Base62(CharacterSets.GMP);
    private static final Base62 INVERTED_INSTANCE = new Base62(CharacterSets.INVERTED);

    private final byte[] alphabet;
    private final byte[] lookup;

    private Base62(byte[] alphabet) {
        this.alphabet = alphabet;
        this.lookup = createLookupTable(alphabet);
    }

    /**
     * Creates a {@link Base62} instance. Defaults to the GMP-style character set.
     *
     * @return a {@link Base62} instance.
     */
    public static Base62 createInstance() {
        return GMP_INSTANCE;
    }

    /**
     * Creates a {@link Base62} instance using the GMP-style character set.
     *
     * @return a {@link Base62} instance.
     */
    public static Base62 createInstanceWithGmpCharacterSet() {
        return GMP_INSTANCE;
    }

    /**
     * Creates a {@link Base62} instance using the inverted character set.
     *
     * @return a {@link Base62} instance.
     */
    public static Base62 createInstanceWithInvertedCharacterSet() {
        return INVERTED_INSTANCE;
    }

    /**
     * Encodes a sequence of bytes in Base62 encoding and pads it accordingly.
     *
     * @param message a byte sequence.
     * @param length  the expected length.
     * @return a sequence of Base62-encoded bytes.
     */
    public byte[] encode(byte[] message, int length) {
        int estimatedLength = (length == -1)
                ? (int) Math.ceil(LOG_256_OVER_62 * message.length)
                : length;
        if (estimatedLength <= 0) {
            return new byte[0];
        }
        if (message.length <= 16) {
            return encodeFast128(message, estimatedLength);
        }
        return encodeGeneral(message, estimatedLength);
    }

    /**
     * Encodes a sequence of bytes in Base62 encoding.
     *
     * @param message a byte sequence.
     * @return a sequence of Base62-encoded bytes.
     */
    public byte[] encode(byte[] message) {
        return encode(message, -1);
    }

    /**
     * Decodes a sequence of Base62-encoded bytes and pads it accordingly.
     *
     * @param encoded a sequence of Base62-encoded bytes.
     * @param length  the expected length.
     * @return a byte sequence.
     */
    public byte[] decode(byte[] encoded, int length) {
        int estimatedLength = (length == -1)
                ? (int) Math.ceil(LOG_62_OVER_256 * encoded.length)
                : length;
        if (estimatedLength <= 0) {
            return new byte[0];
        }
        if (encoded.length <= 26) {
            return decodeFast160(encoded, estimatedLength);
        }
        return decodeGeneral(encoded, estimatedLength);
    }

    /**
     * Decodes a sequence of Base62-encoded bytes.
     *
     * @param encoded a sequence of Base62-encoded bytes.
     * @return a byte sequence.
     */
    public byte[] decode(byte[] encoded) {
        return decode(encoded, -1);
    }

    /**
     * Zero-copy CharSequence slice decode directly into a byte array (avoids {@code String.getBytes()}).
     */
    public byte[] decode(CharSequence encoded, int offset, int len, int outLength) {
        int estimatedLength = (outLength == -1)
                ? (int) Math.ceil(LOG_62_OVER_256 * len)
                : outLength;
        if (estimatedLength <= 0) {
            return new byte[0];
        }
        if (len <= 26) {
            return decodeFast160Chars(encoded, offset, len, estimatedLength);
        }
        byte[] bytes = new byte[len];
        for (int i = 0; i < len; i++) {
            bytes[i] = (byte) encoded.charAt(offset + i);
        }
        return decodeGeneral(bytes, estimatedLength);
    }

    /**
     * Zero-copy CharSequence slice decode of a 128-bit Spotify ID into two 64-bit longs
     * ({@code outHiLo[0] = hi, outHiLo[1] = lo}).
     */
    public void decode128(CharSequence encoded, int offset, int len, long[] outHiLo) {
        long w0 = 0L, w1 = 0L, w2 = 0L, w3 = 0L;
        final byte[] lut = this.lookup;
        int i = 0;
        while (i < len) {
            int chunk = 0;
            int mult = 1;
            int end = Math.min(i + 5, len);
            while (i < end) {
                int ch = encoded.charAt(offset + i++) & 0xFF;
                chunk = chunk * TARGET_BASE + (lut[ch] & 0xFF);
                mult *= TARGET_BASE;
            }
            long m = mult;
            long p0 = w0 * m + chunk;
            w0 = p0 & 0xFFFFFFFFL;
            long carry = p0 >>> 32;

            long p1 = w1 * m + carry;
            w1 = p1 & 0xFFFFFFFFL;
            carry = p1 >>> 32;

            long p2 = w2 * m + carry;
            w2 = p2 & 0xFFFFFFFFL;
            carry = p2 >>> 32;

            w3 = (w3 * m + carry) & 0xFFFFFFFFL;
        }
        outHiLo[0] = (w3 << 32) | w2;
        outHiLo[1] = (w1 << 32) | w0;
    }

    /**
     * Encodes a 128-bit value {@code (hi, lo)} directly into {@code dst[dstOffset .. dstOffset + outLen - 1]}.
     * Zero intermediate allocations.
     */
    public void encode128ToChars(long hi, long lo, int outLen, char[] dst, int dstOffset) {
        long w0 = hi >>> 32;
        long w1 = hi & 0xFFFFFFFFL;
        long w2 = lo >>> 32;
        long w3 = lo & 0xFFFFFFFFL;

        final byte[] alpha = this.alphabet;
        int pos = dstOffset + outLen - 1;

        while ((w0 | w1 | w2 | w3) != 0L && pos >= dstOffset) {
            long rem = 0L;
            if (w0 != 0L) {
                long v = w0;
                w0 = v / BASE62_POW5;
                rem = v - w0 * BASE62_POW5;
            }
            if (rem != 0L || w1 != 0L) {
                long v = (rem << 32) | w1;
                w1 = v / BASE62_POW5;
                rem = v - w1 * BASE62_POW5;
            }
            if (rem != 0L || w2 != 0L) {
                long v = (rem << 32) | w2;
                w2 = v / BASE62_POW5;
                rem = v - w2 * BASE62_POW5;
            }
            long v3 = (rem << 32) | w3;
            w3 = v3 / BASE62_POW5;
            int chunk = (int) (v3 - w3 * BASE62_POW5);

            if ((w0 | w1 | w2 | w3) != 0L) {
                for (int d = 0; d < 5 && pos >= dstOffset; d++) {
                    int q = chunk / TARGET_BASE;
                    dst[pos--] = (char) alpha[chunk - q * TARGET_BASE];
                    chunk = q;
                }
            } else {
                while (chunk != 0 && pos >= dstOffset) {
                    int q = chunk / TARGET_BASE;
                    dst[pos--] = (char) alpha[chunk - q * TARGET_BASE];
                    chunk = q;
                }
            }
        }

        final char zeroChar = (char) alpha[0];
        while (pos >= dstOffset) {
            dst[pos--] = zeroChar;
        }
    }

    private byte[] decodeFast160Chars(CharSequence encoded, int offset, int len, int estimatedLength) {
        long w0 = 0L, w1 = 0L, w2 = 0L, w3 = 0L, w4 = 0L;
        final byte[] lut = this.lookup;
        int i = 0;

        while (i < len) {
            int chunk = 0;
            int mult = 1;
            int end = Math.min(i + 5, len);
            while (i < end) {
                int ch = encoded.charAt(offset + i++) & 0xFF;
                chunk = chunk * TARGET_BASE + (lut[ch] & 0xFF);
                mult *= TARGET_BASE;
            }
            long m = mult;
            long p0 = w0 * m + chunk;
            w0 = p0 & 0xFFFFFFFFL;
            long carry = p0 >>> 32;

            long p1 = w1 * m + carry;
            w1 = p1 & 0xFFFFFFFFL;
            carry = p1 >>> 32;

            long p2 = w2 * m + carry;
            w2 = p2 & 0xFFFFFFFFL;
            carry = p2 >>> 32;

            long p3 = w3 * m + carry;
            w3 = p3 & 0xFFFFFFFFL;
            carry = p3 >>> 32;

            if (estimatedLength > 16) {
                w4 = (w4 * m + carry) & 0xFFFFFFFFL;
            }
        }

        final byte[] out = new byte[estimatedLength];
        int pos = estimatedLength - 1;
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w0 >>> (k * 8));
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w1 >>> (k * 8));
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w2 >>> (k * 8));
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w3 >>> (k * 8));
        if (estimatedLength > 16) {
            for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w4 >>> (k * 8));
        }
        return out;
    }

    /**
     * Fast path for inputs up to 16 bytes (128 bits, e.g., Spotify GIDs).
     * Extracts 5 Base62 digits per iteration using 4 unsigned 32-bit limbs in signed 64-bit longs.
     * Zero intermediate allocations (only the returned output array).
     */
    private byte[] encodeFast128(byte[] message, int estimatedLength) {
        long w0, w1, w2, w3;
        final int len = message.length;
        if (len == 16) {
            w0 = ((message[0] & 0xFFL) << 24) | ((message[1] & 0xFFL) << 16) | ((message[2] & 0xFFL) << 8) | (message[3] & 0xFFL);
            w1 = ((message[4] & 0xFFL) << 24) | ((message[5] & 0xFFL) << 16) | ((message[6] & 0xFFL) << 8) | (message[7] & 0xFFL);
            w2 = ((message[8] & 0xFFL) << 24) | ((message[9] & 0xFFL) << 16) | ((message[10] & 0xFFL) << 8) | (message[11] & 0xFFL);
            w3 = ((message[12] & 0xFFL) << 24) | ((message[13] & 0xFFL) << 16) | ((message[14] & 0xFFL) << 8) | (message[15] & 0xFFL);
        } else {
            long hi = 0L;
            long lo = 0L;
            for (int i = 0; i < len; i++) {
                int shift = (len - 1 - i) * 8;
                if (shift >= 64) {
                    hi |= (message[i] & 0xFFL) << (shift - 64);
                } else {
                    lo |= (message[i] & 0xFFL) << shift;
                }
            }
            w0 = hi >>> 32;
            w1 = hi & 0xFFFFFFFFL;
            w2 = lo >>> 32;
            w3 = lo & 0xFFFFFFFFL;
        }

        final byte[] out = new byte[estimatedLength];
        final byte[] alpha = this.alphabet;
        int pos = estimatedLength - 1;

        while ((w0 | w1 | w2 | w3) != 0L && pos >= 0) {
            long rem = 0L;
            if (w0 != 0L) {
                long v = w0;
                w0 = v / BASE62_POW5;
                rem = v - w0 * BASE62_POW5;
            }
            if (rem != 0L || w1 != 0L) {
                long v = (rem << 32) | w1;
                w1 = v / BASE62_POW5;
                rem = v - w1 * BASE62_POW5;
            }
            if (rem != 0L || w2 != 0L) {
                long v = (rem << 32) | w2;
                w2 = v / BASE62_POW5;
                rem = v - w2 * BASE62_POW5;
            }
            long v3 = (rem << 32) | w3;
            w3 = v3 / BASE62_POW5;
            int chunk = (int) (v3 - w3 * BASE62_POW5);

            if ((w0 | w1 | w2 | w3) != 0L) {
                for (int d = 0; d < 5 && pos >= 0; d++) {
                    int q = chunk / TARGET_BASE;
                    out[pos--] = alpha[chunk - q * TARGET_BASE];
                    chunk = q;
                }
            } else {
                while (chunk != 0 && pos >= 0) {
                    int q = chunk / TARGET_BASE;
                    out[pos--] = alpha[chunk - q * TARGET_BASE];
                    chunk = q;
                }
            }
        }

        final byte zeroChar = alpha[0];
        while (pos >= 0) {
            out[pos--] = zeroChar;
        }
        return out;
    }

    /**
     * Fast path for Base62 strings up to 26 characters (62^26 < 2^155 < 2^160).
     * Processes 5 Base62 digits per iteration into 5 unsigned 32-bit limbs.
     * Zero intermediate allocations (only the returned output array).
     */
    private byte[] decodeFast160(byte[] encoded, int estimatedLength) {
        long w0 = 0L, w1 = 0L, w2 = 0L, w3 = 0L, w4 = 0L;
        final byte[] lut = this.lookup;
        final int len = encoded.length;
        int i = 0;

        while (i < len) {
            int chunk = 0;
            int mult = 1;
            int end = Math.min(i + 5, len);
            while (i < end) {
                chunk = chunk * TARGET_BASE + (lut[encoded[i++] & 0xFF] & 0xFF);
                mult *= TARGET_BASE;
            }
            long m = mult;
            long p0 = w0 * m + chunk;
            w0 = p0 & 0xFFFFFFFFL;
            long carry = p0 >>> 32;

            long p1 = w1 * m + carry;
            w1 = p1 & 0xFFFFFFFFL;
            carry = p1 >>> 32;

            long p2 = w2 * m + carry;
            w2 = p2 & 0xFFFFFFFFL;
            carry = p2 >>> 32;

            long p3 = w3 * m + carry;
            w3 = p3 & 0xFFFFFFFFL;
            carry = p3 >>> 32;

            w4 = (w4 * m + carry) & 0xFFFFFFFFL;
        }

        final byte[] out = new byte[estimatedLength];
        int pos = estimatedLength - 1;
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w0 >>> (k * 8));
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w1 >>> (k * 8));
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w2 >>> (k * 8));
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w3 >>> (k * 8));
        for (int k = 0; k < 4 && pos >= 0; k++) out[pos--] = (byte) (w4 >>> (k * 8));
        return out;
    }

    /**
     * In-place arbitrary-length Base256 -> Base62 encoder (single working array, zero ByteArrayOutputStream).
     */
    private byte[] encodeGeneral(byte[] message, int estimatedLength) {
        byte[] work = Arrays.copyOf(message, message.length);
        byte[] out = new byte[estimatedLength];
        final byte[] alpha = this.alphabet;
        int start = 0;
        int workLen = work.length;
        int pos = estimatedLength - 1;

        while (start < workLen && pos >= 0) {
            int remainder = 0;
            int writeIdx = start;
            for (int i = start; i < workLen; i++) {
                int acc = (work[i] & 0xFF) + (remainder << 8);
                int digit = acc / TARGET_BASE;
                remainder = acc - digit * TARGET_BASE;
                if (writeIdx > start || digit > 0) {
                    work[writeIdx++] = (byte) digit;
                }
            }
            out[pos--] = alpha[remainder];
            workLen = writeIdx;
        }

        final byte zeroChar = alpha[0];
        while (pos >= 0) {
            out[pos--] = zeroChar;
        }
        return out;
    }

    /**
     * In-place arbitrary-length Base62 -> Base256 decoder (single working array, zero ByteArrayOutputStream).
     */
    private byte[] decodeGeneral(byte[] encoded, int estimatedLength) {
        final byte[] lut = this.lookup;
        int workLen = encoded.length;
        byte[] work = new byte[workLen];
        for (int i = 0; i < workLen; i++) {
            work[i] = lut[encoded[i] & 0xFF];
        }

        byte[] out = new byte[estimatedLength];
        int start = 0;
        int pos = estimatedLength - 1;

        while (start < workLen && pos >= 0) {
            int remainder = 0;
            int writeIdx = start;
            for (int i = start; i < workLen; i++) {
                int acc = (work[i] & 0xFF) + remainder * TARGET_BASE;
                int digit = acc >>> 8;
                remainder = acc & 0xFF;
                if (writeIdx > start || digit > 0) {
                    work[writeIdx++] = (byte) digit;
                }
            }
            out[pos--] = (byte) remainder;
            workLen = writeIdx;
        }
        return out;
    }

    /**
     * Creates the lookup table from character to index of character in character set.
     */
    private static byte[] createLookupTable(byte[] alphabet) {
        byte[] table = new byte[256];
        for (int i = 0; i < alphabet.length; i++) {
            table[alphabet[i] & 0xFF] = (byte) (i & 0xFF);
        }
        return table;
    }

    private static class CharacterSets {
        private static final byte[] GMP = {
                (byte) '0', (byte) '1', (byte) '2', (byte) '3', (byte) '4', (byte) '5', (byte) '6', (byte) '7',
                (byte) '8', (byte) '9', (byte) 'A', (byte) 'B', (byte) 'C', (byte) 'D', (byte) 'E', (byte) 'F',
                (byte) 'G', (byte) 'H', (byte) 'I', (byte) 'J', (byte) 'K', (byte) 'L', (byte) 'M', (byte) 'N',
                (byte) 'O', (byte) 'P', (byte) 'Q', (byte) 'R', (byte) 'S', (byte) 'T', (byte) 'U', (byte) 'V',
                (byte) 'W', (byte) 'X', (byte) 'Y', (byte) 'Z', (byte) 'a', (byte) 'b', (byte) 'c', (byte) 'd',
                (byte) 'e', (byte) 'f', (byte) 'g', (byte) 'h', (byte) 'i', (byte) 'j', (byte) 'k', (byte) 'l',
                (byte) 'm', (byte) 'n', (byte) 'o', (byte) 'p', (byte) 'q', (byte) 'r', (byte) 's', (byte) 't',
                (byte) 'u', (byte) 'v', (byte) 'w', (byte) 'x', (byte) 'y', (byte) 'z'
        };
        private static final byte[] INVERTED = {
                (byte) '0', (byte) '1', (byte) '2', (byte) '3', (byte) '4', (byte) '5', (byte) '6', (byte) '7',
                (byte) '8', (byte) '9', (byte) 'a', (byte) 'b', (byte) 'c', (byte) 'd', (byte) 'e', (byte) 'f',
                (byte) 'g', (byte) 'h', (byte) 'i', (byte) 'j', (byte) 'k', (byte) 'l', (byte) 'm', (byte) 'n',
                (byte) 'o', (byte) 'p', (byte) 'q', (byte) 'r', (byte) 's', (byte) 't', (byte) 'u', (byte) 'v',
                (byte) 'w', (byte) 'x', (byte) 'y', (byte) 'z', (byte) 'A', (byte) 'B', (byte) 'C', (byte) 'D',
                (byte) 'E', (byte) 'F', (byte) 'G', (byte) 'H', (byte) 'I', (byte) 'J', (byte) 'K', (byte) 'L',
                (byte) 'M', (byte) 'N', (byte) 'O', (byte) 'P', (byte) 'Q', (byte) 'R', (byte) 'S', (byte) 'T',
                (byte) 'U', (byte) 'V', (byte) 'W', (byte) 'X', (byte) 'Y', (byte) 'Z'
        };
    }
}

