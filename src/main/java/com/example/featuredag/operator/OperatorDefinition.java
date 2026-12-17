package com.example.featuredag.operator;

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

    /** 限制序列所在的参数端口。只有声明了 ELEMENT_WISE 的算子才会调用此方法。 */
    default boolean supportsElementWiseInput(int argument) { return true; }

    /**
     * ELEMENT_WISE 声明保证等长、保序、逐元素独立，结果可安全共享。唯一序列参数已替换为当前元素。
     * 普通标量广播算子直接沿用 evaluate。仅支持序列调用或有特殊校验的算子须覆盖此方法。
     * index 是当前切片内下标，仅可用于报错，不得参与结果计算。空切片仍走原序列调用。
     */
    default Object evaluateElement(List<Object> arguments, int index) { return evaluate(arguments); }

    OperatorInference infer(List<OperatorInputMetadata> inputs);
    @Override
    Object evaluate(List<Object> arguments);
}
