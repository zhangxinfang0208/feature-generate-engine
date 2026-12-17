package com.example.featuredag.runtime;

import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.ElementFailure;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.builtin.TimeBucketKernel;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.rewrite.ElementWisePlan;
import com.example.featuredag.physical.rewrite.ElementWisePlan.Stage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 每次执行一个节点创建一个实例。算子参数缓冲区归当前调用，位置表归本次 ExecutionContext。 */
final class ElementWiseRows implements ElementWiseCache.Evaluator {
    private final ElementWiseCache positions;
    private final List<Stage> stages;
    private final TimeBucketKernel kernel;
    private double base;
    private final List<List<Object>> arguments;
    private int group = -1;
    private int emptyGroup = -1;
    private Object emptyResult;

    ElementWiseRows(PhysicalNode node, ExecutionContext context, RuntimeNodeState state, ElementWisePlan spec) {
        kernel = spec.timeBucket();
        stages = spec.stages();
        positions = new ElementWiseCache(node, context, state, stages,
                kernel == null ? CacheKind.ELEMENT_WISE : CacheKind.TIME_BUCKET);
        if (kernel != null) {
            arguments = Collections.emptyList();
        } else {
            arguments = new ArrayList<List<Object>>(stages.size());
            for (Stage stage : stages) arguments.add(Arrays.asList(new Object[stage.arity()]));
        }
    }

    Object select(int current, Object[] inputs, List<?> slice) {
        // 相同组内空切片的结果只依赖共享参数。首行仍校验，后续直接复用，不建历史位置表。
        if (slice.isEmpty()) {
            if (emptyGroup != current) {
                if (kernel != null) {
                    kernel.baseTime(inputs[2]);
                    emptyResult = Collections.emptyList();
                } else {
                    emptyResult = evaluateSequence(inputs, Collections.emptyList());
                }
                emptyGroup = current;
            }
            return emptyResult;
        }
        // 外部双协议下标的 elementAt 可能与 get 不同。
        if (!(inputs[0] instanceof List<?>) || !(inputs[1] instanceof List<?>)
                || (inputs[0] instanceof OperatorSequence && !(inputs[0] instanceof SequenceList<?>))) {
            return evaluateSequence(inputs, slice);
        }
        // 声明为标量的实参若实际为序列，必须走完整广播与等长校验。
        if (kernel == null) {
            for (int i = 2; i < inputs.length; i++) {
                if (inputs[i] instanceof List<?> || inputs[i] instanceof OperatorSequence) {
                    return evaluateSequence(inputs, slice);
                }
            }
        }
        if (group != current) {
            if (kernel == null) bindShared(inputs);
            else base = kernel.baseTime(inputs[2]);
            group = current;
        }
        return positions.select(current, ((List<?>) inputs[1]).size(), (List<?>) inputs[0], slice, this);
    }

    private void bindShared(Object[] inputs) {
        int input = 2;
        for (int i = 0; i < stages.size(); i++) {
            Stage stage = stages.get(i);
            for (int j = 0; j < stage.arity(); j++) {
                if (j != stage.sequenceArgument()) arguments.get(i).set(j, inputs[input++]);
            }
        }
    }

    @Override public Object compute(Object value, int index) {
        if (kernel != null) return kernel.bucket(value, base, index);
        int step = 0;
        try {
            for (; step < stages.size(); step++) {
                Stage stage = stages.get(step);
                OperatorDefinition op = stage.operator();
                List<Object> args = arguments.get(step);
                args.set(stage.sequenceArgument(), value);
                // 只有显式声明可借用的算子允许复用参数列表。
                if (!(op instanceof BorrowedArgumentsKernel)) args = new ArrayList<Object>(args);
                value = op.evaluateElement(args, index);
            }
            return value;
        } catch (RuntimeException failure) {
            return new ElementFailure(step + 1, index, failure);
        }
    }

    private Object evaluateSequence(Object[] inputs, List<?> slice) {
        Object value = slice;
        int input = 2;
        int step = 0;
        try {
            for (; step < stages.size(); step++) {
                Stage stage = stages.get(step);
                List<Object> args = new ArrayList<Object>(stage.arity());
                for (int j = 0; j < stage.arity(); j++) {
                    args.add(j == stage.sequenceArgument() ? value : inputs[input++]);
                }
                value = stage.operator().evaluate(args);
            }
            return value;
        } catch (RuntimeException failure) {
            return new ElementFailure(step + 1, -1, failure);
        }
    }
}
