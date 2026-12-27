package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.BatchPositionReuse;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.PositionBatchKernel;
import com.example.featuredag.operator.PositionBuffer;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.SequenceMatchSemantic;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按元素计算差值，输出长度和顺序与输入序列完全一致。
 *
 * <p>两参数调用默认计算 {@code base - sequence[i]}；可选第三个配置对象支持通过
 * {@code direction} 调整减法方向，通过 {@code divisor} 对差值做单位换算，并通过
 * {@code need_ceil} 控制是否对换算结果向上取整。
 */
public final class CalculateDeltaSequenceOperator
        extends AbstractElementWiseOperator<CalculateDeltaSequenceOperator.Parameters>
        implements PositionBatchKernel {
    private static final String DIRECTION_KEY = "direction";
    private static final String DIVISOR_KEY = "divisor";
    private static final String NEED_CEIL_KEY = "need_ceil";

    public CalculateDeltaSequenceOperator() {
        super("calc_delta_seq", 2, 3, true,
                Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.DELTA));
    }

    @Override public ArgumentRole argumentRole(int argument) {
        return argument == 0 ? ArgumentRole.ELEMENT : ArgumentRole.SHARED;
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        // 事件序列不做隐式数值投影：构图期即拒绝 EVENT_SEQUENCE，运行时元素检查为防御。
        if (inputs.get(0).outputType() == DataType.EVENT_SEQUENCE) {
            throw new IllegalArgumentException(
                    "calc_delta_seq requires numeric elements; event sequences are not"
                            + " supported (no implicit value projection)");
        }
        return OperatorSupport.fixedInference(inputs, DataType.DOUBLE, ValueShape.SEQUENCE);
    }

    @Override protected Parameters prepare(List<Object> arguments) {
        DeltaOptions options = arguments.size() == 3
                ? DeltaOptions.from(arguments.get(2)) : DeltaOptions.defaults();
        double base = OperatorSupport.finiteDouble(arguments.get(1), "calc_delta_seq base");
        return new Parameters(options, base);
    }

    static final class Parameters {
        final DeltaOptions options;
        final double base;

        Parameters(DeltaOptions options, double base) {
            this.options = options;
            this.base = base;
        }
    }

    @Override protected Object compute(List<Object> arguments, Parameters parameters, int index) {
        return parameters.options.convert(arguments.get(0), parameters.base, index);
    }

    @Override protected RuntimeException elementError(int index, RuntimeException error) {
        // DeltaOptions.convert 已按原有协议包含错误下标。
        return error;
    }

    @Override protected Object evaluatePrepared(List<Object> arguments, Parameters parameters) {
        if (parameters == null) {
            throw new IllegalStateException("calc_delta_seq parameters were not prepared");
        }
        return calculateWithBase(arguments.get(0), parameters.base, parameters.options);
    }

    @Override
    public BatchOperatorResult evaluateBatch(BatchOperatorCall call, boolean reuseEnabled) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        BatchPositionReuse reuse = BatchPositionReuse.forNative(call, result, reuseEnabled, new DeltaRows());
        List<Object> row = reuse == null ? null : Arrays.asList(new Object[3]);
        // 同一请求组内若序列对象、base 与配置都相同，只计算一次；追加结果时仍严格保持 Batch 行顺序。
        Map<DeltaBatchKey, Object> values = new LinkedHashMap<DeltaBatchKey, Object>();
        // 配置列在一次批调用内只读。仅复用同组、同一引用且已成功解析的配置。
        int cachedGroup = -1;
        Object cachedConfig = null;
        DeltaOptions cachedOptions = null;
        // 复用路径保留最近一次成功的原生键与结果，连续重复命中时跳过新建键与哈希查找。
        DeltaBatchKey lastKey = null;
        Object lastValue = null;
        for (int rowIndex = 0; rowIndex < call.rowCount(); rowIndex++) {
            Object sequence = call.arguments().get(0).valueAt(rowIndex);
            Object rawBase = call.arguments().get(1).valueAt(rowIndex);
            Object rawOptions = call.arguments().size() == 3
                    ? call.arguments().get(2).valueAt(rowIndex)
                    : null;
            int groupIndex = call.layout().groupIndexAt(rowIndex);
            try {
                DeltaOptions options;
                if (call.arguments().size() == 2) {
                    options = DeltaOptions.defaults();
                } else if (cachedOptions != null && groupIndex == cachedGroup && rawOptions == cachedConfig) {
                    options = cachedOptions;
                } else {
                    options = DeltaOptions.from(rawOptions);
                    cachedConfig = rawOptions;
                    cachedGroup = groupIndex;
                    cachedOptions = options;
                }
                double base = OperatorSupport.finiteDouble(
                        rawBase, "calc_delta_seq base");
                if (reuse != null && sequence instanceof SequenceList<?>) {
                    row.set(0, sequence);
                    row.set(1, rawBase instanceof Double ? rawBase : Double.valueOf(base));
                    row.set(2, options);
                    List<?> projected = reuse.tryAligned(rowIndex, row, 1);
                    if (projected != null) {
                        if (reuse.isProvisional(projected)) {
                            values.put(new DeltaBatchKey(groupIndex, sequence, base, options), projected);
                        }
                        result.addValue(projected);
                        continue;
                    }
                }
                DeltaBatchKey key = null;
                Object value;
                if (reuse != null && lastKey != null
                        && lastKey.matches(groupIndex, sequence, base, options)) {
                    value = lastValue;
                } else {
                    key = new DeltaBatchKey(groupIndex, sequence, base, options);
                    value = values.get(key);
                }
                boolean cached = value != null;
                if (!cached) {
                    value = calculateWithBase(sequence, base, options);
                    values.put(key, value);
                }
                if (reuse != null) {
                    if (key != null) {
                        lastKey = key;
                        lastValue = value;
                    }
                    reuse.recordNativeRow(rowIndex, row, 1, value, cached);
                }
                result.addValue(value);
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return BatchPositionReuse.finish(result, reuse);
    }

    /** 按 Single 顺序先解析配置再校验 base，再按切片内下标报告读取或转换错误。 */
    private final class DeltaRows implements BatchPositionReuse.Rows {
        @Override public Object evaluate(List<Object> row) {
            return calculateWithBase(row.get(0), (Double) row.get(1), (DeltaOptions) row.get(2));
        }

        @Override public PositionBuffer bindPositions(int size, int port, List<Object> row) {
            double base = (Double) row.get(1);
            DeltaOptions options = (DeltaOptions) row.get(2);
            return PositionBuffer.doubles(size, (args, i) ->
                    convertAt((OperatorSequence) args.get(0), base, options, i));
        }
    }

    private double convertAt(OperatorSequence view, double base, DeltaOptions options, int index) {
        Object element;
        try {
            element = view.elementAt(index);
        } catch (RuntimeException error) {
            throw OperatorSupport.elementFailure(name(), index, error);
        }
        return options.convert(element, base, index);
    }

    private List<Double> calculateWithBase(
            Object rawSequence,
            double base,
            DeltaOptions options) {
        // 双协议输入优先读取逻辑视图。普通 List 沿用原有的类型检查与循环。
        if (rawSequence instanceof OperatorSequence) {
            OperatorSequence view = (OperatorSequence) rawSequence;
            int size = view.size();
            if (size == 0) return Collections.emptyList();
            double[] result = new double[size];
            for (int index = 0; index < size; index++) {
                result[index] = convertAt(view, base, options, index);
            }
            return new NumericSequences.Doubles(result);
        }
        List<?> sequence = OperatorSupport.asList(rawSequence, name(), "sequence");
        int size = sequence.size();
        if (size == 0) return Collections.emptyList();
        double[] result = new double[size];
        for (int index = 0; index < size; index++) {
            result[index] = options.convert(sequence.get(index), base, index);
        }
        return new NumericSequences.Doubles(result);
    }

    private enum DeltaDirection {
        ELEMENT_MINUS_BASE,
        BASE_MINUS_ELEMENT;

        private static DeltaDirection parse(Object value) {
            if (!(value instanceof String)) {
                throw new IllegalArgumentException(
                        "calc_delta_seq direction must be a string");
            }
            try {
                return DeltaDirection.valueOf((String) value);
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException(
                        "calc_delta_seq direction must be ELEMENT_MINUS_BASE"
                                + " or BASE_MINUS_ELEMENT, got: " + value);
            }
        }
    }

    static final class DeltaOptions implements BatchPositionReuse.ValueParameter {
        private static final DeltaOptions DEFAULTS = new DeltaOptions(
                DeltaDirection.BASE_MINUS_ELEMENT, 1.0, false);

        private final DeltaDirection direction;
        private final double divisor;
        private final boolean needCeil;

        private DeltaOptions(
                DeltaDirection direction,
                double divisor,
                boolean needCeil) {
            this.direction = direction;
            this.divisor = divisor;
            this.needCeil = needCeil;
        }

        static DeltaOptions defaults() {
            return DEFAULTS;
        }

        static DeltaOptions from(Object rawConfig) {
            if (!(rawConfig instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(
                        "calc_delta_seq config must be an object");
            }
            Map<?, ?> config = (Map<?, ?>) rawConfig;
            for (Object key : config.keySet()) {
                if (!DIRECTION_KEY.equals(key)
                        && !DIVISOR_KEY.equals(key)
                        && !NEED_CEIL_KEY.equals(key)) {
                    throw new IllegalArgumentException(
                            "calc_delta_seq config contains unknown key: " + key);
                }
            }

            DeltaDirection direction = config.containsKey(DIRECTION_KEY)
                    ? DeltaDirection.parse(config.get(DIRECTION_KEY))
                    : DeltaDirection.BASE_MINUS_ELEMENT;
            double divisor = config.containsKey(DIVISOR_KEY)
                    ? OperatorSupport.finiteDouble(
                            config.get(DIVISOR_KEY), "calc_delta_seq divisor")
                    : 1.0;
            if (divisor <= 0.0) {
                throw new IllegalArgumentException(
                        "calc_delta_seq divisor must be greater than 0");
            }
            boolean needCeil = config.containsKey(NEED_CEIL_KEY)
                    ? parseNeedCeil(config.get(NEED_CEIL_KEY))
                    : false;
            if (direction == DeltaDirection.BASE_MINUS_ELEMENT
                    && divisor == 1.0
                    && !needCeil) {
                return DEFAULTS;
            }
            return new DeltaOptions(direction, divisor, needCeil);
        }

        private static boolean parseNeedCeil(Object value) {
            String errorMessage = "calc_delta_seq need_ceil must be 0 or 1";
            if (!(value instanceof Number)) {
                throw new IllegalArgumentException(errorMessage);
            }
            BigDecimal numeric = OperatorSupport.asPreciseDecimal(
                    (Number) value, errorMessage);
            if (numeric.compareTo(BigDecimal.ZERO) != 0
                    && numeric.compareTo(BigDecimal.ONE) != 0) {
                throw new IllegalArgumentException(errorMessage);
            }
            return numeric.compareTo(BigDecimal.ONE) == 0;
        }

        double convert(Object element, double base, int index) {
            if (element instanceof Map<?, ?>) {
                // 事件序列不做隐式数值投影：事件元素需先显式投影为数值列后才能参与差值计算。
                throw new IllegalArgumentException(
                        "calc_delta_seq requires numeric elements; event sequences are not"
                                + " supported (no implicit value projection)");
            }
            double value = element instanceof Double
                    ? ((Double) element).doubleValue() : OperatorSupport.asNumber(element).doubleValue();
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("calc_delta_seq element at index " + index + " must be finite");
            }
            double delta = direction == DeltaDirection.BASE_MINUS_ELEMENT
                    ? base - value
                    : value - base;
            double converted = delta / divisor;
            if (needCeil) {
                converted = Math.ceil(converted);
                if (converted == 0.0) {
                    converted = 0.0;
                }
            }
            if (!Double.isFinite(converted)) {
                throw new IllegalArgumentException(
                        "calc_delta_seq result at index " + index + " must be finite");
            }
            return converted;
        }

        // 位置表和原生整行缓存共用相同的配置键，切回早先配置时仍能命中。
        @Override public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof DeltaOptions)) return false;
            DeltaOptions other = (DeltaOptions) value;
            return direction == other.direction && needCeil == other.needCeil
                    && Double.doubleToLongBits(divisor) == Double.doubleToLongBits(other.divisor);
        }

        @Override public int hashCode() {
            int hash = 31 * direction.hashCode() + Double.hashCode(divisor);
            return 31 * hash + (needCeil ? 1 : 0);
        }
    }

    private static final class DeltaBatchKey {
        private final int groupIndex;
        private final Object sequence;
        private final long baseBits;
        private final DeltaOptions options;

        private DeltaBatchKey(
                int groupIndex,
                Object sequence,
                double base,
                DeltaOptions options) {
            this.groupIndex = groupIndex;
            // 序列按对象身份比较，避免对长序列做深比较，也防止不同视图因内容相同而误复用。
            this.sequence = sequence;
            this.baseBits = Double.doubleToLongBits(base);
            this.options = options;
        }

        private boolean matches(int groupIndex, Object sequence, double base, DeltaOptions options) {
            return matches(groupIndex, sequence, Double.doubleToLongBits(base), options);
        }

        private boolean matches(int groupIndex, Object sequence, long baseBits, DeltaOptions options) {
            return this.groupIndex == groupIndex
                    && this.sequence == sequence
                    && this.baseBits == baseBits
                    && this.options.equals(options);
        }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof DeltaBatchKey)) return false;
            DeltaBatchKey other = (DeltaBatchKey) value;
            return matches(other.groupIndex, other.sequence, other.baseBits, other.options);
        }

        @Override
        public int hashCode() {
            int hash = 31 * groupIndex + System.identityHashCode(sequence);
            hash = 31 * hash + Long.hashCode(baseBits);
            return 31 * hash + options.hashCode();
        }
    }
}
