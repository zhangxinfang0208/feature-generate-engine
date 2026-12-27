package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ConsoleRuntimeTraceObserver;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** 覆盖显式开启的 DAG 描述和运行时中间值 trace；默认路径仍保持无打印。 */
public final class RuntimeTraceDebugTest {
    private static final String CONFIG = ""
            + "{\n"
            + "  \"feature_set_name\": \"runtime-trace-test\",\n"
            + "  \"version\": \"1\",\n"
            + "  \"features\": [\n"
            + "    {\n"
            + "      \"name\": \"score\",\n"
            + "      \"raw_name\": \"score\",\n"
            + "      \"type\": \"INT\",\n"
            + "      \"definition_type\": \"BASE\",\n"
            + "      \"entity_scopes\": [\"USER\"]\n"
            + "    },\n"
            + "    {\n"
            + "      \"name\": \"score_bucket\",\n"
            + "      \"type\": \"INT\",\n"
            + "      \"definition_type\": \"DERIVED\",\n"
            + "      \"expression\": \"discrete(score, [10, 20])\",\n"
            + "      \"output_policy\": \"OUTPUT\",\n"
            + "      \"value_shape\": \"SCALAR\",\n"
            + "      \"entity_scopes\": [\"USER\"]\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";

    @Test
    public void printsDagPlanAndRuntimeIntermediateValuesWhenExplicitlyEnabled()
            throws UnsupportedEncodingException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream traceOutput = new PrintStream(bytes, true, StandardCharsets.UTF_8.name());
        FeatureDagEngine engine = FeatureDagEngine.init(
                CONFIG,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .planId("runtime-trace-plan")
                        .runtimeTraceObserver(
                                new ConsoleRuntimeTraceObserver(traceOutput, 1_000))
                        .build());

        assertTrue(engine.describeLogicalDag().contains("operator=discrete"));
        assertTrue(engine.describePhysicalPlan().contains(
                "executor=GENERIC_OPERATOR/generic-operator"));
        assertTrue(engine.describePhysicalPlan().contains("operatorName=discrete"));

        GenerateResult generated = engine.generate(new OfflineGenerateRequest(
                "runtime-trace-row",
                Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(15))));

        assertEquals(Jdk8Compat.listOf(1), generated.featureValues().get("score_bucket"));
        String trace = bytes.toString(StandardCharsets.UTF_8.name());
        assertTrue(trace.contains("Runtime Trace runtime-trace-row [plan=runtime-trace-plan]"));
        assertTrue(trace.contains("operator=discrete"));
        assertTrue(trace.contains("input slot:"));
        assertTrue(trace.contains("= 15"));
        assertTrue(trace.contains("= 1"));
    }
}
