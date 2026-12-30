package com.example.featuredag.logical;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 字面量节点：表达式中的常量在逻辑 DAG 中的落点（C5），无输入、无实体域。
 */
public final class LiteralNode extends AbstractLogicalNode {
    private final Object value;
    private final DataType numericLiteralElementType;

    public LiteralNode(String nodeId, Object value, DataType outputType, ValueShape valueShape,
                       String sourceFeatureName, String sourceExpression) {
        super(nodeId, NodeType.LITERAL, java.util.List.of(), outputType, Set.of(), valueShape,
                sourceFeatureName, sourceExpression);
        this.value = immutableValue(value);
        this.numericLiteralElementType = outputType == DataType.OBJECT && valueShape == ValueShape.SEQUENCE
                ? inferNumericLiteralElementType(this.value)
                : null;
    }

    public Object value() { return value; }

    @Override
    public DataType numericLiteralElementType() {
        return numericLiteralElementType;
    }

    /** 仅识别非空纯数值数组字面量的最宽数值类型（DOUBLE > BIGINT > INT），其余返回 null。 */
    private static DataType inferNumericLiteralElementType(Object value) {
        if (!(value instanceof List<?>)) {
            return null;
        }
        List<?> list = (List<?>) value;
        if (list.isEmpty()) {
            return null;
        }
        DataType widest = DataType.INT;
        for (Object element : list) {
            if (!(element instanceof Number)) {
                return null;
            }
            if (element instanceof Integer || element instanceof Short || element instanceof Byte) {
                continue;
            }
            if (element instanceof Long || element instanceof BigInteger) {
                if (widest == DataType.INT) {
                    widest = DataType.BIGINT;
                }
            } else {
                widest = DataType.DOUBLE;
            }
        }
        return widest;
    }

    /** 字面量按值深拷贝后存入节点（C7），Map/List 递归拷贝并包装，标量按引用。 */
    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(entry.getKey(), immutableValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object element : list) {
                copy.add(immutableValue(element));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }
}
