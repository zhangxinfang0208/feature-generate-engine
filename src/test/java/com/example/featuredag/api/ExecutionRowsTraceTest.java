package com.example.featuredag.api;

import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ConsoleRuntimeTraceObserver;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertTrue;

public class ExecutionRowsTraceTest {
    private static String features(String name, String scope) {
        String common = "\"type\":\"INT\",\"entity_scopes\":[\"" + scope + "\"]";
        return "{\"name\":\"" + name + "\",\"raw_name\":\"" + name + "\","
                + common + ",\"definition_type\":\"BASE\"},"
                + "{\"name\":\"" + name + "_bucket\"," + common
                + ",\"definition_type\":\"DERIVED\",\"expression\":\"discrete(" + name
                + ", [10, 20])\",\"dft\":0,\"output_policy\":\"OUTPUT\",\"value_shape\":\"SCALAR\"}";
    }

    @Test
    public void separatesSharedRowsFromCandidatesAndDispatches() {
        String config = "{\"feature_set_name\":\"rows\",\"version\":\"1\",\"features\":["
                + features("user_score", "USER") + "," + features("price", "ITEM") + "]}";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        FeatureDagEngine engine = FeatureDagEngine.init(config, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .propagateMissingInputs(true)
                .runtimeTraceObserver(new ConsoleRuntimeTraceObserver(new PrintStream(bytes), 200)).build());
        Map<String, List<?>> shared = Collections.singletonMap("user_score", Collections.singletonList(15));
        Map<String, List<?>> item = Collections.singletonMap("price", Collections.singletonList(12));
        List<Map<String, List<?>>> items = Collections.nCopies(100, item);
        engine.generate(new OnlineGenerateRequest("single", shared, items));
        String trace = bytes.toString();
        assertTrue(trace, trace.contains("executionStage=REQUEST_SHARED entityScopes=[USER] consumerCount=1\n"
                + "  invocationKind=SINGLE batchDomain=N/A batchRowCount=0 effectiveRows=1 kernelInvocationCount=1"));
        assertTrue(trace, trace.contains("batchDomain=ONLINE_CANDIDATE batchRowCount=100 effectiveRows=100 kernelInvocationCount=1"));
        assertTrue(trace, trace.contains("cacheHit=false cacheLookups=0"));
        bytes.reset();
        engine.generateBatch(new OnlineBatchGenerateRequest("batch", Arrays.asList(
                new OnlineRequestGroup("a", shared, items), new OnlineRequestGroup("b", shared, items))));
        trace = bytes.toString();
        assertTrue(trace, trace.contains("batchDomain=ONLINE_REQUEST batchRowCount=2 effectiveRows=2 kernelInvocationCount=1"));
        assertTrue(trace, trace.contains("batchDomain=ONLINE_CANDIDATE batchRowCount=200 effectiveRows=200 kernelInvocationCount=1"));
        bytes.reset();
        Map<String, List<?>> missing = Collections.emptyMap();
        engine.generate(new OnlineGenerateRequest("partial", shared, Arrays.asList(item, missing)));
        trace = bytes.toString();
        assertTrue(trace, trace.contains("batchRowCount=2 effectiveRows=1 kernelInvocationCount=1"));
        bytes.reset();
        engine.generate(new OnlineGenerateRequest("missing", shared, Collections.singletonList(missing)));
        trace = bytes.toString();
        assertTrue(trace, trace.contains("invocationKind=NONE batchDomain=N/A batchRowCount=0 effectiveRows=0 kernelInvocationCount=0"));
    }
}
