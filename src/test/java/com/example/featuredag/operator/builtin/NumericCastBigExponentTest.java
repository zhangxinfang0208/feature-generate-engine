package com.example.featuredag.operator.builtin;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.FeatureGenerationException;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OfflineBatchGenerateRequest;
import com.example.featuredag.api.OfflineBatchGenerateResult;
import com.example.featuredag.api.OnlineColumnarGenerateRequest;
import com.example.featuredag.api.OnlineColumnarGenerateResult;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 覆盖 to_int / to_bigint 处理大指数十进制字符串、极值截断和按行回退语义。 */
public class NumericCastBigExponentTest {
    private final ToIntOperator toInt = new ToIntOperator();
    private final ToBigintOperator toBigint = new ToBigintOperator();

    @Test
    public void tinyExponentsAndSignedZerosTruncateToZeroWithoutHugeScaleAllocation() {
        List<Object> tinyValues = Arrays.<Object>asList(
                "1e-1000000000",
                "-9.99e-1000000000",
                "1e-2147483647",
                "0e1000000000",
                "-0.0e-1000000000",
                "0e2147483647",
                "0.99999999999999999999",
                "-0.99999999999999999999",
                new BigDecimal(BigInteger.ONE, 1_000_000_000),
                new BigDecimal(BigInteger.ZERO, -1_000_000_000));
        for (Object input : tinyValues) {
            assertEquals("to_int for " + input, Integer.valueOf(0), toInt.evaluate(Collections.singletonList(input)));
            assertEquals("to_bigint for " + input, Long.valueOf(0L), toBigint.evaluate(Collections.singletonList(input)));
        }
    }

    @Test
    public void boundaryDecimalsTruncateTowardZeroAndKeepExactRangeLimits() {
        assertEquals(Integer.valueOf(1), toInt.evaluate(Collections.<Object>singletonList("1.9")));
        assertEquals(Integer.valueOf(-1), toInt.evaluate(Collections.<Object>singletonList("-1.9")));
        assertEquals(Integer.valueOf(1000000000), toInt.evaluate(Collections.<Object>singletonList("1e9")));
        assertEquals(Integer.valueOf(-1000000000), toInt.evaluate(Collections.<Object>singletonList("-1e9")));
        assertEquals(Integer.valueOf(Integer.MAX_VALUE),
                toInt.evaluate(Collections.<Object>singletonList("2147483647.999999999")));
        assertEquals(Integer.valueOf(Integer.MIN_VALUE),
                toInt.evaluate(Collections.<Object>singletonList("-2147483648.999999999")));

        assertEquals(Long.valueOf(1L), toBigint.evaluate(Collections.<Object>singletonList("1.9")));
        assertEquals(Long.valueOf(-1L), toBigint.evaluate(Collections.<Object>singletonList("-1.9")));
        assertEquals(Long.valueOf(1000000000000000000L),
                toBigint.evaluate(Collections.<Object>singletonList("1e18")));
        assertEquals(Long.valueOf(-1000000000000000000L),
                toBigint.evaluate(Collections.<Object>singletonList("-1e18")));
        assertEquals(Long.valueOf(Long.MAX_VALUE),
                toBigint.evaluate(Collections.<Object>singletonList("9223372036854775807.999999999")));
        assertEquals(Long.valueOf(Long.MIN_VALUE),
                toBigint.evaluate(Collections.<Object>singletonList("-9223372036854775808.999999999")));
    }

    @Test
    public void hugeExponentsAndRangeOverflowsPreserveOverflowAndInvalidErrorSemantics() {
        List<Object> intOverflows = Arrays.<Object>asList(
                "1e1000000000",
                "-1e1000000000",
                "1e2147483647",
                "1e10",
                "2147483648.0",
                "-2147483649.0",
                new BigDecimal(BigInteger.ONE, -1_000_000_000),
                BigInteger.TEN.pow(30));
        for (Object input : intOverflows) {
            assertIllegalArgument(toInt, input, "to_int overflow for value: " + input);
        }

        List<Object> longOverflows = Arrays.<Object>asList(
                "1e1000000000",
                "-1e1000000000",
                "1e2147483647",
                "1e19",
                "9223372036854775808.0",
                "-9223372036854775809.0",
                new BigDecimal(BigInteger.ONE, -1_000_000_000),
                BigInteger.TEN.pow(30));
        for (Object input : longOverflows) {
            assertIllegalArgument(toBigint, input, "to_bigint overflow for value: " + input);
        }

        for (Object invalidText : Arrays.<Object>asList("", "   ", "abc", "1e999999999999")) {
            assertIllegalArgument(toInt, invalidText,
                    "to_int requires a finite numeric value or decimal string");
            assertIllegalArgument(toBigint, invalidText,
                    "to_bigint requires a finite numeric value or decimal string");
        }
        for (Object nonFinite : Arrays.<Object>asList(Double.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertIllegalArgument(toInt, nonFinite, "to_int requires a finite numeric value");
            assertIllegalArgument(toBigint, nonFinite, "to_bigint requires a finite numeric value");
        }
        assertIllegalArgument(toInt, null, "Expected numeric value");
        assertIllegalArgument(toBigint, Boolean.TRUE, "Expected numeric value");
    }

    @Test
    public void hugeExponentStringsRecoverPerRowWithDefaultInOnlineAndOfflineBatches() {
        String config =
                "{\"feature_set_name\":\"cast_big_exp\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"raw_text\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"raw_seq\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"value_shape\":\"SEQUENCE\",\"entity_scopes\":[\"ITEM\"]},"
                + "{\"name\":\"i\",\"definition_type\":\"DERIVED\",\"type\":\"INT\",\"dft\":-1,\"expression\":\"to_int(raw_text)\"},"
                + "{\"name\":\"l\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"dft\":-1,\"expression\":\"to_bigint(raw_text)\"},"
                + "{\"name\":\"ls\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"value_shape\":\"SEQUENCE\",\"dft\":-9,\"expression\":\"to_bigint(raw_seq)\"}"
                + "]}";
        FeatureDagEngine online = FeatureDagEngine.init(config, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE)
                .build());
        OnlineColumnarGenerateRequest request = new OnlineColumnarGenerateRequest(
                "big-exp-online",
                Collections.<String, List<?>>emptyMap(),
                Arrays.asList("c0", "c1", "c2", "c3"),
                mapOf(
                        "raw_text", Arrays.asList("1e-1000000000", "1e1000000000", "-2147483648.9", "9223372036854775807.9"),
                        "raw_seq", Arrays.asList(
                                Arrays.asList("1e-1000000000", "-1.9"),
                                Arrays.asList("1", "1e1000000000"),
                                Arrays.asList("0e1000000000"),
                                Arrays.asList("-9223372036854775808.9"))));
        OnlineColumnarGenerateResult result = online.generateColumnarResult(request);
        assertEquals(
                Arrays.asList(0, -1, Integer.MIN_VALUE, -1),
                result.candidateFeatureColumns().get("i"));
        assertEquals(
                Arrays.asList(0L, -1L, -2147483648L, Long.MAX_VALUE),
                result.candidateFeatureColumns().get("l"));
        assertEquals(
                Arrays.asList(
                        Arrays.asList(0L, -1L),
                        Collections.singletonList(-9L),
                        Collections.singletonList(0L),
                        Collections.singletonList(Long.MIN_VALUE)),
                result.candidateFeatureColumns().get("ls"));

        String offlineConfig =
                "{\"feature_set_name\":\"cast_big_exp_off\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"raw_text\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"l\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"dft\":-1,\"expression\":\"to_bigint(raw_text)\"}"
                + "]}";
        FeatureDagEngine offline = FeatureDagEngine.init(offlineConfig, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE)
                .build());
        OfflineBatchGenerateResult batch = offline.generateBatch(new OfflineBatchGenerateRequest(
                "big-exp-off",
                Arrays.asList(
                        Collections.<String, List<?>>singletonMap("raw_text", Collections.singletonList("1e-1000000000")),
                        Collections.<String, List<?>>singletonMap("raw_text", Collections.singletonList("-1e1000000000")),
                        Collections.<String, List<?>>singletonMap("raw_text", Collections.singletonList("42.9")))));
        assertEquals(Collections.singletonList(0L), batch.rows().get(0).get("l"));
        assertEquals(Collections.singletonList(-1L), batch.rows().get(1).get("l"));
        assertEquals(Collections.singletonList(42L), batch.rows().get(2).get("l"));

        String strictConfig =
                "{\"feature_set_name\":\"cast_big_exp_strict\",\"version\":\"1\",\"features\":["
                + "{\"name\":\"raw_text\",\"definition_type\":\"BASE\",\"type\":\"STRING\",\"entity_scopes\":[\"USER\"]},"
                + "{\"name\":\"l\",\"definition_type\":\"DERIVED\",\"type\":\"BIGINT\",\"expression\":\"to_bigint(raw_text)\"}"
                + "]}";
        FeatureDagEngine strict = FeatureDagEngine.init(strictConfig, InitOptions.builder()
                .environment(ExecutionEnvironment.OFFLINE)
                .build());
        try {
            strict.generateBatch(new OfflineBatchGenerateRequest(
                    "strict-off",
                    Collections.singletonList(Collections.<String, List<?>>singletonMap(
                            "raw_text", Collections.singletonList("1e1000000000")))));
            fail("Expected overflow exception without dft");
        } catch (FeatureGenerationException error) {
            assertTrue(error.getMessage(), error.getMessage().contains("overflow"));
        }
    }

    private static void assertIllegalArgument(
            AbstractBuiltinOperator operator, Object input, String expectedMessageSubstring) {
        try {
            operator.evaluate(Collections.singletonList(input));
            fail("Expected IllegalArgumentException for " + operator.name() + "(" + input + ")");
        } catch (IllegalArgumentException error) {
            assertTrue(
                    "Unexpected message: " + error.getMessage(),
                    error.getMessage().contains(expectedMessageSubstring));
        }
    }

    private static Map<String, List<?>> mapOf(String k1, List<?> v1, String k2, List<?> v2) {
        Map<String, List<?>> map = new java.util.LinkedHashMap<String, List<?>>();
        map.put(k1, v1);
        map.put(k2, v2);
        return map;
    }
}
