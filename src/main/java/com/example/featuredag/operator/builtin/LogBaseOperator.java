package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.PositionBuffer;
import com.example.featuredag.operator.PositionReusableOperator;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.SequenceMatchSemantic;

import java.util.List;

/**
 * log_base：对数变换；value 与 base 支持等长序列和标量广播，upbound 固定为标量。
 *
 * <p>全标量调用保持原有行为；任一 value/base 输入为序列时按逻辑下标逐元素计算。
 * 固定底数仅对每次非空序列调用计算一次对数，原生列避免逐项装箱。
 */
public final class LogBaseOperator extends AbstractElementWiseOperator<LogBaseOperator.Parameters>
        implements PositionReusableOperator {
    public LogBaseOperator() {
        super("log_base", 3,
                java.util.Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.LOG_BASE));
    }

    @Override public ArgumentRole argumentRole(int argument) {
        return argument < 2 ? ArgumentRole.ELEMENT : ArgumentRole.SHARED;
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        OperatorInference elementWise = OperatorSupport.elementWiseNumericInference(
                name(), inputs.subList(0, 2), DataType.DOUBLE);
        OperatorInputMetadata upbound = inputs.get(2);
        if (!upbound.outputType().isNumeric()) {
            throw new IllegalArgumentException(
                    "log_base upbound requires numeric scalar input, got: "
                            + upbound.outputType());
        }
        if (upbound.valueShape() != ValueShape.SCALAR
                && upbound.valueShape() != ValueShape.CANDIDATE_VECTOR) {
            throw new IllegalArgumentException(
                    "log_base upbound must be scalar, got: " + upbound.valueShape());
        }
        return OperatorSupport.fixedInference(
                inputs, DataType.DOUBLE, elementWise.valueShape());
    }

    @Override protected Parameters prepare(List<Object> arguments) {
        double upper = OperatorSupport.finiteDouble(arguments.get(2), "log_base upbound");
        validateUpbound(upper);
        return new Parameters(upper, !OperatorSupport.isSequence(arguments.get(1)));
    }

    @Override protected Object compute(List<Object> arguments, Parameters parameters, int index) {
        double value = OperatorSupport.finiteDouble(arguments.get(0), "log_base value");
        return logarithm(value, parameters.logBase(arguments.get(1)), parameters.upper);
    }

    @Override public PositionBuffer bindPositions(int size, int port, List<Object> row) {
        if (port != 0 || !SequenceList.hasDoubles(row.get(0))) {
            return PositionReusableOperator.super.bindPositions(size, port, row);
        }
        Parameters parameters = prepare(row);
        return PositionBuffer.doubles(size, (args, i) -> {
            try {
                double value = SequenceList.doubleAt(args.get(0), i);
                if (!Double.isFinite(value)) throw new IllegalArgumentException("log_base value must be finite");
                return logarithm(value, parameters.logBase(args.get(1)), parameters.upper);
            } catch (RuntimeException error) {
                throw elementError(i, error);
            }
        });
    }

    @Override protected Object evaluatePrepared(List<Object> arguments, Parameters parameters) {
        if (parameters == null) {
            throw new IllegalStateException("log_base parameters were not prepared");
        }
        if (!DoubleSequence.canRead(arguments.get(0)) || !parameters.fixed) {
            return super.evaluatePrepared(arguments, parameters);
        }
        List<?> input = (List<?>) arguments.get(0);
        double[] result = new double[input.size()];
        double logBase = Double.NaN;
        for (int i = 0; i < result.length; i++) {
            try {
                double value = DoubleSequence.read(input, i);
                if (!Double.isFinite(value)) throw new IllegalArgumentException("log_base value must be finite");
                // 保持空序列不读取底数，第一个 value 的有限性校验仍先于底数校验。
                if (i == 0) logBase = parameters.logBase(arguments.get(1));
                result[i] = logarithm(value, logBase, parameters.upper);
            } catch (RuntimeException error) {
                throw elementError(i, error);
            }
        }
        return new NumericSequences.Doubles(result);
    }

    static final class Parameters {
        final double upper;
        private final boolean fixed;
        private double cached = Double.NaN;

        Parameters(double upper, boolean fixed) {
            this.upper = upper;
            this.fixed = fixed;
        }

        // 仅在第一个元素到达后检查底数，保持空序列和 value/base 的原校验顺序。
        double logBase(Object raw) {
            if (fixed && !Double.isNaN(cached)) return cached;
            double base = OperatorSupport.finiteDouble(raw, "log_base base");
            validateBase(base);
            double log = Math.log(base);
            if (fixed) cached = log;
            return log;
        }
    }

    static double logarithm(double value, double logBase, double upbound) {
        validateValue(value);
        // 先按 upbound 截断再使用换底公式；Single Kernel 是标量适配 Batch 路径的语义基准。
        return Math.log(Math.min(value, upbound)) / logBase;
    }

    static void validateBase(double base) {
        if (base <= 0.0 || base == 1.0) {
            throw new IllegalArgumentException(
                    "log_base base must be greater than zero and not equal to one");
        }
    }

    static void validateValue(double value) {
        if (value <= 0.0) {
            throw new IllegalArgumentException("log_base value must be greater than zero");
        }
    }

    static void validateUpbound(double upbound) {
        if (upbound <= 0.0) {
            throw new IllegalArgumentException("log_base upbound must be greater than zero");
        }
    }
}
