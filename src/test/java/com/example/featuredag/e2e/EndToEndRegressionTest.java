package com.example.featuredag.e2e;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureGenerationException;
import com.example.featuredag.api.FusionExtension;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineBatchGenerateResult;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateResult;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.e2e.EndToEndReference.Group;
import com.example.featuredag.e2e.EndToEndReference.Output;
import com.example.featuredag.e2e.EndToEndReference.Row;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.runtime.RuntimeTraceObserver;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 从特征集配置到公共 API 输出的端到端回归。
 *
 * <p>同一份输入经由在线逐行、在线列式、在线分组批、离线单行和离线批入口，在融合开关和缺失传播开关的
 * 每种组合下都必须等于 {@link EndToEndReference} 的独立参考值。期望值不来自引擎，因此算子实现、
 * 规划规则、执行器或输出边界任何一层发生变化都会在这里暴露。离线和在线分组批入口同时严格比较
 * 载体类型；在线逐行和列式入口对声明为 BIGINT / DOUBLE 的序列特征只比较整数值，
 * 见 {@link EndToEndReference#hasUnwidenedSequenceCarrier}。</p>
 *
 * <p>特征集覆盖标准在线融合清单里的全部规则，以及受 C9 保护而保持普通执行的共享链、具名输出和
 * ITEM 标量参数。路由本身也由 {@link #fusionRoutesFollowTheCatalog()} 固定。</p>
 *
 * <p>运行：{@code mvn -Dtest=EndToEndRegressionTest test}。</p>
 */
public class EndToEndRegressionTest {

    // ------------------------------------------------------------------ 主矩阵

    @Test
    public void onlineRowColumnarAndBatchMatchReferenceForEveryOptionCombination() {
        List<Group> groups = EndToEndReference.completeGroups();
        for (boolean fusion : new boolean[] {false, true}) {
            for (boolean propagate : new boolean[] {false, true}) {
                String options = " fusion=" + fusion + " propagate=" + propagate;
                FeatureDagEngine engine = online(fusion, propagate, RuntimeTraceObserver.NOOP);
                List<OnlineRequestGroup> requestGroups = new ArrayList<OnlineRequestGroup>();
                for (Group group : groups) {
                    requestGroups.add(new OnlineRequestGroup(group.id, sharedValues(group), candidateRows(group)));
                    assertGroupMatches("online row" + options, group, engine.generate(
                            new OnlineGenerateRequest(group.id, sharedValues(group), candidateRows(group))), propagate);
                    OnlineColumnarGenerateRequest columnar = columnar(group);
                    assertGroupMatches("online columnar values" + options, group,
                            engine.generateColumnar(columnar), propagate);
                    OnlineColumnarGenerateResult columns = engine.generateColumnarResult(columnar);
                    assertGroupMatches("online columnar columns" + options, group, columns, propagate);
                }
                OnlineBatchGenerateResult batch = engine.generateBatch(
                        new OnlineBatchGenerateRequest("batch", requestGroups));
                assertEquals(groups.size(), batch.groupResults().size());
                for (int index = 0; index < groups.size(); index++) {
                    assertGroupMatches("online batch" + options, groups.get(index), batch.groupResults().get(index),
                            propagate);
                }
            }
        }
    }

    @Test
    public void offlineSingleAndBatchMatchReferenceForBothMissingPolicies() {
        for (boolean propagate : new boolean[] {false, true}) {
            List<Group> groups = EndToEndReference.completeGroups();
            if (propagate) {
                for (Group group : groups) group.rows.addAll(EndToEndReference.missingRows());
            }
            List<Map<String, List<?>>> rows = new ArrayList<Map<String, List<?>>>();
            List<Map<String, List<Object>>> expected = new ArrayList<Map<String, List<Object>>>();
            for (Group group : groups) {
                for (int index = 0; index < group.rows.size(); index++) {
                    rows.add(offlineRow(group, index));
                    expected.add(EndToEndReference.evaluate(group, group.rows.get(index), propagate));
                }
            }
            FeatureDagEngine engine = offline(propagate);
            String options = " propagate=" + propagate;
            for (int index = 0; index < rows.size(); index++) {
                assertOfflineRow("offline single" + options + " row " + index, expected.get(index),
                        engine.generate(new OfflineGenerateRequest("row-" + index, rows.get(index))).featureValues());
            }
            OfflineBatchGenerateResult batch = engine.generateBatch(new OfflineBatchGenerateRequest("batch", rows));
            assertEquals(rows.size(), batch.rows().size());
            for (int index = 0; index < rows.size(); index++) {
                assertOfflineRow("offline batch" + options + " row " + index, expected.get(index), batch.rows().get(index));
            }
        }
    }

    /**
     * 路由是回归面的一部分：同一条表达式在不同特征下可能走融合或普通路径，这里把每个输出上游实际
     * 命中的规则集合固定为目录声明的集合。规划规则、共享依赖保护或独占性判断变化时，必须显式更新
     * {@link EndToEndReference} 的目录，数值对拍也因此始终覆盖全部标准规则。
     */
    @Test
    public void fusionRoutesFollowTheCatalog() {
        Set<String> standard = standardRules();
        assertTrue("unexpected standard rules: " + standard, standard.containsAll(Arrays.asList(
                EndToEndReference.TIME_BUCKET, EndToEndReference.ELEMENT_WISE, EndToEndReference.ZIP,
                EndToEndReference.GROUP_COUNT_ZIP, EndToEndReference.SLICE_DELTA,
                EndToEndReference.INTERSECTION, EndToEndReference.INTERSECTION_COUNT,
                EndToEndReference.FREQUENCY, EndToEndReference.PRESENCE, EndToEndReference.FIRST_MATCH)));
        String fused = online(true, false, RuntimeTraceObserver.NOOP).describePhysicalPlan();
        String plain = online(false, false, RuntimeTraceObserver.NOOP).describePhysicalPlan();
        String offlinePlan = offline(false).describePhysicalPlan();
        for (String rule : standard) {
            assertTrue("disabled fusion must not use " + rule, !plain.contains("rewriteRuleId=" + rule));
            assertTrue("offline must not use " + rule, !offlinePlan.contains("rewriteRuleId=" + rule));
        }
        Set<String> exercised = new TreeSet<String>();
        for (Output output : EndToEndReference.outputs()) {
            Set<String> actual = upstreamRules(fused, output.name);
            assertEquals(output.name + " upstream rewrite rules:\n" + fused,
                    new TreeSet<String>(Arrays.asList(output.fusedRules)), actual);
            exercised.addAll(actual);
        }
        assertEquals("every standard fusion rule must be exercised by the catalog", standard, exercised);
    }

    /** 标准在线融合清单里的全部规则标识。 */
    private static Set<String> standardRules() {
        Set<String> rules = new TreeSet<String>();
        for (FusionExtension extension : FusionExtension.standard()) {
            for (PhysicalRewriteRule rule : extension.rules()) rules.add(rule.ruleId());
        }
        return rules;
    }

    private static final Pattern PLAN_NODE = Pattern.compile(
            "^- physical:\\d+:\\S+ .*?inputs=\\[([^\\]]*)\\] output=slot:(\\d+)(.*)$");
    private static final Pattern PLAN_RULE = Pattern.compile("rewriteRuleId=([a-z0-9-]+)");

    /** 从特征的输出节点沿输入槽回溯到源，收集途中出现的 rewriteRuleId。 */
    private static Set<String> upstreamRules(String plan, String feature) {
        Map<String, List<String>> inputs = new HashMap<String, List<String>>();
        Map<String, String> rules = new HashMap<String, String>();
        String root = null;
        for (String line : plan.split("\n")) {
            Matcher node = PLAN_NODE.matcher(line);
            if (!node.matches()) continue;
            String slot = node.group(2);
            List<String> upstream = new ArrayList<String>();
            for (String input : node.group(1).split(", ")) {
                if (!input.isEmpty()) upstream.add(input.substring("slot:".length()));
            }
            inputs.put(slot, upstream);
            Matcher rule = PLAN_RULE.matcher(node.group(3));
            if (rule.find()) rules.put(slot, rule.group(1));
            if (line.contains("logical=[feature:" + feature + "]")) root = slot;
        }
        assertTrue("no physical node outputs " + feature + ":\n" + plan, root != null);
        Set<String> found = new TreeSet<String>();
        Set<String> seen = new HashSet<String>();
        Deque<String> pending = new ArrayDeque<String>();
        pending.add(root);
        while (!pending.isEmpty()) {
            String slot = pending.poll();
            if (!seen.add(slot)) continue;
            if (rules.containsKey(slot)) found.add(rules.get(slot));
            if (inputs.containsKey(slot)) pending.addAll(inputs.get(slot));
        }
        return found;
    }

    /** 参考实现自身要同时覆盖成功值和默认值，避免对拍因为全是默认值而空转。 */
    @Test
    public void referenceCoversComputedValuesAndDefaults() {
        Map<String, Integer> computedRows = new LinkedHashMap<String, Integer>();
        Map<String, Integer> defaultRows = new LinkedHashMap<String, Integer>();
        for (Group group : EndToEndReference.completeGroups()) {
            for (Row row : group.rows) {
                for (boolean propagate : new boolean[] {false, true}) {
                    Map<String, List<Object>> values = EndToEndReference.evaluate(group, row, propagate);
                    for (Output output : EndToEndReference.outputs()) {
                        boolean fallback = values.get(output.name).equals(output.normalize(output.defaults()));
                        Map<String, Integer> counter = fallback ? defaultRows : computedRows;
                        Integer count = counter.get(output.name);
                        counter.put(output.name, Integer.valueOf(count == null ? 1 : count.intValue() + 1));
                    }
                }
            }
        }
        for (Output output : EndToEndReference.outputs()) {
            assertTrue(output.name + " is never computed", computedRows.containsKey(output.name));
        }
        // 越界下标、非有限时间、未命中、空下标和空切片各自都要走到 dft。
        for (String name : new String[] {"bucket_k", "bucket_pos", "bucket_zip", "delta_a", "arith_a", "arith_cap",
                "text_a", "toint_a", "log_a", "twice_named", "first_xs", "inter_k", "delta_first", "discrete_big"}) {
            assertTrue(name + " never falls back to its default", defaultRows.containsKey(name));
        }
        assertEquals("group_shared must always be computed from the complete shared columns",
                null, defaultRows.get("group_shared"));
    }

    // ------------------------------------------------------------------ 缺失与空序列

    @Test
    public void missingInputsAreIsolatedPerRowWhenPropagated() {
        Group source = EndToEndReference.completeGroups().get(0);
        Group group = new Group("missing");
        group.shared.putAll(source.shared);
        group.rows.addAll(source.rows);
        List<Row> missing = EndToEndReference.missingRows();
        group.rows.addAll(missing);
        for (boolean fusion : new boolean[] {false, true}) {
            FeatureDagEngine engine = online(fusion, true, RuntimeTraceObserver.NOOP);
            String options = " fusion=" + fusion;
            assertGroupMatches("online missing" + options, group, engine.generate(
                    new OnlineGenerateRequest(group.id, sharedValues(group), candidateRows(group))), true);
            assertGroupMatches("online missing columnar" + options, group, engine.generateColumnarResult(columnar(group)),
                    true);
        }
        List<Map<String, List<?>>> rows = new ArrayList<Map<String, List<?>>>();
        List<Map<String, List<Object>>> expected = new ArrayList<Map<String, List<Object>>>();
        for (int index = 0; index < group.rows.size(); index++) {
            rows.add(offlineRow(group, index));
            expected.add(EndToEndReference.evaluate(group, group.rows.get(index), true));
        }
        OfflineBatchGenerateResult batch = offline(true).generateBatch(new OfflineBatchGenerateRequest("batch", rows));
        for (int index = 0; index < rows.size(); index++) {
            assertOfflineRow("offline missing row " + index, expected.get(index), batch.rows().get(index));
        }

        // 显式锚点，顺序同 missingRows()。
        // 缺 k 和 k2：只有依赖它们的输出使用自己的 dft；delta_first 与键无关，照常计算。
        Map<String, List<Object>> noKey = expected.get(expected.size() - missing.size());
        assertEquals(Arrays.asList(Long.valueOf(-1)), noKey.get("bucket_k"));
        assertEquals(Arrays.asList(Integer.valueOf(-1)), noKey.get("count_k"));
        assertEquals(Arrays.asList(Long.valueOf(24)), noKey.get("arith_a"));
        assertEquals(Arrays.asList(Long.valueOf(-1)), noKey.get("first_xs"));
        assertEquals(Arrays.asList(Integer.valueOf(-1)), noKey.get("freq_k2"));
        assertEquals(Arrays.asList(Double.valueOf(0.0)), noKey.get("delta_first"));
        assertEquals(Arrays.asList(Long.valueOf(0)), noKey.get("arith_c"));
        // a 与 b 没有公共下标：交集为空是合法结果，传播策略下保留空序列。
        assertEquals(Collections.emptyList(), noKey.get("arith_ab"));
        assertEquals(Collections.emptyList(), noKey.get("ts_add"));
        // 缺 a：缺失沿具名输出传播，下游 twice_named 使用自己的 dft，而不是拿 named_mid 的 dft 去乘 2。
        Map<String, List<Object>> noIndices = expected.get(expected.size() - missing.size() + 1);
        assertEquals(Arrays.asList(Long.valueOf(-1)), noIndices.get("named_mid"));
        assertEquals(Arrays.asList(Long.valueOf(-1)), noIndices.get("twice_named"));
        assertEquals(Arrays.asList(Integer.valueOf(4)), noIndices.get("count_k"));
        assertEquals(Arrays.asList(Double.valueOf(-1.0)), noIndices.get("delta_first"));
        // 只缺 k2：键 A 命中 4 个位置，依赖 k2 的输出各自回退。
        Map<String, List<Object>> noKey2 = expected.get(expected.size() - 2);
        assertEquals(Arrays.asList(Integer.valueOf(2)), noKey2.get("count_k"));
        assertEquals(Arrays.asList(Integer.valueOf(-1)), noKey2.get("freq_k2"));
        assertEquals(Arrays.asList(Integer.valueOf(-1)), noKey2.get("inter_count"));
        assertEquals(Arrays.asList(Long.valueOf(-1)), noKey2.get("bucket_pos"));
        assertEquals(Arrays.asList(Long.valueOf(24), Long.valueOf(0)), noKey2.get("arith_a"));
    }

    @Test
    public void missingInputsWithoutPropagationFailTheRequest() {
        Group source = EndToEndReference.completeGroups().get(0);
        Row noIndices = EndToEndReference.missingRows().get(1);
        for (boolean fusion : new boolean[] {false, true}) {
            FeatureDagEngine engine = online(fusion, false, RuntimeTraceObserver.NOOP);
            try {
                engine.generate(new OnlineGenerateRequest(source.id, sharedValues(source),
                        Collections.singletonList(candidateRow(noIndices))));
                fail("missing ITEM input without a source default must fail the whole request");
            } catch (FeatureGenerationException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("Missing source feature a"));
            }
        }
        try {
            offline(false).generate(new OfflineGenerateRequest("row", offlineRow(source, 0, noIndices)));
            fail("offline default policy must reject a missing ITEM input too");
        } catch (FeatureGenerationException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("a"));
        }
    }

    @Test
    public void emptySequencesAndFailuresArePinnedAtFeatureBoundaries() {
        Group alpha = EndToEndReference.completeGroups().get(0);
        Group probe = new Group("anchors");
        probe.shared.putAll(alpha.shared);
        // 行 1：零命中且下标为空。行 8：下标越界，算子失败。行 0：整行正常。
        probe.rows.add(alpha.rows.get(1));
        probe.rows.add(alpha.rows.get(8));
        probe.rows.add(alpha.rows.get(0));
        for (boolean fusion : new boolean[] {false, true}) {
            for (boolean propagate : new boolean[] {false, true}) {
                String options = " fusion=" + fusion + " propagate=" + propagate;
                List<Map<String, List<?>>> values = online(fusion, propagate, RuntimeTraceObserver.NOOP).generate(
                        new OnlineGenerateRequest(probe.id, sharedValues(probe), candidateRows(probe)))
                        .candidateFeatureValues();
                Map<String, List<?>> zeroHit = values.get(0);
                Map<String, List<?>> failed = values.get(1);

                // 零命中不是失败：计数为 0，分桶对数是 log2(2)，除数为零的 div 仍是 0.0 而非 dft。
                assertEquals(Arrays.asList(Integer.valueOf(0)), zeroHit.get("count_k"));
                assertEquals(Arrays.asList(Double.valueOf(1.0)), zeroHit.get("bucket_log_k"));
                assertEquals(Arrays.asList(Integer.valueOf(0)), zeroHit.get("distinct_pos_k"));
                assertEquals(Arrays.asList(Integer.valueOf(0)), zeroHit.get("freq_k2"));
                assertEquals(Arrays.asList(Integer.valueOf(0)), zeroHit.get("present_k2"));
                assertEquals(Arrays.asList(Integer.valueOf(0)), zeroHit.get("inter_count"));
                // 默认策略把空序列换成 dft，下游把 dft 当作正常值继续计算；传播策略保留空序列。
                List<?> empty = propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) "missing");
                assertEquals("bucket_zip" + options, empty, zeroHit.get("bucket_zip"));
                assertEquals("bucket_pos" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Long.valueOf(-1)),
                        zeroHit.get("bucket_pos"));
                assertEquals("inter_k" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Integer.valueOf(-1)),
                        zeroHit.get("inter_k"));
                assertEquals("named_mid" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Long.valueOf(-1)),
                        zeroHit.get("named_mid"));
                assertEquals("twice_named" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Long.valueOf(-2)),
                        zeroHit.get("twice_named"));
                assertEquals("delta_a" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Long.valueOf(-7)),
                        zeroHit.get("delta_a"));
                assertEquals("delta_first" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Double.valueOf(-1.0)),
                        zeroHit.get("delta_first"));
                // 键 Z 在 names 里不存在：切片为空，first_element 失败。两种策略下都是 dft。
                assertEquals(Arrays.asList(Long.valueOf(-1)), zeroHit.get("first_xs"));
                assertEquals("arith_c" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Long.valueOf(-1)),
                        zeroHit.get("arith_c"));
                assertEquals("arith_ab" + options,
                        propagate ? Collections.<Object>emptyList() : Collections.singletonList((Object) Long.valueOf(-1)),
                        zeroHit.get("arith_ab"));

                // 下标越界是算子失败：两种策略下具名特征都换成 dft，下游按 dft 值计算。
                assertEquals(Arrays.asList(Long.valueOf(-1)), failed.get("named_mid"));
                assertEquals(Arrays.asList(Long.valueOf(-2)), failed.get("twice_named"));
                assertEquals(Arrays.asList(Long.valueOf(-1)), failed.get("arith_a"));
                assertEquals(Arrays.asList(Long.valueOf(-7)), failed.get("delta_a"));
                assertEquals(Arrays.asList("missing"), failed.get("text_a"));
                assertEquals(Arrays.asList(Double.valueOf(-1.0)), failed.get("delta_first"));
                assertEquals(Arrays.asList(Long.valueOf(-1)), failed.get("discrete_big"));
                // 与下标 a 无关的输出不受影响：键 A 命中 4 个位置。
                assertEquals(Arrays.asList(Integer.valueOf(4)), failed.get("count_k"));
            }
        }
    }

    // ------------------------------------------------------------------ 数值与输出边界

    @Test
    public void decimalArithmeticKeepsExactDecimalSemantics() {
        // 二进制 0.1 + 0.2 不等于字面量 0.3，因此下面的断言能区分两种加法语义。
        assertNotEquals(Double.doubleToLongBits(0.3), Double.doubleToLongBits(0.1 + 0.2));
        for (boolean fusion : new boolean[] {false, true}) {
            FeatureDagEngine engine = online(fusion, false, RuntimeTraceObserver.NOOP);
            Map<String, List<?>> decimal = engine.generate(new OnlineGenerateRequest("alpha",
                    sharedValues(EndToEndReference.completeGroups().get(0)),
                    candidateRows(EndToEndReference.completeGroups().get(0)))).featureValues();
            assertEquals(Arrays.asList(Double.valueOf(0.3)), decimal.get("dec_add"));
            assertEquals(Arrays.asList(Double.valueOf(-0.1)), decimal.get("dec_sub"));
            assertEquals(Arrays.asList(Double.valueOf(0.02)), decimal.get("dec_mul"));
            assertEquals(Arrays.asList(Double.valueOf(0.5)), decimal.get("dec_div"));
            assertEquals(Arrays.asList(Double.valueOf(0.1)), decimal.get("dec_min"));
            assertEquals(Arrays.asList(Double.valueOf(0.2)), decimal.get("dec_max"));

            Group beta = EndToEndReference.completeGroups().get(1);
            Map<String, List<?>> negative = engine.generate(
                    new OnlineGenerateRequest("beta", sharedValues(beta), candidateRows(beta))).featureValues();
            assertEquals(Arrays.asList(Double.valueOf(-0.75)), negative.get("dec_add"));
            assertEquals(Arrays.asList(Double.valueOf(-2.25)), negative.get("dec_sub"));
            assertEquals(Arrays.asList(Double.valueOf(-1.125)), negative.get("dec_mul"));
            assertEquals(Arrays.asList(Double.valueOf(-2.0)), negative.get("dec_div"));
            assertEquals(Arrays.asList(Double.valueOf(-1.5)), negative.get("dec_min"));
            assertEquals(Arrays.asList(Double.valueOf(0.75)), negative.get("dec_max"));
        }
    }

    @Test
    public void outputLengthLimitAndTraceObserverLeaveValuesUnchanged() {
        Group alpha = EndToEndReference.completeGroups().get(0);
        // 行 0 的键 A 命中 4 个位置，bucket_zip 声明了 seq_max_length=3，输出只保留前 3 个。
        Map<String, List<Object>> expected = EndToEndReference.evaluate(alpha, alpha.rows.get(0), false);
        int hits = 0;
        for (Object tag : (List<?>) alpha.shared.get("tag")) if ("A".equals(tag)) hits++;
        assertEquals(4, hits);
        assertEquals(Arrays.asList("A#x#6", "A#y#6", "A#x#6"), expected.get("bucket_zip"));
        for (boolean fusion : new boolean[] {false, true}) {
            AtomicInteger traced = new AtomicInteger();
            List<Map<String, List<?>>> plain = online(fusion, false, RuntimeTraceObserver.NOOP).generate(
                    new OnlineGenerateRequest(alpha.id, sharedValues(alpha), candidateRows(alpha))).candidateFeatureValues();
            List<Map<String, List<?>>> observed = online(fusion, false,
                    (executionId, plan, result) -> traced.incrementAndGet()).generate(
                    new OnlineGenerateRequest(alpha.id, sharedValues(alpha), candidateRows(alpha))).candidateFeatureValues();
            assertTrue("trace observer must actually be invoked", traced.get() > 0);
            assertEquals(plain, observed);
            assertEquals(expected.get("bucket_zip"), plain.get(0).get("bucket_zip"));
        }
    }

    @Test
    public void concurrentRequestsStayIsolated() throws Exception {
        final FeatureDagEngine engine = online(true, false, RuntimeTraceObserver.NOOP);
        final List<Group> groups = EndToEndReference.completeGroups();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Void>> calls = new ArrayList<Callable<Void>>();
            for (int index = 0; index < 160; index++) {
                final Group group = groups.get(index % groups.size());
                calls.add(() -> {
                    assertGroupMatches("concurrent", group, engine.generate(
                            new OnlineGenerateRequest(group.id, sharedValues(group), candidateRows(group))), false);
                    return null;
                });
            }
            for (Future<Void> result : pool.invokeAll(calls)) result.get();
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 引擎与请求

    private static FeatureDagEngine online(boolean fusion, boolean propagate, RuntimeTraceObserver observer) {
        return FeatureDagEngine.init(EndToEndReference.config(), InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(fusion).propagateMissingInputs(propagate)
                .planId("e2e-online-" + fusion + "-" + propagate).runtimeTraceObserver(observer).build());
    }

    private static FeatureDagEngine offline(boolean propagate) {
        return FeatureDagEngine.init(EndToEndReference.config(), InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE).propagateMissingInputs(propagate)
                .planId("e2e-offline-" + propagate).build());
    }

    /** 行式在线请求：共享输入的标量用单元素列表，序列用完整列表。 */
    private static Map<String, List<?>> sharedValues(Group group) {
        Map<String, List<?>> result = new LinkedHashMap<String, List<?>>();
        for (Map.Entry<String, Object> entry : group.shared.entrySet()) {
            result.put(entry.getKey(), asList(entry.getValue()));
        }
        return result;
    }

    private static List<?> asList(Object value) {
        return value instanceof List<?> ? (List<?>) value : Collections.singletonList(value);
    }

    private static List<Map<String, List<?>>> candidateRows(Group group) {
        List<Map<String, List<?>>> rows = new ArrayList<Map<String, List<?>>>();
        for (Row row : group.rows) rows.add(candidateRow(row));
        return rows;
    }

    private static Map<String, List<?>> candidateRow(Row row) {
        Map<String, List<?>> result = new LinkedHashMap<String, List<?>>();
        for (Map.Entry<String, Object> entry : row.item.entrySet()) {
            result.put(entry.getKey(), asList(entry.getValue()));
        }
        return result;
    }

    /** 列式请求：ITEM 标量列每个单元直接是标量，ITEM 序列列每个单元是序列，缺失单元为 null。 */
    private static OnlineColumnarGenerateRequest columnar(Group group) {
        List<String> ids = new ArrayList<String>();
        Map<String, List<?>> columns = new LinkedHashMap<String, List<?>>();
        for (String base : EndToEndReference.itemBases()) columns.put(base, new ArrayList<Object>());
        for (int index = 0; index < group.rows.size(); index++) {
            ids.add("candidate-" + index);
            Row row = group.rows.get(index);
            for (Map.Entry<String, List<?>> column : columns.entrySet()) {
                ((List<Object>) column.getValue()).add(
                        row.item.containsKey(column.getKey()) ? row.item.get(column.getKey()) : null);
            }
        }
        return OnlineColumnarGenerateRequest.borrowed(group.id + "-columnar", sharedValues(group), ids, columns);
    }

    /** 离线行把共享输入和候选输入合并成一个 Map。 */
    private static Map<String, List<?>> offlineRow(Group group, int index, Row row) {
        Map<String, List<?>> result = sharedValues(group);
        result.putAll(candidateRow(row));
        return result;
    }

    private static Map<String, List<?>> offlineRow(Group group, int index) {
        return offlineRow(group, index, group.rows.get(index));
    }

    // ------------------------------------------------------------------ 断言

    private static void assertGroupMatches(String context, Group group, GenerateResult result, boolean propagate) {
        assertEquals(context + " candidate count", group.rows.size(), result.candidateFeatureValues().size());
        for (int index = 0; index < group.rows.size(); index++) {
            assertRowMatches(context + " " + group.id + " row " + index, group, index, propagate, true,
                    result.featureValues(), result.candidateFeatureValues().get(index));
        }
    }

    /** 列式结果里标量特征的单元直接是值，序列特征的单元是 List；这里统一成与行式结果相同的 List。 */
    private static void assertGroupMatches(String context, Group group, OnlineColumnarGenerateResult result,
            boolean propagate) {
        Map<String, List<?>> columns = result.candidateFeatureColumns();
        int count = columns.isEmpty() ? 0 : columns.values().iterator().next().size();
        assertEquals(context + " candidate count", group.rows.size(), count);
        for (int index = 0; index < group.rows.size(); index++) {
            Map<String, List<?>> row = new LinkedHashMap<String, List<?>>();
            for (Map.Entry<String, List<?>> column : columns.entrySet()) {
                Object cell = column.getValue().get(index);
                row.put(column.getKey(), cell instanceof List<?> ? (List<?>) cell : Collections.singletonList(cell));
            }
            assertRowMatches(context + " " + group.id + " row " + index, group, index, propagate, true,
                    result.sharedFeatureValues(), row);
        }
    }

    private static void assertRowMatches(String context, Group group, int index, boolean propagate,
            boolean unwidenedSequenceCarriers, Map<String, List<?>> shared, Map<String, List<?>> candidate) {
        Map<String, List<Object>> expected = EndToEndReference.evaluate(group, group.rows.get(index), propagate);
        assertEquals(context + " feature count", expected.size(), shared.size() + candidate.size());
        assertValues(context + " shared", expected, shared, false, unwidenedSequenceCarriers);
        assertValues(context + " candidate", expected, candidate, true, unwidenedSequenceCarriers);
    }

    private static void assertOfflineRow(String context, Map<String, List<Object>> expected, Map<String, List<?>> actual) {
        assertEquals(context + " feature names", new ArrayList<String>(expected.keySet()),
                new ArrayList<String>(actual.keySet()));
        assertValues(context, expected, actual, false, false);
        assertValues(context, expected, actual, true, false);
    }

    /** 逐特征比较值、载体、顺序和长度；candidateLevel 选择共享输出或候选级输出。 */
    private static void assertValues(String context, Map<String, List<Object>> expected, Map<String, List<?>> actual,
            boolean candidateLevel, boolean unwidenedSequenceCarriers) {
        for (String name : expected.keySet()) {
            if (EndToEndReference.candidateLevel(name) != candidateLevel) continue;
            assertTrue(context + " is missing " + name, actual.containsKey(name));
            List<Object> expectedValues = expected.get(name);
            List<?> actualValues = actual.get(name);
            assertEquals(context + " " + name + " length", expectedValues.size(), actualValues.size());
            boolean sameIntegralValueOnly = unwidenedSequenceCarriers
                    && EndToEndReference.hasUnwidenedSequenceCarrier(name);
            for (int index = 0; index < expectedValues.size(); index++) {
                Object expectedValue = expectedValues.get(index);
                Object actualValue = actualValues.get(index);
                if (expectedValue instanceof Double && actualValue instanceof Double) {
                    assertEquals(context + " " + name + "[" + index + "]",
                            Double.doubleToLongBits(((Double) expectedValue).doubleValue()),
                            Double.doubleToLongBits(((Double) actualValue).doubleValue()));
                } else if (sameIntegralValueOnly && sameIntegralValue(expectedValue, actualValue)) {
                    continue;
                } else {
                    assertEquals(context + " " + name + "[" + index + "] expected " + typed(expectedValue)
                            + " but was " + typed(actualValue), expectedValue, actualValue);
                }
            }
        }
    }

    /** 两个不同载体的数值是否为同一个整数。 */
    private static boolean sameIntegralValue(Object expected, Object actual) {
        if (!(expected instanceof Number) || !(actual instanceof Number)
                || expected.getClass().equals(actual.getClass())) return false;
        return decimal(expected).compareTo(decimal(actual)) == 0;
    }

    private static BigDecimal decimal(Object value) {
        Number number = (Number) value;
        return number instanceof Double ? BigDecimal.valueOf(number.doubleValue())
                : BigDecimal.valueOf(number.longValue());
    }

    private static String typed(Object value) {
        return value == null ? "null" : value.getClass().getSimpleName() + " " + value;
    }
}
