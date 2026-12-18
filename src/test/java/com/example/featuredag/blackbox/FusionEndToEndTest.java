package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FusionExtension;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.blackbox.EndToEndCases.Group;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.runtime.CacheKind;
import com.example.featuredag.runtime.RuntimeTraceObserver;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static java.util.Collections.singletonList;
import static org.junit.Assert.*;

public class FusionEndToEndTest {
    private static EndToEndCases cases;

    @BeforeClass
    public static void loadCases() throws IOException {
        cases = EndToEndCases.fusion();
    }

    private static InitOptions options(boolean enabled, RuntimeTraceObserver trace) {
        return InitOptions.builder().environment(ExecutionEnvironment.ONLINE)
                .fusionEnabled(enabled).propagateMissingInputs(true).runtimeTraceObserver(trace).build();
    }

    @Test
    public void everyStandardRewriteExecutesAndMatchesUnfusedGoldenRows() {
        cases.verifyOffline(FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE).propagateMissingInputs(true).build()));
        for (boolean enabled : new boolean[] {false, true}) {
            EndToEndTrace trace = new EndToEndTrace();
            InitOptions options = options(enabled, trace);
            Set<String> expected = new LinkedHashSet<>();
            for (FusionExtension extension : options.resolvedFusionExtensions()) {
                for (PhysicalRewriteRule rule : extension.rules()) expected.add(rule.ruleId());
            }
            if (enabled) {
                assertEquals("standard rules", new LinkedHashSet<>(Arrays.asList(
                        "sequence-presence", "sequence-frequency", "sequence-first-match",
                        "position-intersection", "position-intersection-count", "sequence-element-wise",
                        "sequence-time-bucket", "slice-delta", "sequence-zip", "group-count-zip")), expected);
            } else {
                assertTrue(expected.isEmpty());
            }
            FeatureDagEngine engine = FeatureDagEngine.init(cases.model, options);
            cases.verifyOnline(engine);
            EndToEndTrace.assertCoverage("executed rewrites", expected, trace.rules);
            trace.rules.clear();
            cases.verifyColumnar(engine);
            EndToEndTrace.assertCoverage("columnar rewrites", expected, trace.rules);

            // 不开启原始值追踪，再验证借用序列和列式输出路径。
            FeatureDagEngine normal = FeatureDagEngine.init(cases.model, options(enabled, RuntimeTraceObserver.NOOP));
            cases.verifyOnline(normal);
            cases.verifyColumnar(normal);
        }
    }

    @Test
    public void firstMatchNeedsASuccessfulRowBeforeTheRuleCountsAsCovered() {
        Group group = cases.groups[0];
        EndToEndTrace trace = new EndToEndTrace();
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).fusionEnabled(true).propagateMissingInputs(true)
                .targetFeatures(Collections.singleton("first")).runtimeTraceObserver(trace).build());
        assertTrue(engine.describePhysicalPlan().contains("rewriteRuleId=sequence-first-match"));
        // favorites 仅包含 A 和 C。首行查询 B，会在 first_element 失败后由输出节点填入 none。
        for (int i = 0; i < 2; i++) {
            EndToEndCases.Item item = group.items.get(i);
            GenerateResult result = engine.generate(new OnlineGenerateRequest(
                    item.id, group.shared, singletonList(item.input)));
            assertEquals(item.expected.get("first"), result.candidateFeatureValues().get(0).get("first"));
            assertEquals(i == 0 ? Collections.emptySet() : Collections.singleton("sequence-first-match"), trace.rules);
        }
    }

    @Test
    public void overlappingSelectionsShareOnlyIdenticalFunctionsAndViews() {
        EndToEndTrace trace = new EndToEndTrace();
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, options(true, trace));
        Group group = cases.groups[0];
        EndToEndCases.assertRows("cache", group,
                engine.generate(new OnlineGenerateRequest(group.id, group.shared, group.rows())));
        // 两个筛选各访问 5 个位置，同一函数只计算 3 个不同下标。
        trace.assertCache(CacheKind.TIME_BUCKET, 1, 1, 1);
        trace.assertWork(CacheKind.TIME_BUCKET, 10, 3);
        // 修改加数、反转底层视图各多建一张表，重复筛选仍共享一张。
        trace.assertCache(CacheKind.ELEMENT_WISE, 1, 3, 3);
        trace.assertWork(CacheKind.ELEMENT_WISE, 18, 9);

        cases.verifyOnline(engine);
        // 最后一次调用是两组请求的联合批，第二组使用不同的时钟和加数。
        trace.assertCache(CacheKind.TIME_BUCKET, 2, 2, 2);
        trace.assertCache(CacheKind.ELEMENT_WISE, 2, 6, 6);
    }

    @Test
    public void sparseHistoryKeepsTheSameSelectedValuesAndWork() {
        Group group = cases.groups[0];
        Map<String, List<?>> shared = new LinkedHashMap<>(group.shared);
        // 不改变筛选下标，只把时间、价格序列扩至稀疏表阈值以上。
        for (String name : Arrays.asList("times", "costs")) {
            List<Object> extended = new ArrayList<>(shared.get(name));
            extended.addAll(Collections.nCopies(4096, -1.0));
            shared.put(name, extended);
        }
        EndToEndTrace trace = new EndToEndTrace();
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, options(true, trace));
        EndToEndCases.assertRows("sparse", group,
                engine.generate(new OnlineGenerateRequest(group.id, shared, group.rows())));
        trace.assertWork(CacheKind.TIME_BUCKET, 10, 3);
        trace.assertWork(CacheKind.ELEMENT_WISE, 18, 9);
    }

    @Test
    public void failedPositionOnlyAffectsItsConsumersAndCannotLeakIntoRetry() {
        Group group = cases.groups[0];
        Map<String, List<?>> invalid = new LinkedHashMap<>(group.shared);
        invalid.put("times", Arrays.asList(7.0, 9.0, 11.0));
        for (boolean enabled : new boolean[] {false, true}) {
            FeatureDagEngine engine = FeatureDagEngine.init(cases.model, options(enabled, RuntimeTraceObserver.NOOP));
            GenerateResult result = engine.generate(new OnlineGenerateRequest(group.id, invalid, group.rows()));
            List<Map<String, List<?>>> rows = result.candidateFeatureValues();
            assertEquals(group.items.size(), rows.size());
            for (int i = 0; i < rows.size(); i++) {
                Map<String, List<?>> expected = new LinkedHashMap<>(group.items.get(i).expected);
                // 下标 2 在 history 中属于 A，在 channel 中属于 B。
                expected.put(i == 1 ? "by_channel" : "by_history", singletonList("invalid"));
                ExternalGoldenCasesVerifier.assertValues("invalid/item[" + i + "]", expected, rows.get(i));
            }
            EndToEndCases.assertRows("retry", group,
                    engine.generate(new OnlineGenerateRequest(group.id, group.shared, group.rows())));
        }
    }

    @Test
    public void concurrentRequestsWithIdenticalIdsKeepTheirOwnInputs() throws Exception {
        FeatureDagEngine engine = FeatureDagEngine.init(cases.model, options(true, RuntimeTraceObserver.NOOP));
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int worker = 0; worker < threads; worker++) {
                final int offset = worker;
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    for (int n = 0; n < 32; n++) {
                        Group group = cases.groups[(n + offset) % cases.groups.length];
                        GenerateResult result = engine.generate(new OnlineGenerateRequest(
                                "same-id", group.shared, group.rows()));
                        assertEquals("same-id", result.executionId());
                        EndToEndCases.assertContents("concurrent", group, result);
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) future.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
