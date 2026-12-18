package com.example.featuredag.blackbox;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureGenerationException;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.Assert.*;

/** 同一份手算结果逐一校验各公共入口，避免两条执行路径一起算错却互相印证。 */
@RunWith(Parameterized.class)
public class RankingEndToEndTest {
    private static final String[] OUTPUTS = {
            "history_size", "match_count", "contexts", "context_count", "tag_overlap"
    };
    private static EndToEndCases cases;

    @BeforeClass
    public static void loadCases() throws IOException {
        cases = new EndToEndCases("ranking", singletonList("category"),
                Arrays.asList("match_count", "context_count", "tag_overlap"));
    }

    @Parameterized.Parameters(name = "fusion={0}")
    public static Object[] modes() {
        return new Object[] {false, true};
    }

    @Parameterized.Parameter
    public boolean fusion;

    private FeatureDagEngine engine(ExecutionEnvironment environment, boolean propagate, String... targets) {
        return FeatureDagEngine.init(cases.model, InitOptions.builder()
                .environment(environment).fusionEnabled(fusion).propagateMissingInputs(propagate)
                .targetFeatures(new LinkedHashSet<>(Arrays.asList(targets))).build());
    }

    @Test
    public void offlineSingleAndBatchKeepFullValuesBeforeOutputTruncation() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.OFFLINE, true, OUTPUTS);
        cases.verifyOffline(engine);
    }

    @Test
    public void onlineSingleAndGroupedBatchIsolateCandidatesAndClocks() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, true, OUTPUTS);
        assertEquals("time bucket fusion", fusion,
                engine.describePhysicalPlan().contains("rewriteRuleId=sequence-time-bucket"));
        cases.verifyOnline(engine);
    }

    @Test
    public void columnarInputsKeepDuplicateIdsMissingCellsAndEmptySequences() {
        cases.verifyColumnar(engine(ExecutionEnvironment.ONLINE, true, OUTPUTS));
    }

    @Test
    public void zeroMatchesPreserveEmptySequenceOnlyWithMissingPropagation() {
        Map<String, List<?>> row = new LinkedHashMap<>();
        row.put("history", singletonList("books"));
        row.put("actions", singletonList("view"));
        row.put("times", singletonList(9.0));
        row.put("now", singletonList(10.0));
        row.put("category", singletonList("games"));
        for (boolean propagate : new boolean[] {false, true}) {
            FeatureDagEngine engine = engine(ExecutionEnvironment.OFFLINE, propagate, "contexts", "context_count");
            Map<String, List<?>> values = engine.generate(new OfflineGenerateRequest("zero", row)).featureValues();
            assertEquals(propagate ? Collections.emptyList() : singletonList("unavailable"),
                    values.get("recent_actions"));
            assertEquals(singletonList(propagate ? 0 : 1), values.get("context_count"));
        }
    }

    @Test
    public void disablingPropagationUsesBaseDefaultAndOnlyReadsReachableInputs() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, false, "match_count");
        assertEquals(singleton("history"), engine.requiredSharedInputNames());
        assertEquals(singleton("category"), engine.requiredCandidateInputNames());
        Map<String, List<?>> shared = singletonMap("history", Arrays.asList("books", "games", "books"));
        OnlineColumnarGenerateRequest request = new OnlineColumnarGenerateRequest("defaults", shared,
                Arrays.asList("a", "b", "c"), singletonMap("category", Arrays.asList(null, "games", "music")));
        assertEquals(singletonMap("match_count", Arrays.asList(2, 1, 0)),
                engine.generateColumnarResult(request).candidateFeatureColumns());
    }

    @Test
    public void missingDefaultPreservesFailureAndEngineCanServeNextRequest() {
        FeatureDagEngine engine = engine(ExecutionEnvironment.ONLINE, true, "first_action");
        Map<String, List<?>> shared = new LinkedHashMap<>();
        shared.put("history", singletonList("books"));
        shared.put("actions", singletonList("view"));
        Map<String, List<?>> hit = singletonMap("category", singletonList("books"));
        Map<String, List<?>> miss = singletonMap("category", singletonList("music"));
        FeatureGenerationException failure = assertThrows(FeatureGenerationException.class, () ->
                engine.generate(new OnlineGenerateRequest("strict", shared, Arrays.asList(hit, miss))));
        assertEquals("strict", failure.executionId());
        assertEquals("first_action", failure.featureName());
        Throwable cause = failure;
        while (cause.getCause() != null) cause = cause.getCause();
        assertTrue(cause.toString(), cause instanceof IllegalArgumentException);

        GenerateResult retry = engine.generate(new OnlineGenerateRequest("strict", shared, singletonList(hit)));
        assertEquals(singletonList(singletonMap("first_action", singletonList("view"))),
                retry.candidateFeatureValues());
    }
}
