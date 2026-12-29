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
    private final boolean onlineBatch;
    private Map<String, ValueHandle> resultSlots;
    private Map<String, Integer> slotIndexes;
    private ValueHandle[] indexedSlots;
    private final RuntimeCache runtimeCache = new RuntimeCache();
    private Map<String, RuntimeNodeState> nodeStates;
    private int expectedLiveSlots;
    private Map<String, MissingRows> missingSlots;

    // 外部调用者可能已经取得低层 Map 引用，只初始化未创建的容器。
    void prepareStorage(int nodes, int liveSlots) {
        expectedLiveSlots = liveSlots;
        if (indexedSlots != null) resultSlots();
        if (resultSlots == null) resultSlots = LinkedHashMap.newLinkedHashMap(liveSlots);
        if (nodeStates == null) nodeStates = LinkedHashMap.newLinkedHashMap(nodes);
    }

    /** C9：仅计划的地址表可并发共享，实际槽数组随请求创建；liveSlots 控制缺失映射初始容量。 */
    void prepareIndexedStorage(Map<String, Integer> indexes, int liveSlots) {
        if (resultSlots != null || indexedSlots != null) {
            prepareStorage(indexes.size(), liveSlots);
            return;
        }
        expectedLiveSlots = liveSlots;
        slotIndexes = indexes;
        indexedSlots = new ValueHandle[indexes.size()];
        if (nodeStates == null) {
            int capacity = (int) Math.min(Integer.MAX_VALUE, (long) indexes.size() * 4L / 3L + 1L);
            nodeStates = new LinkedHashMap<String, RuntimeNodeState>(capacity);
        }
    }

    boolean usesIndexedStorage() { return indexedSlots != null; }

    int batchFailureCheckCount() {
        return batchFailureChecks == null ? 0 : batchFailureChecks.size();
    }

    void storeResult(String slot, int index, ValueHandle value) {
        if (indexedSlots != null) indexedSlots[index] = value;
        else resultSlots.put(slot, value);
    }

    ValueHandle result(String slot, int index) {
        return indexedSlots == null ? resultSlots.get(slot) : indexedSlots[index];
    }

    ValueHandle result(String slot) {
        if (indexedSlots == null) return resultSlots().get(slot);
        Integer index = slotIndexes.get(slot);
        return index == null ? null : indexedSlots[index];
    }

    /** C9：槽缺失属于计划错误，与已绑定句柄中的业务缺失值分开处理。 */
    public ValueHandle requireSlot(String slot) {
        ValueHandle value = result(slot);
        if (value == null) throw new IllegalStateException("Input slot not available: " + slot);
        return value;
    }

    /** C9：扩展执行器按输出槽的执行域判断缺失行，无需访问内部位图或物化整个槽表。 */
    public boolean isMissing(String slot, int row) {
        MissingRows rows = missingRows(slot);
        return rows != null && rows.contains(row);
    }

    MissingRows missingRows(String slot) {
        return missingSlots == null ? null : missingSlots.get(slot);
    }

    void setMissingRows(String slot, MissingRows rows) {
        if (rows != null) {
            if (missingSlots == null) missingSlots = LinkedHashMap.newLinkedHashMap(expectedLiveSlots);
            missingSlots.put(slot, rows);
        } else if (missingSlots != null) {
            missingSlots.remove(slot);
        }
    }

    boolean hasMissingSlots() { return missingSlots != null && !missingSlots.isEmpty(); }

    private static final Object NO_BATCH_FAILURE = new Object();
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
        List<?> values;
        if (handle instanceof CandidateVectorValue vector) values = vector.values();
        else if (handle instanceof OfflineBatchValue batch) values = batch.values();
        else if (handle instanceof RequestBatchValue batch) values = batch.values();
        else if (handle instanceof CandidateBatchValue batch) values = batch.values();
        else return null;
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
    public Map<String, ValueHandle> resultSlots() {
        // 扩展执行器或低层调用者取得可变 Map 后，后续读写统一使用该 Map，避免两份状态。
        if (indexedSlots != null) {
            resultSlots = LinkedHashMap.newLinkedHashMap(indexedSlots.length);
            slotIndexes.forEach((slot, index) -> {
                ValueHandle value = indexedSlots[index];
                if (value != null) resultSlots.put(slot, value);
            });
            indexedSlots = null;
            slotIndexes = null;
        }
        if (resultSlots == null) resultSlots = new LinkedHashMap<>();
        return resultSlots;
    }

    /** 同时清除槽、状态和失败检查缓存持有的引用，保留状态元数据。 */
    void releaseIntermediate(String slot, String physicalNodeId) {
        int slotIndex = -1;
        if (indexedSlots != null && slotIndexes != null) {
            Integer index = slotIndexes.get(slot);
            if (index != null) slotIndex = index.intValue();
        }
        releaseIntermediate(slot, slotIndex, physicalNodeId);
    }

    /** 预绑定在线路径按稠密下标直接清空槽位，不触发 resultSlots() 的 Map 物化。 */
    void releaseIntermediate(String slot, int slotIndex, String physicalNodeId) {
        if (missingSlots != null) missingSlots.remove(slot);
        ValueHandle value;
        if (indexedSlots != null) {
            if (slotIndex >= 0 && slotIndex < indexedSlots.length) {
                value = indexedSlots[slotIndex];
                indexedSlots[slotIndex] = null;
            } else {
                value = null;
            }
        } else if (resultSlots != null) {
            value = resultSlots.remove(slot);
        } else {
            value = null;
        }
        RuntimeNodeState state = nodeStates == null ? null : nodeStates.get(physicalNodeId);
        if (state != null) state.releaseResult();
        if (batchFailureChecks != null && value != null) batchFailureChecks.remove(value);
    }
    public RuntimeCache runtimeCache() { return runtimeCache; }
    /**
     * @deprecated 仅为源兼容保留。直接访问不会生成缓存统计，核心执行器应使用 runtimeCache()。
     */
    @Deprecated(forRemoval = false)
    public Map<Object, Object> cacheRegistry() { return runtimeCache.valuesView(); }
    public Map<String, RuntimeNodeState> nodeStates() {
        if (nodeStates == null) nodeStates = new LinkedHashMap<>();
        return nodeStates;
    }

    public RuntimeNodeState state(String physicalNodeId) {
        return nodeStates().computeIfAbsent(physicalNodeId, RuntimeNodeState::new);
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

}
