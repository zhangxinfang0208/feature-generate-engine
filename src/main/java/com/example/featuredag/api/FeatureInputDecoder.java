package com.example.featuredag.api;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.CanonicalFloatingDecimal;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.SourceNode;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.runtime.DecodedCandidateColumn;
import com.example.featuredag.runtime.SequenceBlock;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * 输入解码器（对外契约适配）：把调用方提供的「外部 List 值」转换为内部源值——
 * SEQUENCE 形状保留完整 List，标量形状取首元素；
 * 在线模式按实体域拆分：非 ITEM 源值进共享输入，ITEM 源值逐候选解码；
 * 分组 Batch 保留相同拆分规则，并由执行上下文维护 group/candidate 边界。
 */
final class FeatureInputDecoder {
    private static final class SourceSpec {
        private final String sourceBinding;
        private final DataType dataType;
        private final ValueShape shape;
        private final boolean itemScoped;

        private SourceSpec(
                String sourceBinding,
                DataType dataType,
                ValueShape shape,
                boolean itemScoped) {
            this.sourceBinding = sourceBinding;
            this.dataType = dataType;
            this.shape = shape;
            this.itemScoped = itemScoped;
        }

        public String sourceBinding() { return sourceBinding; }
        public DataType dataType() { return dataType; }
        public ValueShape shape() { return shape; }
        public boolean itemScoped() { return itemScoped; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SourceSpec)) return false;
            SourceSpec that = (SourceSpec) o;
            return itemScoped == that.itemScoped
                    && Objects.equals(sourceBinding, that.sourceBinding)
                    && Objects.equals(dataType, that.dataType)
                    && Objects.equals(shape, that.shape);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sourceBinding, dataType, shape, itemScoped);
        }

        @Override
        public String toString() {
            return "SourceSpec[sourceBinding=" + sourceBinding
                    + ", dataType=" + dataType
                    + ", shape=" + shape
                    + ", itemScoped=" + itemScoped + "]";
        }
    }

    private enum InputMode { COPY, READ_ONLY, ONLINE_VIEW }

    private final InputMode onlineMode;
    private final List<SourceSpec> sources;
    private final List<SourceSpec> sharedSources;
    private final List<SourceSpec> itemSources;

    private FeatureInputDecoder(List<SourceSpec> sources, boolean borrowOnlineSequences) {
        this.onlineMode = borrowOnlineSequences ? InputMode.ONLINE_VIEW : InputMode.COPY;
        this.sources = Jdk8Compat.copyOfList(sources);
        // C1/C10：实体域来自已验证的逻辑源节点，初始化时固化在线解码分组。
        this.sharedSources = Jdk8Compat.<SourceSpec>toList(
                this.sources.stream().filter(source -> !source.itemScoped()));
        this.itemSources = Jdk8Compat.<SourceSpec>toList(
                this.sources.stream().filter(SourceSpec::itemScoped));
    }

    static FeatureInputDecoder from(LogicalDag dag) {
        return from(dag, true);
    }

    static FeatureInputDecoder from(LogicalDag dag, boolean borrowOnlineSequences) {
        List<SourceSpec> sources = Jdk8Compat.<SourceSpec>toList(dag.orderedNodes().stream()
                .filter(SourceNode.class::isInstance)
                .map(SourceNode.class::cast)
                // 解码规则直接取自已验证的逻辑源节点，避免 API 层重新解释原始配置。
                .map(source -> new SourceSpec(source.sourceBinding(), source.outputType(),
                        source.valueShape(), source.entityScopes().contains(EntityScope.ITEM))));
        return new FeatureInputDecoder(sources, borrowOnlineSequences);
    }

    Map<String, Object> decodeOffline(Map<String, List<?>> external) {
        return decode(external, sources);
    }

    List<Map<String, Object>> decodeOfflineBatch(
            List<Map<String, List<?>>> externalRows) {
        return Jdk8Compat.<Map<String, Object>>toList(
                externalRows.stream().map(row -> decode(row, sources)));
    }

    /** C1：仅接收离线请求已快照冻结或显式借用的稳定输入。 */
    Map<String, Object> decodeOfflineReadOnly(Map<String, List<?>> external) {
        return decode(external, sources, InputMode.READ_ONLY);
    }

    List<Map<String, Object>> decodeOfflineBatchReadOnly(List<Map<String, List<?>>> rows) {
        return Jdk8Compat.<Map<String, Object>>toList(
                rows.stream().map(row -> decode(row, sources, InputMode.READ_ONLY)));
    }

    Map<String, Object> decodeOnlineShared(Map<String, List<?>> external) {
        return decode(external, sharedSources);
    }

    /** C1：仅接收在线请求已快照冻结或显式借用的稳定输入。 */
    Map<String, Object> decodeOnlineSharedReadOnly(Map<String, List<?>> external) {
        return decode(external, sharedSources, onlineMode);
    }

    List<Map<String, Object>> decodeOnlineCandidatesReadOnly(
            List<Map<String, List<?>>> externalCandidates) {
        List<Map<String, Object>> decoded = new ArrayList<>(externalCandidates.size());
        for (Map<String, List<?>> candidate : externalCandidates) {
            decoded.add(decode(candidate, itemSources, onlineMode));
        }
        return Collections.unmodifiableList(decoded);
    }

    /** C1/C6：普通标量直接读列，需要校验或转换的列逐个单元解码并记录缺失。 */
    Map<String, List<?>> decodeOnlineColumnsReadOnly(Map<String, List<?>> external, int candidateCount) {
        Map<String, List<?>> decoded = new LinkedHashMap<>(
                FeatureValueCollections.mapCapacity(Math.min(external.size(), itemSources.size())));
        for (SourceSpec source : itemSources) {
            List<?> column = external.get(source.sourceBinding());
            if (column == null && !external.containsKey(source.sourceBinding())) continue;
            if (column == null || column.size() != candidateCount) {
                throw new IllegalArgumentException("Invalid candidate column " + source.sourceBinding()
                        + ": expected " + candidateCount + " values");
            }
            if (source.shape() != ValueShape.SEQUENCE && source.shape() != ValueShape.CANDIDATE_VECTOR
                    && source.dataType() != DataType.BIGINT) {
                // 普通标量列已是运行时载体；数值规范化仍在既有 FEATURE_OUTPUT 边界完成。
                if (!(column instanceof RandomAccess)) column = new ArrayList<>(column);
                decoded.put(source.sourceBinding(), Collections.unmodifiableList(column));
                continue;
            }
            // 同时支持链表。一次遍历原列，保留 DECODE 阶段的候选下标错误定位。
            Iterator<?> cells = column.iterator();
            decoded.put(source.sourceBinding(), new DecodedCandidateColumn(candidateCount, index -> {
                try {
                    return decodeColumnCell(source, cells.next(), index);
                } catch (RuntimeException error) {
                    throw new IllegalArgumentException("Invalid feature " + source.sourceBinding()
                            + " for candidate " + index + ": " + error.getMessage(), error);
                }
            }));
        }
        return decoded;
    }

    private Object decodeColumnCell(SourceSpec source, Object value, int candidateIndex) {
        // null 单元对应行式输入中缺失的 key，默认值仍由 SOURCE_BINDING 处理。
        if (value == null) return null;
        if (source.shape() == ValueShape.SEQUENCE || source.shape() == ValueShape.CANDIDATE_VECTOR) {
            if (!(value instanceof List<?>)) {
                throw new IllegalArgumentException("Expected a List cell for " + source.shape());
            }
            return decodeValue(source, (List<?>) value, onlineMode);
        }
        return source.dataType() == DataType.BIGINT
                ? decodeBigintValue(source.sourceBinding(), value, candidateIndex) : value;
    }

    List<Map<String, Object>> decodeOnlineSharedBatch(
            List<OnlineRequestGroup> groups) {
        return Jdk8Compat.<Map<String, Object>>toList(groups.stream()
                .map(group -> decodeOnlineShared(group.sharedValues())));
    }

    List<Map<String, Object>> decodeOnlineCandidates(
            List<Map<String, List<?>>> externalCandidates) {
        return Jdk8Compat.<Map<String, Object>>toList(
                externalCandidates.stream().map(values -> decode(values, itemSources)));
    }

    List<List<Map<String, Object>>> decodeOnlineCandidateBatch(
            List<OnlineRequestGroup> groups) {
        return Jdk8Compat.<List<Map<String, Object>>>toList(groups.stream()
                .map(group -> decodeOnlineCandidates(group.candidates())));
    }

    private static Map<String, Object> decode(
            Map<String, List<?>> external,
            List<SourceSpec> sources) {
        return decode(external, sources, InputMode.COPY);
    }

    private static Map<String, Object> decode(
            Map<String, List<?>> external,
            List<SourceSpec> sources,
            InputMode mode) {
        Map<String, Object> result = new LinkedHashMap<>(
                FeatureValueCollections.mapCapacity(Math.min(external.size(), sources.size())));
        for (SourceSpec source : sources) {
            // 缺失值不在解码层报错：运行时 SOURCE_BINDING 还需要按实体域检查默认值和候选位置。
            List<?> values = external.get(source.sourceBinding());
            // 显式 null 仍由 decodeValue 报错；正常非空输入只查找一次。
            if (values == null && !external.containsKey(source.sourceBinding())) continue;
            Object decoded = decodeValue(source, values, mode);
            result.put(source.sourceBinding(), decoded);
        }
        return result;
    }

    private static Object decodeValue(SourceSpec source, List<?> values, InputMode mode) {
        if (values == null) {
            throw new IllegalArgumentException(
                    "Feature " + source.sourceBinding() + " values must not be null");
        }
        boolean readOnlyInputs = mode != InputMode.COPY;
        if (source.shape() == ValueShape.SEQUENCE) {
            // 普通序列只冻结外部 List；事件序列额外转换为支持视图和索引的列式运行时表示。
            if (source.dataType() == DataType.EVENT_SEQUENCE) {
                return decodeEventSequence(source.sourceBinding(), values);
            }
            // C1/C6：同步在线共享源与 ITEM 单元均可借用，保留事件解码和 BIGINT 逐项校验。
            if (mode == InputMode.ONLINE_VIEW) {
                if (source.dataType() == DataType.BIGINT) {
                    List<?> input = values instanceof RandomAccess ? values : SequenceList.copyOf(values);
                    return SequenceList.borrowed(decodeBigintValues(source.sourceBinding(), input, true));
                }
                return SequenceList.borrowed(values);
            }
            if (source.dataType() == DataType.BIGINT) {
                return decodeBigintValues(source.sourceBinding(), values, readOnlyInputs);
            }
            // C1/C6：保留快照身份。借用的普通列表不具备跨边界复用的所有权。
            if (values instanceof SequenceList<?>) return SequenceList.copyOf(values);
            return readOnlyInputs ? Collections.unmodifiableList(values) : FeatureValueCollections.immutableList(values);
        }
        if (source.shape() == ValueShape.CANDIDATE_VECTOR) {
            // 向量保持全部元素；标量则遵循公共 API 的单元素 List 契约，只读取首项。
            if (source.dataType() == DataType.BIGINT) {
                return decodeBigintValues(source.sourceBinding(), values, readOnlyInputs);
            }
            return readOnlyInputs ? Collections.unmodifiableList(values) : FeatureValueCollections.immutableList(values);
        }
        if (values.isEmpty()) {
            throw new IllegalArgumentException(
                    "Feature " + source.sourceBinding()
                            + " expects a non-empty List for " + source.shape());
        }
        Object value = Jdk8Compat.first(values);
        return source.dataType() == DataType.BIGINT
                ? decodeBigintValue(source.sourceBinding(), value, 0)
                : value;
    }

    private static List<?> decodeBigintValues(String sourceBinding, List<?> values, boolean readOnlyInputs) {
        List<Long> decoded = readOnlyInputs ? null : new ArrayList<>(values.size());
        for (int index = 0; index < values.size(); index++) {
            Object original = values.get(index);
            Long converted = decodeBigintValue(sourceBinding, original, index);
            if (decoded == null && converted != original) {
                decoded = new ArrayList<>(values.size());
                for (int prefix = 0; prefix < index; prefix++) decoded.add((Long) values.get(prefix));
            }
            if (decoded != null) decoded.add(converted);
        }
        // 已是 Long 的稳定序列只校验，不分配引用数组；确需转换时才写时复制（C6）。
        if (decoded == null) return Collections.unmodifiableList(values);
        // 此列表为解码器独占，冻结后直接交给运行时，避免再复制一份引用数组。
        return Collections.unmodifiableList(decoded);
    }

    private static Long decodeBigintValue(String sourceBinding, Object value, int index) {
        if (!(value instanceof Number)) {
            throw invalidBigint(sourceBinding, index, value);
        }
        Number number = (Number) value;
        // C6：这些整数载体均可精确落入 BIGINT；Long 直接复用，其余数值仍执行精确校验。
        if (value instanceof Long) return (Long) value;
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return Long.valueOf(number.longValue());
        }
        try {
            // API 输入边界把所有合法整数载体统一为 Long，保证 BIGINT 运行时契约稳定。
            return Long.valueOf(new BigDecimal(CanonicalFloatingDecimal.formatObject(number)).longValueExact());
        } catch (ArithmeticException | NumberFormatException error) {
            throw invalidBigint(sourceBinding, index, value);
        }
    }

    private static IllegalArgumentException invalidBigint(
            String sourceBinding, int index, Object value) {
        return new IllegalArgumentException(
                "Invalid BIGINT feature " + sourceBinding + " at index " + index
                        + ": expected an exact 64-bit integer, got " + value);
    }

    /**
     * 公共输入边界：EVENT_SEQUENCE 的普通 List 转为行式 SequenceBlock（事件 = 不可变 Map），
     * 使通用算子与序列索引融合共享同一种运行时表示（C1/C10）。
     * 纯透传契约：只验证每个事件是 String key 的 Map，不改写、不转换任何业务字段；
     * 深度防御复制与不可变化由 SequenceBlock 统一完成。
     */
    private static SequenceBlock decodeEventSequence(String sourceBinding, List<?> values) {
        List<Map<String, Object>> events = new ArrayList<>(values.size());
        for (int index = 0; index < values.size(); index++) {
            Object value = values.get(index);
            if (!(value instanceof Map<?, ?>)) {
                throw invalidEvent(
                        sourceBinding,
                        index,
                        "expected Map, got " + typeName(value));
            }
            Map<?, ?> event = (Map<?, ?>) value;
            for (Object key : event.keySet()) {
                if (!(key instanceof String)) {
                    throw invalidEvent(
                            sourceBinding,
                            index,
                            "event field names must be strings, got " + typeName(key));
                }
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> stringKeyed = (Map<String, Object>) event;
            events.add(stringKeyed);
        }
        String sequenceId = sourceBinding + "#"
                + Integer.toUnsignedString(System.identityHashCode(values));
        // sequenceId 表示本次外部序列实例，结合版本号参与视图/索引缓存隔离。
        return new SequenceBlock(sequenceId, 0L, events);
    }

    private static IllegalArgumentException invalidEvent(
            String sourceBinding,
            int index,
            String message) {
        return new IllegalArgumentException(
                "Invalid EVENT_SEQUENCE feature " + sourceBinding
                        + " at index " + index + ": " + message);
    }

    private static String typeName(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }
}
