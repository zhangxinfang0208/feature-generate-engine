package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.ComputationGranularity;
import com.example.featuredag.operator.ElementKernel;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.OperatorSequence;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 等长、保序且元素独立的纯算子。普通求值与位置复用共用 prepare 和 compute。
 * P 仅属于当前普通调用或当前节点的一个请求组，不得保存在算子实例上。
 * 子类不得保留、修改或返回借用的参数列表。
 */
public abstract class AbstractElementWiseOperator<P> extends AbstractBuiltinOperator
        implements BorrowedArgumentsKernel {
    private static final int[] NO_ADDITIONAL_PORTS = new int[0];

    protected AbstractElementWiseOperator(String name, int arity) {
        this(name, arity, arity, true, Collections.<OperatorSemantic>emptyList());
    }

    protected AbstractElementWiseOperator(String name, int min, int max) {
        this(name, min, max, true, Collections.<OperatorSemantic>emptyList());
    }

    protected AbstractElementWiseOperator(String name, int arity, List<OperatorSemantic> semantics) {
        this(name, arity, arity, true, semantics);
    }

    protected AbstractElementWiseOperator(String name, int min, int max, boolean views,
            List<OperatorSemantic> semantics) {
        super(name, min, max, true, views, semantics);
    }

    @Override public final ComputationGranularity granularity() {
        return ComputationGranularity.ELEMENT_WISE;
    }

    /** 默认数值广播及类型提升。其他类型或固定输出类型由子类声明。 */
    @Override public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        return OperatorSupport.elementWiseNumericInference(name(), inputs, OperatorSupport.numericResultType(inputs));
    }

    /** 仅可读取共享参数和广播标量，不得读取逐元素序列的内容或长度。 */
    protected P prepare(List<Object> arguments) { return null; }

    /** index 为切片内下标，普通标量调用取 -1。 */
    protected abstract Object compute(List<Object> arguments, P prepared, int index);

    @Override public final ElementKernel bindElement(final int port, final List<Object> arguments) {
        final P prepared = prepare(arguments);
        return new ElementKernel() {
            @Override public Object apply(Object value, int index) {
                arguments.set(port, value);
                return checked(arguments, prepared, index);
            }

            @Override public Object applyAt(OperatorSequence input, int index) {
                Object value;
                try {
                    value = input.elementAt(index);
                } catch (RuntimeException error) {
                    throw elementError(index, error);
                }
                return apply(value, index);
            }
        };
    }

    @Override public final Object evaluateElement(List<Object> arguments, int index) {
        return checked(arguments, prepare(arguments), index);
    }

    protected RuntimeException elementError(int index, RuntimeException error) {
        return OperatorSupport.elementFailure(name(), index, error);
    }

    private Object checked(List<Object> arguments, P prepared, int index) {
        try {
            return compute(arguments, prepared, index);
        } catch (RuntimeException error) {
            throw elementError(index, error);
        }
    }

    @Override public final Object evaluate(List<Object> arguments) {
        return evaluatePrepared(arguments, prepare(arguments));
    }

    /** 允许已有专用序列容器保留原生存储，默认处理标量广播及等长序列。 */
    protected Object evaluatePrepared(List<Object> arguments, P prepared) {
        int size = -1;
        int first = -1;
        int[] additional = NO_ADDITIONAL_PORTS;
        int count = 0;
        for (int j = 0; j < arguments.size(); j++) {
            Object arg = arguments.get(j);
            if (argumentRole(j) != ArgumentRole.ELEMENT) continue;
            // 空切片和低重叠回退也会逐行经过这里，已知序列类型时无需拼接参数名。
            int length;
            if (arg instanceof OperatorSequence) length = ((OperatorSequence) arg).size();
            else if (arg instanceof List<?>) length = ((List<?>) arg).size();
            else continue;
            if (size >= 0 && length != size) {
                throw new IllegalArgumentException(name() + " requires sequences of equal length; argument "
                        + j + " has length " + length + ", expected " + size);
            }
            size = length;
            // 单序列广播只保留一个端口。多个序列按原参数顺序读取，保持失败顺序。
            if (first < 0) {
                first = j;
            } else {
                if (count == 0) additional = new int[arguments.size() - 1];
                additional[count++] = j;
            }
        }
        if (size < 0) return compute(arguments, prepared, -1);
        if (size == 0) return Collections.emptyList();
        List<Object> result = new ArrayList<Object>(size);
        Object[] values = arguments.toArray(new Object[arguments.size()]);
        List<Object> scalar = Arrays.asList(values);
        Object sequence = arguments.get(first);
        for (int i = 0; i < size; i++) {
            try {
                values[first] = elementAt(sequence, i);
                for (int k = 0; k < count; k++) {
                    int port = additional[k];
                    values[port] = elementAt(arguments.get(port), i);
                }
                result.add(compute(scalar, prepared, i));
            } catch (RuntimeException error) {
                throw elementError(i, error);
            }
        }
        return OperatorSupport.freezeOwnedList(result);
    }

    // 端口在进入循环前已确认为序列，双协议输入保持 OperatorSequence 优先。
    private static Object elementAt(Object sequence, int index) {
        return sequence instanceof OperatorSequence
                ? ((OperatorSequence) sequence).elementAt(index) : ((List<?>) sequence).get(index);
    }
}
