package com.example.featuredag.api;

import com.example.featuredag.runtime.SequenceBlock;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

import java.util.AbstractSequentialList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 覆盖借用非 RandomAccess 列表（如 LinkedList）时 BIGINT 与 EVENT_SEQUENCE 的线性解码及错误下标定位。 */
public class NonRandomAccessDecodeTest {
    private static final String CONFIG =
            "{\"feature_set_name\":\"non-random-access\",\"version\":\"1\",\"features\":["
                    + "{\"name\":\"big_seq\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                    + "{\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                    + "{\"name\":\"big_out\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"big_seq\"},"
                    + "{\"name\":\"evt_len\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"get_seq_length(events)\"}"
                    + "]}";

    private static final String ITEM_CONFIG =
            "{\"feature_set_name\":\"non-random-access-item\",\"version\":\"1\",\"features\":["
                    + "{\"name\":\"big_seq\",\"definition_type\":\"BASE\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                    + "{\"name\":\"events\",\"definition_type\":\"BASE\",\"type\":\"EVENT_SEQUENCE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                    + "{\"name\":\"big_out\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"expression\":\"big_seq\"},"
                    + "{\"name\":\"evt_len\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"expression\":\"get_seq_length(events)\"}"
                    + "]}";

    @Test
    public void borrowedNonRandomAccessBigintAndEventSequencesDecodeLinearlyInOfflineBatchAndOnline() {
        final int size = 2000;
        List<Object> expectedBigints = new ArrayList<Object>(size);
        List<Map<String, Object>> rawEvents = new ArrayList<Map<String, Object>>(size);
        for (int i = 0; i < size; i++) {
            expectedBigints.add(Long.valueOf(100000L + i));
            Map<String, Object> event = new LinkedHashMap<String, Object>();
            event.put("key", "k" + i);
            event.put("v", Integer.valueOf(i));
            rawEvents.add(event);
        }

        // 1. 离线批借用：混合 Long 与 Integer、纯 Long 以及 EVENT_SEQUENCE，外层 rows 也用 LinkedList
        FeatureDagEngine offline = FeatureDagEngine.init(CONFIG, InitOptions.offline("nra-off"));
        StepCountingSequentialList<Object> row0Big = new StepCountingSequentialList<Object>(expectedBigints);
        List<Object> mixedInput = new ArrayList<Object>(expectedBigints);
        mixedInput.set(size / 2, Integer.valueOf(100000 + size / 2));
        StepCountingSequentialList<Object> row1Big = new StepCountingSequentialList<Object>(mixedInput);
        StepCountingSequentialList<Object> row0Events = new StepCountingSequentialList<Object>(new ArrayList<Object>(rawEvents));
        StepCountingSequentialList<Object> row1Events = new StepCountingSequentialList<Object>(new ArrayList<Object>(rawEvents));

        LinkedList<Map<String, List<?>>> batchRows = new LinkedList<Map<String, List<?>>>();
        batchRows.add(rowMap(row0Big, row0Events));
        batchRows.add(rowMap(row1Big, row1Events));

        OfflineBatchGenerateResult batchResult = offline.generateBatch(
                OfflineBatchGenerateRequest.borrowed("off-batch", batchRows));
        assertEquals(expectedBigints, batchResult.rows().get(0).get("big_out"));
        assertEquals(expectedBigints, batchResult.rows().get(1).get("big_out"));
        assertEquals(Collections.<Object>singletonList(Integer.valueOf(size)), batchResult.rows().get(0).get("evt_len"));
        assertEquals(Collections.<Object>singletonList(Integer.valueOf(size)), batchResult.rows().get(1).get("evt_len"));
        assertLinearSteps("offline batch pure-Long", row0Big.steps, size);
        assertLinearSteps("offline batch mixed-Long", row1Big.steps, size);
        assertLinearSteps("offline batch events 0", row0Events.steps, size);
        assertLinearSteps("offline batch events 1", row1Events.steps, size);

        // 2. 离线单行借用
        StepCountingSequentialList<Object> singleBig = new StepCountingSequentialList<Object>(expectedBigints);
        StepCountingSequentialList<Object> singleEvents = new StepCountingSequentialList<Object>(new ArrayList<Object>(rawEvents));
        GenerateResult offSingle = offline.generate(
                OfflineGenerateRequest.borrowed("off-single", rowMap(singleBig, singleEvents)));
        assertEquals(expectedBigints, offSingle.featureValues().get("big_out"));
        assertEquals(Collections.<Object>singletonList(Integer.valueOf(size)), offSingle.featureValues().get("evt_len"));
        assertLinearSteps("offline single bigint", singleBig.steps, size);
        assertLinearSteps("offline single events", singleEvents.steps, size);

        // 3. 在线共享与列式借用
        FeatureDagEngine onlineShared = FeatureDagEngine.init(CONFIG, InitOptions.online("nra-on-shared"));
        StepCountingSequentialList<Object> onBig = new StepCountingSequentialList<Object>(expectedBigints);
        StepCountingSequentialList<Object> onEvents = new StepCountingSequentialList<Object>(new ArrayList<Object>(rawEvents));
        GenerateResult onRes = onlineShared.generate(OnlineGenerateRequest.borrowed(
                "on-shared", rowMap(onBig, onEvents), Collections.<Map<String, List<?>>>emptyList()));
        assertEquals(expectedBigints, onRes.featureValues().get("big_out"));
        assertEquals(Collections.<Object>singletonList(Integer.valueOf(size)), onRes.featureValues().get("evt_len"));
        assertLinearSteps("online shared bigint", onBig.steps, size);
        assertLinearSteps("online shared events", onEvents.steps, size);

        FeatureDagEngine onlineItem = FeatureDagEngine.init(ITEM_CONFIG, InitOptions.online("nra-on-item"));
        StepCountingSequentialList<Object> colBigCell = new StepCountingSequentialList<Object>(expectedBigints);
        StepCountingSequentialList<Object> colEvtCell = new StepCountingSequentialList<Object>(new ArrayList<Object>(rawEvents));
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
        columns.put("big_seq", new LinkedList<Object>(Collections.<Object>singletonList(colBigCell)));
        columns.put("events", new LinkedList<Object>(Collections.<Object>singletonList(colEvtCell)));
        OnlineColumnarGenerateResult colRes = onlineItem.generateColumnarResult(
                OnlineColumnarGenerateRequest.borrowed(
                        "on-col", Collections.<String, List<?>>emptyMap(),
                        Collections.singletonList("c0"), columns));
        assertEquals(Collections.<Object>singletonList(expectedBigints), colRes.candidateFeatureColumns().get("big_out"));
        assertEquals(Collections.<Object>singletonList(Integer.valueOf(size)), colRes.candidateFeatureColumns().get("evt_len"));
        assertLinearSteps("online columnar bigint", colBigCell.steps, size);
        assertLinearSteps("online columnar events", colEvtCell.steps, size);

        // 4. SequenceBlock 直接接收非 RandomAccess 列表也保持线性遍历
        StepCountingSequentialList<Map<String, Object>> directEvents =
                new StepCountingSequentialList<Map<String, Object>>(rawEvents);
        SequenceBlock block = new SequenceBlock("direct", 0L, directEvents);
        assertEquals(size, block.size());
        assertEquals("k0", block.columnValueAt("key", 0));
        assertEquals("k" + (size - 1), block.columnValueAt("key", size - 1));
        assertLinearSteps("SequenceBlock direct", directEvents.steps, size);
    }

    @Test
    public void nonRandomAccessDecodePreservesErrorIndexAndElementOrder() {
        final FeatureDagEngine offline = FeatureDagEngine.init(CONFIG, InitOptions.offline("nra-err"));

        final LinkedList<Object> badBigint = new LinkedList<Object>(Arrays.<Object>asList(1L, 2, 3.5, 4L));
        final LinkedList<Object> okEvents = new LinkedList<Object>(Collections.<Object>singletonList(
                Collections.<String, Object>singletonMap("key", "a")));
        FeatureGenerationException bigintError = assertThrows(FeatureGenerationException.class, new ThrowingRunnable() {
            @Override
            public void run() {
                offline.generateBatch(OfflineBatchGenerateRequest.borrowed(
                        "bad-bigint", Collections.<Map<String, List<?>>>singletonList(rowMap(badBigint, okEvents))));
            }
        });
        assertTrue(bigintError.getMessage(), bigintError.getMessage().contains("at index 2"));

        final LinkedList<Object> okBigint = new LinkedList<Object>(Arrays.<Object>asList(10L, 20L));
        final LinkedList<Object> badEventType = new LinkedList<Object>(Arrays.<Object>asList(
                Collections.<String, Object>singletonMap("key", "a"),
                "not-a-map",
                Collections.<String, Object>singletonMap("key", "b")));
        FeatureGenerationException eventTypeError = assertThrows(FeatureGenerationException.class, new ThrowingRunnable() {
            @Override
            public void run() {
                offline.generateBatch(OfflineBatchGenerateRequest.borrowed(
                        "bad-evt-type", Collections.<Map<String, List<?>>>singletonList(rowMap(okBigint, badEventType))));
            }
        });
        assertTrue(eventTypeError.getMessage(), eventTypeError.getMessage().contains("at index 1"));

        Map<Object, Object> nonStringKeyEvent = new LinkedHashMap<Object, Object>();
        nonStringKeyEvent.put(Integer.valueOf(7), "v");
        final LinkedList<Object> badEventKey = new LinkedList<Object>(Arrays.<Object>asList(
                Collections.<String, Object>singletonMap("key", "a"),
                Collections.<String, Object>singletonMap("key", "b"),
                nonStringKeyEvent));
        FeatureGenerationException eventKeyError = assertThrows(FeatureGenerationException.class, new ThrowingRunnable() {
            @Override
            public void run() {
                offline.generate(OfflineGenerateRequest.borrowed("bad-evt-key", rowMap(okBigint, badEventKey)));
            }
        });
        assertTrue(eventKeyError.getMessage(), eventKeyError.getMessage().contains("at index 2"));
    }

    private static Map<String, List<?>> rowMap(List<?> bigints, List<?> events) {
        Map<String, List<?>> row = new LinkedHashMap<String, List<?>>();
        row.put("big_seq", bigints);
        row.put("events", events);
        return row;
    }

    private static void assertLinearSteps(String label, long steps, int size) {
        // O(n²) 在 n=2000 时约需 2,000,000 步；线性单遍遍历至多 O(n)
        assertTrue(label + " took " + steps + " steps for size " + size, steps <= (long) size * 4L);
    }

    /** 非 RandomAccess 顺序列表：在 listIterator 定位与步进时累计实际节点跳转次数，确定性验证线性复杂度。 */
    private static final class StepCountingSequentialList<E> extends AbstractSequentialList<E> {
        private final List<E> backing;
        private long steps;

        private StepCountingSequentialList(List<E> backing) {
            this.backing = new ArrayList<E>(backing);
        }

        @Override
        public int size() {
            return backing.size();
        }

        @Override
        public ListIterator<E> listIterator(final int startIndex) {
            if (startIndex < 0 || startIndex > backing.size()) {
                throw new IndexOutOfBoundsException("Index: " + startIndex);
            }
            // 模拟链表从两端走到 startIndex 的步数成本
            steps += Math.min(startIndex, backing.size() - startIndex);
            return new ListIterator<E>() {
                private int cursor = startIndex;

                @Override public boolean hasNext() { return cursor < backing.size(); }
                @Override public E next() {
                    if (!hasNext()) throw new NoSuchElementException();
                    steps++;
                    return backing.get(cursor++);
                }
                @Override public boolean hasPrevious() { return cursor > 0; }
                @Override public E previous() {
                    if (!hasPrevious()) throw new NoSuchElementException();
                    steps++;
                    return backing.get(--cursor);
                }
                @Override public int nextIndex() { return cursor; }
                @Override public int previousIndex() { return cursor - 1; }
                @Override public void remove() { throw new UnsupportedOperationException(); }
                @Override public void set(E e) { throw new UnsupportedOperationException(); }
                @Override public void add(E e) { throw new UnsupportedOperationException(); }
            };
        }
    }
}
