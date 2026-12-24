package com.example.featuredag.runtime;

import com.example.featuredag.physical.PhysicalNode;

/** 注册式专用物理执行器；通用 source/literal/operator/output 仍由 DagRuntime 直接处理。 */
@FunctionalInterface
public interface PhysicalExecutor {
    default void validate(PhysicalNode node) {
    }

    /**
     * 声明本节点可与其他独立节点同时执行。只允许读取输入槽和只读上下文、更新自身状态。
     * 使用请求级缓存、访问可变槽表或依赖调用线程上下文的执行器必须保持默认独占。
     */
    default boolean supportsNodeParallelism(PhysicalNode node) { return false; }

    /** 上游失败行应原样传递到输出，不重复计数，也不将其当作业务值。 */
    static boolean isFailure(Object value) {
        return value instanceof EvaluationFailure;
    }

    /** C10：扩展将该返回值写入失败候选行，交由原有特征边界按 dft 恢复或抛错。 */
    static Object candidateFailure(ExecutionContext context, RuntimeNodeState state,
            int row, String operator, RuntimeException error) {
        String location;
        if (context.isOnlineBatch()) {
            int group = context.candidateGroupIndex(row);
            location = "online batch group " + group + " (" + context.onlineGroupExecutionId(group)
                    + "), candidate " + context.candidateIndexInGroup(row);
        } else {
            location = "candidate " + row;
        }
        state.addOperatorFailures(1);
        return EvaluationFailure.operatorRow(state.physicalNodeId(), location, operator, error);
    }

    ValueHandle execute(
            PhysicalNode node,
            ExecutionContext context,
            RuntimeNodeState state);
}
