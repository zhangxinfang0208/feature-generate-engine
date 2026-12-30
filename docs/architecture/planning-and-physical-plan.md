# 只读规划分析、物理计划生成与槽位生命周期设计

本文覆盖规划分析（C8）、物理计划生成（C9/C10）、槽位存活期释放，以及全部 **11 条物理改写规则**（10 条标准装配 + 1 条可选示例）。

> [!TIP]
> 想先从教学视角看懂「一条融合如何从逻辑节点走到执行器」，建议配合阅读 [物理节点融合讲解](physical-node-fusion.md)；想接入新的业务融合扩展，见 [算子语义、物理改写与缓存扩展规范](operator-optimization-extension.md)。

## 1. 规划分析与物理计划五阶段全景

```mermaid
flowchart TD
    LDag["不可变 LogicalDag（L1）"] --> Opt["只读规划分析（C8）"]
    Opt -->|"产出外部元数据，不改原图"| Meta["OptimizedLogicalPlan（含 5 项规划事实）"]

    subgraph Planner["PhysicalPlanner 五阶段生成（C9 / C10）"]
        P1["1. 终态 seq_max_length 下推判定"] --> P2["2. 改写规则匹配与冲突仲裁"]
        P2 --> P3["3. 构建物理节点影响特征归因表"]
        P3 --> P4["4. 拓扑序 L1 → L2 转换与槽位分配"]
        P4 --> P5["5. 校验全部根特征均有唯一输出槽"]
    end

    Meta --> P1
    P5 --> Life["静态计算 SlotRelease 与峰值槽数"]
    Life --> PPlan["不可变 PhysicalPlan（L2）"]
```

> **举例（`hit_count` 如何压减节点）**：输入的逻辑图有 7 个节点（2 个源、2 个源输出、1 个 `find_indices`、1 个 `get_seq_length`、1 个根输出）。阶段 2 命中 `sequence-frequency` 规则后跳过 `find_indices`，最终物理计划只剩 **6 个**物理节点，其中一个 `SPECIALIZED/sequence-match` 直接接两个源输出槽。

## 2. 只读规划事实（C8）

规划分析器在不修改任何逻辑节点的前提下，为每个节点计算出 5 项事实，全部存放在外部 `PlannerMetadata` 中：

| 规划事实 | 计算思路 | 后续用途 |
| --- | --- | --- |
| 引用计数 `referenceCount` | 累计全图指向该节点的输入边总数（同对节点多边也累加） | 融合安全判定（被消费中间节点须独占）与终态长度下推 |
| 可达根集合 `reachableRootNodeIds` | 单遍逆拓扑序传播每个根输出可达的所有上游 | 追踪节点影响哪些根特征 |
| 恢复需求 `failureRecoveryRequired` | 单遍逆拓扑序传播：只要下游存在带非空 `dft` 的输出边界即标为需要 | 决定恢复路径的 Batch 内核类型，并过滤不支持恢复的融合规则 |
| 缓存资格 `cacheEligible` | 算子节点要求同时声明确定性与无副作用；其余节点默认为可缓存 | 融合规则匹配前置条件与缓存策略决策 |
| 估算体积 `estimatedSizeBytes` | 固定估算：序列 4096B、索引 2048B、标量/其他 8B | 规划期规模参考 |

> **举例（4 节点小图的 5 项事实）**：假设 `pos = find_indices(tags, key)` 同时供给根 `f_cnt`（带 `dft = 0`）和根 `f_len`（无 `dft`），则：
>
> | 节点 | `referenceCount` | `reachableRootNodeIds` | `failureRecoveryRequired` | `cacheEligible` | `estimatedSizeBytes` |
> | --- | ---: | --- | :---: | :---: | ---: |
> | `pos`（序列） | 2（共享！） | `{f_cnt, f_len}` | `true`（受 `f_cnt` 影响） | `true` | 4096 |
> | `f_cnt`（根） | 0 | `{f_cnt}` | `true`（自带 `dft`） | `true` | 8 |
> | `f_len`（根） | 0 | `{f_len}` | `false` | `true` | 8 |

## 3. 物理策略固化与槽位生命周期

### 3.1 通用节点策略决策表（C10）

未被融合规则消费的逻辑节点会按以下确定规则固化执行策略，请求热路径绝不重新判断：

| 策略维度 | 离线环境（`OFFLINE`） | 在线请求共享（不含 `ITEM`） | 在线候选批（含 `ITEM`） |
| --- | --- | --- | --- |
| 执行阶段 `ExecutionStage` | `OFFLINE_BATCH` | `REQUEST_SHARED` | `CANDIDATE_BATCH` |
| 执行模式 `ExecutionMode` | `BATCH` | `REQUEST` | `BATCH` |
| 缓存策略 `CachePolicy` | `NONE` | 可缓存时标 `REQUEST`（预留） | `NONE` |
| 物化策略 `MaterializationPolicy` | 序列为 `VIEW`，其余为 `LAZY` | 同左 | 同左 |

算子节点还会额外固化三项运行契约：

- **调用分派策略**：统一为 `SINGLE_OR_BATCH_BY_INPUT_DOMAIN`（按输入句柄域选择 Single 或 Batch）。
- **批内核类型**：若节点处于恢复必需路径，则选用支持逐行恢复的内核类型（不支持恢复的旧原生扩展自动降级为 `SCALAR_ADAPTER`）；否则按原注册类型。
- **序列视图模式**：算子声明支持视图时固化为 `DIRECT`（零拷贝透传），否则固化为 `MATERIALIZE`（内核边界按需物化一次）。

终态输出长度下推（`terminalLimit`）：仅当输出特征是根输出、形状为 `SEQUENCE`、输出节点自身无下游消费、且其直接生产者仅被它独占引用时，才允许把 `seq_max_length` 下推到融合执行器内部做提前截断。

### 3.2 槽位存活期与中间槽即时释放

物理计划在构建期静态扫描所有节点：为每个非根输出槽找出**最后一个消费它的下游节点**，并将该槽位挂载到那个节点的释放清单（`SlotRelease`）上，同时模拟出全图理论峰值存活槽数 `peakLiveSlots`。

```mermaid
flowchart LR
    N1["节点 1\n产出 slot:1"] --> N2["节点 2\n消费 slot:1\n产出 slot:2"]
    N2 -->|"执行后释放 slot:1"| N3["节点 3\n消费 slot:2\n产出 slot:3"]
    N3 -->|"执行后释放 slot:2"| N4["节点 4（根输出）\n消费 slot:3\n产出 slot:4"]
    N4 -->|"执行后释放 slot:3；保留根 slot:4"| Done["返回最终结果"]

    style N4 fill:#eef7ee,stroke:#4a8c4a
```

运行时在默认生产模式下每执行完一个节点就立即清空到期槽位的值句柄、缺失标记与失败检查缓存，避免大特征图执行期大量中间序列长期驻留内存。

> **举例（策略、峰值槽与下推）**：
> - **同算子不同固化策略**：`add(user_score, 1)` 在离线是 `OFFLINE_BATCH`/`BATCH`，在线共享域是 `REQUEST_SHARED`/`REQUEST`，换成 `add(user_score, item_price)` 在线则是 `CANDIDATE_BATCH`/`BATCH`。
> - **峰值槽减半**：上图 4 节点链若不释放需常驻 **4 个槽**；节点 2 后立即释放 `slot:1`、节点 3 后释放 `slot:2`，整个执行期同时存活的槽位峰值降为 **2 个**。
> - **`terminalLimit` 下推**：根序列特征配 `seq_max_length = 10` 且上游融合节点仅被它独占时，融合执行器只拼接前 10 项；若该融合节点同时还被另一个需要完整序列的特征复用，则禁止下推。

## 4. 典型多节点融合前后对比

以线上高频的「时间分桶」表达链 `to_bigint(log_base(add(calc_delta_seq(slice_by_indices(ts, pos), base, {"divisor":3600,"need_ceil":1}), 1), 2, 64))` 为例：

```mermaid
flowchart LR
    subgraph Before["融合前（5 个逻辑节点，逐层物化中间序列）"]
        B1["SLICE"] --> B2["DELTA"] --> B3["ADD"] --> B4["LOG_BASE"] --> B5["TO_BIGINT"]
    end

    subgraph After["融合后（1 个 SPECIALIZED 物理节点）"]
        Ext["外部输入：pos / ts / base / 配置与常量"] --> F["SPECIALIZED/sequence-transform\n（sequence-time-bucket）\n按位置一次算完并缓存"]
    end

    Before -.->|"消除 4 个中间槽与 4 次批调度"| After

    style F fill:#eef3fb,stroke:#3b6ea5
```

> **举例（时间分桶实际数值）**：假设 `ts = [1000, 6400]`、`pos = [0, 1]`、`base = 10000`、`inc = 1`、`logBase = 2`、`upper = 64`：
> - **带配置 `{"divisor":3600,"need_ceil":1}`**：`[1000, 6400]` → `delta ceil: [3.0, 1.0]` → `add: [4.0, 2.0]` → `log_base: [2.0, 1.0]` → 最终 **`[2, 1]`**；
> - **省略第 3 个配置参数**（按默认 `BASE_MINUS_ELEMENT`、`divisor = 1.0`、`need_ceil = false` 计算）：`delta: [9000.0, 3600.0]` → `add: [9001.0, 3601.0]` → `log_base: [6.0, 6.0]`（受上限 `64` 截断）→ 最终 **`[6, 6]`**。
> - 两种写法均命中 `sequence-time-bucket` 融合；融合后在 `TimeBucketKernel` 内按位置一次算完，省掉 4 个中间槽且重叠候选位置可复用缓存。

诊断技巧：调用 `engine.describePhysicalPlan()` 查看每个节点；命中融合的节点会显示 `executor=SPECIALIZED/...`、消费的逻辑节点列表 `logical=[...]` 以及规则名 `rewriteRuleId`。

## 5. 物理改写注册、冲突仲裁与 11 条规则全集

### 5.1 冲突仲裁流水线

默认底层注册表 `PhysicalRewriteRegistry.standard()` 是**空的**；标准融合规则通过 `FusionExtension.standard()` 在开启 `fusionEnabled(true)` 后统一装配（包含 `SequenceMatchFusion`、`SequenceFirstMatchFusion`、`SequenceTransformFusion` 三个扩展，共 **10 条标准规则**，且全部支持在线序列借用）。第 11 条 `CountAfterKeyedSequenceFilterRule` 为可选低层示例，需手动注册。

```mermaid
flowchart LR
    Match["遍历拓扑序节点 × 已注册规则收集候选"] --> Verify["校验规则 ID / 优先级 / 根 / 执行器 ID 一致性"]
    Verify --> Sort["四级确定性排序：\n1. priority 降序\n2. estimatedBenefit 降序\n3. root 拓扑序升序\n4. ruleId 字典序升序"]
    Sort --> Pick{"贪心检查"}
    Pick -->|"消费节点含恢复需求\n但规则不支持恢复"| Skip["跳过"]
    Pick -->|"消费节点与已接受集合重叠"| Skip
    Pick -->|"安全且互不重叠"| Accept["接受并锁定消费节点集合"]
```

### 5.2 全部 11 条改写规则汇总（按优先级降序）

所有 11 条规则的物化策略均为 `LAZY`，且均声明支持失败恢复（`failureRecoverySupported = true`）；所有规则**仅在 `ONLINE` 环境生效**。

| # | 规则 / `ruleId` | 优先级 | 执行器 | 匹配模式 | 所属扩展 |
| ---: | --- | ---: | --- | --- | --- |
| 1 | `SequenceFirstMatchRule`<br>`sequence-first-match` | 230 | `sequence-first-match` | 首元素 ← 切片 ← 位置匹配 | `SequenceFirstMatchFusion` |
| 2 | `SequencePresenceRule`<br>`sequence-presence` | 210 | `sequence-match` | `min(长度(位置匹配), 1)`（存在性 0/1） | `SequenceMatchFusion` |
| 3 | `SequenceFrequencyRule`<br>`sequence-frequency` | 200 | `sequence-match` | `长度(位置匹配)`（频次计数） | `SequenceMatchFusion` |
| 4 | `SequenceTimeBucketRule`<br>`sequence-time-bucket` | 200 | `sequence-transform` | 切片 → 时间差 → 加法 → 对数 → 转长整 | `SequenceTransformFusion` |
| 5 | `PositionIntersectionCountRule`<br>`position-intersection-count` | 190 | `sequence-transform` | `长度(交集(位置A, 位置B))`（只计数） | `SequenceTransformFusion` |
| 6 | `GroupCountZipRule`<br>`group-count-zip` | 185 | `sequence-transform` | `分组计数拼接(双列拼接)`（仅限共享域） | `SequenceTransformFusion` |
| 7 | `PositionIntersectionRule`<br>`position-intersection` | 180 | `sequence-transform` | `交集(位置A, 位置B)`（保留有序下标） | `SequenceTransformFusion` |
| 8 | `SequenceElementWiseRule`<br>`sequence-element-wise` | 175 | `sequence-transform` | 切片 + 任意长度线性逐元素算子链 | `SequenceTransformFusion` |
| 9 | `SliceDeltaRule`<br>`slice-delta` | 170 | `sequence-transform` | 切片 → 时间差计算 | `SequenceTransformFusion` |
| 10 | `SequenceZipRule`<br>`sequence-zip` | 170 | `sequence-transform` | 嵌套纯 `zip_concat` 与叶切片树 | `SequenceTransformFusion` |
| 11 | `CountAfterKeyedSequenceFilterRule`<br>`count-after-keyed-sequence-filter` | 100 | `sequence-key-count` | 单参数计数直接接收双参数按键过滤的结果，输入为无默认值的共享事件序列 | **未默认注册**（手动启用） |

### 5.3 核心守卫与安全边界说明

- **独占与非根保护**：除个别保留自身共享能力的根节点（如 `SequenceFrequencyRule` 的计数根、`SequenceElementWiseRule` 的最顶层根）外，所有被吞并的中间节点都必须非根且仅被下游引用 1 次；不穿过具名特征的默认值边界。
- **域与类型限定**：
  - `sequence-first-match`、`sequence-presence`、`sequence-frequency` 要求标签序列为非 `ITEM` 共享字符串序列源，查询键为 `ITEM` 域字符串标量源；
  - `sequence-presence` 严格要求右操作数是 `INT` 常量 `1`（若为 `2` 或计数节点被多处共享，则回退为只融合计数根）；
  - `sequence-time-bucket` 要求处于 `ONLINE` 环境；`times` 为不含 `ITEM` 域的共享数值序列，`clock` 为不含 `ITEM` 域的共享数值标量；`positions` 为含 `ITEM` 域的 `POSITIONS` 算子或受支持的 `PositionIntersection` 节点；中间 `slice`/`delta`/`add`/`log_base` 均为 `ITEM` 域、可缓存、独占非根节点；`increment`/`base`/`upper` 为数值字面量（若 `delta` 传 3 参则第 3 参须为 `OBJECT` 字面量），且能通过 `TimeBucketKernel` 常量折叠校验；
  - `position-intersection*` 保留两侧位置匹配节点作为外部输入，以便多个特征共享同一份匹配结果；单节点交集替换（`position-intersection`）不计入多节点融合数；
  - `group-count-zip` 仅限非 `ITEM` 共享域的双字符串序列源；
  - `sequence-zip` 仅折叠纯序列拼接（不含显式分隔符标量），且至少消费一个嵌套拼接或叶切片；按消费节点数作为仲裁收益，优先选更大融合。
- **执行域固化**：`position-intersection*`、`slice-delta`、`sequence-zip` 随根节点是否包含 `ITEM` 域自动固化为候选批或请求共享阶段。

> **举例（存在性 vs 频次冲突仲裁）**：表达式 `min(get_seq_length(find_indices(tags, key)), 1)` 会同时匹配 `sequence-presence`（优先级 **210**）和 `sequence-frequency`（优先级 **200**）。仲裁器优先选 210 直接输出 `0/1` 并跳过重叠的 200；若把上限改成 `2`，或把中间 `get_seq_length` 计数节点再被另一个特征引用，则 210 不再匹配，自动回退为 200 保留完整频次供下游共用。

## 6. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 只读规划分析（C8） | [`planning/LogicalDagOptimizer.java`](../../src/main/java/com/example/featuredag/planning/LogicalDagOptimizer.java) / [`NodePlanningMetadata.java`](../../src/main/java/com/example/featuredag/planning/NodePlanningMetadata.java) / [`PlannerMetadata.java`](../../src/main/java/com/example/featuredag/planning/PlannerMetadata.java) / [`OptimizedLogicalPlan.java`](../../src/main/java/com/example/featuredag/planning/OptimizedLogicalPlan.java) |
| 物理计划与槽位释放 | [`physical/PhysicalPlanner.java`](../../src/main/java/com/example/featuredag/physical/PhysicalPlanner.java) / [`PhysicalPlan.java`](../../src/main/java/com/example/featuredag/physical/PhysicalPlan.java) / [`PhysicalNode.java`](../../src/main/java/com/example/featuredag/physical/PhysicalNode.java) |
| 策略枚举与执行器 ID | [`physical/`](../../src/main/java/com/example/featuredag/physical/) |
| 改写注册与仲裁 | [`physical/rewrite/PhysicalRewriteRegistry.java`](../../src/main/java/com/example/featuredag/physical/rewrite/PhysicalRewriteRegistry.java) / [`PhysicalRewrite.java`](../../src/main/java/com/example/featuredag/physical/rewrite/PhysicalRewrite.java) |
| 变换计划与匹配支撑 | [`physical/rewrite/SequenceTransform.java`](../../src/main/java/com/example/featuredag/physical/rewrite/SequenceTransform.java) / [`ElementWisePlan.java`](../../src/main/java/com/example/featuredag/physical/rewrite/ElementWisePlan.java) / [`SequenceMatchSupport.java`](../../src/main/java/com/example/featuredag/physical/rewrite/SequenceMatchSupport.java) / [`PositionIntersectionSupport.java`](../../src/main/java/com/example/featuredag/physical/rewrite/PositionIntersectionSupport.java) / [`SequenceProjectionSupport.java`](../../src/main/java/com/example/featuredag/physical/rewrite/SequenceProjectionSupport.java) |
| 全部 11 条改写规则 | [`physical/rewrite/`](../../src/main/java/com/example/featuredag/physical/rewrite/) |
