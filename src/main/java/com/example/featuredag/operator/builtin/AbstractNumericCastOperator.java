package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.operator.BatchColumn;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.BatchPositionReuse;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.PositionBatchKernel;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.SequenceMatchSemantic;

import java.util.Arrays;
import java.util.List;

/** 单参数数值转换直接读输入列，单行与批量复用元素转换及失败语义。 */
abstract class AbstractNumericCastOperator extends AbstractElementWiseOperator<Void>
        implements PositionBatchKernel {
    private final DataType outputType;

    AbstractNumericCastOperator(String name, DataType outputType) {
        super(name, 1,
                outputType == DataType.BIGINT ? java.util.Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.TO_BIGINT)
                        : java.util.Collections.<OperatorSemantic>emptyList());
        this.outputType = outputType;
    }

    @Override
    public final OperatorInference infer(List<OperatorInputMetadata> inputs) {
        return OperatorSupport.numericCastInference(name(), inputs, outputType);
    }

    abstract Number castElement(Object value);

    @Override protected final Object compute(List<Object> arguments, Void prepared, int index) {
        return castElement(arguments.get(0));
    }

    Object castValue(Object value) {
        return OperatorSupport.isSequence(value)
                ? OperatorSupport.mapSequence(value, name(), this::castElement)
                : castElement(value);
    }

    @Override
    protected final Object evaluatePrepared(List<Object> arguments, Void prepared) {
        return castValue(arguments.get(0));
    }

    @Override
    public final BatchOperatorResult evaluateBatch(BatchOperatorCall call, boolean reuseEnabled) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        BatchPositionReuse reuse = this instanceof BatchPositionReuse.Rows
                ? BatchPositionReuse.forNative(call, result, reuseEnabled, (BatchPositionReuse.Rows) this) : null;
        List<Object> args = reuse == null ? null : Arrays.asList(new Object[1]);
        BatchColumn input = call.arguments().get(0);
        for (int row = 0; row < call.rowCount(); row++) {
            Object value = input.valueAt(row);
            try {
                Object projected = null;
                if (reuse != null && value instanceof SequenceList<?>) {
                    args.set(0, value);
                    projected = reuse.tryAligned(row, args, 1);
                }
                if (projected == null) {
                    projected = castValue(value);
                    if (reuse != null) reuse.recordNativeRow(row, args, 1, projected, false);
                }
                result.addValue(projected);
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return BatchPositionReuse.finish(result, reuse);
    }
}
