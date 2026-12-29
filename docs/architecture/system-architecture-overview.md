# 系统总体架构与工程契约总览

本文是 Feature DAG Engine 的架构总纲，用图示和精炼的设计语言说明系统的分层边界、工程契约 C1–C10、初始化与执行两条主链路、并发隔离模型，以及全仓设计文档导航。

## 1. 核心设计理念

Feature DAG Engine 是一个三层特征表达式 DAG 引擎：先将 JSON 配置和表达式编译为不可变逻辑图，再经只读规划分析与融合改写固化为物理计划，最后交由无状态运行时高速执行。

五个关键设计取舍决定了整个系统的形状：

- **编译期做决定，运行期只执行**：解析、环检测、公共子表达式去重、静态类型校验、融合仲裁、策略固化全部在启动阶段完成。线上请求热路径不解析表达式、不匹配规则、不改图。
- **算子只描述单值语义，批处理维外置**：算子实现以单行（Single）作为语义基准；批量执行（离线行批、在线请求批、在线候选批、在线分组批）仅是运行时的承载方式，不会污染逻辑形状。
- **按能力与语义优化，不按算子名分支**：规划器和运行时只认算子声明的纯度、语义标签、视图支持能力与注册的改写规则，核心框架禁止硬编码业务算子名称。
- **算子失败在特征边界收敛**：求值过程中的运行期异常会被封装为单元级失败并沿依赖链短路，最终只在所属衍生特征的输出边界按默认值（`dft`）恢复或抛错；配置、解码、构图与协议错误始终直接失败。
- **观测默认零开销**：未接入观察器时零诊断对象分配；开启后快照不含业务特征值、缓存键或异常原文，且观察器自身异常绝不影响主结果。

> **举例（贯通案例）**：假设特征 `hit_count = get_seq_length(find_indices(user_tags, item_tag))`（统计候选类目在用户历史标签中出现的次数）。引擎在**启动期**一次性把它融合成专用执行器；线上遇到「1 个用户 + 200 个候选」时直接按组查表计数，无需创建 200 份中间下标列表。若第 17 个候选求值异常，仅该候选回退 `dft`（如 `0`），其余 199 个候选照常返回。

## 2. 系统分层与单向依赖全景

```mermaid
flowchart TB
    subgraph API["公共入口层（api）"]
        Engine["FeatureDagEngine 引擎门面"]
        Opts["InitOptions 初始化选项"]
        IO["输入解码器 / 输出编码器 / 借用与快照"]
    end

    subgraph FRONT["前端层（config / expression）"]
        Cfg["JSON 加载、拼写防呆与映射（config）"]
        Expr["词法语法解析与临时 AST（expression）"]
    end

    subgraph L0["L0 定义与算子协议层"]
        Def["特征定义模型（definition）"]
        Op["算子协议、内核与索引（operator）"]
        Builtin["32 个标准内置算子（operator.builtin）"]
    end

    subgraph L1["L1 逻辑 DAG 层（logical）"]
        LDag["目标逆向构图 / 环检测 / 去重 / 类型校验"]
    end

    subgraph L2["L2 规划与物理层（planning / physical）"]
        PlanMeta["只读规划分析（planning）"]
        PPlan["物理计划、融合改写与槽位释放（physical）"]
    end

    subgraph RT["运行时层（runtime）"]
        Exec["DagRuntime / BoundOnlinePlan / 值句柄 / 缓存 / 专用执行器"]
    end

    Engine --> Opts
    Engine --> IO
    Engine --> Cfg
    Engine --> LDag
    Engine --> PPlan
    Engine --> Exec

    Cfg --> Def
    Cfg --> Expr
    LDag --> Def
    LDag --> Expr
    LDag --> Op
    Builtin --> Op
    Op --> Def

    PlanMeta --> LDag
    PlanMeta --> Op
    PPlan --> PlanMeta
    PPlan --> Op
    Exec --> PPlan
    Exec --> Op
```

源码位于 `src/main/java/com/example/featuredag/`，共 12 个包目录（250 个 Java 文件）：

| 分层 | 包名 | 文件数 | 核心职责 |
| --- | --- | ---: | --- |
| 公共入口 | `api` | 23 | 对外门面、初始化装配、5 种执行模式请求/结果、编解码、融合扩展入口 |
| 前端 | `config` | 8 | JSON 配置加载、防呆校验、特征映射、默认值解析 |
| 前端 | `expression` | 9 | 纯函数表达式词法/语法解析、不可变 AST（用完即弃） |
| L0 模型 | `definition` | 6 | 不可变特征定义与数据类型、值形状、实体域、角色枚举 |
| L0 协议 | `operator` | 42 | 算子定义、注册表、Single/Batch 内核协议、只读序列容器与位置复用 |
| 内置算子 | `operator.builtin` | 44 | 32 个标准算子独立实现与共享支撑工具（保持 JDK 1.8 兼容） |
| L1 逻辑层 | `logical` | 13 | 逆向构图、环检测、公共子表达式去重、静态推断与校验 |
| 规划分析 | `planning` | 4 | 只读遍历逻辑图，计算引用计数、可达根、恢复需求、缓存资格 |
| L2 物理层 | `physical` | 13 | 物理计划、槽位分配、执行策略固化、中间槽释放分析 |
| 物理改写 | `physical.rewrite` | 19 | 11 条改写规则（10 条标准 + 1 条可选）、冲突仲裁与变换载体 |
| 运行时 | `runtime` | 59 | 计划执行、在线预绑定、值句柄、缺失传播、缓存、专用执行器与观测 |
| 演示工具 | `demo` | 10 | 仅通过公共入口调测和对比算子的独立示例 |

> [!NOTE]
> `SequenceTimeBucketRule` 在构建期复用 `TimeBucketKernel` 做常量折叠合法性校验；部分专用执行器复用内置算子包里的纯函数工具（如切片、首元素读取、双列分组拼接），但算子定义和语义层始终不依赖物理层与运行时（严格满足 C1）。

> **举例（追踪 `hit_count` 穿过每一层）**：
>
> | 经过的包 | 它拿到的输入 | 它产出的结果 |
> | --- | --- | --- |
> | `config` | 特征集 JSON 文本 | 3 条特征配置（`user_tags`、`item_tag`、`hit_count`） |
> | `expression` | 文本 `"get_seq_length(find_indices(user_tags, item_tag))"` | 临时函数调用 AST 树 |
> | `definition` | 映射后的特征定义 | 不可变 `FeatureDefinition`（含类型、实体域、`dft`） |
> | `logical` | 3 条定义 + 目标 `[hit_count]` | 7 个不可变逻辑节点（AST 丢弃，完成环与类型校验） |
> | `planning` | 不可变 `LogicalDag` | 外部元数据（标记 `find_indices` 引用计数 = 1、可缓存） |
> | `physical` | 带元数据的逻辑图（`ONLINE` + 融合开启） | 将 `find_indices + get_seq_length` 合并为 1 个 `sequence-match` 节点 |
> | `runtime` | 用户 `["数码","美妆","数码"]` + 候选 `"数码"` | 查表直接输出 `2` |

## 3. 两大端到端生命周期

### 3.1 初始化期（启动时执行一次）

```mermaid
sequenceDiagram
    actor Caller as "调用方"
    participant Engine as "FeatureDagEngine"
    participant Config as "config 前端"
    participant Logic as "LogicalDagBuilder"
    participant Optimizer as "LogicalDagOptimizer"
    participant Phys as "PhysicalPlanner"
    participant RT as "DagRuntime"

    Caller->>Engine: "init(configJson, InitOptions)"
    Engine->>Config: "加载 JSON、防呆校验并映射特征与默认值"
    Config-->>Engine: "返回不可变 MappedFeatureSet"
    Engine->>Engine: "装配算子注册表（含扩展）与融合扩展"
    Engine->>Logic: "从目标特征逆向构建逻辑 DAG（去重/环检测/类型校验）"
    Logic-->>Engine: "返回不可变 LogicalDag（不保留 AST）"
    Engine->>Optimizer: "只读分析 5 项规划事实"
    Optimizer-->>Engine: "返回 OptimizedLogicalPlan"
    Engine->>Phys: "仲裁融合规则、分配物理槽、计算槽位释放点"
    Phys-->>Engine: "返回不可变 PhysicalPlan"
    alt "ONLINE 环境"
        Engine->>RT: "预绑定槽位下标、内核与专用执行器"
        RT-->>Engine: "返回 BoundOnlinePlan"
    else "OFFLINE 环境"
        Engine->>RT: "校验全部物理执行器就绪"
    end
    Engine->>Engine: "判定借用资格、构建解码/编码器与必备输入集合"
    Engine-->>Caller: "返回可并发复用的引擎实例"
```

初始化任一步骤出错，都会统一抛出携带特征集、版本、计划 ID 与出错特征名的初始化异常。

### 3.2 执行期（每请求/每批独立执行）

```mermaid
sequenceDiagram
    actor Caller as "调用方"
    participant Engine as "FeatureDagEngine"
    participant Dec as "FeatureInputDecoder"
    participant RT as "DagRuntime / BoundOnlinePlan"
    participant Enc as "FeatureOutputEncoder"
    participant Obs as "RuntimeObserver"

    Caller->>Engine: "generate / generateColumnar / generateBatch"
    Engine->>Engine: "校验环境匹配并快照本次观测策略"
    Engine->>Dec: "解码共享输入与候选/批输入（或零拷贝借用视图）"
    Dec-->>Engine: "构造单次独立 ExecutionContext"
    Engine->>RT: "按拓扑序执行物理节点"
    loop "每个物理节点"
        RT->>RT: "缺失短路检查 → 执行节点 → 释放已到期中间槽"
    end
    RT-->>Engine: "返回根输出值句柄与节点执行状态"
    Engine->>Enc: "编码输出（应用 seq_max_length 前缀截断）"
    Enc-->>Engine: "零拷贝封装最终 Result"
    opt "命中采样 / 失败全采 / 慢请求阈值"
        Engine--)Obs: "投递脱敏诊断快照（异常隔离）"
    end
    Engine-->>Caller: "返回结果"
```

五种公共执行入口对应不同调用场景：

| 公共入口 | 输入形态 | 输出形态 | 适用环境 |
| --- | --- | --- | --- |
| `generate`（离线） | 单行宽表 Map | 行式结果 Map | `OFFLINE` |
| `generate`（在线） | 共享 Map + 候选行列表 | 共享输出 + 候选行结果列表 | `ONLINE` |
| `generateColumnar` | 共享 Map + 候选 ID + 特征列 | 行式结果 | `ONLINE` |
| `generateColumnarResult` | 共享 Map + 候选 ID + 特征列 | 列式结果（标量无单元素 List 包装） | `ONLINE` |
| `generateBatch`（离线/在线） | 离线多行 / 在线多请求分组 | 按行序或按组序一一对应结果 | 对应环境 |

> **举例（一次初始化，多次请求复用）**：服务启动时只调用 **1 次** `init`，得到包含预绑定 `BoundOnlinePlan` 的引擎实例。随后线上并发进来 2 笔请求：用户 A 带 2 个候选（`item_001`、`item_002`），用户 B 带 3 个候选（`item_101`～`item_103`）。两笔请求共享同一份只读物理计划，各自创建独立的 `ExecutionContext` 和缓存，互不阻塞也不互相污染。

## 4. 状态生命周期与并发隔离模型

```mermaid
flowchart LR
    subgraph EngineScope["引擎级（启动后只读，多线程并发共享）"]
        E1["FeatureDagEngine"]
        E2["LogicalDag / PhysicalPlan / BoundOnlinePlan"]
        E3["算子内核 / 专用执行器（无请求状态）"]
    end

    subgraph ReqScope["单请求 / 单批级（每次调用新建，结束即丢）"]
        R1["ExecutionContext 与槽位存储"]
        R2["MissingRows 缺失位集"]
        R3["RuntimeCache（键含 groupIndex 隔离）"]
    end

    subgraph BatchScope["单节点单次 Batch 级（换组或换序列即重置）"]
        B1["BatchPositionReuse 位置表 / 稀疏复用"]
        B2["SharedSequenceRun 连续共享窗口索引"]
    end

    subgraph BorrowScope["同步借用输入（仅本次调用期间）"]
        S1["调用方保证构造至返回期间不被修改"]
    end

    EngineScope --> ReqScope
    ReqScope --> BatchScope
    BorrowScope -.->|"满足 4 项安全条件才启用"| ReqScope
```

> [!WARNING]
> 只要处于离线环境、开启了值级同步追踪（`RuntimeTraceObserver`）、注册了自定义算子扩展，或任意生效融合扩展未声明支持借用，引擎都会自动关闭在线序列借用并恢复快照模式，避免外部容器在同步调用结束后仍被持有。

> **举例（并发隔离与借用复用）**：线程 1 处理用户 A（历史 `["数码","数码"]`），线程 2 同时处理用户 B（历史 `["美妆"]`），两个候选都查 `"数码"`。由于缓存和位置表都只存活在各自请求/批次内且键携带 `groupIndex`，线程 1 返回 `2`、线程 2 返回 `0`，绝不会串值。若线程 1 使用 `borrowed(...)` 传入 `ArrayList`，只要调用期间不改动它，返回后即可安全复用该容器接下一笔请求。

## 5. 工程契约 C1–C10 速查表

| 编号 | 核心契约 | 保障的价值 |
| --- | --- | --- |
| **C1** | 单向分层依赖；算子语义不依赖物理层与运行时 | 算子定义与 `operator.builtin` 可独立抽取复用 |
| **C2** | 特征定义构造后不可变；`RAW` 必有实体域且无表达式，衍生必有表达式 | 杜绝运行期配置篡改与源/衍生职责混淆 |
| **C3** | 从目标特征逆向构建可达子图，计划不保留 AST | 不可达特征不建逻辑/物理节点，不参与解码与执行 |
| **C4** | 双重环检测（特征级 DFS 路径 + 节点级 Kahn 排序） | 启动期杜绝死循环与不可调度图 |
| **C5** | 按 canonical 签名合并等价节点（公共子表达式去重） | 消除重复构建与重复求值，同时保留独立输出边界 |
| **C6** | 静态校验类型、形状与实体域；数值提升仅限 `INT → BIGINT → DOUBLE` | 编译期拦截非法表达式与隐式转换风险 |
| **C7** | 逻辑节点不可变，依赖仅通过节点 ID 与端口号引用 | 保证全图无悬空边、结构稳定 |
| **C8** | 规划器只读分析逻辑图，结果存放在外部元数据 | 逻辑图可被多种环境与策略安全复用 |
| **C9** | 未融合节点各占一槽；融合显式记录被消费节点，保护根与共享依赖 | 确保根输出可观察、共享中间结果不被误吞 |
| **C10** | 按语义、环境、域与注册能力固化执行策略，核心层不按算子名分支 | 决策确定、可解释、可复现，无热路径临时判断 |

> **举例（典型契约如何帮你拦错/省钱）**：
> - **C3**：模型配置有 100 个启用特征，本次只请求 `targetFeatures = ["hit_count"]`。配置映射阶段（`FeatureConfigMapper`）仍会解析全部 100 个启用衍生表达式以检查禁用特征引用；随后逻辑构图阶段（`LogicalDagBuilder`）仅从 `hit_count` 逆向展开可达子图，不可达的 97 个特征不构建逻辑/物理节点，也不参与请求解码与执行，必备源输入自动裁剪为 `user_tags` 与 `item_tag` 2 个字段；
> - **C6**：把 `log_base(...)`（推断 `DOUBLE`）声明为 `INT` 特征，启动时直接报错，防止精度静默丢失；
> - **C9**：若 `pos = find_indices(user_tags, item_tag)` 同时被 `hit_count` 和 `slice_by_indices` 两个特征使用，融合器会保护 `pos` 不被 `hit_count` 单方吞掉。

## 6. 构建环境与 JDK 1.8 抽取约束

- **整仓构建**：JDK 21 + Maven，产出 thin JAR 与重定位了 Jackson 包名的 `-all.jar`（均为库文件，不含 `Main-Class`）。
- **测试体系**：`scripts/run-self-test.sh` 先用 `java -ea` 运行存量自测，再执行 Maven 下的 JUnit 4 单测与端到端回归。
- **JDK 1.8 抽取约束**：`operator.builtin` 全部源码及首期 Demo 刻意只使用 Java 8 语法与标准库 API，仓库内新增和修改的 Java 代码（含测试）也遵守该约束，便于后续平滑迁移或独立抽取。

> **举例（打包选型与抽取）**：宿主服务自己已依赖旧版 Jackson 时，直接引入 `-all.jar`（内部已把 Jackson 重定位到 `com.example.featuredag.internal.jackson`），可彻底避免依赖冲突；`operator.builtin` 源码本身仅使用 Java 8 语法与标准库 API，但它仍依赖 `operator`、`definition` 等协议包（当前 JDK 21 仓中部分协议类使用了 `record` 等特性），因此迁往 JDK 8 环境时需同步提供或适配对应协议接口，不能单独复制 `operator.builtin` 直接用 JDK 8 编译。

## 7. 全仓设计文档导航索引

### 总体与前端
- [系统总体架构与工程契约总览](system-architecture-overview.md)（本文）
- [特征配置、定义模型与类型系统设计](config-and-type-system.md)
- [表达式解析器与 AST 设计](expression-parser-and-ast.md)
- [数值默认值的前台兼容](../numeric-default-compatibility.md)

### 编译、规划与优化
- [逻辑 DAG 构建、静态推断与校验设计](logical-dag-design.md)
- [只读规划分析、物理计划生成与槽位生命周期设计](planning-and-physical-plan.md)
- [物理节点融合讲解](physical-node-fusion.md)
- [算子语义、物理改写与缓存扩展规范](operator-optimization-extension.md)

### 运行时、执行模式与观测
- [公共 API、多入口协议与输入解码/输出编码设计](public-api-and-io-protocol.md)
- [运行时执行引擎、值句柄模型与内存缓存架构](runtime-execution-and-value-model.md)
- [位置复用、序列容器与批内加速子系统设计](position-reuse-and-sequence-acceleration.md)
- [算子 Single/Batch 双执行契约](operator-single-batch-execution.md)
- [算子失败使用衍生特征默认值](operator-failure-default-fallback.md)
- [在线序列查询与执行计划绑定](online-sequence-execution.md)
- [单请求列式在线输入](online-columnar-input.md)
- [在线分组 Batch 执行设计](online-grouped-batch-execution.md)
- [SequenceView 算子支持落地方案](sequence-view-operator-support.md)
- [运行时观测闭环](runtime-observability.md)
- [按目标图过滤输入与开启诊断](input-filtering-and-diagnostics.md)

### 算子体系与专题规格
- [算子体系架构与 32 个标准内置算子完整规格](standard-operators-reference.md)
- [多目标下标匹配与频次排序](find-indices-any-and-group-count-order.md)
- [序列比较、连接、相邻差与均值](sequence-comparison-and-statistics.md)
- [`append` 与 `join` 算子](append-and-join.md)
- [`list_concat` 与 `hit` 算子](list-concat-and-hit.md)
- [`intersection` 交集算子](intersection.md)
- [`calc_delta_seq` 算子](calc-delta-seq.md)
- [数值算子序列逐元素语义](numeric-sequence-operators.md)

### 性能与测试
- [性能用例规范](../performance/benchmark-contract.md) / [多特征拼接用例](../performance/zip-fanout.md) / [时间分桶用例](../performance/time-bucket.md) / [共享序列批处理性能](../performance/shared-sequence-batch.md) / [元素绑定性能](../performance/element-binding.md)
- [列式在线基线](../performance/online-columnar-baseline.md) / [输出剖析](../performance/online-columnar-output-profile.md)
- [端到端回归](../testing/end-to-end-regression.md) / [业务验收 UT 覆盖](../testing/business-acceptance-ut-coverage.md) / [广告黄金用例](../testing/advertising-golden-cases.md) / [外部黄金用例](../testing/external-golden-cases.md) / [算子批处理对比报告](../testing/operator-batch-comparison-report.md) / [ZGC 热点优化记录](../testing/zgc-hotspot-optimization-20260924.md)

## 8. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 引擎门面与初始化编排 | [`api/FeatureDagEngine.java`](../../src/main/java/com/example/featuredag/api/FeatureDagEngine.java) |
| 初始化选项与融合装配 | [`api/InitOptions.java`](../../src/main/java/com/example/featuredag/api/InitOptions.java) |
| 不可变特征定义（C2） | [`definition/FeatureDefinition.java`](../../src/main/java/com/example/featuredag/definition/FeatureDefinition.java) |
| 配置加载与映射 | [`config/FeatureConfigLoader.java`](../../src/main/java/com/example/featuredag/config/FeatureConfigLoader.java) / [`FeatureConfigMapper.java`](../../src/main/java/com/example/featuredag/config/FeatureConfigMapper.java) |
| 表达式解析 | [`expression/ExpressionParser.java`](../../src/main/java/com/example/featuredag/expression/ExpressionParser.java) |
| 逻辑 DAG 构建（C3–C7） | [`logical/LogicalDagBuilder.java`](../../src/main/java/com/example/featuredag/logical/LogicalDagBuilder.java) |
| 只读规划（C8） | [`planning/LogicalDagOptimizer.java`](../../src/main/java/com/example/featuredag/planning/LogicalDagOptimizer.java) |
| 物理计划与改写（C9–C10） | [`physical/PhysicalPlanner.java`](../../src/main/java/com/example/featuredag/physical/PhysicalPlanner.java) / [`rewrite/PhysicalRewriteRegistry.java`](../../src/main/java/com/example/featuredag/physical/rewrite/PhysicalRewriteRegistry.java) |
| 运行时执行 | [`runtime/DagRuntime.java`](../../src/main/java/com/example/featuredag/runtime/DagRuntime.java) |
| 32 个标准算子装配清单 | [`operator/builtin/InitialBusinessOperators.java`](../../src/main/java/com/example/featuredag/operator/builtin/InitialBusinessOperators.java) |
| 构建与阴影打包 | [`pom.xml`](../../pom.xml) |
