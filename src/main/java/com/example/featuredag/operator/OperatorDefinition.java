package com.example.featuredag.operator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public interface OperatorDefinition extends SingleOperatorKernel {
    String name();
    int minArguments();
    int maxArguments();
    boolean deterministic();
    /**
     * Whether Single and registered Native Batch kernels can consume OperatorSequence directly.
     * False means the generic runtime materializes an immutable List at the kernel boundary.
     */
    boolean supportsSequenceView();
    default boolean supportsCurriedInvocation() { return false; }
    /**
     * Optional names for arguments, listed in positional order. An empty list means that the
     * operator accepts positional arguments only. Named arguments are normalized by the logical
     * builder and never enter the persisted plan or runtime kernel protocol.
     */
    default List<String> parameterNames() { return Collections.emptyList(); }
    /** 默认 false：有副作用的算子必须显式声明，避免被误判为可缓存（AGENTS.md 缓存资格约束）。 */
    default boolean sideEffectFree() { return false; }
    default List<OperatorSemantic> semantics() { return Collections.emptyList(); }
    default ComputationGranularity granularity() { return ComputationGranularity.GENERAL; }

    /** 序列参数的用途。逐元素能力仍需通过 granularity 显式启用。 */
    default ArgumentRole argumentRole(int argument) { return ArgumentRole.ELEMENT; }

    /** @deprecated 保留旧扩展的端口限制。新增算子使用 argumentRole。 */
    @Deprecated
    default boolean supportsElementWiseInput(int argument) {
        return argumentRole(argument) == ArgumentRole.ELEMENT;
    }

    /**
     * ELEMENT_WISE 声明保证等长、保序、逐元素独立，结果可安全共享。逐元素参数已替换为当前元素。
     * 普通标量广播算子直接沿用 evaluate。仅支持序列调用或有特殊校验的算子须覆盖此方法。
     * index 是当前切片内下标，仅可用于报错，不得参与结果计算。默认适配器对空切片保留原序列调用。
     */
    default Object evaluateElement(List<Object> arguments, int index) { return evaluate(arguments); }

    /**
     * 绑定一个组内稳定的计算阶段。arguments 为本次绑定独占的定长列表，
     * 变化端口以空列表占位。默认适配原扩展，未声明可借用的算子仍接收独立参数列表。
     */
    default ElementKernel bindElement(final int port, final List<Object> arguments) {
        final boolean borrowed = this instanceof BorrowedArgumentsKernel;
        return new ElementKernel() {
            private List<Object> withValue(Object value) {
                arguments.set(port, value);
                return borrowed ? arguments : new ArrayList<Object>(arguments);
            }

            @Override public Object apply(Object value, int index) {
                return evaluateElement(withValue(value), index);
            }

            @Override public Object empty() {
                return evaluate(withValue(Collections.emptyList()));
            }
        };
    }

    OperatorInference infer(List<OperatorInputMetadata> inputs);
    @Override
    Object evaluate(List<Object> arguments);
}
