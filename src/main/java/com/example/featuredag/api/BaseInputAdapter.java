package com.example.featuredag.api;

import com.example.featuredag.config.FeatureConfig;
import com.example.featuredag.internal.CanonicalFloatingDecimal;
import com.example.featuredag.internal.Jdk8Compat;

import java.io.Serializable;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** 离线 Row 和在线原始字段共用的 BASE 输入转换。按模型初始化一次，可广播到 Spark 分区。 */
public final class BaseInputAdapter implements Serializable {
    private static final long serialVersionUID = 1L;
    private final String name;
    private final String type;
    private final boolean scalar;
    private final String marker;
    private final Object numericMarker;
    private final boolean invalidAsMissing;
    private final Pattern separator;

    public BaseInputAdapter(FeatureConfig feature, String defaultSeparator) {
        this.name = Objects.requireNonNull(feature.name(), "BASE name").trim();
        this.type = feature.type() == null ? "UNKNOWN" : feature.type().trim().toUpperCase(Locale.ROOT);
        String shape = feature.valueShape();
        this.scalar = shape == null || Jdk8Compat.isBlank(shape)
                ? !"EVENT_SEQUENCE".equals(type) && (feature.sequenceMaxLength() == null || feature.sequenceMaxLength() <= 1)
                : "SCALAR".equalsIgnoreCase(shape.trim());
        Map<String, Object> properties = feature.additionalProperties();
        String sep = Objects.toString(properties.get("list_separator"), "").trim();
        if (sep.isEmpty()) sep = Objects.toString(properties.get("sequence_sep"), "").trim();
        if (sep.isEmpty()) sep = Objects.requireNonNull(defaultSeparator, "defaultSeparator");
        if (sep.isEmpty()) throw new IllegalArgumentException("Empty sequence separator for " + name);
        separator = Pattern.compile(Pattern.quote("\\^".equals(sep) ? "^" : sep));
        // 数值 0 等合法域值仅在模型显式声明 missing_value 时作为缺失占位。
        // 显式 null 禁用隐式占位。配置和输入必须使用相同的浮点文本规则。
        Object configured = properties.getOrDefault("missing_value",
                "missing".equals(feature.defaultValue()) ? "missing" : null);
        marker = configured == null ? null : CanonicalFloatingDecimal.formatObject(configured);
        numericMarker = numericMarker();
        Object policy = properties.getOrDefault("invalid_input_as_missing", Boolean.FALSE);
        if (!(policy instanceof Boolean)) {
            throw new IllegalArgumentException("invalid_input_as_missing must be boolean for " + name);
        }
        invalidAsMissing = (Boolean) policy;
    }

    /** null 表示省略 key，空 List 表示有效空序列。调用方须提供未经默认填充的原值。 */
    public List<?> normalize(Object raw) {
        if (absent(raw)) return null;
        List<?> values;
        if (raw instanceof List<?>) values = (List<?>) raw;
        else if (raw.getClass().isArray()) {
            if (raw instanceof Object[]) values = Arrays.asList((Object[]) raw);
            else {
                int count = Array.getLength(raw);
                List<Object> boxed = new ArrayList<>(count);
                for (int i = 0; i < count; i++) boxed.add(Array.get(raw, i));
                values = boxed;
            }
        } else values = Collections.singletonList(raw);

        if (scalar && values.isEmpty()) return null;
        if (scalar && values.size() > 1) throw new IllegalArgumentException("Expected one scalar for " + name);
        if (values.size() == 1) {
            Object value = values.get(0);
            if (absent(value)) return null;
            if (!scalar && value instanceof String) values = Arrays.asList(separator.split((String) value, -1));
        }
        ArrayList<Object> converted = null;
        int index = 0;
        try {
            for (Object original : values) {
                Object token = !scalar && original instanceof String ? ((String) original).trim() : original;
                if (values.size() == 1 && absent(token)) return null;
                Object value = typed(token);
                if (values.size() == 1 && numericMarker != null && numericMarker.equals(value)) return null;
                if (converted == null && value != original) {
                    converted = new ArrayList<>(values.size());
                    converted.addAll(values.subList(0, index));
                }
                if (converted != null) converted.add(value);
                index++;
            }
        } catch (ArithmeticException | NumberFormatException invalid) {
            if (invalidAsMissing) return null;
            throw new IllegalArgumentException("Invalid " + type + " for " + name + " at index " + index, invalid);
        }
        return converted == null ? values : converted;
    }

    private Object numericMarker() {
        if (marker == null || !(type.equals("INT") || type.equals("INTEGER")
                || type.equals("BIGINT") || type.equals("DOUBLE"))) return null;
        try {
            return typed(marker);
        } catch (ArithmeticException | NumberFormatException ignored) {
            // "missing" 等文本占位在数值转换前直接识别。
            return null;
        }
    }

    private boolean absent(Object value) {
        return value == null || "".equals(value)
                || (marker != null && (value instanceof CharSequence || value instanceof Number)
                        && marker.equals(CanonicalFloatingDecimal.formatObject(value)));
    }

    private Object typed(Object value) {
        switch (type) {
            case "INT":
            case "INTEGER":
                if (value instanceof Integer) return value;
                if (value instanceof Long) return Math.toIntExact(((Long) value).longValue());
                if (value instanceof Byte || value instanceof Short) return ((Number) value).intValue();
                return decimal(value).intValueExact();
            case "BIGINT":
                if (value instanceof Long) return value;
                if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
                    return ((Number) value).longValue();
                }
                return decimal(value).longValueExact();
            case "DOUBLE":
                if (value instanceof Double && Double.isFinite(((Double) value).doubleValue())) {
                    return value;
                }
                double number = Double.parseDouble(CanonicalFloatingDecimal.formatObject(value));
                if (!Double.isFinite(number)) throw new NumberFormatException("non-finite number");
                return number;
            default:
                return value;
        }
    }

    private static BigDecimal decimal(Object value) {
        return new BigDecimal(CanonicalFloatingDecimal.formatObject(value));
    }
}
