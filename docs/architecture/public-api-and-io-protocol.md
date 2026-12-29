# 公共 API、多入口协议与输入解码/输出编码设计

本文用图示说明引擎对外提供的初始化选项、五种执行入口协议、快照与借用输入边界、输入解码与输出编码全链路，以及公共异常归因机制。

## 1. 五种公共执行入口全景

`FeatureDagEngine` 是线程安全的公共门面，初始化完成后应在多线程请求间长期复用。

```mermaid
flowchart LR
    subgraph Offline["OFFLINE 环境"]
        O1["generate（离线单行）"] --> OR1["GenerateResult"]
        O2["generateBatch（离线行批）"] --> OR2["OfflineBatchGenerateResult"]
    end

    subgraph Online["ONLINE 环境"]
        N1["generate（在线行式）"] --> NR1["GenerateResult"]
        N2["generateColumnar（列式入）"] --> NR1
        N3["generateColumnarResult（列式入）"] --> NR2["OnlineColumnarGenerateResult"]
        N4["generateBatch（在线分组批）"] --> NR3["OnlineBatchGenerateResult"]
    end
```

| 执行入口 | 输入形态亮点 | 输出形态亮点 |
| --- | --- | --- |
| 离线单行 | 单行宽表 Map（特征名 → 值列表） | 标量包装为单元素列表，序列直出 |
| 离线行批 | 多行宽表列表，一次调用共享物理计划调度 | 按原行序一一对应返回 |
| 在线行式 | 共享特征 Map + 逐候选 Map 列表（支持 `borrowed`） | 共享输出 + 按候选顺序对齐的结果列表 |
| 在线列式 → 行式 | 共享 Map + 候选 ID 列表 + 特征列 Map（支持 `borrowed`） | 与在线行式相同的 `GenerateResult`，兼容旧下游 |
| 在线列式 → 列式 | 同上（详见 [单请求列式在线输入](online-columnar-input.md)） | **仅候选特征列**的标量直接返回（省去逐候选 Map 与单元素 List 包装）；共享输出 `sharedFeatureValues` 仍包装为单元素 List |
| 在线分组批 | 多个相互独立的请求组（详见 [在线分组 Batch 执行设计](online-grouped-batch-execution.md)） | 数据与缓存严格按组隔离；算子异常且配置非空 `dft` 时可局部恢复，若无 `dft` 或输入解码失败则整批抛出 `FeatureGenerationException`（携带组索引与组级 `executionId`），正常组不返回部分结果 |

> 注意：`OnlineColumnarGenerateRequest` 是独立入口类型，未改动原有密封接口 `GenerateRequest`；所有入口均要求 `executionId` 非空白。

> **举例（同一组输入在三种在线入口下的形态对比）**：假设用户 `tags = ["数码", "鞋服"]`，两个候选 `item_001`（`price = 99`）与 `item_002`（`price = 50`），输出衍生特征 `discount = mul(price, 0.8)`：
>
> | 入口 | 候选输入怎么传 | 候选输出长什么样 |
> | --- | --- | --- |
> | 在线行式 | `[{"price":[99]}, {"price":[50]}]` | `[{"discount":[79.2]}, {"discount":[40.0]}]` |
> | 在线列式 → 行式 | `candidateIds=["item_001","item_002"]`, `{"price":[99, 50]}` | `[{"discount":[79.2]}, {"discount":[40.0]}]` |
> | 在线列式 → 列式 | 同上 | `{"discount": [79.2, 40.0]}`（直接返回标量，省掉逐行 Map） |

## 2. `InitOptions` 融合装配决策树

`InitOptions` 共包含 15 项初始化配置，其中融合开关与扩展清单的优先级解析如下：

```mermaid
flowchart TD
    Start["初始化 Fusion 配置"] --> Master{"fusionEnabled\n显式设为了 false？"}
    Master -->|"是（不论调用顺序）"| None["关闭全部融合（空清单）"]
    Master -->|"否"| Legacy{"开启了旧开关\nonlineSequenceFusion？"}
    Legacy -->|"是"| Env{"ONLINE 环境？"}
    Env -->|"是"| LegacyList["SequenceMatchFusion + 显式扩展列表"]
    Env -->|"否"| Explicit1["仅保留显式扩展列表"]
    Legacy -->|"否"| HasExp{"用户显式指定了\nfusionExtensions？"}
    HasExp -->|"未指定（仅开了 fusionEnabled）"| Std["FusionExtension.standard()\n（3 个扩展 / 10 条标准规则）"]
    HasExp -->|"已指定（含空列表清空）"| Explicit2["仅装配显式扩展列表"]
```

### 其他关键初始化选项速览

| 选项 | 默认值 | 作用说明 |
| --- | --- | --- |
| `environment` | 必填 | `OFFLINE` 或 `ONLINE`，运行时严格校验匹配 |
| `planId` | 自动生成 | 格式 `<特征集>-<版本>-<环境>` |
| `propagateMissingInputs` | `false` | 开启后源输入缺失沿图短路传播，且合法空序列不被 `dft` 覆盖 |
| `standalonePositionReuseEnabled` | `false` | 开启独立逐元素算子的批内位置复用（与融合总开关独立） |
| `targetFeatures` | 自动全选 | 指定 C3 逆向构图目标；默认选中所有启用衍生输出特征 |
| `rawFeatureScopes` / `defaultRawFeatureScopes` | 空 / `USER` | 仅覆盖源特征（`BASE`）实体域，不影响衍生特征 |
| `runtimeObserver` / `observabilityController` | `NOOP` / 默认策略 | 脱敏诊断快照出口与热更新采样策略 |
| `runtimeTraceObserver` | `NOOP` | 值级同步追踪（开启会禁用借用输入与终态长度下推） |
| `operatorExtensions` | 空列表 | 注册自定义算子（非空会禁用借用输入） |

> **举例（4 种常见配置组合结果）**：
> - 什么融合选项都不传 → 装配 **0 个**扩展（默认关闭融合）。
> - 只设置 `fusionEnabled(true)` → 自动装配 `FusionExtension.standard()`（**3 个扩展 / 10 条规则**）。
> - 设置 `fusionEnabled(true)` 且 `addFusionExtension(new SequenceMatchFusion())` → 只装配 **1 个**扩展（计数与存在性规则）。
> - 先加了自定义扩展，后面又设 `fusionEnabled(false)` → 最终装配 **0 个**扩展（总开关 `false` 永远生效）。

## 3. 输入解码与输出编码全链路

```mermaid
flowchart LR
    subgraph Input["输入侧"]
        Raw["业务原始字段\n（可选 BaseInputAdapter 归一化）"] --> Mode{"快照 vs 借用"}
        Mode -->|"快照（默认）"| Snap["深拷贝并冻结容器"]
        Mode -->|"借用（满足 4 条件）"| Borrow["零拷贝只读包装\n（candidateIds 仍快照）"]
    end

    subgraph Decode["FeatureInputDecoder"]
        Snap --> D1["按 SourceNode 预拆共享与候选源"]
        Borrow --> D1
        D1 --> Col["列式序列/BIGINT：一次解码产值 + 缺失位集"]
        D1 --> Evt["事件序列：校验键为 String 并构建 SequenceBlock"]
        D1 --> Big["BIGINT：精确整数范围校验（无 Copy 快路径）"]
    end

    Col --> Engine["DagRuntime 执行"]
    Evt --> Engine
    Big --> Engine

    subgraph Encode["FeatureOutputEncoder"]
        Engine --> Trunc{"是否序列且配了\nseq_max_length？"}
        Trunc -->|"是"| Cut["仅截断前缀（永不补齐）"]
        Trunc -->|"否"| Keep["按实际长度物化"]
        Cut --> Shape{"输出模式"}
        Keep --> Shape
        Shape -->|"行式结果"| RowOut["序列直出；非序列包单元素 List"]
        Shape -->|"列式结果"| ColOut["序列直出；非序列直接返回标量"]
    end
```

### 3.1 在线序列借用生效的 4 个充分必要条件

必须**同时满足**以下 4 项，引擎才会对共享序列和 `ITEM` 序列启用零拷贝借用：

1. 处于 `ONLINE` 环境；
2. 未启用值级同步追踪（`RuntimeTraceObserver` 为 `NOOP`）；
3. 未注册任何自定义算子扩展；
4. 所有生效的融合扩展都明确声明支持借用（3 个标准扩展均支持，自定义扩展默认不支持）。

调用方必须保证：从构造请求到最后一次调用返回期间，所有线程不修改借用容器及嵌套元素；返回后即可安全复用容器，因为输出编码与输入完全分离。

### 3.2 `BaseInputAdapter` 业务原始输入归一化

当业务侧拿到的是分隔符拼接串、数组或带自定义缺失标记的原始字段时，可复用内置且可序列化的 `BaseInputAdapter`：

- **分隔符**：依次读取 `list_separator`、`sequence_sep`、默认分隔符（支持 `\\^` 字面量转义）。
- **缺失约定**：返回 `null` 表示**省略该 key（输入缺失）**；返回空列表表示**合法空序列**。支持自定义 `missing_value` 与容错开关 `invalid_input_as_missing`（默认关闭，非法数值直接报错）。

> **举例（缺失、空序列、拆分与截断）**：
> - **列式缺失 vs 空序列**：`price: [99, null]` 表示第 2 个候选缺失 `price`（按源默认值或缺失传播处理）；`tags: [[], ["热卖"]]` 表示第 1 个候选显式传入了**合法空序列** `[]`。
> - **原始字段拆分**：`BaseInputAdapter`（分隔符 `^`）把 `"数码^鞋服"` 拆成 `["数码", "鞋服"]`；仅当扩展属性显式配置 `missing_value: "missing"`，或未配置 `missing_value` 且特征 `dft` 为 `"missing"` 时，遇到 `"missing"` 才返回 `null`（省略该字段）。
> - **输出截断**：序列输出配置 `seq_max_length = 2` 时，`[10, 20, 30]` 截断返回 `[10, 20]`，`[10]` 保持 `[10]`（永不补齐）。

## 4. 异常体系与四阶段失败归因

| 异常类型 | 发生阶段 | 携带的关键定位信息 |
| --- | --- | --- |
| `FeatureDagInitializationException` | 初始化期 | 特征集名、版本、计划 ID、出错特征名 |
| `FeatureGenerationException` | 执行期 | 计划 ID、执行 ID、受影响的特征名（单特征填 `featureName`，多特征填 `featureNames`） |

诊断快照还会把失败精确归因到 4 个执行阶段（`ExecutionPhase`）：`VALIDATION`（环境不匹配）→ `DECODE`（输入解码失败）→ `RUNTIME`（节点执行失败）→ `ENCODE`（输出编码截断失败）。

> **举例（四个阶段的典型排障场景）**：
> - **`VALIDATION`**：向 `OFFLINE` 引擎传入 `OnlineGenerateRequest`；
> - **`DECODE`**：声明为 `BIGINT` 的源输入传了 `"12.3"` 或超出 `Long` 范围的数（不受衍生 `dft` 掩盖）；
> - **`RUNTIME`**：`first_element([])` 遇到空序列且该衍生特征未配置 `dft`；
> - **`ENCODE`**：某个非序列输出在编码期物化失败。

此外，公共入口内置基于 `planId + executionId` 的确定性 64 位 FNV-1a 采样哈希，确保同一请求 ID 的采样决策稳定，并隔离观察器抛出的任何异常。完整机制见 [运行时观测闭环](runtime-observability.md)。

## 5. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 公共门面与采样编排 | [`api/FeatureDagEngine.java`](../../src/main/java/com/example/featuredag/api/FeatureDagEngine.java) |
| 初始化选项 | [`api/InitOptions.java`](../../src/main/java/com/example/featuredag/api/InitOptions.java) |
| 融合扩展与 3 个标准实现 | [`api/FusionExtension.java`](../../src/main/java/com/example/featuredag/api/FusionExtension.java) / [`SequenceMatchFusion.java`](../../src/main/java/com/example/featuredag/api/SequenceMatchFusion.java) / [`SequenceFirstMatchFusion.java`](../../src/main/java/com/example/featuredag/api/SequenceFirstMatchFusion.java) / [`SequenceTransformFusion.java`](../../src/main/java/com/example/featuredag/api/SequenceTransformFusion.java) |
| 请求与结果体系 | [`api/`](../../src/main/java/com/example/featuredag/api/)（`GenerateRequest`、`GenerateResult`、列式与批处理载体） |
| 快照与借用集合工具 | [`api/FeatureValueCollections.java`](../../src/main/java/com/example/featuredag/api/FeatureValueCollections.java) |
| 输入解码、业务适配与输出编码 | [`api/FeatureInputDecoder.java`](../../src/main/java/com/example/featuredag/api/FeatureInputDecoder.java) / [`BaseInputAdapter.java`](../../src/main/java/com/example/featuredag/api/BaseInputAdapter.java) / [`FeatureOutputEncoder.java`](../../src/main/java/com/example/featuredag/api/FeatureOutputEncoder.java) |
| 公共异常 | [`api/FeatureDagInitializationException.java`](../../src/main/java/com/example/featuredag/api/FeatureDagInitializationException.java) / [`FeatureGenerationException.java`](../../src/main/java/com/example/featuredag/api/FeatureGenerationException.java) |
