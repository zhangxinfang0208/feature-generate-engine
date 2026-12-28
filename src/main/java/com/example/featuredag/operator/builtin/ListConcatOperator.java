package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.FloatingDecimalText;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.PositionReusableOperator;

import java.util.List;
import java.util.Map;

/** 将第二个序列的首元素广播到第一个序列，并逐元素拼接为字符串序列。 */
public final class ListConcatOperator extends AbstractElementWiseOperator<String>
        implements PositionReusableOperator {
    public ListConcatOperator() {
        super("list_concat", 2, 3);
    }

    @Override public ArgumentRole argumentRole(int argument) {
        return argument == 0 ? ArgumentRole.ELEMENT : ArgumentRole.SHARED;
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        for (int index = 0; index < 2; index++) {
            if (inputs.get(index).valueShape() != ValueShape.SEQUENCE) {
                throw new IllegalArgumentException(
                        "list_concat expects sequence input at position " + index);
            }
            if (inputs.get(index).outputType() == DataType.EVENT_SEQUENCE) {
                throw new IllegalArgumentException(
                        "list_concat does not support event sequence elements");
            }
        }
        if (inputs.size() == 3
                && (inputs.get(2).outputType() != DataType.OBJECT
                        || inputs.get(2).valueShape() != ValueShape.OBJECT)) {
            throw new IllegalArgumentException(
                    "list_concat expects an object config as its third argument");
        }
        return OperatorSupport.fixedInference(inputs, DataType.STRING, ValueShape.SEQUENCE);
    }

    @Override protected String prepare(List<Object> arguments) {
        Object suffixSequence = arguments.get(1);
        String delimiter = "#";
        if (arguments.size() == 3) {
            Object rawConfig = arguments.get(2);
            if (!(rawConfig instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(
                        "list_concat expects an object config as its third argument");
            }
            Object configured = ((Map<?, ?>) rawConfig).get("delimiter");
            if (configured != null) delimiter = String.valueOf(configured);
        }
        int suffixSize = OperatorSupport.sequenceSize(
                suffixSequence, name(), "suffix sequence");
        if (suffixSize == 0) {
            throw new IllegalArgumentException(
                    "list_concat suffix sequence must not be empty");
        }
        Object suffix = OperatorSupport.sequenceElementAt(
                suffixSequence, 0, name(), "suffix sequence");
        if (suffix instanceof Map<?, ?>) {
            throw new IllegalArgumentException(
                    "list_concat does not support event suffix element");
        }
        return delimiter + FloatingDecimalText.formatObject(suffix);
    }

    @Override protected Object evaluatePrepared(List<Object> arguments, String suffix) {
        // 普通调用仍要求第一个参数为序列，不接受标量广播到该端口。
        if (!OperatorSupport.isSequence(arguments.get(0))) {
            OperatorSupport.sequenceSize(arguments.get(0), name(), "sequence");
        }
        return super.evaluatePrepared(arguments, suffix);
    }

    @Override protected Object compute(List<Object> arguments, String suffix, int index) {
        Object element = arguments.get(0);
        if (element instanceof Map<?, ?>) {
            throw new IllegalArgumentException("list_concat does not support event element at index " + index);
        }
        return FloatingDecimalText.formatObject(element) + suffix;
    }

    @Override protected RuntimeException elementError(int index, RuntimeException error) {
        return error;
    }
}
