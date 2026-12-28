package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ExecutionDiagnostics;
import com.example.featuredag.runtime.InMemoryRuntimeObserver;
import com.example.featuredag.runtime.NodeExecutionSnapshot;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 覆盖恢复计数的公共观测快照，并确保快照不携带敏感异常内容。 */
public final class OperatorFallbackObservabilityTest {

    @Test
    public void nodeDiagnosticsExposeOnlyFailureAndFallbackCounters() {
        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(4);
        FeatureDagEngine engine = FeatureDagEngine.init(
                DerivedFeatureOperatorFallbackTest.logConfig("\"dft\": 99.0,"),
                InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .planId("operator-fallback-observation")
                        .runtimeObserver(observer)
                        .build());

        GenerateResult result = engine.generate(new OfflineGenerateRequest(
                "observed-invalid-log",
                Jdk8Compat.<String, List<?>>mapOf("score", Jdk8Compat.listOf(0.0))));

        assertEquals(Jdk8Compat.listOf(99.0), result.featureValues().get("score_log"));
        ExecutionDiagnostics diagnostics = observer.latest();
        NodeExecutionSnapshot operator = onlyNode(diagnostics, "generic-operator");
        NodeExecutionSnapshot output = diagnostics.nodes().stream()
                .filter(node -> "feature-output".equals(node.executorId()))
                .filter(node -> node.fallbackCount() == 1)
                .findFirst()
                .orElseThrow(NoSuchElementException::new);
        assertEquals(1, operator.operatorFailureCount());
        assertEquals(0, operator.fallbackCount());
        assertFalse(operator.fallbackUsed());
        assertNull(operator.errorType());
        assertEquals(0, output.operatorFailureCount());
        assertEquals(1, output.fallbackCount());
        assertTrue(output.fallbackUsed());
        assertNull(output.errorType());
        assertFalse(diagnostics.toString().contains("log_base value must be greater than zero"));
        int checkedFields = 0;
        for (Field field : NodeExecutionSnapshot.class.getDeclaredFields()) {
            if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            checkedFields++;
            assertFalse(Throwable.class.isAssignableFrom(field.getType()));
        }
        assertTrue(checkedFields > 0);
    }

    private static NodeExecutionSnapshot onlyNode(
            ExecutionDiagnostics diagnostics,
            String executorId) {
        List<NodeExecutionSnapshot> matches = Jdk8Compat.<NodeExecutionSnapshot>toList(
                diagnostics.nodes().stream()
                        .filter(node -> executorId.equals(node.executorId())));
        assertEquals(1, matches.size());
        return matches.get(0);
    }
}
