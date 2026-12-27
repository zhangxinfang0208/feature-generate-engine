package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;

import java.util.List;

/** 内置算子之间传递只读数值列。消费方可直接读取 double，其他调用方仍按 List 取值。 */
interface DoubleSequence extends List<Double> {
    double doubleAt(int index);

    static boolean canRead(Object value) {
        // 与通用读取协议一致，外部视图仍按 elementAt 访问。
        return (value instanceof DoubleSequence && !(value instanceof OperatorSequence))
                || SequenceList.hasDoubles(value);
    }

    static double read(List<?> column, int index) {
        return column instanceof DoubleSequence ? ((DoubleSequence) column).doubleAt(index)
                : SequenceList.doubleAt(column, index);
    }
}
