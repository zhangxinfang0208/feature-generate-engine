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

/** 可复制到在线工程。每次模型加载构造一份，随对应引擎实例一起发布。 */
public final class DagEngineBridgeInputs {
    private record Input(String name, String fieldName, BaseInputAdapter adapter, boolean scalar) {}
    private final List<Input> shared;
    private final List<Input> item;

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
            inputs.add(new Input(name, fieldName, new BaseInputAdapter(source, separator), isScalar(source)));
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
        for (int index = 0; index < candidateIds.size(); index++) {
            String id = requireCandidateId(candidateIds.get(index), index);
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
        for (int index = 0; index < count; index++) {
            String id = requireCandidateId(candidateIds.get(index), index);
            rows.add(itemFeatures == null ? null : itemFeatures.get(id));
        }
        // C1/C6：直接构造候选列，复用 BASE 规范化；不构造候选特征 Map。
        Map<String, List<?>> columns = HashMap.newHashMap(item.size());
        for (Input input : item) {
            Object[] cells = null;
            for (int index = 0; index < count; index++) {
                Map<String, Object> raw = rows.get(index);
                List<?> normalized = input.adapter.normalize(raw == null ? null : raw.get(input.fieldName));
                if (normalized == null) continue;
                if (cells == null) cells = new Object[count];
                cells[index] = input.scalar ? normalized.getFirst() : normalized;
            }
            // 全列缺失时省略列；候选数量和位置仍由 candidateIds 保持。
            if (cells != null) columns.put(input.name, Arrays.asList(cells));
        }
        return OnlineColumnarGenerateRequest.borrowed(
                executionId, convert(userFeatures, shared), candidateIds, columns);
    }

    private static Map<String, List<?>> convert(Map<String, Object> raw, List<Input> inputs) {
        if (raw == null || raw.isEmpty() || inputs.isEmpty()) return Map.of();
        Map<String, List<?>> values = null;
        for (Input input : inputs) {
            List<?> list = input.adapter.normalize(raw.get(input.fieldName));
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
