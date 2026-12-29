# 运行时执行引擎、值句柄模型与内存缓存架构

本文用图示说明运行时执行引擎（`runtime` 包）如何高效执行物理计划：包括在线预绑定槽位数组、五类物理执行器分派、统一值句柄与事件序列零拷贝视图、缺失传播与失败恢复协同，以及请求级缓存和 4 个专用融合执行器。观测模块见 [运行时观测闭环](runtime-observability.md)。

## 1. `DagRuntime` 节点执行主循环

在线环境初始化时会生成预绑定的 `BoundOnlinePlan`：将命名槽位映射为稠密整数下标数组，并预先解析全部算子内核与专用执行器，请求热路径直接用数组下标读写槽位（仅当旧扩展主动读取 Map 视图时才按需转换一次）。离线与分组批沿用有序槽位 Map。

```mermaid
flowchart TD
    Start["按拓扑序取出下一个物理节点"] --> MissCheck{"开启了缺失传播且\n全部输入单元均缺失？"}
    MissCheck -->|"是（且为算子或融合节点）"| Short["直接短路：产出全 null 句柄"]
    MissCheck -->|"否"| Dispatch{"按 ExecutorType 分派"}

    Dispatch -->|"SOURCE_BINDING"| E1["源绑定：严格模式回填/报错\n或缺失传播记录 MissingRows"]
    Dispatch -->|"LITERAL"| E2["字面量包装（保留借用视图）"]
    Dispatch -->|"GENERIC_OPERATOR"| E3["按输入句柄域选 Single / Batch\n健康行投影与局部失败散射"]
    Dispatch -->|"SPECIALIZED"| E4["路由至已预绑定的专用融合执行器"]
    Dispatch -->|"FEATURE_OUTPUT"| E5["收敛缺失/失败/空值边界 dft\n并执行输出数值宽化"]

    Short --> Release["按 SlotRelease 清空到期中间槽"]
    E1 --> Release
    E2 --> Release
    E3 --> Release
    E4 --> Release
    E5 --> Release
    Release --> Next{"还有下一节点？"}
    Next -->|"是"| Start
    Next -->|"否"| Out["收集根输出并返回 ExecutionResult"]
```

> **举例（融合 `hit_count` 的 6 槽数组走查）**：1 笔 2 候选在线请求在 `BoundOnlinePlan` 里分配 `slots[0..5]`：`slots[0]` 为 `source:user_tags`，`slots[1]` 为源输出边界 `feature:user_tags`，`slots[2]` 为 `source:item_tag`，`slots[3]` 为源输出边界 `feature:item_tag`，`slots[4]` 由融合节点 `SPECIALIZED/sequence-match` 读取 `slots[1]`、`slots[3]` 产出计数列并释放到期中间槽，`slots[5]` 为根输出 `feature:hit_count`。整个过程零 Map 查找。

## 2. `ValueHandle` 密封值模型与事件序列零拷贝视图

所有逻辑节点之间传递的值都封装在密封接口 `ValueHandle` 内，批处理维与事件视图都对逻辑层透明。

```mermaid
classDiagram
    class ValueHandle {
        <<sealed interface>>
        +shape() ValueShape
    }
    class ScalarValue
    class CandidateVectorValue
    class OfflineBatchValue
    class RequestBatchValue
    class CandidateBatchValue
    class ListSequenceValue
    class IndexValue
    class FailedValueHandle
    class SequenceValue {
        <<sealed interface>>
    }
    class SequenceBlock {
        +String sequenceId
        +long version
        +不可变事件 Map 列表
    }
    class SequenceView {
        +直接指向原始 baseBlock（链拍平）
    }
    class SequenceSelection {
        <<sealed interface>>
    }
    class RangeSelection
    class IndexSelection
    class BitmapSelection

    ValueHandle <|.. ScalarValue
    ValueHandle <|.. CandidateVectorValue
    ValueHandle <|.. OfflineBatchValue
    ValueHandle <|.. RequestBatchValue
    ValueHandle <|.. CandidateBatchValue
    ValueHandle <|.. ListSequenceValue
    ValueHandle <|.. IndexValue
    ValueHandle <|.. FailedValueHandle
    ValueHandle <|.. SequenceValue
    SequenceValue <|.. SequenceBlock
    SequenceValue <|.. SequenceView
    SequenceView --> SequenceBlock : "零拷贝引用底表"
    SequenceView --> SequenceSelection : "逻辑选中范围"
    SequenceSelection <|.. RangeSelection
    SequenceSelection <|.. IndexSelection
    SequenceSelection <|.. BitmapSelection
```

- **内部零复制移交**：引擎内部新生成的列向量和批值句柄通过包内 `owned` 构造直接复用底层数组，不对外部调用方暴露可变引用。
- **事件视图自动拍平**：连续多次过滤或切片后，`SequenceView` 永远直接指向最底层的 `SequenceBlock`，避免多层跳转。若选中下标连续则自动选用 `RangeSelection`（O(1) 区间），否则选用 `IndexSelection` 保留顺序与重复项。

> **举例（零拷贝拍平视图）**：原 `SequenceBlock` 有 5 条点击事件 `[e0, e1, e2, e3, e4]`。第一次过滤命中连续下标 `[1, 2, 3]`，生成轻量 `RangeSelection(1, 4)`；再对其切片取 `[0, 2]`，引擎直接拍平成指向原底表的 `IndexSelection([1, 3])`，全程没有复制任何事件 Map。

## 3. 在线分组批与列式上下文内存布局

```mermaid
flowchart LR
    subgraph Grouped["在线分组批展平布局"]
        G0["组 0: user-a（3 候选）"] --> Flat["展平 candidates = [a0, a1, a2, b0, b1]"]
        G1["组 1: user-b（2 候选）"] --> Flat
        G2["组 2: user-c（0 候选）"] --> Flat
        Flat --> Off["groupOffsets = [0, 3, 5, 5]\ncandidateGroupIndex = [0, 0, 0, 1, 1]"]
    end

    subgraph Columnar["在线列式上下文布局"]
        CMap["candidateColumns:\nprice → [99, 50]\ntags → [[a,b], [c]]"] --> Fast["标准 SOURCE_BINDING 直接按列读取"]
        CMap -.->|"仅旧扩展遍历行时"| Lazy["懒生成只读单行视图"]
    end
```

分组批在全批范围只调度一次物理计划；请求级输入按组广播到对应候选区间，所有批内缓存键和异常定位都带上 `groupIndex`，确保不同用户间绝不串扰。

> **举例（展平下标反查定位）**：上图里展平候选下标 `3`（即 `b0`）查表得 `groupIndex = 1`（`user-b`），组内偏移为 `3 - groupOffsets[1] = 3 - 3 = 0`；若 `b0` 报错，异常会精确报告「组 1（`user-b`）第 0 个候选」。而 `user-c` 虽然有 0 个候选，仍会保留其请求级特征输出位置。

## 4. 缺失传播与算子失败边界恢复协同

```mermaid
flowchart TD
    InMiss["BASE 输入缺失\n（propagateMissingInputs = true）"] --> MR["生成 MissingRows 位集\n（无缺失 null / 局部 BitSet / 全缺 ALL 单例）"]
    MR -->|"跨阶段广播"| MR2["全缺单元直接跳过下游算子"]

    OpErr["健康单元在算子内抛 RuntimeException"] --> Fail["封装为 EvaluationFailure\n（Single 走 FailedValueHandle / Batch 按行记录）"]
    Fail --> Proj["下游 Batch 仅投影健康行进内核\n结果与新失败按原下标散射"]

    MR2 --> Boundary{"FEATURE_OUTPUT\n特征输出边界"}
    Proj --> Boundary

    Boundary -->|"无 dft 且存在失败/根缺失"| Throw["抛出 FeatureEvaluationException\n保留原始 cause 与精确位置"]
    Boundary -->|"有非空 dft"| Recover["只替换缺失/失败/空值单元\n（开启缺失传播时保留合法空序列 []）"]
    Recover --> Widen["按需执行整数 → BIGINT / DOUBLE 边界宽化"]
```

> **举例（3 个候选混合场景）**：开启缺失传播且某衍生特征配了 `dft = -1`，3 个候选输入分别是 `[正常, 缺失, 算子异常]`。执行过程：第 1 行直接短路跳过算子；只有第 0 行和第 2 行进入 Batch 内核，其中第 2 行捕获局部失败；最终在 `FEATURE_OUTPUT` 边界散射并替换缺失与失败行，输出 **`[正常结果, -1, -1]`**。若第 0 行本身产出了合法空序列 `[]`，则会原样保留为 `[]`。

## 5. 请求级缓存、序列索引与 4 个专用融合执行器

### 5.1 请求级缓存（`RuntimeCache`）

`RuntimeCache` 仅存活于单次请求或单次批调用内，拒绝 `null` 键与值以做到单次查找判命中。统计按 5 类 `CacheKind` 独立汇总（恒满足 `hits + misses == lookups`）：

| 缓存类别 | 缓存单位 / 含义 | 归属执行器 |
| --- | --- | --- |
| `SEQUENCE_INDEX` | 某组某域下具体事件序列的倒排索引 | `SequenceKeyCountExecutor` |
| `SEQUENCE_COUNT` | 某组某域某序列下单个归一化键的计数 | `SequenceKeyCountExecutor` |
| `TIME_BUCKET` | 时间分桶融合链的按组位置结果表 | `SequenceTransformExecutor` |
| `ELEMENT_WISE` | 通用逐元素融合链的按组位置结果表 | `SequenceTransformExecutor` |
| `STANDALONE_POSITION` | 仅汇总批内独立位置表计数（内容不驻留请求缓存） | `DagRuntime` 汇总上报 |

### 5.2 四个专用融合执行器

| 执行器 | 对应执行器 ID | 核心加速思路 |
| --- | --- | --- |
| `SequenceKeyCountExecutor` | `sequence-key-count` | 组内归一化键去重 + 两级请求级缓存（建一次索引，重复键直接查计数） |
| `SequenceMatchExecutor` | `sequence-match` | 首行全量线性扫描（即使存在性模式也扫至末尾保尾错），后续行懒建单份计数哈希索引 |
| `SequenceFirstMatchExecutor` | `sequence-first-match` | 首行扫描保留越界语义，后续行懒建位置索引，末项越界校验后只读第一个命中元素 |
| `SequenceTransformExecutor` | `sequence-transform` | 统一承载有序交集、逐元素融合链、无 `#` 双列分组拼接、切片时间差与多列拼接；对「2 条同下标共享字符串切片列 + 1 条时间分桶位置结果」提供字符串拼接缓存快捷路径 |

> **举例（365 条历史 × 200 个候选的实际元素读取对比）**：某用户有 365 条历史类目，200 个候选商品涉及 15 个去重类目。不同路径的实际行为如下：
>
> | 执行路径 | 历史元素读取次数 | 关键差异 |
> | --- | ---: | --- |
> | 概念上的朴素逐行扫描 | 73,000（200×365） | 无索引复用时的理论上限 |
> | **关闭融合**：`FindIndicesOperator` 原生 Batch | **365** | 同组相邻行共享字符串序列时，首行直接调用 `tryStringPositions` 建位置索引；但仍需产出 200 份中间下标列表并再调度 `get_seq_length` |
> | **开启融合**：`SequenceMatchExecutor` | **730** | 首行完整线性扫描 365 个元素（保留尾错语义），第 2 行建立计数索引再读 365 个元素；后续 199 个候选仍**逐候选查表**（不做组内 key 去重） |
>
> - **与 `SequenceKeyCountExecutor` 的区别**：组内 key 去重并仅按 15 个唯一键缓存计数结果的是 `SequenceKeyCountExecutor`（索引 + 计数两级缓存），不是 `SequenceMatchExecutor`。
> - **收益口径**：`SequenceMatchExecutor` 融合的主要潜在收益在于省去 200 份中间下标列表、对象分配与额外节点调度；元素读取次数本身不等同于最终耗时优劣，须按基准实测判断。

### 5.3 外部物化与序列视图适配

- **`ExternalValueMaterializer`**：在编码期递归生成只读外部容器，并同步完成 `seq_max_length` 前缀截断；对未截断的 `Positions`、`StringSequence` 与匹配长度的 `StringProjection` 直接零复制返回。
- **`SequenceViewArgumentAdapter`**：按物理计划固化的视图模式，支持视图的算子直接透传零拷贝视图；不支持的算子在单次调用/单组内按对象身份只物化一次。

## 6. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 执行主循环与预绑定 | [`runtime/DagRuntime.java`](../../src/main/java/com/example/featuredag/runtime/DagRuntime.java) |
| 五模式上下文与列式/缺失表示 | [`runtime/ExecutionContext.java`](../../src/main/java/com/example/featuredag/runtime/ExecutionContext.java) / [`DecodedCandidateColumn.java`](../../src/main/java/com/example/featuredag/runtime/DecodedCandidateColumn.java) / [`ColumnarCandidateValues.java`](../../src/main/java/com/example/featuredag/runtime/ColumnarCandidateValues.java) / [`MissingRows.java`](../../src/main/java/com/example/featuredag/runtime/MissingRows.java) |
| 值句柄与事件序列零拷贝视图 | [`runtime/ValueHandle.java`](../../src/main/java/com/example/featuredag/runtime/ValueHandle.java) / [`SequenceBlock.java`](../../src/main/java/com/example/featuredag/runtime/SequenceBlock.java) / [`SequenceView.java`](../../src/main/java/com/example/featuredag/runtime/SequenceView.java) / [`SequenceSelection.java`](../../src/main/java/com/example/featuredag/runtime/SequenceSelection.java) |
| 请求级缓存与倒排索引 | [`runtime/RuntimeCache.java`](../../src/main/java/com/example/featuredag/runtime/RuntimeCache.java) / [`SequenceKeyIndex.java`](../../src/main/java/com/example/featuredag/runtime/SequenceKeyIndex.java) / [`SequenceIndexRegistry.java`](../../src/main/java/com/example/featuredag/runtime/SequenceIndexRegistry.java) |
| 4 个专用融合执行器 | [`runtime/SequenceKeyCountExecutor.java`](../../src/main/java/com/example/featuredag/runtime/SequenceKeyCountExecutor.java) / [`SequenceMatchExecutor.java`](../../src/main/java/com/example/featuredag/runtime/SequenceMatchExecutor.java) / [`SequenceFirstMatchExecutor.java`](../../src/main/java/com/example/featuredag/runtime/SequenceFirstMatchExecutor.java) / [`SequenceTransformExecutor.java`](../../src/main/java/com/example/featuredag/runtime/SequenceTransformExecutor.java) |
| 外部物化与视图适配 | [`runtime/ExternalValueMaterializer.java`](../../src/main/java/com/example/featuredag/runtime/ExternalValueMaterializer.java) / [`SequenceViewArgumentAdapter.java`](../../src/main/java/com/example/featuredag/runtime/SequenceViewArgumentAdapter.java) |
