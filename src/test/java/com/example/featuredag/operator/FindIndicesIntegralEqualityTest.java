package com.example.featuredag.operator;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineBatchGenerateResult;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import org.junit.Test;

import java.math.BigInteger;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** 覆盖 find_indices 与 find_indices_any 在扫描和索引路径上的整型载体精确等值及反例。 */
public class FindIndicesIntegralEqualityTest {
    private static final String ENGINE_CONFIG =
            "{\"feature_set_name\":\"integral-match\",\"version\":\"1\",\"features\":["
                    + "{\"name\":\"s\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                    + "{\"name\":\"target\",\"definition_type\":\"BASE\",\"type\":\"INT\",\"entity_scopes\":[\"ITEM\"]},"
                    + "{\"name\":\"shifted\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"add(s,0)\"},"
                    + "{\"name\":\"hit_const\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"find_indices(add(s,0),1)\"},"
                    + "{\"name\":\"hit_item\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"find_indices(add(s,0),target)\"},"
                    + "{\"name\":\"hit_any\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"find_indices_any(add(s,0),[1,3])\"}"
                    + "]}";

    @Test
    public void findIndicesAndFindIndicesAnyMatchArithmeticLongOutputAcrossAllModes() {
        FeatureDagEngine offline = FeatureDagEngine.init(
                ENGINE_CONFIG, InitOptions.offline("integral-off"));
        FeatureDagEngine online = FeatureDagEngine.init(
                ENGINE_CONFIG, InitOptions.online("integral-on"));

        Map<String, List<?>> row = new LinkedHashMap<String, List<?>>();
        row.put("s", Arrays.<Object>asList(1, 2, 1));
        row.put("target", Collections.<Object>singletonList(1));

        GenerateResult offSingle = offline.generate(new OfflineGenerateRequest("off-1", row));
        assertEquals(Arrays.<Object>asList(1L, 2L, 1L), offSingle.featureValues().get("shifted"));
        assertTrue(offSingle.featureValues().get("shifted").get(0) instanceof Long);
        assertEquals(Arrays.<Object>asList(0, 2), offSingle.featureValues().get("hit_const"));
        assertEquals(Arrays.<Object>asList(0, 2), offSingle.featureValues().get("hit_item"));
        assertEquals(Arrays.<Object>asList(0, 2), offSingle.featureValues().get("hit_any"));

        OfflineBatchGenerateResult offBatch = offline.generateBatch(
                new OfflineBatchGenerateRequest("off-b", Arrays.asList(row, row)));
        for (int i = 0; i < 2; i++) {
            assertEquals(Arrays.<Object>asList(0, 2), offBatch.rows().get(i).get("hit_const"));
            assertEquals(Arrays.<Object>asList(0, 2), offBatch.rows().get(i).get("hit_item"));
            assertEquals(Arrays.<Object>asList(0, 2), offBatch.rows().get(i).get("hit_any"));
        }

        Map<String, List<?>> shared = Collections.<String, List<?>>singletonMap("s", Arrays.<Object>asList(1, 2, 1));
        List<Map<String, List<?>>> cands = Arrays.asList(
                Collections.<String, List<?>>singletonMap("target", Collections.<Object>singletonList(1)),
                Collections.<String, List<?>>singletonMap("target", Collections.<Object>singletonList(2)),
                Collections.<String, List<?>>singletonMap("target", Collections.<Object>singletonList(1)));
        GenerateResult onSingle = online.generate(new OnlineGenerateRequest("on-1", shared, cands));
        assertEquals(Arrays.<Object>asList(0, 2), onSingle.featureValues().get("hit_const"));
        assertEquals(Arrays.<Object>asList(0, 2), onSingle.featureValues().get("hit_any"));
        assertEquals(Arrays.<Object>asList(0, 2), onSingle.candidateFeatureValues().get(0).get("hit_item"));
        assertEquals(Collections.<Object>singletonList(1), onSingle.candidateFeatureValues().get(1).get("hit_item"));
        assertEquals(Arrays.<Object>asList(0, 2), onSingle.candidateFeatureValues().get(2).get("hit_item"));

        GenerateResult onCol = online.generateColumnar(new OnlineColumnarGenerateRequest(
                "on-c", shared, Arrays.asList("c0", "c1", "c2"),
                Collections.<String, List<?>>singletonMap("target", Arrays.<Object>asList(1, 2, 1))));
        assertEquals(onSingle.featureValues(), onCol.featureValues());
        assertEquals(onSingle.candidateFeatureValues(), onCol.candidateFeatureValues());

        OnlineBatchGenerateResult onBatch = online.generateBatch(new OnlineBatchGenerateRequest(
                "on-b", Collections.singletonList(new OnlineRequestGroup("g0", shared, cands))));
        assertEquals(onSingle.featureValues(), onBatch.groupResults().get(0).featureValues());
        assertEquals(onSingle.candidateFeatureValues(), onBatch.groupResults().get(0).candidateFeatureValues());
    }

    @Test
    public void findIndicesScanAndIndexMatchAllIntegralCarriersAndPreserveTypeDistinctions() {
        OperatorRegistry registry = OperatorRegistry.standard();
        BigInteger beyondLong = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE);
        List<Object> seq = Arrays.<Object>asList(
                Byte.valueOf((byte) 1),
                Short.valueOf((short) 1),
                Integer.valueOf(1),
                Long.valueOf(1L),
                BigInteger.ONE,
                Double.valueOf(1.0),
                Float.valueOf(1.0f),
                "1",
                null,
                Long.valueOf(Long.MIN_VALUE),
                BigInteger.valueOf(Long.MIN_VALUE),
                beyondLong);

        List<Object> targets = Arrays.<Object>asList(
                Integer.valueOf(1),
                Long.valueOf(1L),
                Byte.valueOf((byte) 1),
                Short.valueOf((short) 1),
                BigInteger.ONE,
                Double.valueOf(1.0),
                Float.valueOf(1.0f),
                "1",
                null,
                Long.valueOf(Long.MIN_VALUE),
                BigInteger.valueOf(Long.MIN_VALUE),
                beyondLong,
                Integer.valueOf(0));

        List<List<Integer>> expected = Arrays.asList(
                Arrays.asList(0, 1, 2, 3, 4),
                Arrays.asList(0, 1, 2, 3, 4),
                Arrays.asList(0, 1, 2, 3, 4),
                Arrays.asList(0, 1, 2, 3, 4),
                Arrays.asList(0, 1, 2, 3, 4),
                Collections.singletonList(5),
                Collections.singletonList(6),
                Collections.singletonList(7),
                Collections.singletonList(8),
                Arrays.asList(9, 10),
                Arrays.asList(9, 10),
                Collections.singletonList(11),
                Collections.<Integer>emptyList());

        // Single scan path
        for (int i = 0; i < targets.size(); i++) {
            assertEquals("scan target index " + i,
                    expected.get(i),
                    registry.evaluate("find_indices", Arrays.<Object>asList(seq, targets.get(i))));
        }

        // Batch path: row 0 scans, row 1 builds index, rows 1..N query index
        List<Object> seqCol = Collections.<Object>nCopies(targets.size(), seq);
        BatchOperatorCall call = new BatchOperatorCall(
                new SingleGroupLayout(targets.size()),
                Arrays.<BatchColumn>asList(new ListBatchColumn(seqCol), new ListBatchColumn(targets)));
        BatchOperatorResult batchResult = registry.evaluateBatch("find_indices", call, BatchKernelKind.NATIVE);
        for (int i = 0; i < targets.size(); i++) {
            assertEquals("batch target index " + i, expected.get(i), batchResult.values().valueAt(i));
        }
    }

    @Test
    public void findIndicesPreservesStringFastPathSingleScanPerGroup() {
        OperatorRegistry registry = OperatorRegistry.standard();
        CountingList<String> sharedStrings = new CountingList<String>(Arrays.asList("a", "b", "a", null, "c"));
        List<Object> targets = Arrays.<Object>asList("a", "b", null, Integer.valueOf(1), "c");
        List<Object> seqCol = Collections.<Object>nCopies(targets.size(), sharedStrings);
        BatchOperatorCall call = new BatchOperatorCall(
                new SingleGroupLayout(targets.size()),
                Arrays.<BatchColumn>asList(new ListBatchColumn(seqCol), new ListBatchColumn(targets)));

        BatchOperatorResult result = registry.evaluateBatch("find_indices", call, BatchKernelKind.NATIVE);
        assertEquals(Arrays.asList(0, 2), result.values().valueAt(0));
        assertEquals(Collections.singletonList(1), result.values().valueAt(1));
        assertEquals(Collections.singletonList(3), result.values().valueAt(2));
        assertEquals(Collections.<Integer>emptyList(), result.values().valueAt(3));
        assertEquals(Collections.singletonList(4), result.values().valueAt(4));
        // tryStringPositions 首行即建索引，整组仅读取源序列一次
        assertEquals(sharedStrings.size(), sharedStrings.reads);
    }

    @Test
    public void findIndicesAnyScanAndIndexUnifyIntegralCarriersAndPreserveDistinctions() {
        OperatorRegistry registry = OperatorRegistry.standard();
        BigInteger beyondLong = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE);

        // 构造 >= 32 元素序列，确保共享 >= 4 行时进入索引路径
        List<Object> seq = new ArrayList<Object>(40);
        seq.add(Long.valueOf(1L));       // 0
        seq.add(Double.valueOf(1.0));    // 1
        seq.add(Integer.valueOf(2));     // 2
        seq.add(null);                   // 3
        seq.add("1");                    // 4
        seq.add(BigInteger.ONE);         // 5
        seq.add(Long.valueOf(Long.MIN_VALUE)); // 6
        seq.add(beyondLong);             // 7
        for (int i = 8; i < 40; i++) {
            seq.add(Long.valueOf(100L + i));
        }

        List<List<Object>> targetSets = Arrays.asList(
                Arrays.<Object>asList(Integer.valueOf(1), Short.valueOf((short) 2), Long.valueOf(1L)),
                Arrays.<Object>asList(Double.valueOf(1.0), null),
                Arrays.<Object>asList("1", BigInteger.valueOf(Long.MIN_VALUE)),
                Arrays.<Object>asList(beyondLong, Byte.valueOf((byte) 1)),
                Collections.<Object>singletonList(Integer.valueOf(999)));

        List<List<Integer>> expected = Arrays.asList(
                Arrays.asList(0, 2, 5),
                Arrays.asList(1, 3),
                Arrays.asList(4, 6),
                Arrays.asList(0, 5, 7),
                Collections.<Integer>emptyList());

        for (int i = 0; i < targetSets.size(); i++) {
            assertEquals("find_indices_any scan " + i,
                    expected.get(i),
                    registry.evaluate("find_indices_any", Arrays.<Object>asList(seq, targetSets.get(i))));
        }

        CountingList<Object> countedSeq = new CountingList<Object>(seq);
        List<Object> seqCol = Collections.<Object>nCopies(targetSets.size(), countedSeq);
        List<Object> targetCol = new ArrayList<Object>(targetSets);
        BatchOperatorCall call = new BatchOperatorCall(
                new SingleGroupLayout(targetSets.size()),
                Arrays.<BatchColumn>asList(new ListBatchColumn(seqCol), new ListBatchColumn(targetCol)));
        BatchOperatorResult batchResult = registry.evaluateBatch("find_indices_any", call, BatchKernelKind.NATIVE);
        for (int i = 0; i < targetSets.size(); i++) {
            assertEquals("find_indices_any indexed " + i, expected.get(i), batchResult.values().valueAt(i));
        }
        // 5 行共享 40 元素序列命中索引路径，整批仅建索引读取 1 遍源序列
        assertEquals(seq.size(), countedSeq.reads);

        // count_distinct 按精确整型等值归并 Integer/Long，并与浮点载体保持区分
        assertEquals(Integer.valueOf(1), registry.evaluate("count_distinct",
                Collections.<Object>singletonList(Arrays.<Object>asList(Integer.valueOf(1), Long.valueOf(1L)))));
        assertEquals(Integer.valueOf(2), registry.evaluate("count_distinct",
                Collections.<Object>singletonList(Arrays.<Object>asList(
                        Integer.valueOf(1), Long.valueOf(1L), Double.valueOf(1.0)))));
    }

    private static final class SingleGroupLayout implements BatchLayout {
        private final int rows;

        private SingleGroupLayout(int rows) { this.rows = rows; }
        @Override public BatchDomain domain() { return BatchDomain.ONLINE_CANDIDATE; }
        @Override public int rowCount() { return rows; }
        @Override public int groupIndexAt(int rowIndex) { return 0; }
        @Override public int indexInGroupAt(int rowIndex) { return rowIndex; }
    }

    private static final class CountingList<E> extends AbstractList<E> {
        private final List<E> delegate;
        private int reads;

        private CountingList(List<E> delegate) { this.delegate = delegate; }
        @Override public int size() { return delegate.size(); }
        @Override public E get(int index) {
            reads++;
            return delegate.get(index);
        }
    }
}
