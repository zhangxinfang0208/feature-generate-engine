package com.example.featuredag.internal;

import java.math.BigInteger;

/**
 * Cross-JDK deterministic IEEE-754 floating-point decimal formatting.
 *
 * <p>Java 19+ (JDK-4511638) adopted the Schubfach shortest round-trip algorithm for
 * {@link Double#toString(double)} and {@link Float#toString(float)}, changing output
 * relative to JDK 8's {@code FloatingDecimal} on boundary values such as {@code 1.0E23},
 * {@code 1.795884584E9f}, and {@code 1.2345678901234568E18d}.
 *
 * <p>On JDK 19+ (including online JDK 21), this class delegates directly to the JVM's
 * built-in {@link Double#toString(double)} and {@link Float#toString(float)} with zero
 * overhead. On pre-JDK-19 JVMs (including offline JDK 8), it executes a pure Java 8
 * Schubfach implementation that produces bit-for-bit identical strings to JDK 21.
 */
public final class CanonicalFloatingDecimal {
    private static final boolean NATIVE_SCHUBFACH =
            "1.0E23".equals(Double.toString(1.0E23))
                    && "1.7958845E9".equals(Float.toString(1.795884584E9f))
                    && "1.2345678901234568E18".equals(Double.toString(1.2345678901234568E18d));

    private CanonicalFloatingDecimal() {}

    public static boolean usesNativeSchubfach() {
        return NATIVE_SCHUBFACH;
    }

    public static String formatDouble(double value) {
        return NATIVE_SCHUBFACH ? Double.toString(value) : schubfachDoubleToString(value);
    }

    public static String formatFloat(float value) {
        return NATIVE_SCHUBFACH ? Float.toString(value) : schubfachFloatToString(value);
    }

    public static String formatObject(Object value) {
        if (value instanceof Double) {
            return formatDouble(((Double) value).doubleValue());
        }
        if (value instanceof Float) {
            return formatFloat(((Float) value).floatValue());
        }
        return String.valueOf(value);
    }

    /** Direct entry point to the pure Java 8 Schubfach double formatter (for cross-JDK verification). */
    public static String schubfachDoubleToString(double value) {
        return DoubleToDecimal.toString(value);
    }

    /** Direct entry point to the pure Java 8 Schubfach float formatter (for cross-JDK verification). */
    public static String schubfachFloatToString(float value) {
        return FloatToDecimal.toString(value);
    }

    /**
     * Lazy-initialized Schubfach power-of-10 table and 128-bit unsigned arithmetic.
     * Never loaded on JDK 19+ unless {@link #schubfachDoubleToString} / {@link #schubfachFloatToString}
     * is called explicitly.
     */
    private static final class MathUtils {
        static final int K_MIN = -292;
        static final int K_MAX = 324;
        static final int H = 17;

        private static final int Q_10 = 19;
        private static final int C_10 = 1_741_647; // floor(2^19 * log2(10))

        private static final int Q_2 = 20;
        private static final int C_2 = 315_653; // floor(2^20 * log10(2))
        private static final int C_3_4 = 131_008; // floor(2^20 * log10(4/3))

        private static final long[] POW10 = {
                1L,
                10L,
                100L,
                1_000L,
                10_000L,
                100_000L,
                1_000_000L,
                10_000_000L,
                100_000_000L,
                1_000_000_000L,
                10_000_000_000L,
                100_000_000_000L,
                1_000_000_000_000L,
                10_000_000_000_000L,
                100_000_000_000_000L,
                1_000_000_000_000_000L,
                10_000_000_000_000_000L,
                100_000_000_000_000_000L,
                1_000_000_000_000_000_000L,
        };

        // g[2 * (k - K_MIN)] = g1 (high 64 bits), g[2 * (k - K_MIN) + 1] = g0 (low 64 bits)
        // where g = floor(10^k * 2^(126 - floor(k * log2(10)))) + 1, so 2^126 <= g < 2^127.
        private static final long[] G = buildTable();

        private static long[] buildTable() {
            int count = K_MAX - K_MIN + 1;
            long[] table = new long[count * 2];
            BigInteger mask64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
            for (int k = K_MIN; k <= K_MAX; k++) {
                int shift = 126 - flog2pow10(k);
                BigInteger g;
                if (k >= 0) {
                    BigInteger pow = BigInteger.TEN.pow(k);
                    g = shift >= 0 ? pow.shiftLeft(shift) : pow.shiftRight(-shift);
                } else {
                    BigInteger pow = BigInteger.TEN.pow(-k);
                    g = BigInteger.ONE.shiftLeft(shift).divide(pow);
                }
                g = g.add(BigInteger.ONE);
                int idx = (k - K_MIN) << 1;
                table[idx] = g.shiftRight(64).longValue();
                table[idx + 1] = g.and(mask64).longValue();
            }
            return table;
        }

        static long pow10(int e) {
            return POW10[e];
        }

        static int flog10pow2(int e) {
            return (e * C_2) >> Q_2;
        }

        static int flog10threeQuartersPow2(int e) {
            return (e * C_2 - C_3_4) >> Q_2;
        }

        static int flog2pow10(int e) {
            return (e * C_10) >> Q_10;
        }

        static long g1(int k) {
            return G[(k - K_MIN) << 1];
        }

        static long g0(int k) {
            return G[((k - K_MIN) << 1) + 1];
        }

        static long multiplyHigh(long x, long y) {
            long x1 = x >> 32;
            long x2 = x & 0xFFFF_FFFFL;
            long y1 = y >> 32;
            long y2 = y & 0xFFFF_FFFFL;
            long z2 = x2 * y2;
            long t = x1 * y2 + (z2 >>> 32);
            long z1 = t & 0xFFFF_FFFFL;
            long z0 = t >> 32;
            z1 += x2 * y1;
            return x1 * y1 + z0 + (z1 >> 32);
        }

        static long unsignedMultiplyHigh(long x, long y) {
            long result = multiplyHigh(x, y);
            result += (y & (x >> 63));
            result += (x & (y >> 63));
            return result;
        }
    }

    /** Pure Java 8 implementation of Raffaello Giulietti's Schubfach DoubleToDecimal (JDK 19+). */
    private static final class DoubleToDecimal {
        private static final int P = 53;
        private static final int W = 11;
        private static final int Q_MIN = (-1 << (W - 1)) - P + 3; // -1074
        private static final long C_TINY = 3L;
        private static final int H = 17;
        private static final long C_MIN = 1L << (P - 1);
        private static final int BQ_MASK = (1 << W) - 1;
        private static final long T_MASK = (1L << (P - 1)) - 1;
        private static final long MASK_28 = (1L << 28) - 1;
        private static final int NON_SPECIAL = 0;
        private static final int PLUS_ZERO = 1 << 8;
        private static final int MINUS_ZERO = 2 << 8;
        private static final int PLUS_INF = 3 << 8;
        private static final int MINUS_INF = 4 << 8;
        private static final int NAN = 5 << 8;

        private final char[] chars = new char[24];
        private int index;

        static String toString(double v) {
            return new DoubleToDecimal().toDecimalString(v);
        }

        private String toDecimalString(double v) {
            switch (toDecimal(v)) {
                case NON_SPECIAL:
                    return new String(chars, 0, index + 1);
                case PLUS_ZERO:
                    return "0.0";
                case MINUS_ZERO:
                    return "-0.0";
                case PLUS_INF:
                    return "Infinity";
                case MINUS_INF:
                    return "-Infinity";
                default:
                    return "NaN";
            }
        }

        private int toDecimal(double v) {
            long bits = Double.doubleToRawLongBits(v);
            long t = bits & T_MASK;
            int bq = (int) (bits >>> (P - 1)) & BQ_MASK;
            if (bq < BQ_MASK) {
                index = -1;
                if (bits < 0) {
                    append('-');
                }
                if (bq != 0) {
                    int mq = -Q_MIN + 1 - bq;
                    long c = C_MIN | t;
                    if (0 < mq && mq < P) {
                        long f = c >> mq;
                        if (f << mq == c) {
                            return toChars(f, 0);
                        }
                    }
                    return toDecimal(-mq, c, 0);
                }
                if (t != 0) {
                    return t < C_TINY
                            ? toDecimal(Q_MIN, 10 * t, -1)
                            : toDecimal(Q_MIN, t, 0);
                }
                return bits == 0 ? PLUS_ZERO : MINUS_ZERO;
            }
            if (t != 0) {
                return NAN;
            }
            return bits > 0 ? PLUS_INF : MINUS_INF;
        }

        private int toDecimal(int q, long c, int dk) {
            int out = (int) c & 1;
            long cb = c << 2;
            long cbr = cb + 2;
            long cbl;
            int k;
            if (c != C_MIN || q == Q_MIN) {
                cbl = cb - 2;
                k = MathUtils.flog10pow2(q);
            } else {
                cbl = cb - 1;
                k = MathUtils.flog10threeQuartersPow2(q);
            }
            int h = q + MathUtils.flog2pow10(-k) + 2;

            long g1 = MathUtils.g1(-k);
            long g0 = MathUtils.g0(-k);

            long vb = rop(g1, g0, cb << h);
            long vbl = rop(g1, g0, cbl << h);
            long vbr = rop(g1, g0, cbr << h);

            long lower = vbl + out;
            long upper = vbr - out;

            long s = vb >> 2;
            if (s >= 100) {
                long sp10 = 10 * MathUtils.multiplyHigh(s, 0x1999_9999_9999_999AL);
                long tp10 = sp10 + 10;
                boolean upin = lower <= (sp10 << 2);
                boolean wpin = (tp10 << 2) <= upper;
                if (upin != wpin) {
                    return toChars(upin ? sp10 : tp10, k);
                }
            }

            long t = s + 1;
            boolean uin = lower <= (s << 2);
            boolean win = (t << 2) <= upper;
            if (uin != win) {
                return toChars(uin ? s : t, k + dk);
            }

            long cmp = vb - ((s + t) << 1);
            return toChars(cmp < 0 || (cmp == 0 && (s & 1) == 0) ? s : t, k + dk);
        }

        private static long rop(long g1, long g0, long cp) {
            long hi0 = MathUtils.unsignedMultiplyHigh(g0, cp);
            long lo1 = g1 * cp;
            long hi1 = MathUtils.unsignedMultiplyHigh(g1, cp);
            long mid = lo1 + hi0;
            long carry = Long.compareUnsigned(mid, lo1) < 0 ? 1L : 0L;
            return (hi1 + carry) | (mid == 0L ? 0L : 1L);
        }

        private int toChars(long f, int e) {
            int len = flog10pow2(64 - Long.numberOfLeadingZeros(f));
            if (f >= MathUtils.pow10(len)) {
                len += 1;
            }
            f *= MathUtils.pow10(H - len);
            e += len;

            long hm = MathUtils.multiplyHigh(f, 193_428_131_138_340_668L) >>> 20;
            int l = (int) (f - 100_000_000L * hm);
            int h = (int) ((hm * 1_441_151_881L) >>> 57);
            int m = (int) (hm - 100_000_000L * h);

            if (0 < e && e <= 7) {
                return toChars1(h, m, l, e);
            }
            if (-3 < e && e <= 0) {
                return toChars2(h, m, l, e);
            }
            return toChars3(h, m, l, e);
        }

        private static int flog10pow2(int e) {
            return MathUtils.flog10pow2(e);
        }

        private int toChars1(int h, int m, int l, int e) {
            appendDigit(h);
            int y = y(m);
            int t;
            int i = 1;
            for (; i < e; ++i) {
                t = 10 * y;
                appendDigit(t >>> 28);
                y = t & (int) MASK_28;
            }
            append('.');
            for (; i <= 8; ++i) {
                t = 10 * y;
                appendDigit(t >>> 28);
                y = t & (int) MASK_28;
            }
            lowDigits(l);
            return NON_SPECIAL;
        }

        private int toChars2(int h, int m, int l, int e) {
            appendDigit(0);
            append('.');
            for (; e < 0; ++e) {
                appendDigit(0);
            }
            appendDigit(h);
            append8Digits(m);
            lowDigits(l);
            return NON_SPECIAL;
        }

        private int toChars3(int h, int m, int l, int e) {
            appendDigit(h);
            append('.');
            append8Digits(m);
            lowDigits(l);
            exponent(e - 1);
            return NON_SPECIAL;
        }

        private void lowDigits(int l) {
            if (l != 0) {
                append8Digits(l);
            }
            removeTrailingZeroes();
        }

        private void append8Digits(int m) {
            int y = y(m);
            for (int i = 0; i < 8; ++i) {
                int t = 10 * y;
                appendDigit(t >>> 28);
                y = t & (int) MASK_28;
            }
        }

        private void removeTrailingZeroes() {
            while (chars[index] == '0') {
                --index;
            }
            if (chars[index] == '.') {
                ++index;
            }
        }

        private int y(int a) {
            return (int) (MathUtils.multiplyHigh(
                    (long) (a + 1) << 28,
                    193_428_131_138_340_668L) >>> 20) - 1;
        }

        private void exponent(int e) {
            append('E');
            if (e < 0) {
                append('-');
                e = -e;
            }
            if (e < 10) {
                appendDigit(e);
                return;
            }
            int d;
            if (e >= 100) {
                d = (e * 1_311) >>> 17;
                appendDigit(d);
                e -= 100 * d;
            }
            d = (e * 103) >>> 10;
            appendDigit(d);
            appendDigit(e - 10 * d);
        }

        private void append(int c) {
            chars[++index] = (char) c;
        }

        private void appendDigit(int d) {
            chars[++index] = (char) ('0' + d);
        }
    }

    /** Pure Java 8 implementation of Raffaello Giulietti's Schubfach FloatToDecimal (JDK 19+). */
    private static final class FloatToDecimal {
        private static final int P = 24;
        private static final int W = 8;
        private static final int Q_MIN = (-1 << (W - 1)) - P + 3; // -149
        private static final int C_TINY = 8;
        private static final int H = 9;
        private static final int C_MIN = 1 << (P - 1);
        private static final int BQ_MASK = (1 << W) - 1;
        private static final int T_MASK = (1 << (P - 1)) - 1;
        private static final int MASK_28 = (1 << 28) - 1;
        private static final int NON_SPECIAL = 0;
        private static final int PLUS_ZERO = 1 << 8;
        private static final int MINUS_ZERO = 2 << 8;
        private static final int PLUS_INF = 3 << 8;
        private static final int MINUS_INF = 4 << 8;
        private static final int NAN = 5 << 8;

        private final char[] chars = new char[15];
        private int index;

        static String toString(float v) {
            return new FloatToDecimal().toDecimalString(v);
        }

        private String toDecimalString(float v) {
            switch (toDecimal(v)) {
                case NON_SPECIAL:
                    return new String(chars, 0, index + 1);
                case PLUS_ZERO:
                    return "0.0";
                case MINUS_ZERO:
                    return "-0.0";
                case PLUS_INF:
                    return "Infinity";
                case MINUS_INF:
                    return "-Infinity";
                default:
                    return "NaN";
            }
        }

        private int toDecimal(float v) {
            int bits = Float.floatToRawIntBits(v);
            int t = bits & T_MASK;
            int bq = (bits >>> (P - 1)) & BQ_MASK;
            if (bq < BQ_MASK) {
                index = -1;
                if (bits < 0) {
                    append('-');
                }
                if (bq != 0) {
                    int mq = -Q_MIN + 1 - bq;
                    int c = C_MIN | t;
                    if (0 < mq && mq < P) {
                        int f = c >> mq;
                        if (f << mq == c) {
                            return toChars(f, 0);
                        }
                    }
                    return toDecimal(-mq, c, 0);
                }
                if (t != 0) {
                    return t < C_TINY
                            ? toDecimal(Q_MIN, 10 * t, -1)
                            : toDecimal(Q_MIN, t, 0);
                }
                return bits == 0 ? PLUS_ZERO : MINUS_ZERO;
            }
            if (t != 0) {
                return NAN;
            }
            return bits > 0 ? PLUS_INF : MINUS_INF;
        }

        private int toDecimal(int q, int c, int dk) {
            int out = c & 1;
            long cb = (long) c << 2;
            long cbr = cb + 2;
            long cbl;
            int k;
            if (c != C_MIN || q == Q_MIN) {
                cbl = cb - 2;
                k = MathUtils.flog10pow2(q);
            } else {
                cbl = cb - 1;
                k = MathUtils.flog10threeQuartersPow2(q);
            }
            int h = q + MathUtils.flog2pow10(-k) + 2;

            // Reuse exact 128-bit rop using the same g table (64-bit fast path is equivalent,
            // and exact 128-bit rop avoids any extra precision rounding table).
            long g1 = MathUtils.g1(-k);
            long g0 = MathUtils.g0(-k);

            int vb = (int) DoubleToDecimal.rop(g1, g0, cb << h);
            int vbl = (int) DoubleToDecimal.rop(g1, g0, cbl << h);
            int vbr = (int) DoubleToDecimal.rop(g1, g0, cbr << h);

            int lower = vbl + out;
            int upper = vbr - out;

            int s = vb >> 2;
            if (s >= 100) {
                int sp10 = 10 * (int) ((s * 1_717_986_919L) >>> 34);
                int tp10 = sp10 + 10;
                boolean upin = lower <= (sp10 << 2);
                boolean wpin = (tp10 << 2) <= upper;
                if (upin != wpin) {
                    return toChars(upin ? sp10 : tp10, k);
                }
            }

            int t = s + 1;
            boolean uin = lower <= (s << 2);
            boolean win = (t << 2) <= upper;
            if (uin != win) {
                return toChars(uin ? s : t, k + dk);
            }

            int cmp = vb - ((s + t) << 1);
            return toChars(cmp < 0 || (cmp == 0 && (s & 1) == 0) ? s : t, k + dk);
        }

        private int toChars(int f, int e) {
            int len = MathUtils.flog10pow2(32 - Integer.numberOfLeadingZeros(f));
            if (f >= MathUtils.pow10(len)) {
                len += 1;
            }
            f *= (int) MathUtils.pow10(H - len);
            e += len;

            int h = (int) ((f * 1_441_151_881L) >>> 57);
            int l = f - 100_000_000 * h;

            if (0 < e && e <= 7) {
                return toChars1(h, l, e);
            }
            if (-3 < e && e <= 0) {
                return toChars2(h, l, e);
            }
            return toChars3(h, l, e);
        }

        private int toChars1(int h, int l, int e) {
            appendDigit(h);
            int y = y(l);
            int t;
            int i = 1;
            for (; i < e; ++i) {
                t = 10 * y;
                appendDigit(t >>> 28);
                y = t & MASK_28;
            }
            append('.');
            for (; i <= 8; ++i) {
                t = 10 * y;
                appendDigit(t >>> 28);
                y = t & MASK_28;
            }
            removeTrailingZeroes();
            return NON_SPECIAL;
        }

        private int toChars2(int h, int l, int e) {
            appendDigit(0);
            append('.');
            for (; e < 0; ++e) {
                appendDigit(0);
            }
            appendDigit(h);
            append8Digits(l);
            removeTrailingZeroes();
            return NON_SPECIAL;
        }

        private int toChars3(int h, int l, int e) {
            appendDigit(h);
            append('.');
            append8Digits(l);
            removeTrailingZeroes();
            exponent(e - 1);
            return NON_SPECIAL;
        }

        private void append8Digits(int m) {
            int y = y(m);
            for (int i = 0; i < 8; ++i) {
                int t = 10 * y;
                appendDigit(t >>> 28);
                y = t & MASK_28;
            }
        }

        private void removeTrailingZeroes() {
            while (chars[index] == '0') {
                --index;
            }
            if (chars[index] == '.') {
                ++index;
            }
        }

        private int y(int a) {
            return (int) (MathUtils.multiplyHigh(
                    (long) (a + 1) << 28,
                    193_428_131_138_340_668L) >>> 20) - 1;
        }

        private void exponent(int e) {
            append('E');
            if (e < 0) {
                append('-');
                e = -e;
            }
            if (e < 10) {
                appendDigit(e);
                return;
            }
            int d = (e * 103) >>> 10;
            appendDigit(d);
            appendDigit(e - 10 * d);
        }

        private void append(int c) {
            chars[++index] = (char) c;
        }

        private void appendDigit(int d) {
            chars[++index] = (char) ('0' + d);
        }
    }
}
