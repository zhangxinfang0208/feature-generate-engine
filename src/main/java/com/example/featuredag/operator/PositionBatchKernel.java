package com.example.featuredag.operator;

/** 原生 Batch 在编译注册时接收独立位置复用开关，不向共享算子写入请求或计划状态。 */
public interface PositionBatchKernel extends RecoverableBatchOperatorKernel {
    BatchOperatorResult evaluateBatch(BatchOperatorCall call, boolean reuseEnabled);

    @Override default BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
        return evaluateBatch(call, false);
    }
}
