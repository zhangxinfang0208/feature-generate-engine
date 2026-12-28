package com.example.featuredag.operator;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineGenerateRequest;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public final class DateFormatOperatorTest {
    private final OperatorRegistry registry = OperatorRegistry.standard();

    @Test
    public void registersAndInfersScalarString() {
        OperatorDefinition definition = registry.require("date_format");
        assertTrue(definition.deterministic());
        assertTrue(definition.sideEffectFree());
        assertEquals(BatchKernelKind.SCALAR_ADAPTER, registry.batchKernelKind("date_format"));
        Input timestamp = new Input(DataType.BIGINT, Jdk8Compat.setOf(EntityScope.ITEM), ValueShape.CANDIDATE_VECTOR);
        Input pattern = new Input(DataType.STRING, Jdk8Compat.<EntityScope>setOf(), ValueShape.SCALAR);
        OperatorInference inferred = registry.infer("date_format", Jdk8Compat.listOf(timestamp, pattern));
        assertEquals(DataType.STRING, inferred.outputType());
        assertEquals(ValueShape.SCALAR, inferred.valueShape());
        assertEquals(Jdk8Compat.setOf(EntityScope.ITEM), inferred.entityScopes());
        assertThrows(IllegalArgumentException.class,
                () -> registry.infer("date_format", Jdk8Compat.listOf(pattern, pattern)));
    }

    @Test
    public void formatsMillisecondsInRequestedZone() {
        assertEquals("70010108", registry.evaluate("date_format", Jdk8Compat.<Object>listOf(0L, "yyMMddHH")));
        assertEquals("69123123", registry.evaluate("date_format", Jdk8Compat.<Object>listOf(-999, "yyMMddHH", "UTC")));
        assertEquals("69123123", registry.evaluate("date_format", Jdk8Compat.<Object>listOf(-1000, "yyMMddHH", "+00:00")));
        assertEquals("2024-07-01 08", registry.evaluate("date_format",
                Jdk8Compat.<Object>listOf(1719835200000L, "yyyy-MM-dd HH", "America/New_York")));
        assertThrows(IllegalArgumentException.class,
                () -> registry.evaluate("date_format", Jdk8Compat.<Object>listOf(0, "HH", "unknown")));
        assertThrows(IllegalArgumentException.class,
                () -> registry.evaluate("date_format", Jdk8Compat.<Object>listOf(0, "HH'")));
    }

    @Test
    public void preservesMillisecondPrecisionForIntAndLongTimestamps() {
        for (Object timestamp : Jdk8Compat.<Object>listOf(1234, 1234L)) {
            assertEquals("00:00:01.234", registry.evaluate("date_format",
                    Jdk8Compat.<Object>listOf(timestamp, "HH:mm:ss.SSS", "UTC")));
            assertEquals("08:00:01.234", registry.evaluate("date_format",
                    Jdk8Compat.<Object>listOf(timestamp, "HH:mm:ss.SSS")));
        }
        assertEquals("00:00:00.000", registry.evaluate("date_format",
                Jdk8Compat.<Object>listOf(0L, "HH:mm:ss.SSS", "UTC")));
    }

    @Test
    public void preservesNegativeMillisecondsAcrossEpochBoundary() {
        for (Object timestamp : Jdk8Compat.<Object>listOf(-1, -1L)) {
            assertEquals("1969-12-31 23:59:59.999", registry.evaluate("date_format",
                    Jdk8Compat.<Object>listOf(timestamp, "yyyy-MM-dd HH:mm:ss.SSS", "UTC")));
        }
        assertEquals("1969-12-31 23:59:58.999", registry.evaluate("date_format",
                Jdk8Compat.<Object>listOf(-1001L, "yyyy-MM-dd HH:mm:ss.SSS", "UTC")));
    }

    @Test
    public void formatsStringTimestampThroughPublicApi() {
        String config = "{\"feature_set_name\":\"dates\",\"version\":\"1\",\"features\":[\n"
                + "  {\"name\":\"timestamp_s\",\"raw_name\":\"timestamp_s\",\"type\":\"STRING\",\n"
                + "   \"definition_type\":\"BASE\",\"entity_scopes\":[\"USER\"],\"value_shape\":\"SCALAR\"},\n"
                + "  {\"name\":\"hour\",\"type\":\"STRING\",\"definition_type\":\"DERIVED\",\n"
                + "   \"expression\":\"date_format(to_bigint(timestamp_s), \\\"yyMMddHH\\\")\",\n"
                + "   \"output_policy\":\"OUTPUT\",\"entity_scopes\":[\"USER\"],\"value_shape\":\"SCALAR\"}]}\n";
        FeatureDagEngine engine = FeatureDagEngine.init(config,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        assertEquals(Jdk8Compat.listOf("70010108"), engine.generate(new OfflineGenerateRequest(
                "row", Jdk8Compat.<String, List<?>>mapOf("timestamp_s", Jdk8Compat.listOf("0"))))
                .featureValues().get("hour"));
    }

    private static final class Input implements OperatorInputMetadata {
        private final DataType outputType;
        private final Set<EntityScope> entityScopes;
        private final ValueShape valueShape;

        private Input(DataType outputType, Set<EntityScope> entityScopes, ValueShape valueShape) {
            this.outputType = outputType;
            this.entityScopes = entityScopes;
            this.valueShape = valueShape;
        }

        @Override public DataType outputType() { return outputType; }
        @Override public Set<EntityScope> entityScopes() { return entityScopes; }
        @Override public ValueShape valueShape() { return valueShape; }
        @Override public String sourceFeatureName() { return null; }
    }
}
