package com.example.featuredag.runtime;

import com.example.featuredag.physical.ExecutionEnvironment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 单次执行的上下文（运行时）：承载单请求、离线行批或在线分组批输入，
 * 输出槽表（物理节点结果按 slot:N 写入）、缓存注册表与节点状态表；
 * 生命周期与一次 generate 调用一致。
 */
public final class ExecutionContext {
    private final String executionId;
    private final ExecutionEnvironment environment;
    private final Map<String, Object> sharedSourceValues;
    private final List<Map<String, Object>> candidates;
    private final ColumnarCandidateValues candidateColumns;
    private final List<Map<String, Object>> offlineRows;
    private final boolean offlineBatch;
    private final List<String> onlineGroupExecutionIds;
    private final List<Map<String, Object>> onlineSharedGroups;
    private final int[] candidateGroupOffsets;
    private final int[] candidateGroupIndexes;
    private List<Map<String, Object>> tasks;
    private List<String> taskIds;
    private int[] taskGroupOffsets;
    private int[] taskGroupIndexes;
    private int[] candidateTaskIndexes;
    private int[] candidateTaskOffsets;
    private boolean taskBatch;
    private final boolean onlineBatch;
    private final Map<String, ValueHandle> resultSlots = new LinkedHashMap<>();
    private final RuntimeCache runtimeCache = new RuntimeCache();
    private final Map<String, RuntimeNodeState> nodeStates = new LinkedHashMap<>();
    private static final Object NO_BATCH_FAILURE = new Object();
    private static final int[] EMPTY_INT_ARRAY = new int[0];
    // 只在当前请求存活，以 identity 为键，避免 record.hashCode 遍历整个向量。
    private IdentityHashMap<ValueHandle, Object> batchFailureChecks;

    private ExecutionContext(
            String executionId,
            ExecutionEnvironment environment,
            Map<String, Object> sharedSourceValues,
            List<Map<String, Object>> candidates,
            List<Map<String, Object>> offlineRows,
            boolean offlineBatch,
            List<String> onlineGroupExecutionIds,
            List<Map<String, Object>> onlineSharedGroups,
            int[] candidateGroupOffsets,
            boolean onlineBatch) {
        this(executionId, environment, sharedSourceValues, candidates, offlineRows, offlineBatch,
                onlineGroupExecutionIds, onlineSharedGroups, candidateGroupOffsets, onlineBatch, false);
    }

    private ExecutionContext(
            String executionId,
            ExecutionEnvironment environment,
            Map<String, Object> sharedSourceValues,
            List<Map<String, Object>> candidates,
            List<Map<String, Object>> offlineRows,
            boolean offlineBatch,
            List<String> onlineGroupExecutionIds,
            List<Map<String, Object>> onlineSharedGroups,
            int[] candidateGroupOffsets,
            boolean onlineBatch,
            boolean ownedDecodedInputs) {
        this(executionId, environment, sharedSourceValues, candidates, offlineRows, offlineBatch,
                onlineGroupExecutionIds, onlineSharedGroups, candidateGroupOffsets, onlineBatch,
                ownedDecodedInputs, null);
    }

    private ExecutionContext(
            String executionId,
            ExecutionEnvironment environment,
            Map<String, Object> sharedSourceValues,
            List<Map<String, Object>> candidates,
            List<Map<String, Object>> offlineRows,
            boolean offlineBatch,
            List<String> onlineGroupExecutionIds,
            List<Map<String, Object>> onlineSharedGroups,
            int[] candidateGroupOffsets,
            boolean onlineBatch,
            boolean ownedDecodedInputs,
            ColumnarCandidateValues candidateColumns) {
        // 输入容器在请求入口复制并冻结，确保执行期间看到稳定快照；结果槽、缓存和状态则仅在本上下文内可变。
        this.executionId = Objects.requireNonNull(executionId, "executionId");
        this.environment = Objects.requireNonNull(environment, "environment");
        this.sharedSourceValues = freezeInputMap(sharedSourceValues, ownedDecodedInputs);
        this.candidateColumns = candidateColumns;
        this.candidates = candidateColumns != null ? candidateColumns : candidates.stream()
                .map(candidate -> freezeInputMap(candidate, ownedDecodedInputs))
                .toList();
        this.offlineRows = offlineRows.stream()
                .map(row -> freezeInputMap(row, ownedDecodedInputs))
                .toList();
        this.offlineBatch = offlineBatch;
        this.onlineGroupExecutionIds = List.copyOf(onlineGroupExecutionIds);
        this.onlineSharedGroups = onlineSharedGroups.stream()
                // 单请求的共享输入与唯一 group 是同一张 Map，只需冻结一次。
                .map(group -> group == sharedSourceValues ? this.sharedSourceValues
                        : freezeInputMap(group, ownedDecodedInputs))
                .toList();
        this.candidateGroupOffsets = candidateGroupOffsets.clone();
        this.onlineBatch = onlineBatch;
        validateOnlineBatchLayout();
        this.candidateGroupIndexes = buildCandidateGroupIndexes();
        this.tasks = List.of();
        this.taskIds = List.of();
        this.taskGroupOffsets = new int[] {0};
        this.taskGroupIndexes = EMPTY_INT_ARRAY;
        this.candidateTaskIndexes = EMPTY_INT_ARRAY;
        this.candidateTaskOffsets = EMPTY_INT_ARRAY;
        this.taskBatch = false;
    }

    private static Map<String, Object> freezeInputMap(Map<String, Object> values, boolean owned) {
        return Collections.unmodifiableMap(owned ? values : new LinkedHashMap<>(values));
    }

    /**
     * 引擎编解码边界的所有权交接入口（C1/C10），只用于刚完成解码的独占 Map。
     * 调用方交出共享 Map 和每张候选 Map 的所有权，后续不得通过任何别名修改；
     * 嵌套值必须已由解码器完成必要的快照/转换。外层候选列表仍重新组装并冻结。
     * 普通调用方应使用保留防御复制的 onlineRequest。
     */
    public static ExecutionContext onlineRequestFromOwnedDecodedValues(
            String requestId,
            Map<String, Object> shared,
            List<Map<String, Object>> candidates) {
        Objects.requireNonNull(candidates, "candidates");
        return new ExecutionContext(requestId, ExecutionEnvironment.ONLINE,
                shared, candidates, List.of(), false, List.of(requestId), List.of(shared),
                new int[] {0, candidates.size()}, false, true);
    }

    /**
     * C1/C10：接管解码器独占的列 Map，列及嵌套值必须在执行期间稳定且只读。
     * 不物化候选行；candidates() 保留按需行视图供已有扩展读取。
     */
    public static ExecutionContext onlineColumnarRequestFromOwnedDecodedValues(
            String requestId,
            Map<String, Object> shared,
            Map<String, List<?>> columns,
            int candidateCount) {
        return new ExecutionContext(requestId, ExecutionEnvironment.ONLINE,
                shared, List.of(), List.of(), false, List.of(requestId), List.of(shared),
                new int[] {0, candidateCount}, false, true,
                new ColumnarCandidateValues(columns, candidateCount));
    }

    /** 顶层批元素不可变；逐个值句柄只扫描一次，不能依赖算子纯度推断成功。 */
    EvaluationFailure firstBatchFailure(ValueHandle handle) {
        List<?> values = switch (handle) {
            case CandidateVectorValue vector -> vector.values();
            case OfflineBatchValue batch -> batch.values();
            case RequestBatchValue batch -> batch.values();
            case CandidateBatchValue batch -> batch.values();
            case TaskBatchValue batch -> batch.values();
            case ScalarValue scalar -> null;
            case SequenceValue sequence -> null;
            case IndexValue index -> null;
            case FailedValueHandle failed -> null;
            case ListSequenceValue sequence -> null;
        };
        if (values == null) return null;
        if (batchFailureChecks == null) batchFailureChecks = new IdentityHashMap<>();
        Object checked = batchFailureChecks.get(handle);
        if (checked != null) {
            return checked == NO_BATCH_FAILURE ? null : (EvaluationFailure) checked;
        }
        for (Object value : values) {
            if (value instanceof EvaluationFailure failure) {
                batchFailureChecks.put(handle, failure);
                return failure;
            }
        }
        batchFailureChecks.put(handle, NO_BATCH_FAILURE);
        return null;
    }

    public static ExecutionContext offlineRow(String executionId, Map<String, Object> rowValues) {
        // 离线单行沿用共享源值容器，但不启用批标记，因此算子无批句柄输入时走 Single Kernel。
        return new ExecutionContext(
                executionId, ExecutionEnvironment.OFFLINE,
                rowValues, List.of(), List.of(), false,
                List.of(), List.of(), new int[] {0}, false);
    }

    public static ExecutionContext offlineBatch(
            String executionId,
            List<Map<String, Object>> rows) {
        Objects.requireNonNull(rows, "rows");
        // 离线整批以行列表为唯一变化维度，SOURCE_BINDING 会产出 OfflineBatchValue。
        return new ExecutionContext(
                executionId, ExecutionEnvironment.OFFLINE,
                Map.of(), List.of(), rows, true,
                List.of(), List.of(), new int[] {0}, false);
    }

    /** C1/C10：接管解码器新建的独占行 Map；调用方交接后不得修改这些 Map。 */
    public static ExecutionContext offlineBatchFromOwnedDecodedValues(
            String executionId, List<Map<String, Object>> rows) {
        Objects.requireNonNull(rows, "rows");
        return new ExecutionContext(executionId, ExecutionEnvironment.OFFLINE,
                Map.of(), List.of(), rows, true,
                List.of(), List.of(), new int[] {0}, false, true);
    }

    /** C1/C10：单行解码也使用同一所有权交接契约。 */
    public static ExecutionContext offlineRowFromOwnedDecodedValues(
            String executionId, Map<String, Object> row) {
        return new ExecutionContext(executionId, ExecutionEnvironment.OFFLINE,
                row, List.of(), List.of(), false,
                List.of(), List.of(), new int[] {0}, false, true);
    }

    public static ExecutionContext onlineRequest(
            String requestId,
            Map<String, Object> userAndSceneValues,
            List<Map<String, Object>> candidates) {
        Objects.requireNonNull(candidates, "candidates");
        // 单个在线请求也保存一组 offsets，使专用执行器可复用与在线分组批一致的候选定位语义。
        return new ExecutionContext(
                requestId, ExecutionEnvironment.ONLINE,
                userAndSceneValues, candidates, List.of(), false,
                List.of(requestId), List.of(userAndSceneValues),
                new int[] {0, candidates.size()}, false);
    }

    public static ExecutionContext onlineBatch(
            String batchExecutionId,
            List<String> groupExecutionIds,
            List<Map<String, Object>> sharedGroups,
            List<List<Map<String, Object>>> candidateGroups) {
        Objects.requireNonNull(groupExecutionIds, "groupExecutionIds");
        Objects.requireNonNull(sharedGroups, "sharedGroups");
        Objects.requireNonNull(candidateGroups, "candidateGroups");
        if (groupExecutionIds.size() != sharedGroups.size()
                || groupExecutionIds.size() != candidateGroups.size()) {
            throw new IllegalArgumentException(
                    "Online batch group ids, shared groups and candidate groups must have equal size");
        }
        List<Map<String, Object>> flattenedCandidates = new ArrayList<>();
        int[] offsets = new int[groupExecutionIds.size() + 1];
        // 在线分组批先展平成连续候选域；offsets 保留组边界，供共享值广播、报错定位和结果还原。
        for (int groupIndex = 0; groupIndex < candidateGroups.size(); groupIndex++) {
            List<Map<String, Object>> group = Objects.requireNonNull(
                    candidateGroups.get(groupIndex), "candidate group " + groupIndex);
            flattenedCandidates.addAll(group);
            offsets[groupIndex + 1] = flattenedCandidates.size();
        }
        return new ExecutionContext(
                batchExecutionId, ExecutionEnvironment.ONLINE,
                Map.of(), flattenedCandidates, List.of(), false,
                groupExecutionIds, sharedGroups, offsets, true);
    }

    /** Hierarchical online batch: groups contain tasks, and each task contains candidates. */
    public static ExecutionContext onlineTaskBatch(
            String batchExecutionId,
            List<String> groupExecutionIds,
            List<Map<String, Object>> sharedGroups,
            List<List<String>> taskIds,
            List<List<Map<String, Object>>> taskGroups,
            List<List<List<Map<String, Object>>>> candidateGroups) {
        return onlineTaskBatchInternal(batchExecutionId, groupExecutionIds, sharedGroups,
                taskIds, taskGroups, candidateGroups, false);
    }

    /** Ownership-transfer variant for decoder-created maps. */
    public static ExecutionContext onlineTaskBatchFromOwnedDecodedValues(
            String batchExecutionId,
            List<String> groupExecutionIds,
            List<Map<String, Object>> sharedGroups,
            List<List<String>> taskIds,
            List<List<Map<String, Object>>> taskGroups,
            List<List<List<Map<String, Object>>>> candidateGroups) {
        return onlineTaskBatchInternal(batchExecutionId, groupExecutionIds, sharedGroups,
                taskIds, taskGroups, candidateGroups, true);
    }

    private static ExecutionContext onlineTaskBatchInternal(
            String id, List<String> groupIds, List<Map<String, Object>> shared,
            List<List<String>> taskIds,
            List<List<Map<String, Object>>> taskGroups,
            List<List<List<Map<String, Object>>>> candidateGroups, boolean owned) {
        Objects.requireNonNull(groupIds, "groupExecutionIds");
        Objects.requireNonNull(shared, "sharedGroups");
        Objects.requireNonNull(taskGroups, "taskGroups");
        Objects.requireNonNull(taskIds, "taskIds");
        Objects.requireNonNull(candidateGroups, "candidateGroups");
        if (groupIds.size() != shared.size() || groupIds.size() != taskGroups.size()
                || groupIds.size() != taskIds.size()
                || groupIds.size() != candidateGroups.size()) {
            throw new IllegalArgumentException("Online task batch group lists must have equal size");
        }
        List<Map<String, Object>> tasks = new ArrayList<>();
        List<Map<String, Object>> candidates = new ArrayList<>();
        int[] taskOffsets = new int[groupIds.size() + 1];
        int[] candidateOffsets = new int[groupIds.size() + 1];
        int candidateCount = 0;
        for (List<List<Map<String, Object>>> group : candidateGroups) {
            for (List<Map<String, Object>> task : group) candidateCount += task.size();
        }
        int[] candidateTask = new int[candidateCount];
        int candidateCursor = 0;
        int taskIndex = 0;
        for (int g = 0; g < groupIds.size(); g++) {
            List<Map<String, Object>> groupTasks = Objects.requireNonNull(taskGroups.get(g), "task group " + g);
            List<String> groupTaskIds = Objects.requireNonNull(taskIds.get(g), "task ids " + g);
            List<List<Map<String, Object>>> groupCandidates = Objects.requireNonNull(candidateGroups.get(g), "candidate group " + g);
            if (groupTasks.size() != groupCandidates.size() || groupTasks.size() != groupTaskIds.size()) {
                throw new IllegalArgumentException("Task and candidate lists must have equal size for group " + g);
            }
            for (int t = 0; t < groupTasks.size(); t++) {
                tasks.add(groupTasks.get(t));
                List<Map<String, Object>> taskCandidates = Objects.requireNonNull(groupCandidates.get(t), "candidates " + g + "/" + t);
                for (Map<String, Object> candidate : taskCandidates) {
                    candidates.add(candidate);
                    candidateTask[candidateCursor++] = taskIndex;
                }
                taskIndex++;
            }
            taskOffsets[g + 1] = tasks.size();
            candidateOffsets[g + 1] = candidates.size();
        }
        List<Map<String, Object>> flattenedShared = shared;
        ExecutionContext context = new ExecutionContext(id, ExecutionEnvironment.ONLINE, Map.of(), candidates,
                List.of(), false, groupIds, flattenedShared, candidateOffsets, true, owned);
        context.tasks = tasks.stream().map(task -> freezeInputMap(task, owned)).toList();
        List<String> flattenedTaskIds = new ArrayList<>();
        for (List<String> group : taskIds) flattenedTaskIds.addAll(group);
        context.taskIds = List.copyOf(flattenedTaskIds);
        context.taskGroupOffsets = taskOffsets;
        context.taskGroupIndexes = buildGroupIndexes(taskOffsets, tasks.size());
        context.candidateTaskIndexes = candidateTask;
        context.candidateTaskOffsets = buildTaskOffsets(context.candidateTaskIndexes, tasks.size());
        context.taskBatch = true;
        context.validateTaskBatchLayout();
        return context;
    }

    public String executionId() { return executionId; }
    public ExecutionEnvironment environment() { return environment; }
    public Map<String, Object> sharedSourceValues() { return sharedSourceValues; }
    public List<Map<String, Object>> candidates() { return candidates; }
    public int candidateCount() { return candidates.size(); }
    boolean hasCandidateColumns() { return candidateColumns != null; }
    List<?> candidateColumn(String name) { return candidateColumns.column(name); }
    public List<Map<String, Object>> offlineRows() { return offlineRows; }
    public boolean isOfflineBatch() { return offlineBatch; }
    public int offlineBatchSize() { return offlineRows.size(); }
    public boolean isOnlineBatch() { return onlineBatch; }
    public int onlineGroupCount() { return onlineGroupExecutionIds.size(); }
    public String onlineGroupExecutionId(int groupIndex) {
        return onlineGroupExecutionIds.get(groupIndex);
    }
    public List<Map<String, Object>> onlineSharedGroups() { return onlineSharedGroups; }
    public int candidateGroupStart(int groupIndex) { return candidateGroupOffsets[groupIndex]; }
    public int candidateGroupEnd(int groupIndex) { return candidateGroupOffsets[groupIndex + 1]; }
    public int candidateGroupIndex(int candidateIndex) {
        return candidateGroupIndexes[candidateIndex];
    }
    public int candidateIndexInGroup(int candidateIndex) {
        int groupIndex = candidateGroupIndex(candidateIndex);
        return candidateIndex - candidateGroupOffsets[groupIndex];
    }
    public boolean isOnlineTaskBatch() { return taskBatch; }
    public int taskCount() { return tasks.size(); }
    public List<Map<String, Object>> tasks() { return tasks; }
    public String taskId(int taskIndex) { return taskIds.get(taskIndex); }
    public int taskGroupIndex(int taskIndex) { return taskGroupIndexes[taskIndex]; }
    public int taskIndexInGroup(int taskIndex) {
        int group = taskGroupIndex(taskIndex);
        return taskIndex - taskGroupOffsets[group];
    }
    public int taskGroupStart(int groupIndex) { return taskGroupOffsets[groupIndex]; }
    public int taskGroupEnd(int groupIndex) { return taskGroupOffsets[groupIndex + 1]; }
    public int candidateTaskIndex(int candidateIndex) { return candidateTaskIndexes[candidateIndex]; }
    public int candidateIndexInTask(int candidateIndex) {
        int task = candidateTaskIndex(candidateIndex);
        return candidateIndex - candidateTaskOffsets[task];
    }
    public Map<String, ValueHandle> resultSlots() { return resultSlots; }

    /** 同时清除槽、状态和失败检查缓存持有的引用，保留状态元数据。 */
    void releaseIntermediate(String slot, String physicalNodeId) {
        ValueHandle value = resultSlots.remove(slot);
        RuntimeNodeState state = nodeStates.get(physicalNodeId);
        if (state != null) state.releaseResult();
        if (batchFailureChecks != null && value != null) batchFailureChecks.remove(value);
    }
    public RuntimeCache runtimeCache() { return runtimeCache; }
    /**
     * @deprecated 仅为源兼容保留。直接访问不会生成缓存统计，核心执行器应使用 runtimeCache()。
     */
    @Deprecated(forRemoval = false)
    public Map<Object, Object> cacheRegistry() { return runtimeCache.valuesView(); }
    public Map<String, RuntimeNodeState> nodeStates() { return nodeStates; }

    public RuntimeNodeState state(String physicalNodeId) {
        return nodeStates.computeIfAbsent(physicalNodeId, RuntimeNodeState::new);
    }

    private void validateOnlineBatchLayout() {
        // offsets 必须覆盖 [0, candidateCount] 且单调不减；相等的相邻值合法，表示该组没有候选。
        if (onlineGroupExecutionIds.size() != onlineSharedGroups.size()) {
            throw new IllegalArgumentException(
                    "Online batch group ids and shared groups must have equal size");
        }
        if (candidateGroupOffsets.length != onlineGroupExecutionIds.size() + 1) {
            throw new IllegalArgumentException("Invalid online batch candidate offsets");
        }
        if (candidateGroupOffsets[0] != 0
                || candidateGroupOffsets[candidateGroupOffsets.length - 1] != candidates.size()) {
            throw new IllegalArgumentException("Online batch candidate offsets do not cover candidates");
        }
        for (int index = 1; index < candidateGroupOffsets.length; index++) {
            if (candidateGroupOffsets[index] < candidateGroupOffsets[index - 1]) {
                throw new IllegalArgumentException("Online batch candidate offsets must be ordered");
            }
        }
    }

    private int[] buildCandidateGroupIndexes() {
        int[] indexes = new int[candidates.size()];
        // 预建 candidateIndex → groupIndex 的反向索引，避免运行时每次按 offsets 线性查找。
        for (int groupIndex = 0; groupIndex + 1 < candidateGroupOffsets.length; groupIndex++) {
            Arrays.fill(
                    indexes,
                    candidateGroupOffsets[groupIndex],
                    candidateGroupOffsets[groupIndex + 1],
                    groupIndex);
        }
        return indexes;
    }

    private static int[] buildGroupIndexes(int[] offsets, int count) {
        int[] indexes = new int[count];
        for (int group = 0; group + 1 < offsets.length; group++) {
            Arrays.fill(indexes, offsets[group], offsets[group + 1], group);
        }
        return indexes;
    }

    private static int[] buildTaskOffsets(int[] candidateTasks, int taskCount) {
        int[] offsets = new int[taskCount + 1];
        for (int task : candidateTasks) {
            if (task < 0 || task >= taskCount) throw new IllegalArgumentException("Invalid candidate task index");
            offsets[task + 1]++;
        }
        for (int i = 1; i < offsets.length; i++) offsets[i] += offsets[i - 1];
        return offsets;
    }

    private void validateTaskBatchLayout() {
        if (taskGroupOffsets.length != onlineGroupExecutionIds.size() + 1
                || taskGroupOffsets[0] != 0
                || taskGroupOffsets[taskGroupOffsets.length - 1] != tasks.size()) {
            throw new IllegalArgumentException("Invalid online task offsets");
        }
        if (candidateTaskIndexes.length != candidates.size()) {
            throw new IllegalArgumentException("Candidate task mapping does not cover candidates");
        }
    }

}
