package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.ComputationGranularity;
import com.example.featuredag.operator.OperatorSemantic;

import java.util.Collections;
import java.util.List;

/** 标准数值算子共用原标量计算，保留普通序列路径的行内错误位置。 */
abstract class AbstractElementWiseOperator extends AbstractBuiltinOperator implements BorrowedArgumentsKernel {
    AbstractElementWiseOperator(String name, int arity) {
        this(name, arity, Collections.<OperatorSemantic>emptyList());
    }

    AbstractElementWiseOperator(String name, int arity, List<OperatorSemantic> semantics) {
        super(name, arity, arity, true, true, semantics);
    }

    @Override public final ComputationGranularity granularity() {
        return ComputationGranularity.ELEMENT_WISE;
    }

    @Override public Object evaluateElement(List<Object> arguments, int index) {
        try {
            return evaluateScalars(arguments);
        } catch (RuntimeException error) {
            throw OperatorSupport.elementFailure(name(), index, error);
        }
    }

    abstract Object evaluateScalars(List<Object> arguments);
}
