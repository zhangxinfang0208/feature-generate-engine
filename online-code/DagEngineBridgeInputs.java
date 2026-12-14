import com.example.featuredag.api.BaseInputAdapter;
import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.config.FeatureConfig;
import com.example.featuredag.config.FeatureSetConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** 可复制到在线工程。每次模型加载构造一份，随对应引擎实例一起发布。 */
public final class DagEngineBridgeInputs {
    // 初始化时绑定转换策略。切换输入布局不改变字段、缺失或旧模型的转换规则。
    record Input(String name, String fieldName, Function<Object, List<?>> normalize, boolean scalar) {
        Object cell(Object raw) {
            List<?> values = normalize.apply(raw);
            return scalar && values != null ? values.getFirst() : values;
        }
    }
    private final List<Input> shared;
    private final List<Input> item;

    DagEngineBridgeInputs(List<Input> shared, List<Input> item) {
        this.shared = List.copyOf(shared);
        this.item = List.copyOf(item);
    }

    public DagEngineBridgeInputs(FeatureSetConfig model, FeatureDagEngine engine,
            Map<String, String> fieldNameByDagName, String defaultSeparator) {
        Map<String, FeatureConfig> sources = new HashMap<>();
        for (FeatureConfig feature : model.features()) {
            if (!Boolean.FALSE.equals(feature.toUse()) && feature.name() != null) {
                sources.put(feature.name().trim(), feature);
            }
        }
        shared = bind(engine.requiredSharedInputNames(), sources, fieldNameByDagName, defaultSeparator);
        item = bind(engine.requiredCandidateInputNames(), sources, fieldNameByDagName, defaultSeparator);
    }

    private static List<Input> bind(Set<String> required, Map<String, FeatureConfig> sources,
            Map<String, String> fieldNames, String separator) {
        List<Input> inputs = new ArrayList<>(required.size());
        for (String name : required) {
            FeatureConfig source = sources.get(name);
            if (source == null) throw new IllegalArgumentException("No BASE definition for " + name);
            String fieldName = fieldNames.get(name);
            if (fieldName == null || fieldName.isBlank()) fieldName = name;
            inputs.add(new Input(name, fieldName, new BaseInputAdapter(source, separator)::normalize, isScalar(source)));
        }
        return List.copyOf(inputs);
    }

    private static boolean isScalar(FeatureConfig source) {
        // C6：与 BaseInputAdapter 的 BASE 形状规则一致，不能按单次输入长度猜测标量。
        String shape = source.valueShape();
        if (shape != null && !shape.isBlank()) return "SCALAR".equalsIgnoreCase(shape.trim());
        String type = source.type();
        return !(type != null && "EVENT_SEQUENCE".equalsIgnoreCase(type.trim()))
                && (source.sequenceMaxLength() == null || source.sequenceMaxLength() <= 1);
    }

    public OnlineGenerateRequest toOnlineRequest(String executionId, Map<String, Object> userFeatures,
            Map<String, Map<String, Object>> itemFeatures, List<String> candidateIds) {
        List<Map<String, List<?>>> candidates = new ArrayList<>(candidateIds.size());
        for (String id : candidateIds) {
            requireCandidateId(id, candidates.size());
            candidates.add(convert(itemFeatures == null ? null : itemFeatures.get(id), item));
        }
        return OnlineGenerateRequest.borrowed(executionId, convert(userFeatures, shared), candidates);
    }

    /**
     * 列式接入：标量单元直接存值，序列/向量单元保留完整 List；缺失单元为 null。
     * 同步 generateColumnar/generateColumnarResult 返回前，原始输入及嵌套值须保持只读。
     */
    public OnlineColumnarGenerateRequest toOnlineColumnarRequest(String executionId,
            Map<String, Object> userFeatures, Map<String, Map<String, Object>> itemFeatures,
            List<String> candidateIds) {
        int count = candidateIds.size();
        List<Map<String, Object>> rows = new ArrayList<>(count);
        for (String id : candidateIds) {
            requireCandidateId(id, rows.size());
            rows.add(itemFeatures == null ? null : itemFeatures.get(id));
        }
        // C1/C6：直接构造候选列，复用 BASE 规范化；不构造候选特征 Map。
        Map<String, List<?>> columns = HashMap.newHashMap(item.size());
        for (Input input : item) {
            Object[] cells = null;
            for (int index = 0; index < count; index++) {
                Map<String, Object> raw = rows.get(index);
                if (raw == null || raw.isEmpty()) continue;
                Object cell = input.cell(raw.get(input.fieldName));
                if (cell == null) continue;
                if (cells == null) cells = new Object[count];
                cells[index] = cell;
            }
            // 全列缺失时省略列；候选数量和位置仍由 candidateIds 保持。
            if (cells != null) columns.put(input.name, Arrays.asList(cells));
        }
        return OnlineColumnarGenerateRequest.borrowed(
                executionId, convert(userFeatures, shared), candidateIds, columns);
    }

    /** 原生业务列按候选位置对齐，允许相同 ID 的不同位置具有不同的输入。 */
    public OnlineColumnarGenerateRequest fromColumns(String executionId, Map<String, Object> userFeatures,
            Map<String, ? extends List<?>> itemColumns, List<String> candidateIds) {
        int count = candidateIds.size();
        int index = 0;
        for (String id : candidateIds) requireCandidateId(id, index++);
        // 在裁剪不可达字段之前检查布局，避免掩盖上游筛选候选后未同步调整列的问题。
        itemColumns.forEach((name, column) -> {
            if (name == null || column == null || column.size() != count) {
                throw new IllegalArgumentException("Invalid candidate column " + name + ": expected " + count + " cells");
            }
        });
        Map<String, List<?>> columns = HashMap.newHashMap(Math.min(item.size(), itemColumns.size()));
        for (Input input : item) {
            List<?> raw = itemColumns.get(input.fieldName);
            if (raw == null) continue;
            List<?> values = normalizeColumn(input, raw);
            if (values != null) columns.put(input.name, values);
        }
        return OnlineColumnarGenerateRequest.borrowed(
                executionId, convert(userFeatures, shared), candidateIds, columns);
    }

    // 已规范化的列只读借用。首次发生类型转换或占位替换时才复制，始终保留缺失位置。
    private static List<?> normalizeColumn(Input input, List<?> raw) {
        Object[] converted = null;
        boolean present = false;
        int index = 0;
        for (Object value : raw) {
            Object cell = input.cell(value);
            if (cell != null) present = true;
            if (converted == null && cell != value) converted = raw.toArray();
            if (converted != null) converted[index] = cell;
            index++;
        }
        if (!present) return null;
        return converted == null ? raw : Arrays.asList(converted);
    }

    private static Map<String, List<?>> convert(Map<String, Object> raw, List<Input> inputs) {
        if (raw == null || raw.isEmpty() || inputs.isEmpty()) return Map.of();
        Map<String, List<?>> values = null;
        for (Input input : inputs) {
            List<?> list = input.normalize.apply(raw.get(input.fieldName));
            if (list == null) continue;
            if (values == null) values = HashMap.newHashMap(Math.min(raw.size(), inputs.size()));
            values.put(input.name, list);
        }
        return values == null ? Map.of() : values;
    }

    static String requireCandidateId(String id, int index) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Candidate ID is blank at index " + index);
        }
        return id;
    }
}
