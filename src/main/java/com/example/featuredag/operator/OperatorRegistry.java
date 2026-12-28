package com.example.featuredag.operator;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.builtin.InitialBusinessOperators;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 算子定义注册表，同时服务于逻辑推断、单值执行与批量执行。
 *
 * <p>注册表只负责装配、查找、参数数量校验和执行内核路由；每个标准算子的元数据、
 * 推断与求值实现位于 {@code operator.builtin} 包中的独立 Java 类。
 */
public final class OperatorRegistry {
    private final boolean standalonePositionReuseEnabled;
    private final Map<String, OperatorDefinition> definitions = new ConcurrentHashMap<String, OperatorDefinition>();
    private final Map<String, BatchOperatorKernel> batchKernels = new ConcurrentHashMap<String, BatchOperatorKernel>();
    private final Map<String, BatchOperatorKernel> scalarBatchAdapters = new ConcurrentHashMap<String, BatchOperatorKernel>();

    public OperatorRegistry() {
        this(false);
    }

    private OperatorRegistry(boolean standalonePositionReuseEnabled) {
        this.standalonePositionReuseEnabled = standalonePositionReuseEnabled;
    }

    public OperatorRegistry register(OperatorDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        validateParameterNames(definition);
        OperatorDefinition previous = definitions.putIfAbsent(definition.name(), definition);
        if (previous != null) {
            throw new IllegalArgumentException("Operator already registered: " + definition.name());
        }
        BatchOperatorKernel scalarAdapter = new SingleLoopBatchOperatorKernel(
                definition, standalonePositionReuseEnabled);
        scalarBatchAdapters.put(definition.name(), scalarAdapter);
        BatchOperatorKernel batch = definition instanceof BatchOperatorKernel
                ? (BatchOperatorKernel) definition : scalarAdapter;
        if (standalonePositionReuseEnabled && batch instanceof PositionBatchKernel
                && batch.batchKernelKind() == BatchKernelKind.NATIVE && BatchPositionReuse.supportsReuse(definition)) {
            final PositionBatchKernel nativeKernel = (PositionBatchKernel) batch;
            batch = (RecoverableBatchOperatorKernel) call -> nativeKernel.evaluateBatch(call, true);
        }
        batchKernels.put(definition.name(), batch);
        return this;
    }

    public OperatorDefinition require(String name) {
        OperatorDefinition definition = definitions.get(name);
        if (definition == null) {
            throw new IllegalArgumentException("Unknown operator: " + name);
        }
        return definition;
    }

    public Optional<OperatorDefinition> find(String name) {
        return Optional.ofNullable(definitions.get(name));
    }

    public OperatorInference infer(
            String name,
            List<? extends OperatorInputMetadata> inputs) {
        OperatorDefinition definition = require(name);
        validateArity(definition, inputs.size());
        return definition.infer(Jdk8Compat.<OperatorInputMetadata>copyOfList(inputs));
    }

    public Object evaluate(String name, List<Object> arguments) {
        OperatorEvaluationResult result = evaluateRecovering(name, arguments);
        if (result.failed()) {
            throw result.failure();
        }
        return result.value();
    }

    public OperatorEvaluationResult evaluateRecovering(String name, List<Object> arguments) {
        OperatorDefinition definition = require(name);
        validateArity(definition, arguments.size());
        return evaluateSingle(definition, arguments);
    }

    private static OperatorEvaluationResult evaluateSingle(OperatorDefinition definition, List<Object> arguments) {
        try {
            return OperatorEvaluationResult.success(definition.evaluate(arguments));
        } catch (RuntimeException failure) {
            return OperatorEvaluationResult.failure(failure);
        }
    }

    public BatchOperatorResult evaluateBatch(String name, BatchOperatorCall call) {
        return evaluateBatch(name, call, batchKernelKind(name));
    }

    public BatchOperatorResult evaluateBatch(
            String name,
            BatchOperatorCall call,
            BatchKernelKind plannedKind) {
        BatchOperatorResult result = evaluateBatchRecovering(name, call, plannedKind);
        if (result.hasFailures()) {
            Map.Entry<Integer, RuntimeException> firstFailure = result.rowFailures().entrySet().stream()
                    .min(Map.Entry.<Integer, RuntimeException>comparingByKey())
                    .orElseThrow(NoSuchElementException::new);
            throw new BatchOperatorEvaluationException(firstFailure.getKey(), firstFailure.getValue());
        }
        return result;
    }

    public BatchOperatorResult evaluateBatchRecovering(String name, BatchOperatorCall call) {
        return evaluateBatchRecovering(name, call, batchKernelKind(name));
    }

    public BatchOperatorResult evaluateBatchRecovering(
            String name,
            BatchOperatorCall call,
            BatchKernelKind plannedKind) {
        Objects.requireNonNull(call, "call");
        Objects.requireNonNull(plannedKind, "plannedKind");
        OperatorDefinition definition = require(name);
        validateArity(definition, call.arguments().size());
        return evaluateChecked(name, resolveBatch(definition, plannedKind), call);
    }

    private BatchOperatorKernel resolveBatch(OperatorDefinition definition, BatchKernelKind plannedKind) {
        BatchOperatorKernel registered = batchKernel(definition.name());
        if (plannedKind == BatchKernelKind.SCALAR_ADAPTER) {
            return scalarBatchAdapter(definition.name());
        }
        if (registered.batchKernelKind() != BatchKernelKind.NATIVE) {
            throw new IllegalStateException(
                    "Physical plan requires native Batch kernel for operator " + definition.name());
        }
        return registered;
    }

    private static BatchOperatorResult evaluateChecked(String name, BatchOperatorKernel kernel,
            BatchOperatorCall call) {
        BatchOperatorResult result = kernel.evaluateBatch(call);
        if (result.values().size() != call.rowCount()) {
            throw new IllegalStateException(
                    "Batch operator " + name + " returned " + result.values().size()
                            + " rows, expected " + call.rowCount());
        }
        return result;
    }

    /** C10：只绑定已选定的内核，不重选批策略。行数和错误隔离仍在每次求值时检查。 */
    public BoundKernels bind(String singleId, String batchId, int arity, BatchKernelKind plannedKind) {
        OperatorDefinition single = require(singleId);
        OperatorDefinition batch = require(batchId);
        validateArity(single, arity);
        validateArity(batch, arity);
        return new BoundKernels(single, batchId, resolveBatch(batch, Objects.requireNonNull(plannedKind)), arity);
    }

    public static final class BoundKernels {
        private final OperatorDefinition single;
        private final String batchId;
        private final BatchOperatorKernel batch;
        private final int arity;

        private BoundKernels(OperatorDefinition single, String batchId, BatchOperatorKernel batch, int arity) {
            this.single = single;
            this.batchId = batchId;
            this.batch = batch;
            this.arity = arity;
        }

        public OperatorEvaluationResult evaluateRecovering(List<Object> arguments) {
            checkArity(arguments.size());
            return evaluateSingle(single, arguments);
        }

        public BatchOperatorResult evaluateBatchRecovering(BatchOperatorCall call) {
            checkArity(call.arguments().size());
            return evaluateChecked(batchId, batch, call);
        }

        private void checkArity(int actual) {
            if (actual != arity) {
                throw new IllegalArgumentException("Bound kernel expects " + arity + " arguments, got " + actual);
            }
        }
    }

    public BatchKernelKind batchKernelKind(String name) {
        require(name);
        return batchKernel(name).batchKernelKind();
    }

    public BatchKernelKind recoveringBatchKernelKind(String name) {
        require(name);
        BatchOperatorKernel registered = batchKernel(name);
        return registered.batchKernelKind() == BatchKernelKind.NATIVE
                && registered instanceof RecoverableBatchOperatorKernel
                ? BatchKernelKind.NATIVE
                : BatchKernelKind.SCALAR_ADAPTER;
    }

    public <T extends OperatorSemantic> Optional<T> semantic(
            String operatorName,
            Class<T> semanticType) {
        Objects.requireNonNull(semanticType, "semanticType");
        OperatorDefinition definition = definitions.get(operatorName);
        if (definition == null) return Optional.<T>empty();
        return definition.semantics().stream()
                .filter(semanticType::isInstance)
                .map(semanticType::cast)
                .findFirst();
    }

    public static OperatorRegistry standard() {
        return standard(false);
    }

    public static OperatorRegistry standard(boolean standalonePositionReuseEnabled) {
        OperatorRegistry registry = new OperatorRegistry(standalonePositionReuseEnabled);
        for (OperatorDefinition definition : InitialBusinessOperators.definitions()) {
            registry.register(definition);
        }
        return registry;
    }

    private BatchOperatorKernel batchKernel(String name) {
        BatchOperatorKernel kernel = batchKernels.get(name);
        if (kernel == null) {
            throw new IllegalStateException("Missing batch kernel for operator: " + name);
        }
        return kernel;
    }

    private BatchOperatorKernel scalarBatchAdapter(String name) {
        BatchOperatorKernel kernel = scalarBatchAdapters.get(name);
        if (kernel == null) {
            throw new IllegalStateException("Missing scalar Batch adapter for operator: " + name);
        }
        return kernel;
    }

    private static void validateArity(OperatorDefinition definition, int count) {
        if (count < definition.minArguments() || count > definition.maxArguments()) {
            throw new IllegalArgumentException(
                    "Operator " + definition.name() + " expects " + definition.minArguments()
                            + ".." + definition.maxArguments() + " arguments, got " + count);
        }
    }

    private static void validateParameterNames(OperatorDefinition definition) {
        List<String> parameterNames = Objects.requireNonNull(
                definition.parameterNames(),
                "parameterNames for operator " + definition.name());
        if (parameterNames.isEmpty()) return;
        if (parameterNames.size() != definition.maxArguments()) {
            throw new IllegalArgumentException(
                    "Operator " + definition.name() + " declares " + parameterNames.size()
                            + " parameter names but maxArguments is " + definition.maxArguments());
        }
        HashSet<String> uniqueNames = new HashSet<String>();
        for (String parameterName : parameterNames) {
            if (parameterName == null || Jdk8Compat.isBlank(parameterName)) {
                throw new IllegalArgumentException(
                        "Operator " + definition.name() + " has a blank parameter name");
            }
            if (!uniqueNames.add(parameterName)) {
                throw new IllegalArgumentException(
                        "Operator " + definition.name()
                                + " has duplicate parameter name: " + parameterName);
            }
        }
    }
}
