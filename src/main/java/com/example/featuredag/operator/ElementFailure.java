package com.example.featuredag.operator;

/** 位置计算失败，独立于候选和回退值。下标仅用于在不同切片中重新定位诊断，-1 表示消息与下标无关。 */
public final class ElementFailure {
    private final int stage;
    private final int index;
    private final RuntimeException cause;

    public ElementFailure(int stage, int index, RuntimeException cause) {
        this.stage = stage;
        this.index = index;
        this.cause = cause;
    }

    public int stage() { return stage; }
    public int index() { return index; }
    public RuntimeException cause() { return cause; }
}
