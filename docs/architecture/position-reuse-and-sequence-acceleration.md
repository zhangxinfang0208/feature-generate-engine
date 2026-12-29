# 位置复用、序列容器与批内加速子系统设计

本文用图示讲解在线高扇出候选场景的底层加速体系：只读序列容器家族、开放寻址哈希索引、独立算子批内位置复用状态机、融合路径跨算子位置缓存，以及五个专用加速组件。

## 1. 两层位置复用架构

同一个用户请求下往往有数百个候选，各候选经 `slice_by_indices` 切出高度重叠的历史位置。引擎提供两套互补的位置复用机制，消除重复计算与对象分配：

```mermaid
flowchart LR
    UserSeq["共享历史序列（如 365~1000 项）"] --> Slice["各候选重叠切片（slice_by_indices）"]
    Slice --> Mode{"表达式是否命中融合？"}
    Mode -->|"已融合（fusionEnabled = true）"| EWC["ElementWiseCache\n融合链内按位置缓存最终结果\n存活于单请求 RuntimeCache"]
    Mode -->|"独立算子（standalonePositionReuseEnabled = true）"| BPR["BatchPositionReuse\n单算子批内按底表位置复用\n输出继续保留下标供下游延续"]
    EWC --> Out["按原切片下标投影返回"]
    BPR --> Out
```

| 维度 | 融合路径 `ElementWiseCache` | 独立算子 `BatchPositionReuse` |
| --- | --- | --- |
| 开启开关 | `fusionEnabled(true)` | `standalonePositionReuseEnabled(true)` |
| 缓存范围 | 整条融合计算链 | 单个独立算子的一次在线候选批调用 |
| 生命周期 | 单请求级 `RuntimeCache`（`TIME_BUCKET`/`ELEMENT_WISE`） | 单节点 Batch 内局部存活，结束仅上报计数 |
| 覆盖算子 | 逐元素融合链与时间分桶链 | 10 个 `PositionReusableOperator` + 3 个原生位置复用内核 |

> **举例（访问 10 次只算 4 次）**：同组 3 个候选分别切同一条 5 项历史序列的 `[0, 1, 3]`、`[0, 2, 3]`、`[0, 1, 2, 3]`。总共访问 **10 个**位置，位置复用只计算位置 0、1、2、3 共 **4 次**；从未被访问过的位置 4 即使里面是非法值，也不会读取或报错。

## 2. `SequenceList` 只读容器家族与原语列

```mermaid
classDiagram
    class SequenceList {
        <<abstract List + RandomAccess>>
    }
    class Borrowed {
        +同步借用外部列表（零拷贝）
    }
    class Snapshot {
        +不可变 Object 数组
    }
    class Positions {
        +严格升序 int 下标数组
        +Builder 初始容量 8 按需倍增
    }
    class DoubleBase {
        +原生 double 数组（无装箱）
    }
    class LongBase {
        +原生 long 数组（无装箱）
    }
    class Selection {
        +直接指向底表 base 与 int 下标数组
        +嵌套切片自动拍平
    }
    class StringProjection {
        +String 数组底表投影
        +懒缓存 StringSequence 快照
    }
    class IndexKey {
        +包装 int 下标数组用于精确切片查表
    }

    SequenceList <|-- Borrowed
    SequenceList <|-- Snapshot
    SequenceList <|-- Positions
    SequenceList <|-- DoubleBase
    SequenceList <|-- LongBase
    SequenceList <|-- Selection
    Selection <|-- StringProjection
    SequenceList ..> IndexKey : "稀疏切片键"
```

三大关键收益：

- **切片链拍平**：对切片再次切片时直接映射到最底层 `base`，不产生多层嵌套转发。
- **O(1) 升序越界校验**：下标来自 `Positions`（严格升序非负）时，只需验证末项小于底表长度即可共享下标数组。
- **原语无装箱通道**：`calc_delta_seq`、`add`、`log_base`、`to_bigint`、`zip_concat` 等可直接读写 `double[]`/`long[]`/`String[]` 原语列，跳过装箱与拆箱。

> **举例（拍平与连续原语传递）**：对 `base = [10, 20, 30, 40, 50]` 先切 `[1, 3, 4]` 得到 `[20, 40, 50]`，再切 `[0, 2]` 时直接拍平成指向 `base` 的 `[1, 4]`（结果 `[20, 50]`）。在 `calc_delta_seq → add → log_base → to_bigint` 链上，每一层都用原生 `double[]`/`long[]` 承载新底表并透传同一份不可变下标，下游可连续复用。

## 3. `SequenceMatchIndex` 开放寻址索引结构

为避免单次调用内构建 `HashMap` 产生大量 `Entry` 对象与装箱开销，位置与计数查询共用轻量开放寻址哈希表（最大 16,384 槽、Fibonacci 乘数散列、最多线性探测 16 步）：

```mermaid
flowchart LR
    Key["查询键 key（支持 null）"] --> Hash["Fibonacci 散列\n最多线性探测 16 步"]
    Hash -->|"命中槽位"| Slots["开放寻址表（最大 16,384 槽）\n槽值 = 0 表示空槽\n槽值 = 1-based 最新命中位置"]
    Hash -->|"超过 16 步仍冲突"| Overflow["局部溢出 HashMap"]
    Slots --> Chain["previous 数组（逆序单链表）\n仅位置模式分配"]
    Chain --> LazyPos["首次查询时按升序物化 Positions\n或用 BitSet 合并多目标命中"]
```

计数与存在性模式不需要分配 `previous` 位置链与下标列表；`find_indices` 的字符串热路径还会跳过非字符串元素检查失败时的无谓建表。

> **举例（位置链还原升序下标）**：扫描 `["a", "b", "a", "c", "a"]` 时，键 `"a"` 在表槽记录最新 1-based 位置 **`5`**，`previous` 链依次指向 **`5 → 3 → 1 → 0`**；首次查询 `"a"` 时按逆序减 1 还原出升序不可变下标 **`[0, 2, 4]`**。

## 4. `BatchPositionReuse` 独立位置复用状态机

仅在**多行在线候选批**、且底表长度不超过 **4,096** 时触发。换请求组时重置当前位置表与全部探测状态；同一请求组内，**已确认的位置表**遇到不同底表或参数不匹配的行仅回退普通路径，原表仍会保留，后续再次匹配该绑定的行仍可继续命中复用。

```mermaid
stateDiagram-v2
    [*] --> CheckLen : "收到同组非空切片行"

    state "短底表临时位置表（长度 <= 64）" as SmallTable
    state "已确认位置表（单 long 位图）" as SmallConfirmed
    state "探测链 Probe + seen 位图" as Probing
    state "评估 worthTable（整组访问量 > 底表长度？）" as Eval
    state "晋升位置表 Table（回写已记录探测行）" as FullTable
    state "稀疏精确切片复用（内联 8 条 → 哈希表）" as Sparse

    CheckLen --> SmallTable : "底表长度 <= 64"
    SmallTable --> SmallConfirmed : "同绑定第 2 行成功命中"
    SmallTable --> SmallTable : "未确认前被重叠新绑定替换一次"

    CheckLen --> Probing : "65 <= 底表长度 <= 4096"
    Probing --> Probing : "新切片与历史位置无重叠（成功行入链）"
    Probing --> Eval : "首次出现位置重叠"
    Eval --> FullTable : "累计访问量超过底表长度"
    Eval --> Sparse : "访问量不足（按预算复用相同下标整行）"
```

### 三个直观例子

- **长底表晋升位置表**：365 项历史、200 个候选轮换 9 组各 16 个位置。累计访问量 3,200 > 365 触发晋升位置表，最终只算 9×16 = **144 项**（省去 3,056 次计算）。
- **稀疏场景不浪费建表**：1,000 项历史、200 个候选中只有 40 行命中（4 个标签各 16 项）。累计访问量远小于 1,000，状态机不会分配整张位置表，而是走稀疏精确切片复用，无论这 40 行集中在组首还是组尾，最终都只计算 **64 项**。
- **短表防止抖动**：短表首次命中且尚未确认时，原生内核会同步写入整行缓存；即使遇到 `A → B → B → A` 交替导致 B 取代 A 的临时表，末行 A 仍可命中整行缓存不重复计算。

### 统计口径与参数判定

- **精确等式**：`实际计算元素数 = 访问总位置数 - 位置表命中数 - 整行复用节省元素数`。只有建过位置表才会记入 `CacheKind.STANDALONE_POSITION`，整行复用节省数单独统计、互不重复。
- **参数匹配规则**：默认要求同一引用；基本数值包装类按同型同值匹配（浮点比较原始位以区分 `-0.0` 与 `+0.0`）；原生内核额外支持不可变配置键（如时间差选项）按解析值匹配。
- **结果缓冲（`PositionBuffer`）**：按算子提供 `objects`、`strings`（配合 `ZipProjections` 复用字符串投影）、`doubles`、`longs` 四种底层存储，避免装箱。

## 5. 融合与批内五个专用加速组件

| 组件 | 服务场景 | 核心优化机制 |
| --- | --- | --- |
| `ElementWiseCache` | 融合逐元素/时间分桶链 | 底表 ≤ 4,096 用稠密数组，更大用稀疏 Map；用哨兵值区分缓存的 `null`；失败时按当前切片相对下标重算保证报错精确；内置 `stringsFor` 供 3 列时间分桶 ZIP 复用 |
| `TimeBucketKernel` | 时间分桶 5 节点融合 | 常量折叠为 4 阶段直算，精确保留失败阶段号与元素下标 |
| `GroupedZip` | 共享域双列拼接后分组计数 | 等长、全字符串且不含 `'#'` 时单遍直接计数，达 `limit` 后只累加已有键；不符合条件自动回退通用双算子 |
| `PositionIntersection` | 有序下标交集 | 双指针归并；仅计数或零命中不分配数组，保留下标时初始容量上限 8 按需倍增 |
| `SharedSequenceRun` | `find_indices_any` / `hit` / `intersection` 批处理 | 仅当同组连续 ≥ 4 行引用同一份长度 ≥ 32 的序列时才建共享索引，换组或换引用即丢弃 |
| `SequenceFirstMatchLookup` | `first_element(slice(values, find_indices(...)))` | 组内首行完整扫描保留越界异常，后续行懒建位置索引并只读取首项 |

> **举例（每个组件一句话看懂）**：
> - **`ElementWiseCache`**：候选 1 在位置 5 失败（切片内下标 1），候选 2 在 `[0, 2, 5]` 命中同一失败时，重算并准确报出切片内下标 `2`。
> - **`TimeBucketKernel`**：负时间值在对数阶段失败时，报告阶段 3（`log_base`）而非误报成阶段 1（`calc_delta_seq`）。
> - **`GroupedZip`**：输入 `["a","b"]` 与 `["x","y"]` 直接单遍输出 `["a#x#1", "b#y#1"]`；若元素含 `"a#1"` 则自动退回通用双算子保语义。
> - **`PositionIntersection`**：`[0, 2, 5, 8]` ∩ `[2, 4, 8]` 双指针直接得出 **`[2, 8]`**（`COUNT` 模式只返 `2`，零分配）。
> - **`SharedSequenceRun`**：同组连续 **4 行**共享 50 项序列时建索引加速；只有 **3 行**共享或长度 20 时直接扫描不建表。
> - **`SequenceFirstMatchLookup`**：`tags=["a","b","a"]` 命中 `[0, 2]`，`times=[100, 200]` 只有 2 项时，仍会报出末项下标 `2` 越界而非悄悄返回 `100`。

## 6. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 只读序列容器家族 | [`operator/SequenceList.java`](../../src/main/java/com/example/featuredag/operator/SequenceList.java) / [`StringSequence.java`](../../src/main/java/com/example/featuredag/operator/StringSequence.java) |
| 开放寻址索引 | [`operator/SequenceMatchIndex.java`](../../src/main/java/com/example/featuredag/operator/SequenceMatchIndex.java) |
| 批内位置复用状态机与缓冲 | [`operator/BatchPositionReuse.java`](../../src/main/java/com/example/featuredag/operator/BatchPositionReuse.java) / [`PositionBuffer.java`](../../src/main/java/com/example/featuredag/operator/PositionBuffer.java) / [`PositionReuseStats.java`](../../src/main/java/com/example/featuredag/operator/PositionReuseStats.java) |
| 双指针交集 | [`operator/PositionIntersection.java`](../../src/main/java/com/example/featuredag/operator/PositionIntersection.java) |
| 融合位置缓存 | [`runtime/ElementWiseCache.java`](../../src/main/java/com/example/featuredag/runtime/ElementWiseCache.java) |
| 原语数值列与批加速组件 | [`operator/builtin/NumericSequences.java`](../../src/main/java/com/example/featuredag/operator/builtin/NumericSequences.java) / [`DoubleSequence.java`](../../src/main/java/com/example/featuredag/operator/builtin/DoubleSequence.java) / [`SharedSequenceRun.java`](../../src/main/java/com/example/featuredag/operator/builtin/SharedSequenceRun.java) / [`TimeBucketKernel.java`](../../src/main/java/com/example/featuredag/operator/builtin/TimeBucketKernel.java) / [`GroupedZip.java`](../../src/main/java/com/example/featuredag/operator/builtin/GroupedZip.java) / [`SequenceFirstMatchLookup.java`](../../src/main/java/com/example/featuredag/operator/builtin/SequenceFirstMatchLookup.java) |
