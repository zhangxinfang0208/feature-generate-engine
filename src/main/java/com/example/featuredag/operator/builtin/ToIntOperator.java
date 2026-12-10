package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;

/**
 * to_int：把数值或十进制数字字符串标量/序列转换为 32 位 int 载体（java.lang.Integer）。
 *
 * <p>本算子固定推断元素类型为 DataType.INT 并产出 Integer；输入为序列时
 * 逐元素转换并保持长度与顺序。小数部分向零截断
 * （与 SQL CAST 语义一致），超出 int 范围直接失败而非回绕；
 * 字符串只在本显式转换入口解析；空串、非数字字符串和其他非数值输入在求值期拒绝。
 */
public final class ToIntOperator extends AbstractNumericCastOperator {
    public ToIntOperator() {
        super("to_int", DataType.INT);
    }

    @Override
    Number castElement(Object value) {
        return Integer.valueOf(OperatorSupport.truncatedInt(value, name()));
    }
}
