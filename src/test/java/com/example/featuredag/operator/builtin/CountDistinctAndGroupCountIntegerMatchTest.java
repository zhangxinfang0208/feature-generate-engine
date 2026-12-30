package com.example.featuredag.operator.builtin;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.operator.BatchColumn;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.BatchLayout;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.ListBatchColumn;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 覆盖 count_distinct 与 group_count_concat 的整型匹配统一、原值文本、顺序、浮点/null 区分及融合等价。 */
public class CountDistinctAndGroupCountIntegerMatchTest {
    private static final BigInteger OVER_MAX_LONG =
            BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE);
    private static final BigInteger UNDER_MIN_LONG =
            BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE);

    private final CountDistinctOperator countDistinct = new CountDistinctOperator();
    private final GroupCountConcatOperator groupCount = new GroupCountConcatOperator();

    @Test
    public void countDistinctUnifiesIntegralCarriersAcrossCollectionArraySequenceViewAndNativeBatch() {
        List<Object> mixedIntegrals = Arrays.<Object>asList(
                Byte.valueOf((byte) 7),
                Short.valueOf((short) 7),
                Integer.valueOf(7),
                Long.valueOf(7L),
                BigInteger.valueOf(7L),
                BigInteger.valueOf(Long.MAX_VALUE),
                Long.valueOf(Long.MAX_VALUE),
                BigInteger.valueOf(Long.MIN_VALUE),
                Long.valueOf(Long.MIN_VALUE));
        List<Object> distinctions = Arrays.<Object>asList(
                Integer.valueOf(1),
                Long.valueOf(1L),
                Double.valueOf(1.0),
                Float.valueOf(1.0f),
                "1",
                null,
                null,
                OVER_MAX_LONG,
                new BigInteger(OVER_MAX_LONG.toString()),
                UNDER_MIN_LONG,
                Double.valueOf(0.0),
                Double.valueOf(-0.0),
                Integer.valueOf(0));

        OperatorSequence viewIntegrals = customView(mixedIntegrals);
        OperatorSequence viewDistinctions = customView(distinctions);
        Object[] arrayIntegrals = mixedIntegrals.toArray();
        Object[] arrayDistinctions = distinctions.toArray();

        assertEquals(Integer.valueOf(3), countDistinct.evaluate(Collections.<Object>singletonList(mixedIntegrals)));
        assertEquals(Integer.valueOf(3), countDistinct.evaluate(Collections.<Object>singletonList(viewIntegrals)));
        assertEquals(Integer.valueOf(3), countDistinct.evaluate(Collections.<Object>singletonList(arrayIntegrals)));
        assertEquals(Integer.valueOf(3), countDistinct.evaluate(Collections.<Object>singletonList(
                SequenceList.copyOf(mixedIntegrals))));

        // 1L, 1.0(Double), 1.0f(Float), "1", null, OVER_MAX_LONG, UNDER_MIN_LONG, 0.0, -0.0, 0L -> 共 10 种
        assertEquals(Integer.valueOf(10), countDistinct.evaluate(Collections.<Object>singletonList(distinctions)));
        assertEquals(Integer.valueOf(10), countDistinct.evaluate(Collections.<Object>singletonList(viewDistinctions)));
        assertEquals(Integer.valueOf(10), countDistinct.evaluate(Collections.<Object>singletonList(arrayDistinctions)));
        assertEquals(Integer.valueOf(10), countDistinct.evaluate(Collections.<Object>singletonList(
                SequenceList.copyOf(distinctions))));

        List<Object> batchColumn = Arrays.<Object>asList(
                mixedIntegrals, mixedIntegrals, viewDistinctions, arrayDistinctions, distinctions);
        BatchOperatorResult batchResult = countDistinct.evaluateBatch(batchCall(batchColumn));
        assertFalse(batchResult.hasFailures());
        assertEquals(Integer.valueOf(3), batchResult.values().valueAt(0));
        assertEquals(Integer.valueOf(3), batchResult.values().valueAt(1));
        assertEquals(Integer.valueOf(10), batchResult.values().valueAt(2));
        assertEquals(Integer.valueOf(10), batchResult.values().valueAt(3));
        assertEquals(Integer.valueOf(10), batchResult.values().valueAt(4));
    }

    @Test
    public void groupCountConcatUnifiesIntegralsAndPreservesOrderOriginalTextNullFloatsAndBigInteger() {
        List<Object> values = Arrays.<Object>asList(
                Short.valueOf((short) 2),
                Integer.valueOf(1),
                Long.valueOf(2L),
                Double.valueOf(1.0),
                Float.valueOf(1.0f),
                "1",
                null,
                BigInteger.ONE,
                null,
                Double.valueOf(1.0),
                Double.valueOf(-0.0),
                Double.valueOf(0.0),
                Byte.valueOf((byte) 0),
                BigInteger.valueOf(Long.MAX_VALUE),
                Long.valueOf(Long.MAX_VALUE),
                OVER_MAX_LONG,
                new BigInteger(OVER_MAX_LONG.toString()),
                BigInteger.valueOf(Long.MIN_VALUE),
                Long.valueOf(Long.MIN_VALUE),
                UNDER_MIN_LONG);

        List<String> expectedFirst = Arrays.asList(
                "2#2",
                "1#2",
                "1.0#2",
                "1.0#1",
                "1#1",
                "null#2",
                "-0.0#1",
                "0.0#1",
                "0#1",
                Long.MAX_VALUE + "#2",
                OVER_MAX_LONG + "#2",
                Long.MIN_VALUE + "#2",
                UNDER_MIN_LONG + "#1");
        assertEquals(expectedFirst, groupCount.evaluate(Collections.<Object>singletonList(values)));
        assertEquals(expectedFirst, groupCount.evaluate(Collections.<Object>singletonList(customView(values))));
        assertEquals(expectedFirst, groupCount.evaluate(Collections.<Object>singletonList(SequenceList.copyOf(values))));

        // 保留首个相等元素的原值文本。
        final Object customFirst = new CustomTextKey(42, "first_label");
        final Object customSecond = new CustomTextKey(42, "second_label");
        assertEquals(
                Collections.singletonList("first_label#2"),
                groupCount.evaluate(Collections.<Object>singletonList(Arrays.asList(customFirst, customSecond))));

        // COUNT_DESC 同频时保持首次出现顺序。
        List<Object> orderInput = Arrays.<Object>asList(
                Long.valueOf(2L), Integer.valueOf(1), Short.valueOf((short) 2),
                Byte.valueOf((byte) 3), BigInteger.ONE, Long.valueOf(1L));
        Map<String, Object> descConfig = new LinkedHashMap<String, Object>();
        descConfig.put("delimiter", ":");
        descConfig.put("order", "COUNT_DESC");
        assertEquals(
                Arrays.asList("1:3", "2:2", "3:1"),
                groupCount.evaluate(Arrays.<Object>asList(orderInput, descConfig)));

        // 通过注册表的 Batch（SCALAR_ADAPTER）路径与 Single 保持逐行一致。
        OperatorRegistry registry = OperatorRegistry.standard();
        BatchOperatorResult batchResult = registry.evaluateBatch(
                "group_count_concat",
                batchCall(Arrays.<Object>asList(values, customView(values))));
        assertFalse(batchResult.hasFailures());
        assertEquals(expectedFirst, batchResult.values().valueAt(0));
        assertEquals(expectedFirst, batchResult.values().valueAt(1));
    }

    @Test
    public void groupCountZipFusionAndShortcutMatchUnfusedResults() {
        String config =
                "{\"feature_set_name\":\"gcz\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"a\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"b\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"out\",\"definition_type\":\"DERIVED\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\","
                + "\"expression\":\"group_count_concat(zip_concat(a,b))\"}"
                + "]}";
        FeatureDagEngine plain = FeatureDagEngine.init(config, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(false).build());
        FeatureDagEngine fused = FeatureDagEngine.init(config, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(true).build());
        assertFalse(plain.describePhysicalPlan().contains("rewriteRuleId=group-count-zip"));
        assertTrue(fused.describePhysicalPlan().contains("rewriteRuleId=group-count-zip"));

        // 1. 纯无 # 字符串走 GroupedZip 快捷路径。
        Map<String, List<?>> fastShared = new LinkedHashMap<String, List<?>>();
        fastShared.put("a", Arrays.asList("1", "2", "1"));
        fastShared.put("b", Arrays.asList("x", "y", "x"));
        GenerateResult plainFast = plain.generate(new OnlineGenerateRequest(
                "fast", fastShared, Collections.<Map<String, List<?>>>emptyList()));
        GenerateResult fusedFast = fused.generate(new OnlineGenerateRequest(
                "fast", fastShared, Collections.<Map<String, List<?>>>emptyList()));
        assertEquals(Arrays.asList("1#x#2", "2#y#1"), plainFast.featureValues().get("out"));
        assertEquals(plainFast.featureValues(), fusedFast.featureValues());

        // 2. 含 null 或 # 回退到原始 zip_concat + group_count_concat，结果一致。
        Map<String, List<?>> fallbackShared = new LinkedHashMap<String, List<?>>();
        fallbackShared.put("a", Arrays.asList("a#b", "a", null, null));
        fallbackShared.put("b", Arrays.asList("c", "b#c", "k", "k"));
        GenerateResult plainFallback = plain.generate(new OnlineGenerateRequest(
                "fb", fallbackShared, Collections.<Map<String, List<?>>>emptyList()));
        GenerateResult fusedFallback = fused.generate(new OnlineGenerateRequest(
                "fb", fallbackShared, Collections.<Map<String, List<?>>>emptyList()));
        assertEquals(Arrays.asList("a#b#c#2", "null#k#2"), plainFallback.featureValues().get("out"));
        assertEquals(plainFallback.featureValues(), fusedFallback.featureValues());

        // 3. GroupedZip 遇到非字符串元素（如整型）保守返回 null，交由原始算子链路处理。
        assertNull(GroupedZip.tryEvaluate(Arrays.<Object>asList(1, 1L), Arrays.<Object>asList("x", "x"), Integer.MAX_VALUE));
    }

    private static OperatorSequence customView(final List<Object> values) {
        return new OperatorSequence() {
            @Override public int size() { return values.size(); }
            @Override public Object elementAt(int index) { return values.get(index); }
            @Override public OperatorSequence filterByColumn(String column, Object value) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static BatchOperatorCall batchCall(final List<Object> column) {
        BatchLayout layout = new BatchLayout() {
            @Override public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
            @Override public int rowCount() { return column.size(); }
            @Override public int groupIndexAt(int rowIndex) { return 0; }
            @Override public int indexInGroupAt(int rowIndex) { return rowIndex; }
        };
        return new BatchOperatorCall(layout, Collections.<BatchColumn>singletonList(new ListBatchColumn(column)));
    }

    private static final class CustomTextKey {
        private final int id;
        private final String label;

        CustomTextKey(int id, String label) {
            this.id = id;
            this.label = label;
        }

        @Override public int hashCode() { return id; }

        @Override public boolean equals(Object other) {
            return other instanceof CustomTextKey && ((CustomTextKey) other).id == id;
        }

        @Override public String toString() { return label; }
    }
}
