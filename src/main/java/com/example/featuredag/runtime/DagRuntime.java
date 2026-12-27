package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.BatchColumn;
import com.example.featuredag.operator.BatchDomain;
import com.example.featuredag.operator.BatchKernelKind;
import com.example.featuredag.operator.BatchLayout;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorEvaluationException;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.ListBatchColumn;
import com.example.featuredag.operator.OperatorEvaluationResult;
import com.example.featuredag.operator.OperatorRegistry;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.physical.ExecutorType;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.OperatorInvocationPolicy;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.PhysicalPlan;
import com.example.featuredag.physical.SequenceViewInputMode;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * 运行时只消费已确定的物理计划：按拓扑序读取输入槽并写入唯一输出槽（C9），
 * 执行阶段、模式、缓存策略及专用执行器均由物理层给定，运行时不再临时决策（C10）。
 */
public final class DagRuntime {
    private final boolean propagateMissingInputs;
    private final OperatorRegistry operatorRegistry;
    private final PhysicalExecutorRegistry executorRegistry;

    public DagRuntime(OperatorRegistry operatorRegistry) {
        this(
                operatorRegistry,
                PhysicalExecutorRegistry.standard(SequenceIndexRegistry.standard()));
    }

    public DagRuntime(
            OperatorRegistry operatorRegistry,
            PhysicalExecutorRegistry executorRegistry) {
        this(operatorRegistry, executorRegistry, false);
    }

    public DagRuntime(OperatorRegistry operatorRegistry, PhysicalExecutorRegistry executorRegistry,
            boolean propagateMissingInputs) {
        this.propagateMissingInputs = propagateMissingInputs;
        this.operatorRegistry = Objects.requireNonNull(operatorRegistry, "operatorRegistry");
        this.executorRegistry = Objects.requireNonNull(executorRegistry, "executorRegistry");
    }

    /** C9/C10：在初始化阶段解析槽位和执行器，只绑定当前引擎的不可变在线计划。 */
    public BoundOnlinePlan bindOnline(PhysicalPlan plan) {
        return new BoundOnlinePlan(plan);
    }

    private static final class BoundNode {
        private final int output;
        private final int[] inputs;
        private final PhysicalExecutor executor;
        private final OperatorRegistry.BoundKernels kernels;
        private final BatchKernelKind kind;
        private final SequenceViewInputMode sequenceMode;

        public BoundNode(
                int output,
                int[] inputs,
                PhysicalExecutor executor,
                OperatorRegistry.BoundKernels kernels,
                BatchKernelKind kind,
                SequenceViewInputMode sequenceMode) {
            this.output = output;
            this.inputs = inputs;
            this.executor = executor;
            this.kernels = kernels;
            this.kind = kind;
            this.sequenceMode = sequenceMode;
        }

        public int output() { return output; }
        public int[] inputs() { return inputs; }
        public PhysicalExecutor executor() { return executor; }
        public OperatorRegistry.BoundKernels kernels() { return kernels; }
        public BatchKernelKind kind() { return kind; }
        public SequenceViewInputMode sequenceMode() { return sequenceMode; }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof BoundNode)) return false;
            BoundNode other = (BoundNode) obj;
            return output == other.output
                    && Objects.equals(inputs, other.inputs)
                    && Objects.equals(executor, other.executor)
                    && Objects.equals(kernels, other.kernels)
                    && kind == other.kind
                    && sequenceMode == other.sequenceMode;
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(output);
            result = 31 * result + Objects.hashCode(inputs);
            result = 31 * result + Objects.hashCode(executor);
            result = 31 * result + Objects.hashCode(kernels);
            result = 31 * result + Objects.hashCode(kind);
            result = 31 * result + Objects.hashCode(sequenceMode);
            return result;
        }

        @Override
        public String toString() {
            return "BoundNode[output=" + output
                    + ", inputs=" + inputs
                    + ", executor=" + executor
                    + ", kernels=" + kernels
                    + ", kind=" + kind
                    + ", sequenceMode=" + sequenceMode + "]";
        }
    }

    public final class BoundOnlinePlan {
        private final PhysicalPlan plan;
        private final Map<String, Integer> indexes;
        private final BoundNode[] nodes;

        private BoundOnlinePlan(PhysicalPlan plan) {
            if (plan.environment() != ExecutionEnvironment.ONLINE) {
                throw new IllegalArgumentException("Expected an online plan");
            }
            this.plan = plan;
            executorRegistry.validate(plan);
            validateExecutionStages(plan);
            nodes = new BoundNode[plan.nodes().size()];
            Map<String, Integer> outputs = Jdk8Compat.<String, Integer>newLinkedHashMap(nodes.length);
            for (int i = 0; i < nodes.length; i++) {
                PhysicalNode node = plan.nodes().get(i);
                int[] inputs = new int[node.inputSlots().size()];
                for (int j = 0; j < inputs.length; j++) {
                    String slot = node.inputSlots().get(j);
                    Integer index = outputs.get(slot);
                    if (index == null) throw new IllegalArgumentException("Input slot not available: " + slot);
                    inputs[j] = index;
                }
                if (outputs.putIfAbsent(node.outputSlot(), i) != null) {
                    throw new IllegalArgumentException("Duplicate output slot: " + node.outputSlot());
                }
                nodes[i] = bindNode(node, i, inputs);
            }
            for (String slot : plan.outputFeatureSlots().values()) {
                if (!outputs.containsKey(slot)) throw new IllegalArgumentException("Missing root slot: " + slot);
            }
            indexes = Collections.unmodifiableMap(outputs);
        }

        public ExecutionResult execute(ExecutionContext context) {
            return DagRuntime.this.execute(plan, context, true, this);
        }
    }

    private BoundNode bindNode(PhysicalNode node, int output, int[] inputs) {
        if (node.executorType() == ExecutorType.GENERIC_OPERATOR) {
            Map<String, Object> config = node.executorConfig();
            String name = String.valueOf(config.get("operatorName"));
            BatchKernelKind kind = plannedBatchKernelKind(node);
            OperatorRegistry.BoundKernels kernels = operatorRegistry.bind(
                    String.valueOf(config.getOrDefault("singleKernelId", name)),
                    String.valueOf(config.getOrDefault("batchKernelId", name)), inputs.length, kind);
            return new BoundNode(output, inputs, null, kernels, kind, sequenceViewInputMode(node));
        }
        PhysicalExecutor executor = node.executorType() == ExecutorType.SPECIALIZED
                ? executorRegistry.require(node.executorId()) : null;
        return new BoundNode(output, inputs, executor, null, null, null);
    }

    public ExecutionResult execute(PhysicalPlan plan, ExecutionContext context) {
        return execute(plan, context, true);
    }

    /** retainIntermediateValues=false 仅用于无需值追踪的执行；公共低层默认保留。 */
    public ExecutionResult execute(PhysicalPlan plan, ExecutionContext context, boolean retainIntermediateValues) {
        return execute(plan, context, retainIntermediateValues, null);
    }

    private ExecutionResult execute(PhysicalPlan plan, ExecutionContext context,
            boolean retainIntermediateValues, BoundOnlinePlan bound) {
        if (plan.environment() != context.environment()) {
            throw new IllegalArgumentException(
                    "Plan environment " + plan.environment() + " does not match context " + context.environment());
        }
        int nodes = plan.nodes().size();
        if (bound == null) {
            executorRegistry.validate(plan);
            validateExecutionStages(plan);
            context.prepareStorage(nodes, retainIntermediateValues ? nodes : plan.peakLiveSlots());
        } else {
            context.prepareIndexedStorage(bound.indexes);
        }
        // C9：按物理拓扑序逐节点执行，每个节点只写入计划分配的唯一输出槽（slot:N）。
        for (int index = 0; index < plan.nodes().size(); index++) {
            executeNode(plan.nodes().get(index), context, bound == null ? null : bound.nodes[index]);
            if (!retainIntermediateValues) {
                for (PhysicalPlan.SlotRelease release : plan.releasesAfterNode(index)) {
                    context.releaseIntermediate(release.slot(), release.physicalNodeId());
                }
            }
        }
        Map<String, ValueHandle> outputs = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : plan.outputFeatureSlots().entrySet()) {
            ValueHandle value = context.result(entry.getValue());
            if (value == null) {
                throw new IllegalStateException("Output slot not produced: " + entry.getValue());
            }
            outputs.put(entry.getKey(), value);
        }
        // C9：输出特征只从物理计划声明的一一对应根槽位收集。
        return new ExecutionResult(
                outputs, context.nodeStates(), context.runtimeCache().snapshot());
    }

    private void executeNode(PhysicalNode node, ExecutionContext context, BoundNode bound) {
        RuntimeNodeState state = context.state(node.physicalNodeId());
        state.markRunning();
        long start = System.nanoTime();
        try {
            MissingRows missing = null;
            if (propagateMissingInputs && context.hasMissingSlots() && !node.inputSlots().isEmpty()) {
                missing = inheritedMissing(node, context);
                context.setMissingRows(node.outputSlot(), missing);
            }
            ValueHandle result;
            if (missing == MissingRows.ALL && (node.executorType() == ExecutorType.GENERIC_OPERATOR
                    || node.executorType() == ExecutorType.SPECIALIZED)) {
                result = missingValue(node, context);
            } else {
                switch (node.executorType()) {
                    case SOURCE_BINDING:
                        result = propagateMissingInputs
                                ? bindNullableSource(node, context) : executeSource(node, context);
                        break;
                    case LITERAL:
                        result = wrap(
                                node.executorConfig().get("value"),
                                node.logicalValueShape(),
                                context.executionId());
                        break;
                    case FEATURE_OUTPUT:
                        result = executeFeatureOutput(node, context, state, bound);
                        break;
                    case GENERIC_OPERATOR:
                        result = executeGenericOperator(node, context, state, bound);
                        break;
                    case SPECIALIZED:
                        state.recordOperatorInvocation(
                                OperatorInvocationKind.SPECIALIZED, null, 0);
                        PhysicalExecutor executor = bound == null
                                ? executorRegistry.require(node.executorId()) : bound.executor();
                        result = executor.execute(node, context, state);
                        break;
                    default:
                        throw new IllegalStateException("Unsupported executor type: " + node.executorType());
                }
            }
            context.storeResult(node.outputSlot(), bound == null ? -1 : bound.output(), result);
            state.markSuccess(result, System.nanoTime() - start);
        } catch (RuntimeException error) {
            state.markFailure(error, System.nanoTime() - start);
            throw error;
        }
    }

    private static int domainSize(PhysicalNode node, ExecutionContext context) {
        if (context.isOfflineBatch()) return context.offlineBatchSize();
        if (node.executionStage() == ExecutionStage.CANDIDATE_BATCH) return context.candidateCount();
        return context.isOnlineBatch() ? context.onlineGroupCount() : 1;
    }

    private static MissingRows inheritedMissing(PhysicalNode node, ExecutionContext context) {
        int size = domainSize(node, context);
        if (size == 0) return null;
        MissingRows merged = null;
        for (String slot : node.inputSlots()) {
            MissingRows input = context.missingRows(slot);
            if (input == null) continue;
            if (context.isOnlineBatch() && node.executionStage() == ExecutionStage.CANDIDATE_BATCH
                    && context.requireSlot(slot) instanceof RequestBatchValue) {
                input = input.broadcastGroups(context);
            }
            merged = MissingRows.union(merged, input, size);
            if (merged == MissingRows.ALL) break;
        }
        return merged;
    }

    private static ValueHandle missingValue(PhysicalNode node, ExecutionContext context) {
        return domainValue(node, context, Collections.<Object>nCopies(domainSize(node, context), null));
    }

    private static ValueHandle domainValue(PhysicalNode node, ExecutionContext context, List<Object> values) {
        ValueShape shape = node.logicalValueShape();
        if (context.isOfflineBatch()) return OfflineBatchValue.owned(values, shape);
        if (node.executionStage() == ExecutionStage.CANDIDATE_BATCH) {
            return context.isOnlineBatch() ? CandidateBatchValue.owned(values, shape) : CandidateVectorValue.owned(values);
        }
        if (context.isOnlineBatch()) return RequestBatchValue.owned(values, shape);
        return wrapSource(Jdk8Compat.first(values), shape, context);
    }

    /** C9/C10：只在首次缺失时分配位图；共享单值直接记录 ALL。 */
    private static ValueHandle bindNullableSource(PhysicalNode node, ExecutionContext context) {
        String name = (String) node.executorConfig().get("sourceBinding");
        if (node.executionStage() == ExecutionStage.CANDIDATE_BATCH && context.hasCandidateColumns()) {
            return bindNullableCandidateColumn(node.outputSlot(), name, context);
        }
        List<Map<String, Object>> rows;
        if (context.isOfflineBatch()) rows = context.offlineRows();
        else if (node.executionStage() == ExecutionStage.CANDIDATE_BATCH) rows = context.candidates();
        else if (context.isOnlineBatch()) rows = context.onlineSharedGroups();
        else {
            Object value = context.sharedSourceValues().get(name);
            context.setMissingRows(node.outputSlot(), value == null ? MissingRows.ALL : null);
            return wrapSource(value, node.logicalValueShape(), context);
        }
        List<Object> values = new ArrayList<>(rows.size());
        BitSet missing = null;
        for (int index = 0; index < rows.size(); index++) {
            Object value = rows.get(index).get(name);
            if (value == null) {
                if (missing == null) missing = new BitSet();
                missing.set(index);
            }
            values.add(value);
        }
        context.setMissingRows(node.outputSlot(), MissingRows.owned(missing, rows.size()));
        return domainValue(node, context, values);
    }

    /** C10：列式 ITEM 源直接按列标记缺失，避免为每个候选构造行视图。 */
    private static CandidateVectorValue bindNullableCandidateColumn(
            String outputSlot, String name, ExecutionContext context) {
        int size = context.candidateCount();
        List<?> column = context.candidateColumn(name);
        if (column == null) {
            context.setMissingRows(outputSlot, size == 0 ? null : MissingRows.ALL);
            return CandidateVectorValue.owned(Collections.<Object>nCopies(size, null));
        }
        if (column instanceof DecodedCandidateColumn) {
            DecodedCandidateColumn decoded = (DecodedCandidateColumn) column;
            context.setMissingRows(outputSlot, decoded.missingRows());
            return new CandidateVectorValue(decoded);
        }
        BitSet missing = null;
        for (int index = 0; index < size; index++) {
            if (column.get(index) == null) {
                if (missing == null) missing = new BitSet();
                missing.set(index);
            }
        }
        context.setMissingRows(outputSlot, MissingRows.owned(missing, size));
        // 候选向量构造器复制输入列，调用方不会写入原列表。
        @SuppressWarnings("unchecked")
        List<Object> values = (List<Object>) column;
        return new CandidateVectorValue(values);
    }

    /**
     * 源节点取值（运行时）：取值优先级为 候选向量（ONLINE + ITEM 域）→ 共享源值 → 默认值；
     * 候选源值缺失且无默认值时抛错，并定位到具体候选下标。
     */
    private ValueHandle executeSource(PhysicalNode node, ExecutionContext context) {
        String featureName = String.valueOf(node.executorConfig().get("sourceBinding"));
        Object defaultValue = node.executorConfig().get("defaultValue");
        @SuppressWarnings("unchecked")
        List<String> scopes = (List<String>) node.executorConfig().getOrDefault(
                "entityScopes", Jdk8Compat.<String>listOf());
        boolean itemScoped = scopes.contains("ITEM");

        if (context.isOfflineBatch()) {
            // C10：OFFLINE_BATCH 已由物理计划确定；运行时只按批内行号绑定 RAW 值。
            List<Object> values = new ArrayList<>(context.offlineBatchSize());
            for (int index = 0; index < context.offlineRows().size(); index++) {
                Map<String, Object> row = context.offlineRows().get(index);
                Object value = row.get(featureName);
                if (value != null || row.containsKey(featureName)) {
                    values.add(value);
                } else if (defaultValue != null) {
                    values.add(defaultValue);
                } else {
                    throw new IllegalArgumentException(
                            "Missing source feature " + featureName
                                    + " for offline batch row " + index);
                }
            }
            return OfflineBatchValue.owned(values, node.logicalValueShape());
        }

        if (context.isOnlineBatch()) {
            if (itemScoped) {
                // ITEM 域按展平后的候选顺序绑定，结果句柄长度必须等于全批候选数。
                List<Object> values = new ArrayList<>(context.candidateCount());
                for (int candidateIndex = 0;
                        candidateIndex < context.candidates().size();
                        candidateIndex++) {
                    Map<String, Object> candidate = context.candidates().get(candidateIndex);
                    if (candidate.containsKey(featureName)) {
                        values.add(candidate.get(featureName));
                    } else if (defaultValue != null) {
                        values.add(defaultValue);
                    } else {
                        int groupIndex = context.candidateGroupIndex(candidateIndex);
                        throw new IllegalArgumentException(
                                "Missing source feature " + featureName
                                        + " for online batch group " + groupIndex
                                        + " (" + context.onlineGroupExecutionId(groupIndex) + ")"
                                        + ", candidate "
                                        + context.candidateIndexInGroup(candidateIndex));
                    }
                }
                return CandidateBatchValue.owned(values, node.logicalValueShape());
            }
            // USER/SCENE 等非 ITEM 源值每组一份，形成 RequestBatchValue，后续可广播到组内候选。
            List<Object> values = new ArrayList<>(context.onlineGroupCount());
            for (int groupIndex = 0;
                    groupIndex < context.onlineSharedGroups().size();
                    groupIndex++) {
                Map<String, Object> group = context.onlineSharedGroups().get(groupIndex);
                if (group.containsKey(featureName)) {
                    values.add(group.get(featureName));
                } else if (defaultValue != null) {
                    values.add(defaultValue);
                } else {
                    throw new IllegalArgumentException(
                            "Missing source feature " + featureName
                                    + " for online batch group " + groupIndex
                                    + " (" + context.onlineGroupExecutionId(groupIndex) + ")");
                }
            }
            return RequestBatchValue.owned(values, node.logicalValueShape());
        }

        if (context.environment() == com.example.featuredag.physical.ExecutionEnvironment.ONLINE && itemScoped) {
            if (context.hasCandidateColumns()) {
                return bindCandidateColumn(featureName, defaultValue, context);
            }
            List<Object> values = new ArrayList<>(context.candidateCount());
            for (int index = 0; index < context.candidates().size(); index++) {
                Map<String, Object> candidate = context.candidates().get(index);
                if (candidate.containsKey(featureName)) {
                    values.add(candidate.get(featureName));
                } else if (defaultValue != null) {
                    values.add(defaultValue);
                } else {
                    throw new IllegalArgumentException(
                            "Missing source feature " + featureName + " for candidate " + index);
                }
            }
            return CandidateVectorValue.owned(values);
        }
        if (context.sharedSourceValues().containsKey(featureName)) {
            return wrapSource(
                    context.sharedSourceValues().get(featureName),
                    node.logicalValueShape(),
                    context);
        }
        if (defaultValue == null) {
            throw new IllegalArgumentException("Missing source feature: " + featureName);
        }
        return wrapSource(defaultValue, node.logicalValueShape(), context);
    }

    /** C6/C10：列式源直接绑定候选向量；缺失单元沿用行式源默认值语义。 */
    private static CandidateVectorValue bindCandidateColumn(
            String featureName, Object defaultValue, ExecutionContext context) {
        List<?> column = context.candidateColumn(featureName);
        // C6/C10：无缺失的已解码列无需重复扫描。缺失时沿用默认值与候选下标报错规则。
        if (column instanceof DecodedCandidateColumn) {
            DecodedCandidateColumn decoded = (DecodedCandidateColumn) column;
            if (decoded.missingRows() == null) {
                return new CandidateVectorValue(decoded);
            }
        }
        List<Object> filled = null;
        for (int index = 0; index < context.candidateCount(); index++) {
            if (column != null && column.get(index) != null) continue;
            if (defaultValue == null) {
                throw new IllegalArgumentException(
                        "Missing source feature " + featureName + " for candidate " + index);
            }
            if (filled == null) {
                filled = column == null
                        ? new ArrayList<Object>(Collections.<Object>nCopies(context.candidateCount(), defaultValue))
                        : new ArrayList<Object>(column);
            }
            filled.set(index, defaultValue);
        }
        if (filled != null) return CandidateVectorValue.owned(filled);
        // 普通外部列按原有边界复制，防止低层调用方修改已返回的候选向量。
        @SuppressWarnings("unchecked")
        List<Object> values = column == null ? Jdk8Compat.<Object>listOf() : (List<Object>) column;
        return new CandidateVectorValue(values);
    }

    /** 通用算子执行（运行时）：从输入槽取出已算好的值句柄，交给算子注册表求值。 */
    private ValueHandle executeGenericOperator(
            PhysicalNode node,
            ExecutionContext context,
            RuntimeNodeState state,
            BoundNode bound) {
        String operatorName = String.valueOf(node.executorConfig().get("operatorName"));
        List<ValueHandle> inputHandles = new ArrayList<>(node.inputSlots().size());
        for (int i = 0; i < node.inputSlots().size(); i++) {
            inputHandles.add(requireInput(node, context, bound, i));
        }
        return vectorizedApply(
                node, operatorName, inputHandles, context, state, node.logicalValueShape(), bound);
    }

    /**
     * 向量化求值（运行时）：根据值句柄确定单候选、离线行、在线请求组或在线候选域；
     * 在线候选域通过 groupOffsets 广播所属请求组的共享值，普通标量在整个求值域广播。
     */
    private ValueHandle vectorizedApply(
            PhysicalNode node,
            String operatorName,
            List<ValueHandle> inputHandles,
            ExecutionContext context,
            RuntimeNodeState state,
            ValueShape logicalValueShape,
            BoundNode bound) {
        OperatorInvocationPolicy policy = invocationPolicy(node);
        switch (policy) {
            case SINGLE_OR_BATCH_BY_INPUT_DOMAIN:
                return applySingleOrBatchByInputDomain(
                        node,
                        operatorName,
                        inputHandles,
                        context,
                        state,
                        logicalValueShape,
                        bound);
            default:
                throw new IllegalStateException("Unsupported operator invocation policy: " + policy);
        }
    }

    private ValueHandle applySingleOrBatchByInputDomain(
            PhysicalNode node,
            String operatorName,
            List<ValueHandle> inputHandles,
            ExecutionContext context,
            RuntimeNodeState state,
            ValueShape logicalValueShape,
            BoundNode bound) {
        for (ValueHandle inputHandle : inputHandles) {
            if (inputHandle instanceof FailedValueHandle && context.missingRows(node.outputSlot()) == null) {
                FailedValueHandle failed = (FailedValueHandle) inputHandle;
                return new FailedValueHandle(logicalValueShape, failed.failure());
            }
        }
        EvaluationDomain domain = evaluationDomain(inputHandles);
        if (domain == EvaluationDomain.NONE) {
            state.recordOperatorInvocation(OperatorInvocationKind.SINGLE, null, 0);
            SequenceViewInputMode sequenceMode = bound == null ? sequenceViewInputMode(node) : bound.sequenceMode();
            IdentityHashMap<OperatorSequence, Object> materialized = new IdentityHashMap<>();
            List<Object> args = new ArrayList<>(inputHandles.size());
            for (ValueHandle inputHandle : inputHandles) {
                args.add(SequenceViewArgumentAdapter.adapt(
                        inputHandle.raw(), sequenceMode, materialized));
            }
            OperatorEvaluationResult result = bound == null
                    ? operatorRegistry.evaluateRecovering(
                            String.valueOf(node.executorConfig().getOrDefault("singleKernelId", operatorName)), args)
                    : bound.kernels().evaluateRecovering(args);
            if (result.failed()) {
                state.addOperatorFailures(1);
                return new FailedValueHandle(
                        logicalValueShape,
                        EvaluationFailure.single(node.physicalNodeId(), result.failure()));
            }
            return wrap(result.value(), logicalValueShape, context.executionId());
        }
        // C10：批维度来自执行上下文，标量/字面量在批内广播，不在运行时改变执行阶段。
        int size = evaluationSize(domain, context);
        for (ValueHandle handle : inputHandles) {
            validateBatchValueSize(handle, domain, size, context, operatorName);
        }
        BatchKernelKind plannedKind = bound == null ? plannedBatchKernelKind(node) : bound.kind();
        state.recordOperatorInvocation(
                plannedKind == BatchKernelKind.NATIVE
                        ? OperatorInvocationKind.BATCH_NATIVE
                        : OperatorInvocationKind.BATCH_SCALAR_ADAPTER,
                batchDomain(domain),
                0);
        List<Object> result = evaluateBatch(
                node, operatorName, inputHandles, domain, context, state, bound, plannedKind);
        // C9：result 为本次求值独占列表或 Kernel 已冻结的列表；运行时只读共享，避免二次拷贝。
        switch (domain) {
            case SINGLE_CANDIDATE:
                return CandidateVectorValue.owned(result);
            case OFFLINE_ROW:
                return OfflineBatchValue.owned(result, logicalValueShape);
            case ONLINE_REQUEST:
                return RequestBatchValue.owned(result, logicalValueShape);
            case ONLINE_CANDIDATE:
                return CandidateBatchValue.owned(result, logicalValueShape);
            case NONE:
            default:
                throw new IllegalStateException("Missing evaluation domain");
        }
    }

    private static OperatorInvocationPolicy invocationPolicy(PhysicalNode node) {
        Object value = node.executorConfig().getOrDefault(
                "invocationPolicy",
                OperatorInvocationPolicy.SINGLE_OR_BATCH_BY_INPUT_DOMAIN);
        if (value instanceof OperatorInvocationPolicy) return (OperatorInvocationPolicy) value;
        throw new IllegalStateException(
                "Invalid operator invocation policy for " + node.physicalNodeId() + ": " + value);
    }

    private static BatchKernelKind plannedBatchKernelKind(PhysicalNode node) {
        return BatchKernelKind.valueOf(String.valueOf(
                node.executorConfig().getOrDefault(
                        "batchKernelKind", BatchKernelKind.SCALAR_ADAPTER.name())));
    }

    private static SequenceViewInputMode sequenceViewInputMode(PhysicalNode node) {
        Object value = node.executorConfig().getOrDefault(
                "sequenceViewInputMode", SequenceViewInputMode.MATERIALIZE);
        if (value instanceof SequenceViewInputMode) return (SequenceViewInputMode) value;
        try {
            return SequenceViewInputMode.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException error) {
            throw new IllegalStateException(
                    "Invalid sequence view input mode for " + node.physicalNodeId()
                            + ": " + value,
                    error);
        }
    }

    private static BatchDomain batchDomain(EvaluationDomain domain) {
        switch (domain) {
            case SINGLE_CANDIDATE:
            case ONLINE_CANDIDATE:
                return BatchDomain.ONLINE_CANDIDATE;
            case OFFLINE_ROW:
                return BatchDomain.OFFLINE_ROW;
            case ONLINE_REQUEST:
                return BatchDomain.ONLINE_REQUEST;
            case NONE:
            default:
                throw new IllegalArgumentException("Scalar evaluation has no Batch domain");
        }
    }

    /**
     * 通用 Batch 执行（C10）：Single/Batch Kernel ID 已固化在物理节点配置中；
     * 运行时只依据输入值句柄形成批域和虚拟广播列，不做节点融合或算法改写。
     */
    private List<Object> evaluateBatch(
            PhysicalNode node,
            String operatorName,
            List<ValueHandle> inputHandles,
            EvaluationDomain domain,
            ExecutionContext context,
            RuntimeNodeState state,
            BoundNode bound,
            BatchKernelKind plannedKind) {
        int originalSize = evaluationSize(domain, context);
        state.setBatchRowCount(originalSize);
        if (originalSize == 0) return Collections.emptyList();
        // C10：正常批次使用连续行布局；只有继承失败时才构造投影与散射容器。
        int[] healthyRows = null;
        int healthyCount = 0;
        List<Object> merged = null;
        boolean inheritedFailures = false;
        for (ValueHandle inputHandle : inputHandles) {
            if (context.firstBatchFailure(inputHandle) != null
                    || inputHandle.raw() instanceof EvaluationFailure) {
                inheritedFailures = true;
                break;
            }
        }
        // C10：所有批输入已验证成功时，直接使用连续布局；失败时沿用原投影/散射语义。
        MissingRows missing = context.missingRows(node.outputSlot());
        if (inheritedFailures || missing != null) {
            for (int originalRow = 0; originalRow < originalSize; originalRow++) {
                boolean skipMissing = missing != null && missing.contains(originalRow);
                EvaluationFailure inherited = null;
                if (!skipMissing && inheritedFailures) {
                    for (ValueHandle inputHandle : inputHandles) {
                        Object argument = argumentAt(inputHandle, domain, originalRow, context);
                        if (argument instanceof EvaluationFailure) {
                            inherited = (EvaluationFailure) argument;
                            break;
                        }
                    }
                }
                if (!skipMissing && inherited == null) {
                    if (healthyRows != null) healthyRows[healthyCount++] = originalRow;
                } else {
                    if (healthyRows == null) {
                        healthyRows = new int[originalSize];
                        for (int previous = 0; previous < originalRow; previous++) healthyRows[previous] = previous;
                        healthyCount = originalRow;
                        merged = new ArrayList<Object>(Collections.<Object>nCopies(originalSize, null));
                    }
                    if (inherited != null) merged.set(originalRow, inherited);
                }
            }
        }
        if (healthyRows != null && healthyCount == 0) return merged;

        RuntimeBatchLayout layout = new RuntimeBatchLayout(domain, context, healthyRows, healthyCount);
        SequenceViewInputMode sequenceMode = bound == null ? sequenceViewInputMode(node) : bound.sequenceMode();
        // C10：按计划声明的能力直接传列；物化缓存仅在首次访问序列视图时创建，且按组隔离。
        BatchSequenceMaterialization materialization = sequenceMode == SequenceViewInputMode.DIRECT
                ? null : new BatchSequenceMaterialization();
        List<BatchColumn> arguments = new ArrayList<>(inputHandles.size());
        for (ValueHandle handle : inputHandles) {
            BatchColumn input = new InputBatchColumn(handle, layout, context);
            arguments.add(materialization == null ? input
                    : new SequenceAdaptingBatchColumn(input, layout, sequenceMode, materialization));
        }
        BatchOperatorResult result;
        try {
            BatchOperatorCall call = new BatchOperatorCall(layout, arguments);
            result = bound == null
                    ? operatorRegistry.evaluateBatchRecovering(
                            String.valueOf(node.executorConfig().getOrDefault("batchKernelId", operatorName)),
                            call, plannedKind)
                    : bound.kernels().evaluateBatchRecovering(call);
        } catch (BatchOperatorEvaluationException error) {
            int originalRow = layout.originalRowIndex(error.rowIndex());
            throw EvaluationFailure.batchRowException(
                    operatorName, evaluationLocation(domain, originalRow, context), error.getCause());
        } catch (RuntimeException error) {
            throw new IllegalArgumentException(
                    "Operator " + operatorName + " failed for "
                            + batchLocation(domain) + ": " + error.getMessage(),
                    error);
        }
        if (result.positionReuseStats() != null) {
            context.runtimeCache().recordPositions(result.positionReuseStats(), state);
        }
        state.addOperatorFailures(result.rowFailures().size());
        if (merged == null && !result.hasFailures()) {
            // 仅复用明确不可变的内置列；扩展 Kernel 的任意 BatchColumn 仍立即快照，避免别名泄漏。
            if (result.values() instanceof ListBatchColumn) {
                return ((ListBatchColumn) result.values()).values();
            }
            List<Object> values = new ArrayList<>(originalSize);
            for (int row = 0; row < originalSize; row++) values.add(result.values().valueAt(row));
            return values;
        }
        if (merged == null) merged = new ArrayList<Object>(Collections.<Object>nCopies(originalSize, null));
        for (int localRow = 0; localRow < result.values().size(); localRow++) {
            int originalRow = layout.originalRowIndex(localRow);
            RuntimeException error = result.rowFailures().get(localRow);
            merged.set(
                    originalRow,
                    error == null
                            ? result.values().valueAt(localRow)
                            // C10：可恢复行先传播原始失败，走到无 dft 的特征边界时才包装异常。
                            : EvaluationFailure.operatorRow(
                                    node.physicalNodeId(),
                                    evaluationLocation(domain, originalRow, context),
                                    operatorName, error));
        }
        return merged;
    }

    private static String batchLocation(EvaluationDomain domain) {
        switch (domain) {
            case SINGLE_CANDIDATE:
            case ONLINE_CANDIDATE:
                return "candidate batch";
            case OFFLINE_ROW:
                return "offline batch";
            case ONLINE_REQUEST:
                return "online request batch";
            case NONE:
                return "scalar value";
            default:
                throw new IllegalStateException("Unsupported evaluation domain: " + domain);
        }
    }

    private static EvaluationDomain evaluationDomain(List<ValueHandle> handles) {
        // 批域由输入句柄携带；在线请求值可向候选域广播，但离线行、在线候选等域禁止混用（C10）。
        boolean singleCandidate = false;
        boolean offlineRow = false;
        boolean onlineRequest = false;
        boolean onlineCandidate = false;
        for (ValueHandle handle : handles) {
            if (handle instanceof CandidateVectorValue) singleCandidate = true;
            else if (handle instanceof OfflineBatchValue) offlineRow = true;
            else if (handle instanceof RequestBatchValue) onlineRequest = true;
            else if (handle instanceof CandidateBatchValue) onlineCandidate = true;
        }
        int incompatibleDomains = (singleCandidate ? 1 : 0)
                + (offlineRow ? 1 : 0)
                + ((onlineRequest || onlineCandidate) ? 1 : 0);
        if (incompatibleDomains > 1) {
            throw new IllegalStateException("Cannot mix values from different batch domains");
        }
        if (onlineCandidate) return EvaluationDomain.ONLINE_CANDIDATE;
        if (onlineRequest) return EvaluationDomain.ONLINE_REQUEST;
        if (offlineRow) return EvaluationDomain.OFFLINE_ROW;
        if (singleCandidate) return EvaluationDomain.SINGLE_CANDIDATE;
        return EvaluationDomain.NONE;
    }

    private static int evaluationSize(EvaluationDomain domain, ExecutionContext context) {
        // ONLINE 允许零候选：候选域节点执行零次并产出空向量，供公共 API 原样编码。
        switch (domain) {
            case SINGLE_CANDIDATE:
            case ONLINE_CANDIDATE:
                return context.candidateCount();
            case OFFLINE_ROW:
                return context.offlineBatchSize();
            case ONLINE_REQUEST:
                return context.onlineGroupCount();
            case NONE:
                return 1;
            default:
                throw new IllegalStateException("Unsupported evaluation domain: " + domain);
        }
    }

    private static void validateBatchValueSize(
            ValueHandle handle,
            EvaluationDomain domain,
            int evaluationSize,
            ExecutionContext context,
            String operatorName) {
        // 在调用 Kernel 前统一检查列长，避免越界被误报为某个算子的业务异常。
        if (handle instanceof CandidateVectorValue) {
            CandidateVectorValue value = (CandidateVectorValue) handle;
            requireVectorSize(value.size(), evaluationSize, operatorName);
        } else if (handle instanceof OfflineBatchValue) {
            OfflineBatchValue value = (OfflineBatchValue) handle;
            requireVectorSize(value.size(), evaluationSize, operatorName);
        } else if (handle instanceof RequestBatchValue) {
            RequestBatchValue value = (RequestBatchValue) handle;
            requireVectorSize(value.size(), context.onlineGroupCount(), operatorName);
        } else if (handle instanceof CandidateBatchValue) {
            CandidateBatchValue value = (CandidateBatchValue) handle;
            if (domain != EvaluationDomain.ONLINE_CANDIDATE) {
                throw new IllegalStateException(
                        "Candidate batch value requires online candidate evaluation");
            }
            requireVectorSize(value.size(), evaluationSize, operatorName);
        }
    }

    private static Object argumentAt(
            ValueHandle handle,
            EvaluationDomain domain,
            int index,
            ExecutionContext context) {
        if (handle instanceof CandidateVectorValue) return ((CandidateVectorValue) handle).valueAt(index);
        if (handle instanceof OfflineBatchValue) return ((OfflineBatchValue) handle).valueAt(index);
        if (handle instanceof CandidateBatchValue) return ((CandidateBatchValue) handle).valueAt(index);
        if (handle instanceof RequestBatchValue) {
            RequestBatchValue value = (RequestBatchValue) handle;
            // 在线候选批中，共享请求值按 candidate → group 映射广播到所属候选行。
            int groupIndex = domain == EvaluationDomain.ONLINE_CANDIDATE
                    ? context.candidateGroupIndex(index)
                    : index;
            return value.valueAt(groupIndex);
        }
        return handle.raw();
    }

    private static int evaluationGroupIndex(
            EvaluationDomain domain,
            int index,
            ExecutionContext context) {
        // groupIndex 同时参与序列物化复用和错误定位；离线行没有请求组，因此使用 -1。
        switch (domain) {
            case ONLINE_CANDIDATE:
                return context.candidateGroupIndex(index);
            case ONLINE_REQUEST:
                return index;
            case SINGLE_CANDIDATE:
                return 0;
            case OFFLINE_ROW:
            case NONE:
                return -1;
            default:
                throw new IllegalStateException("Unsupported evaluation domain: " + domain);
        }
    }

    private static String evaluationLocation(
            EvaluationDomain domain,
            int index,
            ExecutionContext context) {
        switch (domain) {
            case OFFLINE_ROW:
                return "offline batch row " + index;
            case SINGLE_CANDIDATE:
                return "candidate " + index;
            case ONLINE_REQUEST:
                return "online batch group " + index + " ("
                        + context.onlineGroupExecutionId(index) + ")";
            case ONLINE_CANDIDATE:
                int groupIndex = context.candidateGroupIndex(index);
                return "online batch group " + groupIndex + " ("
                        + context.onlineGroupExecutionId(groupIndex) + "), candidate "
                        + context.candidateIndexInGroup(index);
            case NONE:
                return "scalar value";
            default:
                throw new IllegalStateException("Unsupported evaluation domain: " + domain);
        }
    }

    private static void requireVectorSize(int actual, int expected, String operatorName) {
        if (actual != expected) {
            throw new IllegalStateException(
                    "Operator " + operatorName + " received vector size " + actual
                            + ", expected " + expected);
        }
    }

    private static final class RuntimeBatchLayout implements BatchLayout {
        private final EvaluationDomain evaluationDomain;
        private final ExecutionContext context;
        private final int[] originalRowIndexes;
        private final int rowCount;

        private RuntimeBatchLayout(
                EvaluationDomain evaluationDomain,
                ExecutionContext context,
                int[] originalRowIndexes,
                int projectedCount) {
            if (evaluationDomain == EvaluationDomain.NONE) {
                throw new IllegalArgumentException("Scalar evaluation does not have a Batch layout");
            }
            this.evaluationDomain = evaluationDomain;
            this.context = context;
            int evaluationSize = evaluationSize(evaluationDomain, context);
            if (originalRowIndexes == null) {
                this.originalRowIndexes = null;
                this.rowCount = evaluationSize;
                return;
            }
            // 调用方移交数组所有权；只有前 projectedCount 个位置有效。
            int previous = -1;
            for (int i = 0; i < projectedCount; i++) {
                int originalRow = originalRowIndexes[i];
                if (originalRow < 0 || originalRow >= evaluationSize) {
                    throw new IllegalArgumentException("Invalid projected Batch row: " + originalRow);
                }
                if (originalRow <= previous) {
                    throw new IllegalArgumentException("Projected Batch rows must be strictly ordered");
                }
                previous = originalRow;
            }
            this.originalRowIndexes = originalRowIndexes;
            this.rowCount = projectedCount;
        }

        @Override
        public BatchDomain domain() {
            return batchDomain(evaluationDomain);
        }

        @Override
        public int rowCount() {
            return rowCount;
        }

        @Override
        public int groupIndexAt(int rowIndex) {
            return evaluationGroupIndex(
                    evaluationDomain, originalRowIndex(rowIndex), context);
        }

        @Override
        public int indexInGroupAt(int rowIndex) {
            int originalRow = originalRowIndex(rowIndex);
            switch (evaluationDomain) {
                case SINGLE_CANDIDATE:
                case OFFLINE_ROW:
                    return originalRow;
                case ONLINE_CANDIDATE:
                    return context.candidateIndexInGroup(originalRow);
                case ONLINE_REQUEST:
                    return 0;
                case NONE:
                default:
                    throw new IllegalStateException("Scalar evaluation has no Batch row");
            }
        }

        private int originalRowIndex(int rowIndex) {
            if (rowIndex < 0 || rowIndex >= rowCount) {
                throw new IndexOutOfBoundsException(
                        "Batch row " + rowIndex + " out of bounds for size "
                                + rowCount);
            }
            return originalRowIndexes == null ? rowIndex : originalRowIndexes[rowIndex];
        }
    }

    private static final class InputBatchColumn implements BatchColumn {
        private final ValueHandle handle;
        private final RuntimeBatchLayout layout;
        private final ExecutionContext context;

        private InputBatchColumn(
                ValueHandle handle,
                RuntimeBatchLayout layout,
                ExecutionContext context) {
            this.handle = handle;
            this.layout = layout;
            this.context = context;
        }

        @Override
        public int size() {
            return layout.rowCount();
        }

        @Override
        public int selectionSizeAt(int rowIndex, Object reference) {
            // 句柄已完成绑定或物化。沿用健康行映射和组内广播，不读取序列元素。
            return SequenceList.sharedSelectionSize(valueAt(rowIndex), reference);
        }

        @Override
        public Object valueAt(int rowIndex) {
            return argumentAt(
                    handle,
                    layout.evaluationDomain,
                    layout.originalRowIndex(rowIndex),
                    context);
        }
    }

    private static final class SequenceAdaptingBatchColumn implements BatchColumn {
        private final BatchColumn delegate;
        private final RuntimeBatchLayout layout;
        private final SequenceViewInputMode mode;
        private final BatchSequenceMaterialization materialization;

        private SequenceAdaptingBatchColumn(
                BatchColumn delegate,
                RuntimeBatchLayout layout,
                SequenceViewInputMode mode,
                BatchSequenceMaterialization materialization) {
            this.delegate = delegate;
            this.layout = layout;
            this.mode = mode;
            this.materialization = materialization;
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public Object valueAt(int rowIndex) {
            Object value = delegate.valueAt(rowIndex);
            if (!(value instanceof OperatorSequence)) {
                return value;
            }
            OperatorSequence sequence = (OperatorSequence) value;
            return materialization.adapt(sequence, mode, layout.groupIndexAt(rowIndex));
        }
    }

    /** 单次 Batch 调用内共享；普通标量和 List 输入不分配物化缓存。 */
    private static final class BatchSequenceMaterialization {
        private Map<Integer, IdentityHashMap<OperatorSequence, Object>> materializedByGroup;

        private Object adapt(OperatorSequence sequence, SequenceViewInputMode mode, int groupIndex) {
            if (materializedByGroup == null) materializedByGroup = new LinkedHashMap<>();
            IdentityHashMap<OperatorSequence, Object> groupValues =
                    materializedByGroup.computeIfAbsent(
                            groupIndex, ignored -> new IdentityHashMap<OperatorSequence, Object>());
            return SequenceViewArgumentAdapter.adapt(sequence, mode, groupValues);
        }
    }

    private enum EvaluationDomain {
        NONE,
        SINGLE_CANDIDATE,
        OFFLINE_ROW,
        ONLINE_REQUEST,
        ONLINE_CANDIDATE
    }

    private static ValueHandle requireInput(
            PhysicalNode node, ExecutionContext context, BoundNode bound, int port) {
        String slot = node.inputSlots().get(port);
        if (bound == null) return context.requireSlot(slot);
        ValueHandle value = context.result(slot, bound.inputs()[port]);
        if (value == null) throw new IllegalStateException("Input slot not available: " + slot);
        return value;
    }

    /**
     * 衍生特征边界语义：算子失败、null 或空容器可使用模型 dft；没有 dft 的算子失败
     * 在此转换为可定位的 FeatureEvaluationException。默认值替换先于数值定宽，
     * 确保 BIGINT/DOUBLE 的整数配置值对外得到声明对应的 Long/Double（C6/C10）。
     */
    private ValueHandle executeFeatureOutput(
            PhysicalNode node,
            ExecutionContext context,
            RuntimeNodeState state,
            BoundNode bound) {
        String name = (String) node.executorConfig().get("featureName");
        Object defaultValue = node.executorConfig().get("defaultValue");
        MissingRows missing = context.missingRows(node.outputSlot());
        if (node.inputSlots().size() != 1) {
            throw new IllegalStateException("Feature output must have exactly one input");
        }
        ValueHandle input = requireInput(node, context, bound, 0);
        if (missing != null) {
            defaultValue = node.executorConfig().getOrDefault("missingDefault", defaultValue);
            if (defaultValue == null && Boolean.TRUE.equals(node.executorConfig().get("isRoot"))) {
                int row = missing.first();
                EvaluationDomain domain = evaluationDomain(Jdk8Compat.listOf(input));
                String location = evaluationLocation(domain, row, context);
                throw new FeatureEvaluationException(name, node.physicalNodeId(), location,
                        new IllegalArgumentException("Missing BASE input and no output dft for " + name));
            }
            if (missing == MissingRows.ALL) {
                // C9：整域缺失时不扫描元素；仅根输出需要物化模型默认值。
                if (!Boolean.TRUE.equals(node.executorConfig().get("isRoot"))) return input;
                int size = domainSize(node, context);
                state.setFallbackUsed(true);
                state.addFallbacks(size);
                ValueHandle fallback = normalizeFeatureOutput(node,
                        defaultHandle(defaultValue, node.logicalValueShape(), context.executionId()));
                return domainValue(node, context, Collections.nCopies(size, fallback.raw()));
            }
        }
        ValueHandle value = applyFeatureDefault(input, name, defaultValue, node.logicalValueShape(),
                context.executionId(), state, context, missing, propagateMissingInputs);
        return normalizeFeatureOutput(node, value);
    }

    private static ValueHandle normalizeFeatureOutput(PhysicalNode node, ValueHandle value) {
        value = normalizeIntegralFeatureOutput(
                value,
                node.executorConfig().get("widenIntegralToBigint"),
                DagRuntime::widenIntegralToBigint);
        return normalizeIntegralFeatureOutput(
                value,
                node.executorConfig().get("widenIntegralToDouble"),
                DagRuntime::widenIntegralToDouble);
    }

    private static ValueHandle applyFeatureDefault(
            ValueHandle handle,
            String featureName,
            Object defaultValue,
            ValueShape logicalValueShape,
            String alignmentId,
            RuntimeNodeState state,
            ExecutionContext context, MissingRows missing, boolean preserveEmptySequences) {
        if (handle instanceof FailedValueHandle) {
            EvaluationFailure failure = ((FailedValueHandle) handle).failure();
            if (defaultValue == null) {
                throw failure.toFeatureException(featureName);
            }
            state.setFallbackUsed(true);
            state.addFallbacks(1);
            return defaultHandle(defaultValue, logicalValueShape, alignmentId);
        }
        EvaluationFailure batchFailure = context.firstBatchFailure(handle);
        if (batchFailure != null && defaultValue == null) {
            throw batchFailure.toFeatureException(featureName);
        }
        if (defaultValue == null) return handle;

        Objects.requireNonNull(handle, "handle");
        DefaultApplication application;
        if (handle instanceof ScalarValue) {
            ScalarValue scalar = (ScalarValue) handle;
            application = missing != null || isEmptyFeatureValue(scalar.value())
                    ? new DefaultApplication(
                            defaultHandle(defaultValue, logicalValueShape, alignmentId), 1)
                    : new DefaultApplication(handle, 0);
        } else if (handle instanceof ListSequenceValue) {
            ListSequenceValue sequence = (ListSequenceValue) handle;
            application = missing != null || (!preserveEmptySequences && sequence.size() == 0)
                    ? new DefaultApplication(
                            defaultHandle(
                                    defaultValue,
                                    ValueShape.SEQUENCE,
                                    sequence.alignmentId()),
                            1)
                    : new DefaultApplication(handle, 0);
        } else if (handle instanceof SequenceValue) {
            SequenceValue sequence = (SequenceValue) handle;
            application = missing != null || (!preserveEmptySequences && sequence.size() == 0)
                    ? new DefaultApplication(
                            defaultHandle(defaultValue, ValueShape.SEQUENCE, alignmentId), 1)
                    : new DefaultApplication(handle, 0);
        } else if (handle instanceof CandidateVectorValue) {
            CandidateVectorValue vector = (CandidateVectorValue) handle;
            ElementReplacement replaced = replaceEmptyElements(
                    vector.values(), defaultValue, logicalValueShape, missing, preserveEmptySequences);
            if (replaced.replacementCount() == 0) {
                application = new DefaultApplication(handle, 0);
            } else {
                @SuppressWarnings("unchecked")
                List<Object> objectValues = (List<Object>) replaced.values();
                application = new DefaultApplication(
                        CandidateVectorValue.owned(objectValues),
                        replaced.replacementCount());
            }
        } else if (handle instanceof OfflineBatchValue) {
            OfflineBatchValue batch = (OfflineBatchValue) handle;
            ElementReplacement replaced = replaceEmptyElements(
                    batch.values(), defaultValue, batch.elementShape(), missing, preserveEmptySequences);
            if (replaced.replacementCount() == 0) {
                application = new DefaultApplication(handle, 0);
            } else {
                @SuppressWarnings("unchecked")
                List<Object> objectValues = (List<Object>) replaced.values();
                application = new DefaultApplication(
                        OfflineBatchValue.owned(objectValues, batch.elementShape()),
                        replaced.replacementCount());
            }
        } else if (handle instanceof RequestBatchValue) {
            RequestBatchValue batch = (RequestBatchValue) handle;
            ElementReplacement replaced = replaceEmptyElements(
                    batch.values(), defaultValue, batch.elementShape(), missing, preserveEmptySequences);
            if (replaced.replacementCount() == 0) {
                application = new DefaultApplication(handle, 0);
            } else {
                @SuppressWarnings("unchecked")
                List<Object> objectValues = (List<Object>) replaced.values();
                application = new DefaultApplication(
                        RequestBatchValue.owned(objectValues, batch.elementShape()),
                        replaced.replacementCount());
            }
        } else if (handle instanceof CandidateBatchValue) {
            CandidateBatchValue batch = (CandidateBatchValue) handle;
            ElementReplacement replaced = replaceEmptyElements(
                    batch.values(), defaultValue, batch.elementShape(), missing, preserveEmptySequences);
            if (replaced.replacementCount() == 0) {
                application = new DefaultApplication(handle, 0);
            } else {
                @SuppressWarnings("unchecked")
                List<Object> objectValues = (List<Object>) replaced.values();
                application = new DefaultApplication(
                        CandidateBatchValue.owned(objectValues, batch.elementShape()),
                        replaced.replacementCount());
            }
        } else {
            application = new DefaultApplication(handle, 0);
        }
        if (application.replacementCount() > 0) {
            state.setFallbackUsed(true);
            state.addFallbacks(application.replacementCount());
        }
        return application.handle();
    }

    /** Copy-on-write：批/候选中没有空元素时保持原容器引用。 */
    private static ElementReplacement replaceEmptyElements(
            List<?> values,
            Object defaultValue,
            ValueShape elementShape, MissingRows missing, boolean preserveEmptySequences) {
        List<Object> replaced = null;
        Object replacement = null;
        int replacementCount = 0;
        for (int index = 0; index < values.size(); index++) {
            Object value = values.get(index);
            boolean empty = (missing != null && missing.contains(index)) || value instanceof EvaluationFailure
                    || value == null || ((!preserveEmptySequences || elementShape != ValueShape.SEQUENCE)
                            && isEmptyFeatureValue(value));
            if (empty && replacement == null) {
                replacement = defaultRawValue(defaultValue, elementShape);
            }
            if (empty) replacementCount++;
            Object normalized = empty ? replacement : value;
            if (replaced == null && empty) {
                replaced = new ArrayList<>(values.size());
                for (int prefix = 0; prefix < index; prefix++) {
                    replaced.add(values.get(prefix));
                }
            }
            if (replaced != null) replaced.add(normalized);
        }
        if (replaced == null) return new ElementReplacement(values, 0);
        return new ElementReplacement(
                Collections.unmodifiableList(replaced), replacementCount);
    }

    private static final class DefaultApplication {
        private final ValueHandle handle;
        private final int replacementCount;

        public DefaultApplication(ValueHandle handle, int replacementCount) {
            this.handle = handle;
            this.replacementCount = replacementCount;
        }

        public ValueHandle handle() { return handle; }
        public int replacementCount() { return replacementCount; }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof DefaultApplication)) return false;
            DefaultApplication other = (DefaultApplication) obj;
            return Objects.equals(handle, other.handle)
                    && replacementCount == other.replacementCount;
        }

        @Override
        public int hashCode() {
            int result = Objects.hashCode(handle);
            result = 31 * result + Integer.hashCode(replacementCount);
            return result;
        }

        @Override
        public String toString() {
            return "DefaultApplication[handle=" + handle
                    + ", replacementCount=" + replacementCount + "]";
        }
    }

    private static final class ElementReplacement {
        private final List<?> values;
        private final int replacementCount;

        public ElementReplacement(List<?> values, int replacementCount) {
            this.values = values;
            this.replacementCount = replacementCount;
        }

        public List<?> values() { return values; }
        public int replacementCount() { return replacementCount; }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ElementReplacement)) return false;
            ElementReplacement other = (ElementReplacement) obj;
            return Objects.equals(values, other.values)
                    && replacementCount == other.replacementCount;
        }

        @Override
        public int hashCode() {
            int result = Objects.hashCode(values);
            result = 31 * result + Integer.hashCode(replacementCount);
            return result;
        }

        @Override
        public String toString() {
            return "ElementReplacement[values=" + values
                    + ", replacementCount=" + replacementCount + "]";
        }
    }

    private static ValueHandle defaultHandle(
            Object defaultValue,
            ValueShape valueShape,
            String alignmentId) {
        if (valueShape == ValueShape.SEQUENCE) {
            return new ListSequenceValue(
                    alignmentId, defaultSequenceValue(defaultValue));
        }
        return new ScalarValue(defaultValue);
    }

    private static Object defaultRawValue(Object defaultValue, ValueShape valueShape) {
        return valueShape == ValueShape.SEQUENCE
                ? defaultSequenceValue(defaultValue)
                : defaultValue;
    }

    /** 序列 dft 可直接是完整 List；标量 dft 则表示一个兜底元素。 */
    private static List<?> defaultSequenceValue(Object defaultValue) {
        if (defaultValue instanceof List<?>) return (List<?>) defaultValue;
        return Collections.singletonList(defaultValue);
    }

    private static boolean isEmptyFeatureValue(Object value) {
        if (value == null) return true;
        if (value instanceof ScalarValue) {
            return isEmptyFeatureValue(((ScalarValue) value).value());
        }
        if (value instanceof ListSequenceValue) return ((ListSequenceValue) value).size() == 0;
        if (value instanceof SequenceValue) return ((SequenceValue) value).size() == 0;
        if (value instanceof CharSequence) return ((CharSequence) value).length() == 0;
        if (value instanceof Collection<?>) return ((Collection<?>) value).isEmpty();
        if (value instanceof Map<?, ?>) return ((Map<?, ?>) value).isEmpty();
        return value.getClass().isArray() && java.lang.reflect.Array.getLength(value) == 0;
    }

    /**
     * 数值边界定宽：由物理计划分别启用 BIGINT/DOUBLE 安全提升策略，不按算子名特判
     * （C10）。容器采用 copy-on-write，未发现需提升的载体时直接复用原句柄。
     */
    private static ValueHandle normalizeIntegralFeatureOutput(
            ValueHandle handle,
            Object enabled,
            UnaryOperator<Object> normalizer) {
        if (!Boolean.TRUE.equals(enabled)) return handle;

        Objects.requireNonNull(handle, "handle");
        if (handle instanceof ScalarValue) {
            ScalarValue scalar = (ScalarValue) handle;
            Object widened = normalizer.apply(scalar.value());
            return widened == scalar.value() ? handle : new ScalarValue(widened);
        }
        if (handle instanceof ListSequenceValue) {
            ListSequenceValue sequence = (ListSequenceValue) handle;
            List<?> widened = normalizeScalars(sequence.values(), normalizer);
            return widened != sequence.values()
                    ? new ListSequenceValue(sequence.alignmentId(), widened)
                    : handle;
        }
        if (handle instanceof CandidateVectorValue) {
            CandidateVectorValue vector = (CandidateVectorValue) handle;
            List<?> widened = normalizeScalars(vector.values(), normalizer);
            if (widened == vector.values()) return handle;
            // normalizeScalars 发生改写时返回新建的只读列。
            @SuppressWarnings("unchecked")
            List<Object> objectValues = (List<Object>) widened;
            return CandidateVectorValue.owned(objectValues);
        }
        if (handle instanceof OfflineBatchValue) {
            OfflineBatchValue batch = (OfflineBatchValue) handle;
            List<?> widened = normalizeBatchValues(
                    batch.values(), batch.elementShape(), normalizer);
            if (widened == batch.values()) return handle;
            @SuppressWarnings("unchecked")
            List<Object> objectValues = (List<Object>) widened;
            return OfflineBatchValue.owned(objectValues, batch.elementShape());
        }
        if (handle instanceof RequestBatchValue) {
            RequestBatchValue batch = (RequestBatchValue) handle;
            List<?> widened = normalizeBatchValues(
                    batch.values(), batch.elementShape(), normalizer);
            if (widened == batch.values()) return handle;
            @SuppressWarnings("unchecked")
            List<Object> objectValues = (List<Object>) widened;
            return RequestBatchValue.owned(objectValues, batch.elementShape());
        }
        if (handle instanceof CandidateBatchValue) {
            CandidateBatchValue batch = (CandidateBatchValue) handle;
            List<?> widened = normalizeBatchValues(
                    batch.values(), batch.elementShape(), normalizer);
            if (widened == batch.values()) return handle;
            @SuppressWarnings("unchecked")
            List<Object> objectValues = (List<Object>) widened;
            return CandidateBatchValue.owned(objectValues, batch.elementShape());
        }
        return handle;
    }

    /** Copy-on-write：没有整型载体时沿用原列表；首次发现后才复制已扫描前缀。 */
    private static List<?> normalizeScalars(
            List<?> values,
            UnaryOperator<Object> normalizer) {
        List<Object> widened = null;
        for (int index = 0; index < values.size(); index++) {
            Object value = values.get(index);
            Object normalized = normalizer.apply(value);
            if (widened == null && normalized != value) {
                widened = new ArrayList<>(values.size());
                for (int prefix = 0; prefix < index; prefix++) {
                    widened.add(values.get(prefix));
                }
            }
            if (widened != null) widened.add(normalized);
        }
        if (widened == null) return values;
        return Collections.unmodifiableList(widened);
    }

    private static List<?> normalizeBatchValues(
            List<?> values,
            ValueShape elementShape,
            UnaryOperator<Object> normalizer) {
        if (elementShape != ValueShape.SEQUENCE) return normalizeScalars(values, normalizer);

        IdentityHashMap<List<?>, List<?>> widenedSequences = null;
        List<?> lastSequence = null;
        Object lastResult = null;
        List<Object> widened = null;
        for (int index = 0; index < values.size(); index++) {
            Object value = values.get(index);
            Object normalized;
            if (value instanceof List<?>) {
                List<?> sequence = (List<?>) value;
                if (sequence == lastSequence) {
                    // 最常见的重复模式：连续多行复用同一引用（如缺失行统一回退到同一个默认
                    // 序列），O(1) 直接命中，不必等缓存分配。
                    normalized = lastResult;
                } else {
                    List<?> cached = widenedSequences == null
                            ? null : widenedSequences.get(sequence);
                    if (cached != null) {
                        normalized = cached;
                    } else {
                        List<?> sequenceResult = normalizeScalars(sequence, normalizer);
                        normalized = sequenceResult;
                        if (sequenceResult != sequence) {
                            if (widenedSequences == null) widenedSequences = new IdentityHashMap<>();
                            widenedSequences.put(sequence, sequenceResult);
                        } else if (widenedSequences != null) {
                            // 本批已经确认存在需要改写的序列（缓存已分配）：顺带缓存“确认无需
                            // 改写”的结果，避免同一引用非连续复用时仍反复全量扫描；未分配缓存的
                            // 全干净批次不为此付出额外的 Map 开销。
                            widenedSequences.put(sequence, sequence);
                        }
                    }
                    lastSequence = sequence;
                    lastResult = normalized;
                }
            } else {
                normalized = normalizer.apply(value);
            }
            if (widened == null && normalized != value) {
                widened = new ArrayList<>(values.size());
                for (int prefix = 0; prefix < index; prefix++) {
                    widened.add(values.get(prefix));
                }
            }
            if (widened != null) widened.add(normalized);
        }
        if (widened == null) return values;
        return Collections.unmodifiableList(widened);
    }

    private static Object widenIntegralToBigint(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer) {
            return Long.valueOf(((Number) value).longValue());
        }
        if (value instanceof java.math.BigInteger) {
            java.math.BigInteger integer = (java.math.BigInteger) value;
            try {
                return Long.valueOf(integer.longValueExact());
            } catch (ArithmeticException error) {
                throw new IllegalArgumentException("BIGINT feature output overflow: " + value);
            }
        }
        return value;
    }

    private static Object widenIntegralToDouble(Object value) {
        if (value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long
                || value instanceof java.math.BigInteger) {
            return Double.valueOf(((Number) value).doubleValue());
        }
        return value;
    }

    /**
     * C10 最小闭环：计划固化阶段与执行上下文一致性校验——
     * OFFLINE 计划只允许 OFFLINE_BATCH 阶段节点，ONLINE 计划只允许候选批/请求共享节点。
     */
    private static void validateExecutionStages(PhysicalPlan plan) {
        for (PhysicalNode node : plan.nodes()) {
            if (plan.environment() == ExecutionEnvironment.OFFLINE) {
                if (node.executionStage() != ExecutionStage.OFFLINE_BATCH) {
                    throw new IllegalArgumentException(
                            "Physical node " + node.physicalNodeId() + " has stage "
                                    + node.executionStage() + " but plan environment is OFFLINE");
                }
            } else if (node.executionStage() != ExecutionStage.CANDIDATE_BATCH
                    && node.executionStage() != ExecutionStage.REQUEST_SHARED) {
                throw new IllegalArgumentException(
                        "Physical node " + node.physicalNodeId() + " has stage "
                                + node.executionStage() + " but plan environment is ONLINE");
            }
        }
    }

    private static ValueHandle wrapSource(
            Object value,
            ValueShape logicalValueShape,
            ExecutionContext context) {
        if (value instanceof ValueHandle) return (ValueHandle) value;
        if (logicalValueShape == ValueShape.SEQUENCE && value instanceof List<?>) {
            return ListSequenceValue.forExecution(context.executionId(), (List<?>) value);
        }
        return wrap(value, logicalValueShape, context.executionId());
    }

    /**
     * 值包装（运行时）：按逻辑值形状把普通对象包成对应句柄——
     * SEQUENCE 形状的 List → ListSequenceValue，CANDIDATE_VECTOR 形状的 List → 候选向量，
     * 其余 → ScalarValue；已是句柄则原样返回。
     */
    private static ValueHandle wrap(
            Object value,
            ValueShape logicalValueShape,
            String alignmentId) {
        if (value instanceof ValueHandle) return (ValueHandle) value;
        if (logicalValueShape == ValueShape.SEQUENCE && value instanceof List<?>) {
            return ListSequenceValue.forExecution(alignmentId, (List<?>) value);
        }
        if (logicalValueShape == ValueShape.CANDIDATE_VECTOR && value instanceof List<?>) {
            // list 可能是配置里长期共享的字面量，不能跳过拷贝；但 CandidateVectorValue 的紧凑
            // 构造器本身已经会拷贝一次，这里不必再预先拷贝一遍，用强转直接交给它拷贝即可。
            @SuppressWarnings("unchecked")
            List<Object> objectList = (List<Object>) value;
            return new CandidateVectorValue(objectList);
        }
        return new ScalarValue(value);
    }
}
