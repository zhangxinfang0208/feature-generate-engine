import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateResult;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.config.FeatureConfigMapper;
import com.example.featuredag.config.FeatureSetConfig;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.logical.SourceNode;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.physical.ExecutionEnvironment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 模型加载时创建 PreparedPlan。一次请求只读一个计划快照，借用结束后再写回业务容器。 */
public final class DagEngineBridge {
    /** AdsSysConfig.init 入口。保持调用方设置的融合、缺失、目标、实体域、扩展和观测选项。 */
    public PreparedPlan prepare(String modelJson, InitOptions options,
            Map<String, String> inputKeyByName, Map<String, String> listSplitByName,
            Map<String, String> typeByName, Map<String, String> dftByName, String defaultSequenceSeparator) {
        FeatureDagEngine engine = FeatureDagEngine.init(modelJson, options);
        return prepare(engine, FeatureConfigLoader.load(modelJson), options, inputKeyByName,
                listSplitByName, typeByName, dftByName, defaultSequenceSeparator);
    }

    /** 保留已有服务的初始化签名。engine、config、options 必须来自本次模型加载。 */
    public PreparedPlan prepare(FeatureDagEngine engine, FeatureSetConfig config, InitOptions options,
            Map<String, String> inputKeyByName, Map<String, String> listSplitByName,
            Map<String, String> typeByName, Map<String, String> dftByName) {
        return prepare(engine, config, options, inputKeyByName, listSplitByName, typeByName, dftByName, "^");
    }

    public PreparedPlan prepare(FeatureDagEngine engine, FeatureSetConfig config, InitOptions options,
            Map<String, String> inputKeyByName, Map<String, String> listSplitByName,
            Map<String, String> typeByName, Map<String, String> dftByName, String defaultSequenceSeparator) {
        Objects.requireNonNull(inputKeyByName, "inputKeyByName");
        Objects.requireNonNull(listSplitByName, "listSplitByName");
        Objects.requireNonNull(typeByName, "typeByName");
        Objects.requireNonNull(dftByName, "dftByName");
        if (engine.environment() != ExecutionEnvironment.ONLINE || options.environment() != ExecutionEnvironment.ONLINE) {
            throw new IllegalArgumentException("Online bridge requires ONLINE engine and options");
        }
        // C3/C6：引擎未公开输出形状，只在初始化时按同一组目标、域和算子重建逻辑图。
        // 物理计划和融合只交给 FeatureDagEngine.init，桥接不重复注册融合扩展。
        var mapped = FeatureConfigMapper.map(config, options.targetFeatures(),
                options.rawFeatureScopes(), options.defaultRawFeatureScopes());
        var operators = OperatorRegistry.standard();
        for (var extension : options.operatorExtensions()) operators.register(extension);
        var dag = new LogicalDagBuilder(new ExpressionParser(), operators)
                .build(mapped.definitions(), mapped.targetFeatures());
        Map<String, ValueShape> outputs = new HashMap<>();
        for (var output : mapped.outputs()) {
            outputs.put(output.storeName(), dag.featureOutput(output.featureName()).valueShape());
        }

        DagEngineBridgeInputs inputs;
        if (options.propagateMissingInputs()) {
            inputs = new DagEngineBridgeInputs(config, engine, inputKeyByName, defaultSequenceSeparator);
        } else {
            // 旧模型保留原有的类型、分隔符和默认值。两种布局都用同一份输入绑定。
            Map<String, ValueShape> shapes = new HashMap<>();
            for (var node : dag.orderedNodes()) {
                if (node instanceof SourceNode source) shapes.put(source.sourceBinding(), source.valueShape());
            }
            inputs = new DagEngineBridgeInputs(
                    legacyInputs(engine.requiredSharedInputNames(), shapes, inputKeyByName,
                            listSplitByName, typeByName, dftByName, defaultSequenceSeparator),
                    legacyInputs(engine.requiredCandidateInputNames(), shapes, inputKeyByName,
                            listSplitByName, typeByName, dftByName, defaultSequenceSeparator));
        }
        return new PreparedPlan(engine, inputs, outputs);
    }

    public static final class PreparedPlan {
        private final FeatureDagEngine engine;
        private final DagEngineBridgeInputs inputs;
        private final Map<String, ValueShape> outputs;

        private PreparedPlan(FeatureDagEngine engine, DagEngineBridgeInputs inputs, Map<String, ValueShape> outputs) {
            this.engine = engine;
            this.inputs = inputs;
            this.outputs = Map.copyOf(outputs);
        }

        public FeatureDagEngine getEngine() { return engine; }
        public int getSharedInputCount() { return engine.requiredSharedInputNames().size(); }
        public int getCandidateInputCount() { return engine.requiredCandidateInputNames().size(); }
        public int getOutputCount() { return outputs.size(); }
    }

    public OnlineGenerateRequest toOnlineRequest(String executionId, Map<String, Object> userFeatures,
            Map<String, Map<String, Object>> itemFeatures, List<String> candidateSet, PreparedPlan plan) {
        return plan.inputs.toOnlineRequest(executionId, userFeatures, itemFeatures, candidateSet);
    }

    public OnlineColumnarGenerateRequest toOnlineColumnarRequest(String executionId, Map<String, Object> userFeatures,
            Map<String, Map<String, Object>> itemFeatures, List<String> candidateSet, PreparedPlan plan) {
        return plan.inputs.toOnlineColumnarRequest(executionId, userFeatures, itemFeatures, candidateSet);
    }

    public OnlineColumnarGenerateRequest fromColumns(String executionId, Map<String, Object> userFeatures,
            Map<String, ? extends List<?>> itemColumns, List<String> candidateSet, PreparedPlan plan) {
        return plan.inputs.fromColumns(executionId, userFeatures, itemColumns, candidateSet);
    }

    /** 现有 itemId → 字段 Map 服务。两种引擎输入均返回行式结果，复用 writeBackFeatures。 */
    public MergeOutcome generateAndMerge(String executionId, Map<String, Object> userFeatures,
            Map<String, Map<String, Object>> itemFeatures, List<String> candidateSet,
            PreparedPlan plan, boolean columnarInput) {
        GenerateResult result = columnarInput
                ? plan.engine.generateColumnar(toOnlineColumnarRequest(
                        executionId, userFeatures, itemFeatures, candidateSet, plan))
                : plan.engine.generate(toOnlineRequest(executionId, userFeatures, itemFeatures, candidateSet, plan));
        return mergeResultInPlace(result, userFeatures, itemFeatures, candidateSet, plan);
    }

    /** 上下游均使用特征列。以位置为准，直接写回引擎冻结的列，不生成逐候选 Map。 */
    public void generateColumnsInPlace(String executionId, Map<String, Object> userFeatures,
            Map<String, List<?>> itemColumns, List<String> candidateSet, PreparedPlan plan) {
        var request = fromColumns(executionId, userFeatures, itemColumns, candidateSet, plan);
        var result = plan.engine.generateColumnarResult(request);
        mergeColumnarResultInPlace(result, userFeatures, itemColumns, candidateSet, plan);
    }

    public void mergeColumnarResultInPlace(OnlineColumnarGenerateResult result,
            Map<String, Object> userFeatures, Map<String, List<?>> itemColumns,
            List<String> candidateSet, PreparedPlan plan) {
        Objects.requireNonNull(userFeatures, "userFeatures");
        Objects.requireNonNull(itemColumns, "itemColumns");
        if (!result.candidateIds().equals(candidateSet)) {
            throw new IllegalStateException("DAG candidate IDs or order mismatch");
        }
        validateOutputs(result.sharedFeatureValues(), plan);
        for (var entry : result.candidateFeatureColumns().entrySet()) {
            requireShape(entry.getKey(), plan);
            if (entry.getValue().size() != candidateSet.size()) {
                throw new IllegalStateException("DAG column size mismatch: " + entry.getKey());
            }
        }
        writeOutputs(result.sharedFeatureValues(), userFeatures, plan);
        itemColumns.putAll(result.candidateFeatureColumns());
    }

    /** 业务 Map 须请求独占且可写。先校验全部输出，校验失败不会部分写回。 */
    public MergeOutcome mergeResultInPlace(GenerateResult result, Map<String, Object> userFeatures,
            Map<String, Map<String, Object>> itemFeatures, List<String> candidateSet, PreparedPlan plan) {
        Objects.requireNonNull(userFeatures, "userFeatures");
        Objects.requireNonNull(itemFeatures, "itemFeatures");
        var rows = result.candidateFeatureValues();
        if (rows.size() != candidateSet.size()) {
            throw new IllegalStateException("DAG candidate result size mismatch: expected "
                    + candidateSet.size() + ", actual " + rows.size());
        }
        validateOutputs(result.featureValues(), plan);
        int index = 0;
        for (String id : candidateSet) {
            DagEngineBridgeInputs.requireCandidateId(id, index);
            validateOutputs(rows.get(index++), plan);
        }
        writeOutputs(result.featureValues(), userFeatures, plan);
        index = 0;
        for (String id : candidateSet) {
            var row = rows.get(index++);
            if (row.isEmpty()) continue;
            Map<String, Object> target = itemFeatures.get(id);
            if (target == null) {
                target = HashMap.newHashMap(row.size());
                itemFeatures.put(id, target);
            }
            writeOutputs(row, target, plan);
        }
        return new MergeOutcome(userFeatures, itemFeatures);
    }

    private static ValueShape requireShape(String storeName, PreparedPlan plan) {
        ValueShape shape = plan.outputs.get(storeName);
        if (shape == null) throw new IllegalStateException("Unknown output store_name: " + storeName);
        return shape;
    }

    private static void validateOutputs(Map<String, List<?>> values, PreparedPlan plan) {
        for (var entry : values.entrySet()) {
            if (requireShape(entry.getKey(), plan) != ValueShape.SEQUENCE && entry.getValue().size() != 1) {
                throw new IllegalStateException("Non-sequence output must contain exactly one value: " + entry.getKey());
            }
        }
    }

    private static void writeOutputs(Map<String, List<?>> values, Map<String, Object> target, PreparedPlan plan) {
        for (var entry : values.entrySet()) {
            // C6：按推断形状解包，不能用 List 长度判定；单元素序列和空序列都要保留。
            target.put(entry.getKey(), plan.outputs.get(entry.getKey()) == ValueShape.SEQUENCE
                    ? entry.getValue() : entry.getValue().getFirst());
        }
    }

    /** 返回的是原始 Map 引用，不是事务副本。 */
    public static final class MergeOutcome {
        private final Map<String, Object> userFeatures;
        private final Map<String, Map<String, Object>> itemFeatures;

        private MergeOutcome(Map<String, Object> userFeatures,
                             Map<String, Map<String, Object>> itemFeatures) {
            this.userFeatures = userFeatures;
            this.itemFeatures = itemFeatures;
        }

        public Map<String, Object> getUserFeatures() {
            return userFeatures;
        }
        public Map<String, Map<String, Object>> getItemFeatures() {
            return itemFeatures;
        }
    }

    private static List<DagEngineBridgeInputs.Input> legacyInputs(Set<String> names, Map<String, ValueShape> shapes,
            Map<String, String> keys, Map<String, String> separators, Map<String, String> types,
            Map<String, String> defaults, String defaultSeparator) {
        List<DagEngineBridgeInputs.Input> inputs = new ArrayList<>(names.size());
        for (String name : names) {
            String key = keys.get(name);
            if (key == null || key.isBlank()) key = name;
            ValueShape shape = Objects.requireNonNull(shapes.get(name), name);
            boolean scalar = shape != ValueShape.SEQUENCE && shape != ValueShape.CANDIDATE_VECTOR;
            LegacyInput input = new LegacyInput(name, key, separators.getOrDefault(name, defaultSeparator),
                    types.get(name), defaults.get(name), scalar);
            inputs.add(new DagEngineBridgeInputs.Input(name, key, input::normalize, scalar));
        }
        return inputs;
    }

    // 仅供关闭缺失传播的存量模型使用。保留历史的拆串、空 token 过滤、数值解析和兜底规则。
    private static final class LegacyInput {
        private enum InputType { LONG, DOUBLE, STRING, AUTO }

        private final String separator;
        private final InputType type;
        private final String defaultToken;
        private final Object defaultValue;
        private final boolean scalar;

        LegacyInput(String name, String key, String separator, String typeName, String dft, boolean scalar) {
            this.separator = separator == null ? "" : separator;
            this.scalar = scalar;
            this.type = switch (typeName == null ? "" : typeName.trim().toUpperCase(Locale.ROOT)) {
                case "DOUBLE", "FLOAT", "FLOAT64", "FP32", "FLOAT32" -> InputType.DOUBLE;
                case "INT", "INTEGER", "BIGINT", "INT64", "LONG", "INT32" -> InputType.LONG;
                case "" -> InputType.AUTO;
                default -> InputType.STRING;
            };
            defaultToken = dft == null || dft.isEmpty() ? null : dft;
            try {
                defaultValue = defaultToken == null ? null : parse(defaultToken);
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("Invalid numeric default for DAG input: " + name + ", key: " + key, error);
            }
        }

        List<?> normalize(Object raw) {
            if (raw == null) return null;
            List<?> values = switch (raw) {
                case List<?> list -> list.size() == 1 && list.getFirst() instanceof String s ? split(s) : list;
                case String s -> split(s);
                case long[] array -> {
                    List<Long> result = new ArrayList<>(array.length);
                    for (long value : array) result.add(value);
                    yield result;
                }
                case int[] array -> {
                    List<Integer> result = new ArrayList<>(array.length);
                    for (int value : array) result.add(value);
                    yield result;
                }
                case double[] array -> {
                    List<Double> result = new ArrayList<>(array.length);
                    for (double value : array) result.add(value);
                    yield result;
                }
                case float[] array -> {
                    List<Float> result = new ArrayList<>(array.length);
                    for (float value : array) result.add(value);
                    yield result;
                }
                default -> Collections.singletonList(raw);
            };
            return scalar && values.isEmpty() ? null : values;
        }

        private List<?> split(String value) {
            if (value.isEmpty()) {
                return scalar && defaultValue != null ? List.of(defaultValue) : List.of();
            }
            int end = separator.isEmpty() ? -1 : value.indexOf(separator);
            if (end < 0) return List.of(convert(value));
            List<Object> result = new ArrayList<>();
            int start = 0;
            while (true) {
                String token = value.substring(start, end < 0 ? value.length() : end).trim();
                if (!token.isEmpty()) result.add(convert(token));
                if (end < 0) return result;
                start = end + separator.length();
                end = value.indexOf(separator, start);
            }
        }

        private Object convert(String token) {
            if (type == InputType.STRING) {
                return token;
            }
            if (defaultToken != null && defaultToken.equals(token)) {
                return defaultValue;
            }
            try {
                return parse(token);
            } catch (NumberFormatException error) {
                // 保留原行为：无默认值则保留 token，由引擎/算子按既有规则报错。
                return defaultToken == null ? token : defaultValue;
            }
        }

        private Object parse(String token) {
            return switch (type) {
                case LONG -> Long.parseLong(token.trim());
                case DOUBLE -> Double.parseDouble(token.trim());
                case STRING -> token;
                case AUTO -> {
                    try {
                        yield Double.parseDouble(token.trim());
                    } catch (NumberFormatException ignored) {
                        yield token;
                    }
                }
            };
        }
    }
}
