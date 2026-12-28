package com.example.featuredag.api;

import com.example.featuredag.config.FeatureConfigLoader;
import com.example.featuredag.config.FeatureConfigMapper;
import com.example.featuredag.config.FeatureSetConfig;
import com.example.featuredag.config.MappedFeatureSet;
import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.FeatureRole;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.expression.ExpressionParser;
import com.example.featuredag.internal.CanonicalFloatingDecimal;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.builtin.ConcatOperator;
import com.example.featuredag.operator.builtin.GroupCountConcatOperator;
import com.example.featuredag.operator.builtin.JoinOperator;
import com.example.featuredag.operator.builtin.ListConcatOperator;
import com.example.featuredag.operator.builtin.ToBigintOperator;
import com.example.featuredag.operator.builtin.ZipConcatOperator;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.assertEquals;

/**
 * Verifies identical floating-point conversion and string formatting outputs across
 * offline JDK 8 and online JDK 21 using fixed JDK 21 Schubfach expected values.
 */
public final class CrossJdkFloatingConsistencyTest {

    @Test
    public void baseInputAdapterMatchesFixedCrossJdkBigintValues() {
        FeatureSetConfig model = FeatureConfigLoader.load(
                "{\"features\":[{\"name\":\"id\",\"type\":\"BIGINT\"}]}");
        BaseInputAdapter adapter = new BaseInputAdapter(model.features().get(0), "^");

        assertEquals(Collections.singletonList(Long.valueOf(1795884500L)), adapter.normalize(Float.valueOf(1.795884584E9f)));
        assertEquals(Collections.singletonList(Long.valueOf(1795884584L)), adapter.normalize(Double.valueOf(1.795884584E9d)));
        assertEquals(Collections.singletonList(Long.valueOf(1234567890123456800L)), adapter.normalize(Double.valueOf(1.2345678901234568E18d)));
        assertEquals(Collections.singletonList(Long.valueOf(3600L)), adapter.normalize(Double.valueOf(3600.0d)));
    }

    @Test
    public void featureInputDecoderMatchesFixedCrossJdkBigintValues() {
        FeatureDefinition scalar = FeatureDefinition.raw("wide_id", DataType.BIGINT, EntityScope.USER, null);
        LogicalDag dag = new LogicalDagBuilder(new ExpressionParser(), OperatorRegistry.standard())
                .build(Collections.singletonList(scalar), Collections.singleton("wide_id"));
        FeatureInputDecoder decoder = FeatureInputDecoder.from(dag);

        assertEquals(Long.valueOf(1795884500L),
                decoder.decodeOffline(Collections.<String, List<?>>singletonMap(
                        "wide_id", Collections.singletonList(Float.valueOf(1.795884584E9f)))).get("wide_id"));
        assertEquals(Long.valueOf(1795884584L),
                decoder.decodeOffline(Collections.<String, List<?>>singletonMap(
                        "wide_id", Collections.singletonList(Double.valueOf(1.795884584E9d)))).get("wide_id"));
        assertEquals(Long.valueOf(1234567890123456800L),
                decoder.decodeOffline(Collections.<String, List<?>>singletonMap(
                        "wide_id", Collections.singletonList(Double.valueOf(1.2345678901234568E18d)))).get("wide_id"));
        assertEquals(Long.valueOf(3600L),
                decoder.decodeOffline(Collections.<String, List<?>>singletonMap(
                        "wide_id", Collections.singletonList(Double.valueOf(3600.0d)))).get("wide_id"));
    }

    @Test
    public void configDefaultBigintMatchesFixedCrossJdkValue() {
        FeatureSetConfig config = FeatureConfigLoader.load(
                "{\"feature_set_name\":\"cfg_float\",\"version\":\"1\",\"features\":["
                        + "{\"definition_type\":\"BASE\",\"name\":\"base_id\",\"type\":\"BIGINT\",\"entity_scopes\":[\"USER\"]},"
                        + "{\"definition_type\":\"DERIVED\",\"name\":\"wide_id\",\"type\":\"BIGINT\","
                        + "\"expression\":\"add(base_id,0)\",\"dft\":1.2345678901234568E18,\"output_policy\":\"OUTPUT\"}]}");
        MappedFeatureSet mapped = FeatureConfigMapper.map(
                config,
                Collections.singleton("wide_id"),
                Collections.<String, Set<EntityScope>>emptyMap());
        FeatureDefinition derived = mapped.definitions().stream()
                .filter(def -> "wide_id".equals(def.name()))
                .findFirst()
                .get();
        assertEquals(Long.valueOf(1234567890123456800L), derived.defaultValue());
    }

    @Test
    public void builtinOperatorsMatchFixedCrossJdkStringAndCastOutputs() {
        ZipConcatOperator zip = new ZipConcatOperator();
        assertEquals(Collections.singletonList("ad#1.0E23"),
                zip.evaluate(Arrays.<Object>asList(
                        Collections.singletonList("ad"),
                        Collections.singletonList(Double.valueOf(1.0E23)))));
        assertEquals(Collections.singletonList("ad#1.0E23#1.7958845E9"),
                zip.evaluate(Arrays.<Object>asList(
                        Collections.singletonList("ad"),
                        Collections.singletonList(Double.valueOf(1.0E23)),
                        Collections.singletonList(Float.valueOf(1.795884584E9f)))));

        assertEquals("ad#1.0E23",
                new ConcatOperator().evaluate(Arrays.<Object>asList("ad", Double.valueOf(1.0E23))));
        assertEquals("1.0E23#1.7958845E9",
                new JoinOperator().evaluate(Collections.<Object>singletonList(
                        Arrays.<Object>asList(Double.valueOf(1.0E23), Float.valueOf(1.795884584E9f)))));
        assertEquals(Collections.singletonList("1.0E23#1.7958845E9"),
                new ListConcatOperator().evaluate(Arrays.<Object>asList(
                        Collections.singletonList(Double.valueOf(1.0E23)),
                        Collections.singletonList(Float.valueOf(1.795884584E9f)))));
        assertEquals(Collections.singletonList("1.0E23#2"),
                new GroupCountConcatOperator().evaluate(Collections.<Object>singletonList(
                        Arrays.asList(Double.valueOf(1.0E23), Double.valueOf(1.0E23)))));

        ToBigintOperator toBigint = new ToBigintOperator();
        assertEquals(Long.valueOf(1795884500L),
                toBigint.evaluate(Collections.<Object>singletonList(Float.valueOf(1.795884584E9f))));
        assertEquals(Long.valueOf(1234567890123456800L),
                toBigint.evaluate(Collections.<Object>singletonList(Double.valueOf(1.2345678901234568E18d))));
    }

    @Test
    public void engineEndToEndZipConcatMatchesAcrossOfflineAndOnline() {
        String config = "{\"feature_set_name\":\"float_cross_jdk\",\"version\":\"1\",\"features\":["
                + "{\"definition_type\":\"BASE\",\"name\":\"tags\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"definition_type\":\"BASE\",\"name\":\"scores\",\"type\":\"DOUBLE\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"USER\"]},"
                + "{\"definition_type\":\"DERIVED\",\"name\":\"zipped\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\","
                + "\"expression\":\"zip_concat(tags,scores)\",\"output_policy\":\"OUTPUT\"}]}";
        FeatureDagEngine engine = FeatureDagEngine.init(config,
                InitOptions.builder().environment(ExecutionEnvironment.OFFLINE).build());
        Map<String, List<?>> inputs = new HashMap<String, List<?>>();
        inputs.put("tags", Arrays.asList("ad", "ctx"));
        inputs.put("scores", Arrays.asList(Double.valueOf(1.0E23), Double.valueOf(1.2345678901234568E18d)));
        GenerateResult result = engine.generate(new OfflineGenerateRequest("req-1", inputs));
        List<String> expected = Arrays.asList("ad#1.0E23", "ctx#1.2345678901234568E18");
        assertEquals(expected, result.featureValues().get("zipped"));
        FeatureDagEngine online = FeatureDagEngine.init(config,
                InitOptions.builder().environment(ExecutionEnvironment.ONLINE).build());
        OnlineGenerateRequest request = new OnlineGenerateRequest("req-2", inputs,
                Collections.singletonList(Collections.<String, List<?>>emptyMap()));
        assertEquals(expected, online.generate(request).featureValues().get("zipped"));
    }

    @Test
    public void pureJava8SchubfachMatchesNativeJdkWhenRunningOnJdk19Plus() {
        // Always assert fixed boundary strings on every JDK (including JDK 8).
        assertEquals("1.0E23", CanonicalFloatingDecimal.schubfachDoubleToString(1.0E23));
        assertEquals("1.7958845E9", CanonicalFloatingDecimal.schubfachFloatToString(1.795884584E9f));
        assertEquals("1.2345678901234568E18", CanonicalFloatingDecimal.schubfachDoubleToString(1.2345678901234568E18d));
        assertEquals("0.0", CanonicalFloatingDecimal.schubfachDoubleToString(0.0));
        assertEquals("-0.0", CanonicalFloatingDecimal.schubfachDoubleToString(-0.0));
        assertEquals("NaN", CanonicalFloatingDecimal.schubfachDoubleToString(Double.NaN));
        assertEquals("Infinity", CanonicalFloatingDecimal.schubfachDoubleToString(Double.POSITIVE_INFINITY));
        assertEquals("-Infinity", CanonicalFloatingDecimal.schubfachDoubleToString(Double.NEGATIVE_INFINITY));

        if (!CanonicalFloatingDecimal.usesNativeSchubfach()) {
            return;
        }
        // On JDK 19+/21, verify our pure Java 8 Schubfach matches native Double/Float.toString bit-for-bit.
        Random random = new Random(20260401L);
        for (int e = -324; e <= 308; e++) {
            double p = Double.parseDouble("1e" + e);
            assertEquals(Double.toString(p), CanonicalFloatingDecimal.schubfachDoubleToString(p));
            assertEquals(Double.toString(Math.nextUp(p)), CanonicalFloatingDecimal.schubfachDoubleToString(Math.nextUp(p)));
            assertEquals(Double.toString(Math.nextDown(p)), CanonicalFloatingDecimal.schubfachDoubleToString(Math.nextDown(p)));
        }
        for (int i = 0; i < 20_000; i++) {
            double d = Double.longBitsToDouble(random.nextLong());
            assertEquals(Double.toString(d), CanonicalFloatingDecimal.schubfachDoubleToString(d));
            float f = Float.intBitsToFloat(random.nextInt());
            assertEquals(Float.toString(f), CanonicalFloatingDecimal.schubfachFloatToString(f));
        }
    }
}
