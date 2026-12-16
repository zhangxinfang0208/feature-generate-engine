package com.example.featuredag.operator.builtin;

import java.util.List;

/** 内置算子之间传递只读数值列。消费方可直接读取 double，其他调用方仍按 List 取值。 */
interface DoubleSequence extends List<Double> {
    double doubleAt(int index);
}
