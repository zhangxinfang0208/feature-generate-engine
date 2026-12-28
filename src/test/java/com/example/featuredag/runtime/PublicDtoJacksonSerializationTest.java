package com.example.featuredag.runtime;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.config.FeatureOutputDescriptor;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.SourceSpan;
import com.example.featuredag.logical.NodeInput;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.PhysicalPlan;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Verifies default Jackson ObjectMapper serialization for public immutable DTOs that were
 * originally declared as Java records.
 */
public final class PublicDtoJacksonSerializationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    public void executionDiagnosticsAndNestedSnapshotsSerializeWithExactRecordFieldNames() throws Exception {
        InMemoryRuntimeObserver observer = new InMemoryRuntimeObserver(4);
        String config = "{\"feature_set_name\":\"diag_json\",\"version\":\"1\",\"features\":["
                + "{\"definition_type\":\"BASE\",\"name\":\"a\",\"type\":\"INT\",\"entity_scopes\":[\"USER\"]},"
                + "{\"definition_type\":\"DERIVED\",\"name\":\"out\",\"type\":\"INT\",\"expression\":\"add(a,1)\",\"output_policy\":\"OUTPUT\"}]}";
        FeatureDagEngine engine = FeatureDagEngine.init(config,
                InitOptions.builder()
                        .environment(ExecutionEnvironment.OFFLINE)
                        .planId("diag-json-plan")
                        .runtimeObserver(observer)
                        .build());

        engine.generate(new OfflineGenerateRequest(
                "req-diag",
                Collections.<String, List<?>>singletonMap("a", Collections.singletonList(Integer.valueOf(41)))));

        ExecutionDiagnostics diagnostics = observer.latest();
        JsonNode root = mapper.readTree(mapper.writeValueAsString(diagnostics));

        Set<String> expectedDiagFields = new HashSet<String>(Arrays.asList(
                "planId", "featureSetName", "version", "executionId", "environment",
                "status", "failurePhase", "errorType", "sampled", "slow", "detailLevel",
                "totalDurationNanos", "decodeDurationNanos", "runtimeDurationNanos", "encodeDurationNanos",
                "groupCount", "candidateCount", "offlineRowCount",
                "sourceSequenceCount", "sourceSequenceElementCount", "maxSourceSequenceLength",
                "physicalNodeCount", "logicalNodeCount", "fusedPhysicalNodeCount",
                "cacheStats", "nodes"));
        assertEquals(expectedDiagFields, fieldNames(root));
        assertEquals("diag-json-plan", root.get("planId").asText());
        assertTrue(root.get("nodes").isArray());
        assertTrue(root.get("nodes").size() > 0);

        Set<String> expectedNodeFields = new HashSet<String>(Arrays.asList(
                "physicalNodeId", "executorId", "operatorInvocationKind", "batchDomain",
                "batchRowCount", "executionStage", "cachePolicy", "status", "durationNanos",
                "cacheStats", "inputCount", "uniqueInputCount", "fallbackUsed",
                "operatorFailureCount", "fallbackCount", "errorType"));
        assertEquals(expectedNodeFields, fieldNames(root.get("nodes").get(0)));
        assertEquals(diagnostics, mapper.treeToValue(root, ExecutionDiagnostics.class));
        assertEquals(diagnostics.nodes().get(0),
                mapper.treeToValue(root.get("nodes").get(0), NodeExecutionSnapshot.class));
    }

    @Test
    public void cacheStatsAndAsyncObserverStatsSerializeWithExactRecordFieldNames() throws Exception {
        CacheStats cacheStats = new CacheStats(10, 7, 3, 3);
        JsonNode cacheNode = mapper.readTree(mapper.writeValueAsString(cacheStats));
        assertEquals(new HashSet<String>(Arrays.asList("lookups", "hits", "misses", "puts")),
                fieldNames(cacheNode));
        assertEquals(10L, cacheNode.get("lookups").asLong());
        assertEquals(7L, cacheNode.get("hits").asLong());

        AsyncObserverStats asyncStats = new AsyncObserverStats(20, 1, 18, 0, 1);
        JsonNode asyncNode = mapper.readTree(mapper.writeValueAsString(asyncStats));
        assertEquals(new HashSet<String>(Arrays.asList("accepted", "dropped", "exported", "exportFailures", "pending")),
                fieldNames(asyncNode));
        assertEquals(20L, asyncNode.get("accepted").asLong());
        assertEquals(cacheStats, mapper.treeToValue(cacheNode, CacheStats.class));
        assertEquals(asyncStats, mapper.treeToValue(asyncNode, AsyncObserverStats.class));
    }

    @Test
    public void readBackStillEnforcesCounterInvariants() {
        JsonMappingException failure = assertThrows(JsonMappingException.class, () ->
                mapper.readValue("{\"lookups\":1,\"hits\":2,\"misses\":0,\"puts\":1}", CacheStats.class));
        assertTrue(failure.getCause() instanceof IllegalArgumentException);
    }

    @Test
    public void otherPublicFormerRecordDtosSerializeCleanly() throws Exception {
        JsonNode descriptor = mapper.readTree(mapper.writeValueAsString(
                new FeatureOutputDescriptor("f1", "s1", 1, 0, 100)));
        assertEquals("f1", descriptor.get("featureName").asText());
        assertEquals("s1", descriptor.get("storeName").asText());
        assertEquals(new FeatureOutputDescriptor("f1", "s1", 1, 0, 100),
                mapper.treeToValue(descriptor, FeatureOutputDescriptor.class));

        JsonNode span = mapper.readTree(mapper.writeValueAsString(new SourceSpan(2, 9)));
        assertEquals(2, span.get("startOffset").asInt());
        assertEquals(9, span.get("endOffset").asInt());
        assertEquals(new SourceSpan(2, 9), mapper.treeToValue(span, SourceSpan.class));

        JsonNode input = mapper.readTree(mapper.writeValueAsString(new NodeInput("n1", 0, "left")));
        assertEquals("n1", input.get("nodeId").asText());

        JsonNode inference = mapper.readTree(mapper.writeValueAsString(
                new OperatorInference(DataType.INT, Collections.singleton(EntityScope.USER), ValueShape.SCALAR)));
        assertEquals("INT", inference.get("outputType").asText());

        JsonNode release = mapper.readTree(mapper.writeValueAsString(new PhysicalPlan.SlotRelease("slot_0", "p0")));
        assertEquals("slot_0", release.get("slot").asText());

        JsonNode lookup = mapper.readTree(mapper.writeValueAsString(new RuntimeCache.CacheLookup(true, "v")));
        assertTrue(lookup.get("hit").asBoolean());
        assertEquals("v", lookup.get("value").asText());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<String>();
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return names;
    }
}
