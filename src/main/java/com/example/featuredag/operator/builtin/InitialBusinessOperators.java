package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.OperatorDefinition;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 显式标准算子清单：算子实例只在此装配，推断和求值逻辑均位于独立实现类。 */
public final class InitialBusinessOperators {
    private InitialBusinessOperators() {}

    /** 仅兼容历史表达式的这一种拼写，不对算子名称统一忽略大小写。 */
    public static Map<String, String> aliases() {
        return Collections.singletonMap("Intersection", "intersection");
    }

    public static List<OperatorDefinition> definitions() {
        return Collections.unmodifiableList(Arrays.<OperatorDefinition>asList(
                new DiscreteOperator(),
                new LogBaseOperator(),
                new SliceByIndicesOperator(),
                new FindIndicesOperator(),
                new FindIndicesAnyOperator(),
                new CompareSmallerOperator(),
                new CompareGreaterOperator(),
                new ConcatSequenceOperator(),
                new CalculateSequenceSubOperator(),
                new MeanOperator(),
                new GetSequenceLengthOperator(),
                new FirstElementOperator(),
                new CountDistinctOperator(),
                new ZipConcatOperator(),
                new ConcatOperator(),
                new LowerOperator(),
                new AppendOperator(),
                new IntersectionOperator(),
                new JoinOperator(),
                new ListConcatOperator(),
                new HitOperator(),
                new GroupCountConcatOperator(),
                new CalculateDeltaSequenceOperator(),
                new ToIntOperator(),
                new ToBigintOperator(),
                new DateFormatOperator(),
                new MinOperator(),
                new MaxOperator(),
                new AddOperator(),
                new SubOperator(),
                new MulOperator(),
                new DivOperator()));
    }
}
