package com.example.featuredag.operator;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;

import java.util.Set;

/**
 * 算子推断所需的 L0 只读输入元数据（C1）。
 * 逻辑节点实现该接口，但 operator 层不依赖任何逻辑节点类型。
 */
public interface OperatorInputMetadata {
    DataType outputType();
    Set<EntityScope> entityScopes();
    ValueShape valueShape();
    String sourceFeatureName();

    /**
     * 纯数值数组字面量的最宽数值元素类型提示（INT/BIGINT/DOUBLE）；
     * 非纯数值数组字面量返回 {@code null}，不改变数组字面量本身的 {@link DataType#OBJECT} 语义。
     */
    default DataType numericLiteralElementType() {
        return null;
    }
}
