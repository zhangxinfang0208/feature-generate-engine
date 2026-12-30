package com.example.featuredag.expression;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.definition.OutputPolicy;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.logical.DagBuildException;
import com.example.featuredag.logical.LiteralNode;
import com.example.featuredag.logical.LogicalDag;
import com.example.featuredag.logical.LogicalDagBuilder;
import com.example.featuredag.logical.LogicalNode;
import com.example.featuredag.operator.OperatorRegistry;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class NumericLiteralInferenceRegressionTest {
    private final ExpressionParser parser = new ExpressionParser();
    private final LogicalDagBuilder builder = new LogicalDagBuilder(parser, OperatorRegistry.standard());

    @Test
    public void parserRejectsOverflowingDecimalLiteralsWithOriginalOffsetAndSyntax() {
        String huge = repeatNine(309) + ".0";
        expectParseError("add(x, " + huge + ")", 7, "Invalid numeric literal");
        expectParseError("add(x, -" + huge + ")", 7, "Invalid numeric literal");

        // Scientific notation syntax remains unsupported.
        expectParseError("1e5", 1, "Expected EOF");
        expectParseError("add(x, 1e5)", 8, "Expected RPAREN");

        AstNode valid = parser.parse("1.5");
        assertTrue(valid instanceof AstLiteral);
        assertEquals(Double.valueOf(1.5), ((AstLiteral) valid).value());
    }

    @Test
    public void elementWiseArithmeticAndExtremumRespectPureNumericArrayLiteralWidth() {
        expectTypeMismatch(DataType.INT, "add([1.5,2.5],1)", "declared=INT, inferred=DOUBLE");
        expectTypeMismatch(DataType.BIGINT, "add([1.5,2.5],1)", "declared=BIGINT, inferred=DOUBLE");
        expectTypeMismatch(DataType.INT, "max([1.5,2.5],1)", "declared=INT, inferred=DOUBLE");
        expectTypeMismatch(DataType.INT, "min([1.5,2.5],1)", "declared=INT, inferred=DOUBLE");
        expectTypeMismatch(DataType.INT, "sub([1.5,2.5],1)", "declared=INT, inferred=DOUBLE");
        expectTypeMismatch(DataType.INT, "mul([1.5,2.5],1)", "declared=INT, inferred=DOUBLE");

        expectTypeMismatch(DataType.INT, "add([3000000000,4000000000],1)", "declared=INT, inferred=BIGINT");
        expectTypeMismatch(DataType.INT, "max([3000000000,1],1)", "declared=INT, inferred=BIGINT");

        LogicalDag addDouble = buildSingle(DataType.DOUBLE, "add([1.5,2.5],1)");
        assertEquals(DataType.DOUBLE, addDouble.featureOutput("f").outputType());
        assertEquals(ValueShape.SEQUENCE, addDouble.featureOutput("f").valueShape());
        assertEquals(DataType.DOUBLE, buildSingle(DataType.DOUBLE, "max([1.5,2.5],1)").featureOutput("f").outputType());
        assertEquals(DataType.BIGINT, buildSingle(DataType.BIGINT, "add([3000000000,4000000000],1)").featureOutput("f").outputType());
        assertEquals(DataType.DOUBLE, buildSingle(DataType.DOUBLE, "add([3000000000,4000000000],1)").featureOutput("f").outputType());
        assertEquals(DataType.INT, buildSingle(DataType.INT, "add([1,2],1)").featureOutput("f").outputType());
        assertEquals(DataType.BIGINT, buildSingle(DataType.BIGINT, "add([1,2],1)").featureOutput("f").outputType());
        assertEquals(DataType.INT, buildSingle(DataType.INT, "add([],1)").featureOutput("f").outputType());
    }

    @Test
    public void arrayLiteralKeepsObjectSemanticsAndExistingOperatorRestrictions() {
        LogicalDag dag = buildSingle(DataType.DOUBLE, "add([1.5,2.5],1)");
        LiteralNode arrayNode = findArrayLiteral(dag);
        assertEquals(DataType.OBJECT, arrayNode.outputType());
        assertEquals(ValueShape.SEQUENCE, arrayNode.valueShape());
        assertEquals(DataType.DOUBLE, arrayNode.numericLiteralElementType());

        LogicalDag mixed = buildSingle(DataType.INT, "add([1.5,'a'],1)");
        LiteralNode mixedNode = findArrayLiteral(mixed);
        assertEquals(DataType.OBJECT, mixedNode.outputType());
        assertNull(mixedNode.numericLiteralElementType());

        expectBuildError(DataType.STRING, "lower(['A','B'])", "lower requires STRING input, got: OBJECT");
        expectBuildError(DataType.INT, "to_int([1.5,2.5])", "to_int requires numeric or decimal-string input, got: OBJECT");
        expectBuildError(DataType.BIGINT, "to_bigint([1.5,2.5])", "to_bigint requires numeric or decimal-string input, got: OBJECT");
    }

    private LogicalDag buildSingle(DataType declaredType, String expression) {
        FeatureDefinition feature = FeatureDefinition.derived("f", declaredType, expression, OutputPolicy.OUTPUT);
        return builder.build(Collections.singletonList(feature), Collections.singleton("f"));
    }

    private void expectTypeMismatch(DataType declaredType, String expression, String expectedMessage) {
        expectBuildError(declaredType, expression, expectedMessage);
    }

    private void expectBuildError(DataType declaredType, String expression, String expectedMessage) {
        try {
            buildSingle(declaredType, expression);
            fail("Expected DagBuildException for " + expression + " as " + declaredType);
        } catch (DagBuildException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(expectedMessage));
        }
    }

    private void expectParseError(String expression, int expectedOffset, String expectedPrefix) {
        try {
            parser.parse(expression);
            fail("Expected ExpressionParseException for " + expression);
        } catch (ExpressionParseException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(expectedPrefix));
            assertTrue(expected.getMessage(), expected.getMessage().contains("at offset " + expectedOffset));
        }
    }

    private static LiteralNode findArrayLiteral(LogicalDag dag) {
        for (LogicalNode node : dag.orderedNodes()) {
            if (node instanceof LiteralNode && node.valueShape() == ValueShape.SEQUENCE) {
                return (LiteralNode) node;
            }
        }
        fail("Expected sequence LiteralNode");
        return null;
    }

    private static String repeatNine(int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append('9');
        }
        return sb.toString();
    }
}
