package com.example.featuredag.runtime;

import com.example.featuredag.operator.ArgumentRole;
import com.example.featuredag.operator.ElementFailure;
import com.example.featuredag.operator.ElementKernel;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.builtin.TimeBucketKernel;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.SequenceViewInputMode;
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
    private final ElementKernel[] bound;
    private int boundCount;
    private ElementFailure bindingFailure;
    private boolean fallback;
    private int group = -1;
    private int emptyGroup = -1;
    private Object emptyResult;

    ElementWiseRows(PhysicalNode node, ExecutionContext context, RuntimeNodeState state, ElementWisePlan spec) {
        kernel = spec.timeBucket();
        stages = spec.stages();
        positions = new ElementWiseCache(node, context, state, stages,
                kernel == null ? CacheKind.ELEMENT_WISE : CacheKind.TIME_BUCKET);
        bound = kernel == null ? new ElementKernel[stages.size()] : null;
    }

    Object select(int current, Object[] inputs, List<?> slice) {
        if (group != current) {
            if (kernel != null) {
                base = kernel.baseTime(inputs[2]);
            } else {
                bindShared(inputs);
            }
            group = current;
        }
        if (fallback) return evaluateSequence(inputs, slice);
        if (slice.isEmpty()) {
            // 空切片也要检查共享参数，混合空行和非空行时复用同一次绑定。
            if (emptyGroup != current) {
                emptyResult = kernel == null ? emptySelection() : Collections.emptyList();
                emptyGroup = current;
            }
            return emptyResult;
        }
        // 外部双协议下标的 elementAt 可能与 get 不同。
        if (!(inputs[0] instanceof List<?>) || !(inputs[1] instanceof List<?>)
                || (inputs[0] instanceof OperatorSequence && !(inputs[0] instanceof SequenceList<?>))) {
            return evaluateSequence(inputs, slice);
        }
        return positions.select(current, ((List<?>) inputs[1]).size(), (List<?>) inputs[0], slice, this);
    }

    private void bindShared(Object[] inputs) {
        bindingFailure = null;
        fallback = false;
        int input = 2;
        try {
            for (boundCount = 0; boundCount < stages.size(); boundCount++) {
                Stage stage = stages.get(boundCount);
                List<Object> args = Arrays.asList(new Object[stage.arity()]);
                for (int j = 0; j < stage.arity(); j++) {
                    if (j == stage.sequenceArgument()) {
                        args.set(j, Collections.emptyList());
                        continue;
                    }
                    Object arg = inputs[input++];
                    if ((arg instanceof List<?> || arg instanceof OperatorSequence)
                            && stage.operator().argumentRole(j) != ArgumentRole.SHARED) {
                        // 本应是广播标量，实际为第二条数据序列，保留普通路径的等长校验。
                        fallback = true;
                        return;
                    }
                    args.set(j, adaptShared(stage, arg));
                }
                bound[boundCount] = stage.operator().bindElement(stage.sequenceArgument(), args);
            }
        } catch (RuntimeException error) {
            // 后段参数错误不能遮蔽前段某个元素的失败。执行已绑定的前段后再报告。
            bindingFailure = new ElementFailure(boundCount + 1, -1, error);
        }
    }

    private static Object adaptShared(Stage stage, Object arg) {
        if (arg instanceof OperatorSequence && !stage.operator().supportsSequenceView()) {
            return SequenceViewArgumentAdapter.adapt(arg, SequenceViewInputMode.MATERIALIZE);
        }
        return arg;
    }

    private Object emptySelection() {
        Object result = Collections.emptyList();
        for (int i = 0; i < boundCount; i++) {
            try {
                result = bound[i].empty();
            } catch (RuntimeException error) {
                return new ElementFailure(i + 1, -1, error);
            }
        }
        return bindingFailure == null ? result : bindingFailure;
    }

    @Override public Object compute(Object value, int index) {
        if (kernel != null) return kernel.bucket(value, base, index);
        int step = 0;
        try {
            for (; step < boundCount; step++) {
                value = bound[step].apply(value, index);
            }
            return bindingFailure == null ? value : bindingFailure;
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
                    args.add(j == stage.sequenceArgument() ? value : adaptShared(stage, inputs[input++]));
                }
                value = stage.operator().evaluate(args);
            }
            return value;
        } catch (RuntimeException failure) {
            return new ElementFailure(step + 1, -1, failure);
        }
    }
}
