package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.operator.BatchColumn;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;

import java.util.List;

/** 单参数数值转换直接读输入列，单行与批量复用元素转换及失败语义。 */
abstract class AbstractNumericCastOperator extends AbstractElementWiseOperator<Void>
        implements RecoverableBatchOperatorKernel {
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

    private Object castValue(Object value) {
        return OperatorSupport.isSequence(value)
                ? OperatorSupport.mapSequence(value, name(), this::castElement)
                : castElement(value);
    }

    @Override
    protected final Object evaluatePrepared(List<Object> arguments, Void prepared) {
        return castValue(arguments.get(0));
    }

    @Override
    public final BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        BatchColumn input = call.arguments().get(0);
        for (int row = 0; row < call.rowCount(); row++) {
            Object value = input.valueAt(row);
            try {
                result.addValue(castValue(value));
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return result.build();
    }
}
