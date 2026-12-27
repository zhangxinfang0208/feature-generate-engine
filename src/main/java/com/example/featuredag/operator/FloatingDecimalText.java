package com.example.featuredag.operator;

import com.example.featuredag.internal.CanonicalFloatingDecimal;

/**
 * Cross-JDK canonical decimal formatting facade for operator implementations.
 *
 * <p>Keeps {@code operator.builtin} decoupled from {@code com.example.featuredag.internal}
 * while guaranteeing identical IEEE-754 decimal output across offline JDK 8 and online JDK 21.
 */
public final class FloatingDecimalText {
    private FloatingDecimalText() {}

    public static String formatDouble(double value) {
        return CanonicalFloatingDecimal.formatDouble(value);
    }

    public static String formatFloat(float value) {
        return CanonicalFloatingDecimal.formatFloat(value);
    }

    public static String formatObject(Object value) {
        return CanonicalFloatingDecimal.formatObject(value);
    }
}
