package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

import static java.util.Collections.*;
import static org.junit.Assert.*;

/** 在不打开原始值追踪的在线借用路径上，直接统计底层历史的读取量。 */
public class SharedHistoryEndToEndTest {
    private static final int CANDIDATES = 512;

    private static final class History extends AbstractList<String> implements RandomAccess {
        private final int size;
        private int reads;

        History(int size) { this.size = size; }
        @Override public int size() { return size; }
        @Override public String get(int index) {
            if (index < 0 || index >= size) throw new IndexOutOfBoundsException();
            reads++;
            if (index == 0 || index == size - 1) return "A";
            return index == size / 2 ? "B" : "_";
        }

        void checkReads(String path, int maxScans) {
            // find_indices 首行扫描，第二行建索引。允许未来合成一遍，禁止按候选反复扫描。
            assertTrue(path + " length=" + size + " reads=" + reads, reads >= size && reads <= maxScans * size);
            reads = 0;
        }
    }

    @Test public void findIndicesReusesTheIndexAcrossCandidates() {
        verify("positions", 2);
    }

    @Test public void findIndicesAnyScansSharedHistoryOnce() {
        verify("any_positions", 1);
    }

    @Test public void intersectionIndexesTheSharedRightInputOnce() {
        verify("common", 1);
    }

    private static void verify(String target, int maxScans) {
        FeatureDagEngine engine = FeatureDagEngine.init(EndToEndCases.DATA.resolve("catalog-model-feature-set.json"),
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).fusionEnabled(false)
                        .propagateMissingInputs(true).targetFeatures(singleton(target)).build());
        List<String> ids = new ArrayList<>();
        List<List<String>> tags = new ArrayList<>();
        List<Map<String, List<?>>> rows = new ArrayList<>();
        List<String> keys = Arrays.asList("A", "B", "X");
        for (int i = 0; i < CANDIDATES; i++) {
            ids.add("id-" + i);
            List<String> input = singletonList(keys.get(i % keys.size()));
            tags.add(input);
            rows.add(singletonMap("tags", input));
        }
        for (int size : new int[] {365, 730, 1000}) {
            History history = new History(size);
            Map<String, List<?>> shared = singletonMap("history", history);
            List<List<?>> answers = "common".equals(target)
                    ? Arrays.asList(singletonList("A"), singletonList("B"), emptyList())
                    : Arrays.asList(Arrays.asList(0, size - 1), singletonList(size / 2), emptyList());
            List<List<?>> expected = new ArrayList<>();
            List<Map<String, List<?>>> expectedRows = new ArrayList<>();
            for (int i = 0; i < CANDIDATES; i++) {
                List<?> answer = answers.get(i % answers.size());
                expected.add(answer);
                expectedRows.add(singletonMap(target, answer));
            }

            OnlineGenerateRequest rowRequest = OnlineGenerateRequest.borrowed("rows", shared, rows);
            assertEquals(expectedRows, engine.generate(rowRequest).candidateFeatureValues());
            history.checkReads(target + "/rows", maxScans);

            OnlineColumnarGenerateRequest columns = OnlineColumnarGenerateRequest.borrowed(
                    "columns", shared, ids, singletonMap("tags", tags));
            assertEquals(expectedRows, engine.generateColumnar(columns).candidateFeatureValues());
            history.checkReads(target + "/column-to-row", maxScans);
            assertEquals(singletonMap(target, expected), engine.generateColumnarResult(columns).candidateFeatureColumns());
            history.checkReads(target + "/column-to-column", maxScans);
        }
    }
}
