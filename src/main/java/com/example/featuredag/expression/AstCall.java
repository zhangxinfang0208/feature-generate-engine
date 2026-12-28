package com.example.featuredag.expression;

import com.example.featuredag.internal.Jdk8Compat;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class AstCall implements AstNode {
    private final String functionName;
    private final List<AstNode> arguments;
    private final Map<Integer, String> argumentNames;
    private final int invocationCount;
    private final SourceSpan sourceSpan;

    public AstCall(String functionName, List<AstNode> arguments, SourceSpan sourceSpan) {
        this(functionName, arguments, Jdk8Compat.<Integer, String>mapOf(), 1, sourceSpan);
    }

    public AstCall(
            String functionName,
            List<AstNode> arguments,
            int invocationCount,
            SourceSpan sourceSpan) {
        this(functionName, arguments, Jdk8Compat.<Integer, String>mapOf(), invocationCount, sourceSpan);
    }

    public AstCall(
            String functionName,
            List<AstNode> arguments,
            Map<Integer, String> argumentNames,
            int invocationCount,
            SourceSpan sourceSpan) {
        Objects.requireNonNull(functionName, "functionName");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(argumentNames, "argumentNames");
        Objects.requireNonNull(sourceSpan, "sourceSpan");
        if (invocationCount < 1) {
            throw new IllegalArgumentException("invocationCount must be positive");
        }
        arguments = Jdk8Compat.copyOfList(arguments);
        argumentNames = Jdk8Compat.copyOfMap(argumentNames);
        for (Map.Entry<Integer, String> entry : argumentNames.entrySet()) {
            int argumentIndex = entry.getKey();
            if (argumentIndex < 0 || argumentIndex >= arguments.size()) {
                throw new IllegalArgumentException(
                        "Named argument index out of range: " + argumentIndex);
            }
            if (entry.getValue() == null || Jdk8Compat.isBlank(entry.getValue())) {
                throw new IllegalArgumentException("Named argument must not be blank");
            }
        }
        this.functionName = functionName;
        this.arguments = arguments;
        this.argumentNames = argumentNames;
        this.invocationCount = invocationCount;
        this.sourceSpan = sourceSpan;
    }

    public String functionName() {
        return functionName;
    }

    public List<AstNode> arguments() {
        return arguments;
    }

    public Map<Integer, String> argumentNames() {
        return argumentNames;
    }

    public int invocationCount() {
        return invocationCount;
    }

    @Override
    public SourceSpan sourceSpan() {
        return sourceSpan;
    }

    public String argumentName(int argumentIndex) {
        return argumentNames.get(argumentIndex);
    }

    public boolean hasNamedArguments() {
        return !argumentNames.isEmpty();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AstCall)) return false;
        AstCall that = (AstCall) o;
        return invocationCount == that.invocationCount
                && Objects.equals(functionName, that.functionName)
                && Objects.equals(arguments, that.arguments)
                && Objects.equals(argumentNames, that.argumentNames)
                && Objects.equals(sourceSpan, that.sourceSpan);
    }

    @Override
    public int hashCode() {
        return Objects.hash(functionName, arguments, argumentNames, invocationCount, sourceSpan);
    }

    @Override
    public String toString() {
        return "AstCall[functionName=" + functionName
                + ", arguments=" + arguments
                + ", argumentNames=" + argumentNames
                + ", invocationCount=" + invocationCount
                + ", sourceSpan=" + sourceSpan + "]";
    }
}
