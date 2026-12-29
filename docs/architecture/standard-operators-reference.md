# 算子体系架构与 32 个标准内置算子完整规格

本文用图示说明算子协议与内核继承体系、单个算子在运行时的路由决策流程，并按 `InitialBusinessOperators` 清单完整呈现全部 **32 个标准内置算子**的功能域分布、能力矩阵和逐项设计规格。

## 1. 算子协议与内置基类体系

```mermaid
classDiagram
    class SingleOperatorKernel {
        <<functional interface>>
        +单值求值基准
    }
    class BorrowedArgumentsKernel {
        <<marker interface>>
        +同步只读借用参数列表
    }
    class OperatorDefinition {
        <<interface>>
        +元数据 / 推断 / 语义标签 / 粒度
    }
    class PositionReusableOperator {
        <<interface>>
        +支持独立逐元素位置复用
    }
    class BatchOperatorKernel {
        <<interface>>
        +原生批量求值
    }
    class RecoverableBatchOperatorKernel {
        <<marker interface>>
        +按行隔离异常不中断整批
    }
    class PositionBatchKernel {
        <<interface>>
        +原生 Batch + 可选位置复用
    }
    class SingleLoopBatchOperatorKernel {
        +SCALAR_ADAPTER 逐行适配器
    }
    class AbstractBuiltinOperator {
        +默认声明无副作用
    }
    class AbstractElementWiseOperator {
        +逐元素与等长广播模板
    }
    class AbstractNumericCastOperator {
        +to_int / to_bigint 共享模板
    }

    SingleOperatorKernel <|-- BorrowedArgumentsKernel
    SingleOperatorKernel <|-- OperatorDefinition
    OperatorDefinition <|-- PositionReusableOperator
    BorrowedArgumentsKernel <|-- PositionReusableOperator
    BatchOperatorKernel <|-- RecoverableBatchOperatorKernel
    RecoverableBatchOperatorKernel <|-- PositionBatchKernel
    RecoverableBatchOperatorKernel <|.. SingleLoopBatchOperatorKernel
    OperatorDefinition <|.. AbstractBuiltinOperator
    AbstractBuiltinOperator <|-- AbstractElementWiseOperator
    BorrowedArgumentsKernel <|.. AbstractElementWiseOperator
    AbstractElementWiseOperator <|-- AbstractNumericCastOperator
    PositionBatchKernel <|.. AbstractNumericCastOperator
```

> 所有 `operator.builtin` 源码均保持 **JDK 1.8 语法与标准库 API 兼容**，便于后续独立抽取。

> **举例（为什么设计基类模板）**：新增一个逐元素数值算子（如 `abs`）时，只需继承 `AbstractElementWiseOperator` 写单元素公式，自动免费获得标量/等长序列广播、批处理逐行适配与精确下标报错，不用重复写循环和批协议。

## 2. 单个算子的运行时路由决策

```mermaid
flowchart TD
    Op["逻辑算子节点"] --> Fused{"初始化期是否命中\n物理融合规则？"}
    Fused -->|"是"| Spec["SPECIALIZED 专用执行器\n（详见规划与物理计划文档）"]
    Fused -->|"否（通用节点）"| Domain{"输入句柄域"}
    Domain -->|"纯标量 / 单行"| Single["SINGLE 单值求值基准"]
    Domain -->|"离线行批 / 在线请求批 / 候选批"| Rec{"是否处于恢复路径且\n原生内核不支持恢复？"}
    Rec -->|"是（旧扩展保护）"| Adapter["SCALAR_ADAPTER 逐行适配"]
    Rec -->|"否"| Kind{"算子是否提供\nNATIVE Batch 内核？"}
    Kind -->|"是（9 个标准算子）"| Native["BATCH_NATIVE\n身份键缓存 / SharedSequenceRun\n或 PositionBatchKernel 位置复用"]
    Kind -->|"否（23 个标准算子）"| Adapter2["BATCH_SCALAR_ADAPTER\n（其中 10 个支持独立位置复用）"]
```

> **举例（4 条表达式各自落在哪条路径）**：
> - `get_seq_length(find_indices(tags, key))`（融合开启）→ **`SPECIALIZED`**（`sequence-match`）；
> - `find_indices_any(tags, targets)`（多候选共享长序列）→ **`BATCH_NATIVE`**（`SharedSequenceRun`）；
> - `discrete(slice_by_indices(scores, pos), [10, 20])`（开启位置复用）→ **`BATCH_SCALAR_ADAPTER`**（复用位置表）；
> - 旧第三方原生 Batch 扩展（未声明可恢复）且特征配了 `dft` → 自动安全降级为 **`SCALAR_ADAPTER`**。

## 3. 32 个标准内置算子五大功能域全景

```mermaid
flowchart LR
    subgraph D1["组 A：定位、比较与过滤（6 个）"]
        A1["find_indices [N]"]
        A2["find_indices_any [N]"]
        A3["compare_smaller"]
        A4["compare_greater"]
        A5["hit [N]"]
        A6["intersection [N]"]
    end

    subgraph D2["组 B：切片、拼接与序列变换（9 个）"]
        B1["slice_by_indices"]
        B2["first_element"]
        B3["concat_seq"]
        B4["append"]
        B5["zip_concat [N+P]"]
        B6["list_concat [R]"]
        B7["join"]
        B8["calc_delta_seq [N+P]"]
        B9["calc_seq_sub"]
    end

    subgraph D3["组 C：统计与聚合（4 个）"]
        C1["get_seq_length"]
        C2["count_distinct [N]"]
        C3["mean"]
        C4["group_count_concat"]
    end

    subgraph D4["组 D：算术、极值、分桶与对数（8 个）"]
        E1["add [R] / sub [R] / mul [R] / div [R]"]
        E2["min [R] / max [R]"]
        E3["discrete [R] / log_base [R]"]
    end

    subgraph D5["组 E：类型转换、字符串与时间（5 个）"]
        F1["to_int [N]"]
        F2["to_bigint [N+P]"]
        F3["lower [R]"]
        F4["concat"]
        F5["date_format"]
    end
```

图例：`[N]` = 原生可恢复 Batch 内核（共 9 个）；`[N+P]` = 原生 Batch 且支持批内位置复用（3 个）；`[R]` = `SCALAR_ADAPTER` 下的 `PositionReusableOperator` 独立位置复用算子（共 10 个）。

> **举例（一条广告特征串联五大域算子）**：用户 `tags = ["数码","美妆","数码"]`、`ts = [1000, 5000, 6400]`，候选 `item_tag = "数码"`、当前时间 `now = 10000`：
> `find_indices(tags, "数码")` → `[0, 2]` → `slice_by_indices(ts, [0,2])` → `[1000, 6400]` → `calc_delta_seq(..., 10000, {"divisor":3600,"need_ceil":1})` → `[3.0, 1.0]` → `add(..., 1)` → `[4.0, 2.0]` → `log_base(..., 2, 64)` → `[2.0, 1.0]` → `to_bigint(...)` → `[2, 1]` → `zip_concat(["数码","数码"], [2,1])` → `["数码#2", "数码#1"]`（若只关心个数，接 `get_seq_length` 得 `2`）。

## 4. 通用数值精度与语义标签契约

- **精确十进制算术**：加减乘与差值运算采用精确十进制语义并拦截非有限浮点（`NaN`/`Infinity`）；双整型操作数结果保持 `Long`（溢出报错），含浮点返回有限 `Double`。
- **防除零**：`div` 遇到除数为 `0`（含 `-0.0`）直接返回 `0.0`，其余情况按有限双精度返回。
- **向零截断**：`to_int`、`to_bigint` 遵循 SQL CAST 向零截断语义；安全区间内走快速强转，大数与十进制字符串走精确范围校验。
- **最左平手极值**：`min`、`max` 使用精确比较，数值相等时保留最左侧输入及其原始数值载体。
- **标准语义标签（12 个 `SequenceMatchSemantic`）**：`POSITIONS`、`LENGTH`、`MINIMUM`、`SLICE`、`FIRST`、`INTERSECTION`、`ZIP`、`DELTA`、`ADD`、`LOG_BASE`、`TO_BIGINT`、`GROUP_COUNT_CONCAT`，全部由对应标准算子注册，供物理改写规则识别。

> **举例（数值契约实测）**：`add(10, 20) → 30L`（`Long`），`add(10, 0.5) → 10.5`（`Double`），`div(5, 0) → 0.0`（不抛异常），`to_int(-3.9) → -3`（向零截断）；`min(2, 2.0)` 直接调用 `MinOperator.evaluate` 返回最左原始载体 `Integer(2)`，但在 `FeatureDagEngine` 中因推断类型为 `DOUBLE`，输出边界宽化后最终返回 **`2.0`**（`Double`）。

## 5. 32 个标准内置算子能力总览矩阵

> 全部 32 个标准算子均为**确定性、无副作用、不支持柯里化调用**，输出实体域均取所有输入实体域的并集；除 `concat` 与 `date_format` 外，其余 **30 个**算子均直接支持零拷贝序列视图。

顺序与 [`InitialBusinessOperators.definitions()`](../../src/main/java/com/example/featuredag/operator/builtin/InitialBusinessOperators.java) 严格一致：

| # | 算子名 | 实现类 | 参数数 | 输出类型 / 形状 | 视图 | Batch 路径 / 复用 | 粒度 | 注册语义 |
| ---: | --- | --- | --- | --- | :---: | --- | --- | --- |
| 1 | `discrete` | `DiscreteOperator` | 2 | `INT` / 随输入0 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | — |
| 2 | `log_base` | `LogBaseOperator` | 3 | `DOUBLE` / 随输入0,1 | ✓ | Adapter + 位置复用(double) | `ELEMENT_WISE` | `LOG_BASE` |
| 3 | `slice_by_indices` | `SliceByIndicesOperator` | 2 | 透传输入0 | ✓ | Adapter | `GATHER` | `SLICE` |
| 4 | `find_indices` | `FindIndicesOperator` | 2 | `INT` / 序列 | ✓ | **Native** | `GENERAL` | `POSITIONS` |
| 5 | `find_indices_any` | `FindIndicesAnyOperator` | 2 | `INT` / 序列 | ✓ | **Native** (共享窗口) | `GENERAL` | — |
| 6 | `compare_smaller` | `CompareSmallerOperator` | 2 | `INT` / 序列 | ✓ | Adapter | `GENERAL` | — |
| 7 | `compare_greater` | `CompareGreaterOperator` | 2 | `INT` / 序列 | ✓ | Adapter | `GENERAL` | — |
| 8 | `concat_seq` | `ConcatSequenceOperator` | 2 | 合并类型 / 序列 | ✓ | Adapter | `GENERAL` | — |
| 9 | `calc_seq_sub` | `CalculateSequenceSubOperator` | 1 | 随输入 / 序列 | ✓ | Adapter | `GENERAL` | — |
| 10 | `mean` | `MeanOperator` | 1 | `DOUBLE` / 标量 | ✓ | Adapter | `REDUCE` | — |
| 11 | `get_seq_length` | `GetSequenceLengthOperator` | 1 | `INT` / 标量 | ✓ | Adapter | `REDUCE` | `LENGTH` |
| 12 | `first_element` | `FirstElementOperator` | 1 | 元素类型 / 标量 | ✓ | Adapter | `GENERAL` | `FIRST` |
| 13 | `count_distinct` | `CountDistinctOperator` | 1 | `INT` / 标量 | ✓ | **Native** | `GENERAL` | — |
| 14 | `zip_concat` | `ZipConcatOperator` | 2+ | `STRING` / 序列 | ✓ | **Native** + 位置复用(String) | `GENERAL` | `ZIP` |
| 15 | `concat` | `ConcatOperator` | 2+ | `STRING` / 标量 | ✗ | Adapter | `GENERAL` | — |
| 16 | `lower` | `LowerOperator` | 1 | `STRING` / 随输入0 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | — |
| 17 | `append` | `AppendOperator` | 2 | 公共类型 / 序列 | ✓ | Adapter | `GENERAL` | — |
| 18 | `intersection` | `IntersectionOperator` | 2 | 透传左输入 / 序列 | ✓ | **Native** (共享窗口) | `GENERAL` | `INTERSECTION` |
| 19 | `join` | `JoinOperator` | 1~2 | `STRING` / 标量 | ✓ | Adapter | `GENERAL` | — |
| 20 | `list_concat` | `ListConcatOperator` | 2~3 | `STRING` / 序列 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | — |
| 21 | `hit` | `HitOperator` | 2 | 透传主输入 | ✓ | **Native** (共享窗口) | `GENERAL` | — |
| 22 | `group_count_concat` | `GroupCountConcatOperator` | 1~2 | `STRING` / 序列 | ✓ | Adapter | `REDUCE` | `GROUP_COUNT_CONCAT` |
| 23 | `calc_delta_seq` | `CalculateDeltaSequenceOperator` | 2~3 | `DOUBLE` / 序列 | ✓ | **Native** + 位置复用(double) | `ELEMENT_WISE` | `DELTA` |
| 24 | `to_int` | `ToIntOperator` | 1 | `INT` / 随输入 | ✓ | **Native**（无位置复用） | `ELEMENT_WISE` | — |
| 25 | `to_bigint` | `ToBigintOperator` | 1 | `BIGINT` / 随输入 | ✓ | **Native** + 位置复用(long) | `ELEMENT_WISE` | `TO_BIGINT` |
| 26 | `date_format` | `DateFormatOperator` | 2~3 | `STRING` / 标量 | ✗ | Adapter | `GENERAL` | — |
| 27 | `min` | `MinOperator` | 2+ | 数值提升 / 随输入 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | `MINIMUM` |
| 28 | `max` | `MaxOperator` | 2+ | 数值提升 / 随输入 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | — |
| 29 | `add` | `AddOperator` | 2 | 数值提升 / 随输入 | ✓ | Adapter + 位置复用(double) | `ELEMENT_WISE` | `ADD` |
| 30 | `sub` | `SubOperator` | 2 | 数值提升 / 随输入 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | — |
| 31 | `mul` | `MulOperator` | 2 | 数值提升 / 随输入 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | — |
| 32 | `div` | `DivOperator` | 2 | `DOUBLE` / 随输入 | ✓ | Adapter + 位置复用 | `ELEMENT_WISE` | — |

## 6. 分域算子设计要点与专项文档索引

> [!NOTE]
> **构图表达式 vs 直接算子求值**：表达式里的数组字面量 `[...]` 在逻辑层推断为 `OBJECT`（不携带元素类型），因此 `lower`、`to_int` 等要求明确元素类型的序列入参在 `FeatureDagEngine` 中须传带类型的序列特征（标量字面量则可直接传入）。下文注明「示例」且含序列特征名的表达式均可直接构图执行；括号内列出该特征某组输入对应的预期输出。

### 组 A：定位、比较与过滤
- **`find_indices(sequence, target)`**：按相等性（支持 `null`）返回全部严格升序下标，无命中返回空列表。批内同组同序列若相邻行查询字符串键则直接建字符串位置索引，否则首行扫描、二次命中建表。示例：`find_indices(["a","b","a"], "a") → [0, 2]`（直接调用或传入 `STRING/SEQUENCE` 特征）。
- **`find_indices_any`** → [多目标下标匹配与频次排序](find-indices-any-and-group-count-order.md)
- **`compare_smaller` / `compare_greater`** → [序列比较、连接、相邻差与均值](sequence-comparison-and-statistics.md)
- **`hit`** → [`list_concat` 与 `hit` 算子](list-concat-and-hit.md)
- **`intersection`** → [`intersection` 交集算子](intersection.md)

### 组 B：切片、访问、拼接与变换
- **`slice_by_indices(sequence, indices)`**：按下标顺序提取元素并保留重复项，拒绝浮点、负数与越界；输入是引擎 `SequenceList` 时自动返回拍平后的零拷贝切片视图，遇到 `Positions` 下标走 O(1) 末项校验。示例：`slice_by_indices(["a","b","c"], [2, 0, 2]) → ["c", "a", "c"]`。
- **`first_element(sequence)`**：仅读逻辑下标 0，不排序、不跳过 `null`；空序列和结构化首元素报错。示例：`first_element(["A", "B"]) → "A"`，`first_element([null, "B"]) → null`。
- **`zip_concat(seq1, seq2, ..., config?)`**：至少 2 条等长非事件序列按分隔符（默认 `#`）拼接为字符串序列；支持尾部对象配置 `delimiter`；拒绝 `Map` 元素；对双列与原生 `double`/`long` 列走格式化快路径（小整数 double 保留 `.0` 并区分 `-0.0`）。示例：`zip_concat(["a","b"], [1,2]) → ["a#1","b#2"]`。
- **`concat_seq` / `calc_seq_sub`** → [序列比较、连接、相邻差与均值](sequence-comparison-and-statistics.md)
- **`append` / `join`** → [`append` 与 `join` 算子](append-and-join.md)
- **`list_concat`** → [`list_concat` 与 `hit` 算子](list-concat-and-hit.md)
- **`calc_delta_seq`** → [`calc_delta_seq` 算子](calc-delta-seq.md)

### 组 C：统计与聚合
- **`get_seq_length(sequence)`**：支持 `OperatorSequence`（O(1)）、`Collection` 与 Java 数组；`null` 或非法对象报错。示例：`get_seq_length(["a", "b", "c"]) → 3`。
- **`count_distinct(sequence)`**：按相等性去重计数（支持 `null` 元素）；原生 Batch 按同组同序列对象引用复用结果。示例：`count_distinct(["a", "b", "a", null]) → 3`。
- **`mean`** → [序列比较、连接、相邻差与均值](sequence-comparison-and-statistics.md)
- **`group_count_concat`** → [多目标下标匹配与频次排序](find-indices-any-and-group-count-order.md)

### 组 D：数值算术、极值、分桶与对数
- **`discrete(value, boundaries)`**：`boundaries` 为共享的严格递增有限数值边界；左闭右开分桶。示例：`discrete([5, 10, 15, 25], [10, 20]) → [0, 1, 1, 2]`。
- **`log_base(value, base, upbound)`**：`value`/`base` 支持标量或等长序列广播，`upbound` 为共享正有限上限；空序列不触发 `base` 合法性校验；要求 `value > 0`、`base > 0 && base != 1`，计算 `log(min(value, upbound)) / log(base)`。示例：`log_base([1, 8, 128], 2, 64) → [0.0, 3.0, 6.0]`。
- **`add` / `sub` / `mul` / `div` / `min` / `max`** → [数值算子序列逐元素语义](numeric-sequence-operators.md)（`add` 额外对绝对值不超过 2 的 52 次方的整数与原生 double 列走快速精确加法）。

### 组 E：类型转换、字符串与时间格式化
- **`to_int(value)`**：数值或前后带空白的十进制字符串向零截断为 32 位整数；溢出、非有限数或非法串报错。使用原生 Batch 按列转换，但**未启用独立位置复用**。示例：标量 `to_int(" 3.9 ") → 3`、`to_int(-2.7) → -2`；序列特征 `to_int(raw_strs)`（当 `STRING/SEQUENCE` 输入为 `[" 3.9 ", "-2.7"]` 时输出 `[3, -2]`；直接传数组字面量 `to_int([" 3.9 ", -2.7])` 会因推断为 `OBJECT` 在构图期报错）。
- **`to_bigint(value)`**：同上但输出 64 位整数；`Long` 直通、原生 `double` 列直出 `long[]` 列，**支持独立位置复用**并注册 `TO_BIGINT` 语义。示例：`to_bigint("3000000000") → 3000000000L`。
- **`lower(x)`**：固定使用 `Locale.ROOT` 将字符串标量或序列逐元素转小写，不受服务器默认语言影响；遇到 `null` 或非字符串报错。示例：标量 `lower("COM.WA.YY") → "com.wa.yy"`；序列特征 `lower(pkg_names)`（当 `STRING/SEQUENCE` 输入为 `["COM.WA.YY", "AbC"]` 时输出 `["com.wa.yy", "abc"]`；直接传数组字面量 `lower(["COM.WA.YY", "AbC"])` 会因推断为 `OBJECT` 在构图期报错）。
- **`concat(v1, v2, ..., config?)`**：至少 2 个标量值按分隔符（默认 `#`）拼接为字符串，拒绝序列与事件对象；对最多 8 个 0/1 二值标记且分隔符为 `#` 或 `_` 的组合命中预计算查表。示例：`concat(1, 0, {"delimiter":"_"}) → "1_0"`。
- **`date_format(timestamp, pattern, zone?)`**：将 32/64 位 Unix 毫秒时间戳按 `DateTimeFormatter` 模式格式化为字符串，默认时区 `Asia/Shanghai`；非法模式/时区/时间戳直接报错。示例：`date_format(1700000000000, "yyyyMMdd", "UTC") → "20231114"`，省略时区（默认 `Asia/Shanghai`）→ `"20231115"`。

## 7. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 注册表与预绑定 | [`operator/OperatorRegistry.java`](../../src/main/java/com/example/featuredag/operator/OperatorRegistry.java) |
| 算子定义与语义标签 | [`operator/OperatorDefinition.java`](../../src/main/java/com/example/featuredag/operator/OperatorDefinition.java) / [`SequenceMatchSemantic.java`](../../src/main/java/com/example/featuredag/operator/SequenceMatchSemantic.java) |
| 32 个标准算子清单 | [`operator/builtin/InitialBusinessOperators.java`](../../src/main/java/com/example/featuredag/operator/builtin/InitialBusinessOperators.java) |
| 模板基类与通用支撑 | [`operator/builtin/AbstractBuiltinOperator.java`](../../src/main/java/com/example/featuredag/operator/builtin/AbstractBuiltinOperator.java) / [`AbstractElementWiseOperator.java`](../../src/main/java/com/example/featuredag/operator/builtin/AbstractElementWiseOperator.java) / [`AbstractNumericCastOperator.java`](../../src/main/java/com/example/featuredag/operator/builtin/AbstractNumericCastOperator.java) / [`OperatorSupport.java`](../../src/main/java/com/example/featuredag/operator/builtin/OperatorSupport.java) |
| 32 个算子独立实现 | [`operator/builtin/`](../../src/main/java/com/example/featuredag/operator/builtin/) |
