# 算子语义、物理改写与缓存扩展规范

本文规定特征 DAG 引擎新增算子优化、专用执行器、序列索引和缓存策略时必须遵守的扩展方式。
目标是让核心 `planning`、`physical`、`runtime` 只依赖稳定协议，不再按业务算子名称增加分支。

当前标准注册表由 `InitialBusinessOperators.definitions()` 显式装配全部 **32 个**标准内置算子，
完整能力矩阵与逐项规格见 [算子体系架构与 32 个标准内置算子完整规格](standard-operators-reference.md)。
每个算子必须拥有独立实现类；注册清单不得承载推断或求值逻辑。`operator.builtin` 源码保持
JDK 1.8 语法/API 兼容，项目整体构建基线仍为 Java 21。物理规划、全部 11 条改写规则与槽位生命周期见
[只读规划分析、物理计划生成与槽位生命周期设计](planning-and-physical-plan.md)，批内位置复用与
序列加速组件见 [位置复用、序列容器与批内加速子系统设计](position-reuse-and-sequence-acceleration.md)。

## 1. 基本原则

1. 算子名称只用于表达式解析、注册表查找和通用算子执行，不得作为规划或物理优化条件。
2. 算子在 L0 声明“它是什么”；物理规则声明“哪些 DAG 模式可以安全改写”；运行时执行器声明“具体怎么算”。
3. `LogicalDagOptimizer` 只读计算引用数、可达根、缓存资格和大小估算，不得修改逻辑 DAG（C8）。
4. 融合只能消费非根、单引用的中间节点；规则必须显式列出所有被消费节点和外部输入（C9）。
5. 执行阶段、模式、缓存和物化策略必须在物理计划构建期确定，运行时只执行计划（C10）。
6. 注册失败、执行器缺失或索引 Provider 缺失必须 fail-fast，不得静默回退为不同语义。

## 2. 分层职责

```text
OperatorDefinition + OperatorSemantic
    描述算子行为、纯度和逻辑语义
                    ↓
LogicalDagOptimizer + NodePlanningMetadata
    计算与业务名称无关的规划事实
                    ↓
PhysicalRewriteRegistry
    使用算子语义匹配 DAG 模式并产出 PhysicalRewrite
                    ↓
PhysicalPlanner + PhysicalNode
    固化 executorId、slot、stage、mode、cache 和 materialization
                    ↓
PhysicalExecutorRegistry + SequenceIndexRegistry
    执行专用算法并解析索引 Provider
```

L0 的 `OperatorSemantic` 不得引用 `PhysicalNode`、`CachePolicy`、`PhysicalExecutor` 或运行时实现。
物理层可以读取逻辑语义；运行时可以读取物理计划，禁止反向依赖。

## 3. 注册算子语义

`OperatorDefinition` 除了名称、参数数量、推断和求值函数，还提供：

- `deterministic()`：相同输入是否产生相同输出；
- `sideEffectFree()`：是否没有外部副作用（默认 false，内置算子经 `AbstractBuiltinOperator` 显式声明 true）；
- `supportsSequenceView()`：Single 与 Native Batch Kernel 是否可直接消费 `OperatorSequence`；
- `semantics()`：可被规则消费的逻辑语义列表。

当前标准语义：

- `KeyedSequenceFilterSemantic(sequenceInputIndex, keyInputIndex, keyDomain)`：按 key 等值过滤序列；
- `SequenceCardinalitySemantic(sequenceInputIndex)`：返回序列元素数量。

例如，未来扩展的序列过滤算子可以声明：

```java
new KeyedSequenceFilterSemantic(
        0,
        1,
        SequenceKeyDomains.INDUSTRY)
```

对应的序列基数算子可以声明：

```java
new SequenceCardinalitySemantic(0)
```

语义是正确性承诺。只有当算子对所有合法输入都满足该语义时才能注册；名称、参数数量或输出 shape
相似并不足以注册相同语义。

### 3.1 Single/Batch 执行能力

`OperatorDefinition` 继承 `SingleOperatorKernel`，其单值结果是算子语义基准。需要原生批量优化的
算子同时实现 `BatchOperatorKernel`；其他算子由 `SingleLoopBatchOperatorKernel` 自动适配。
Batch 输入只依赖 operator 层的 `BatchColumn`、`BatchLayout` 等只读协议，不得引用 runtime 的
`ExecutionContext` 或 `ValueHandle`（C1）。

物理计划必须记录 `singleKernelId`、`batchKernelId`、`batchKernelKind` 和
`OperatorInvocationPolicy` 枚举。运行时必须读取该枚举，可按
输入载体选择计划已声明的 Single 或 Batch Kernel，但不得在请求阶段匹配融合规则或改写节点
（C10）。详细契约见 `docs/architecture/operator-single-batch-execution.md`。

`supportsSequenceView()` 是正确性承诺。物理计划把它固化为
`sequenceViewInputMode=DIRECT|MATERIALIZE`：支持时保留零拷贝视图，不支持时由运行时按逻辑 selection
物化为只读 `List`。算子层只能依赖 `OperatorSequence`，不得引用 runtime 的 `SequenceView`；运行时
也不得按业务算子名决定输入策略。详细设计见 `docs/architecture/sequence-view-operator-support.md`。

### 3.2 失败恢复兼容能力

自定义 `OperatorDefinition.evaluate` 抛出的 `RuntimeException` 可在特征 DAG 内由衍生特征非空
`dft` 恢复；扩展无需实现额外 Single 接口。直接 Registry 调用仍然 fail-fast。

自定义原生 Batch 若要在恢复必需路径保留 Native 路由，须同时实现
`RecoverableBatchOperatorKernel`，并通过 `BatchOperatorResult.rowFailures()` 报告每个失败行。未实现该
标记的旧 Native 扩展会在恢复路径自动使用 `SingleLoopBatchOperatorKernel`，普通路径仍按原计划使用
Native，兼容已有实现。

捕获范围只包围 Kernel 求值，不包括注册、参数数量、推断、物理路由或结果行数校验。扩展 Kernel
不得依赖引擎重试或事务回滚；失败前已产生的外部副作用无法撤销，因此推荐显式声明并实现无副作用。

## 融合扩展入口

每个 `FusionExtension` 将一组规则和一个执行器绑定在一起。业务侧可将模型的布尔配置传给 `fusionEnabled`。只需要标准融合时，配置如下。

```java
InitOptions options = InitOptions.builder()
        .environment(ExecutionEnvironment.ONLINE)
        .fusionEnabled(true)
        .build();
FeatureDagEngine engine = FeatureDagEngine.init(json, options);
System.out.println(engine.describePhysicalPlan());
```

| 初始化配置 | 本次装配的融合扩展 |
|---|---|
| 无融合配置 | 无 |
| `.fusionEnabled(false)` | 无。即使同时设置了旧开关、标准扩展或业务扩展，调用顺序也不影响关闭效果 |
| 仅 `.fusionEnabled(true)` | `FusionExtension.standard()` 中的 `SequenceMatchFusion`、`SequenceFirstMatchFusion` 和 [`SequenceTransformFusion`](online-sequence-execution.md#有序下标求交和序列拼接) |
| `.fusionEnabled(true).addFusionExtension(new SequenceMatchFusion())` | 只装配计数和存在性规则 |
| `.fusionEnabled(true).fusionExtensions(list)` | 只装配显式清单。空列表和 `null` 均表示清空，后续可用 `addFusionExtension` 追加 |
| 未设置总开关，显式指定了扩展 | 保持原行为，装配指定的扩展 |

第一次调用 `addFusionExtension` 就会开始使用显式清单。要在标准融合的基础上追加业务扩展，可这样配置。

```java
InitOptions options = InitOptions.builder()
        .environment(ExecutionEnvironment.ONLINE)
        .fusionEnabled(enabled)
        .fusionExtensions(FusionExtension.standard())
        .addFusionExtension(customFusion)
        .build();
```

旧选项 `.onlineSequenceFusion(true)` 仅在在线环境向显式清单追加 `SequenceMatchFusion`，保留原有范围。与总开关混用时，`false` 会关闭全部融合，`true` 保持旧选项指定的范围。迁移时移除旧选项即可使用新开关的标准清单。普通表达式算子仍通过 `addOperatorExtension` 注册，独立于融合总开关。

`options.fusionExtensions()` 仅返回显式配置，`options.resolvedFusionExtensions()` 返回本次实际装配的扩展。每条规则自行检查环境与子图。当前标准规则仅匹配在线计划，离线可注册适用于离线的业务规则。排查某个表达式是否融合时，查看 `engine.describePhysicalPlan()` 中的 `executor=SPECIALIZED/...` 和 `rewriteRuleId`。开关在初始化时生效，修改后需要重建引擎。

### 如何接入新的融合算法

1. 实现 `PhysicalRewriteRule`，通过 `OperatorSemantic` 识别算子，按下节检查可安全消费的节点。将稳定的执行器 ID 定义在业务扩展或规则中。
2. 实现 `PhysicalExecutor`，通过 `validate` 检查节点配置，在 `execute` 读取有序输入槽。使用 `context.requireSlot(slot)` 可直接读已绑定槽，避免将整张槽表转换成 Map。通过 `context.isMissing(node.outputSlot(), row)` 跳过缺失行。将 `PhysicalExecutor.isFailure(value)` 识别出的上游失败原样传递。在线候选行新发生的算子异常可用 `PhysicalExecutor.candidateFailure(context, state, row, operatorName, error)` 记录并写回对应行，保留失败位置和上层默认值。注册错误和输入槽错误应直接抛出。
3. 实现 `FusionExtension` 并在初始化时加入 builder。无需修改引擎核心、标准算子清单或全局 ID 清单。已有表达式仍可关闭扩展走通用路径。

下面是首项匹配扩展的完整装配方式。多条规则可以从 `rules()` 返回同一个列表，每条规则的 `PhysicalRewrite.executorId()` 必须与扩展一致。

```java
public final class SequenceFirstMatchFusion implements FusionExtension {
    @Override public List<PhysicalRewriteRule> rules() {
        return List.of(new SequenceFirstMatchRule());
    }

    @Override public String executorId() { return SequenceFirstMatchRule.EXECUTOR_ID; }
    @Override public PhysicalExecutor executor() { return new SequenceFirstMatchExecutor(); }
    @Override public boolean supportsBorrowedSequences() { return true; }
}
```

### 为已有执行器增加匹配规则

以 [四条在线序列变换规则](online-sequence-execution.md#有序下标求交和序列拼接) 为例，每个类维护自己的匹配条件、规则 ID 和优先级。`PositionIntersectionSupport` 校验两路有序下标并绑定输入槽。`SequenceProjectionSupport` 为每次匹配单独收集切片列、外部输入和已消费节点。四条规则将 `IntersectionMode` 或 `ProjectionMode` 写入计划，统一交给 `SequenceTransformExecutor` 执行。

若新增的表达式可以沿用已有执行模式和输入槽布局，单独实现规则并加入扩展的 `rules()` 即可。若需要新的输出语义，还要适配对应的枚举、计划校验和执行逻辑。[SequenceTransformRulesTest](../../src/test/java/com/example/featuredag/physical/rewrite/SequenceTransformRulesTest.java) 演示了单独注册、共享依赖保护和注册顺序验证。

### 注册、并发和回退

- 注册表按引擎实例隔离。扩展必须提供非空规则列表、非空白的规则与执行器 ID、有效执行器。重复注册将导致初始化失败。使用旧开关或已加载标准清单时，请勿重复注册 `SequenceMatchFusion`。
- 匹配结果的规则 ID、优先级、根和执行器 ID 在仲裁前校验。多条独立规则匹配同一子图时仍按原优先级仲裁。只有被选中的执行器参与物理计划执行。
- `InitOptions` 对扩展列表做不可变快照。每次初始化装配一次，执行器在多个请求间并发复用，索引和临时数据应保存在本次调用中。关闭融合时不读取扩展的借用能力。生效的业务扩展默认禁用在线序列借用。只有所有生效扩展都保证不跨同步调用持有借用输入、切片和外部容器时，才可声明 `supportsBorrowedSequences()` 返回 true。原始值追踪、普通算子扩展的快照保护仍生效。
- 高层 API 会自动装配执行器。若直接用低层 `DagRuntime` 回放含自定义执行器的物理计划，调用方须在自己的 `PhysicalExecutorRegistry` 注册对应 ID 和执行器。移除扩展并重建引擎即可回退。
- 可运行 `mvn -Dtest=FusionSwitchTest,FusionExtensionTest,SequenceFirstMatchFusionTest,OnlineSequenceFusionTest test`。跨包示例见 [FusionExtensionTest](../../src/test/java/com/example/featuredag/extension/FusionExtensionTest.java)，首项匹配的表达式和适用范围见[在线序列执行](online-sequence-execution.md#可选的首项匹配)。

## 4. 注册物理改写规则

所有融合规则实现 `PhysicalRewriteRule`，并注册到 `PhysicalRewriteRegistry`。规则必须：

1. 根据 `OperatorSemantic` 和 DAG 边匹配，不判断业务算子名；
2. 检查 `ExecutionEnvironment`；
3. 检查融合根之外的中间节点不属于输出根，且引用数为 1；
4. 检查算子确定性和无副作用；
5. 返回 root、consumed nodes、external inputs、executorId 和完整执行策略；
6. 不修改任何 `LogicalNode`。

规则产出的 `PhysicalRewrite` 必须显式声明 `failureRecoverySupported`。若 consumed 节点位于需要失败
恢复的路径，注册表只接受声明支持的 Rewrite；对应专用执行器必须对 Single/row/group/candidate
提供与通用执行路径相同的失败范围和顺序语义。未声明支持时只禁用该次融合，不改变逻辑结果。

可选规则 `CountAfterKeyedSequenceFilterRule`（默认不注册，需显式 `register` 启用）匹配：

```text
SequenceCardinality(
    KeyedSequenceFilter(sequence, candidateKey)
)
```

并生成 `executorId=sequence-key-count` 的专用节点。单参数基数算子须返回 `INT/SCALAR`，并直接消费双参数过滤算子的 `EVENT_SEQUENCE/SEQUENCE` 输出。序列输入须来自无默认值的请求级事件源或其过滤视图。若过滤结果先经过具名特征，规划器保留该特征的独立槽位，以便在其边界处理失败和默认值。

多条规则发生冲突时，注册表按以下顺序选择：

1. `priority` 降序；
2. `estimatedBenefit` 降序；
3. root 的逻辑拓扑序；
4. `ruleId` 字典序。

已经被一条规则消费的逻辑节点不能再被另一条规则消费。

## 5. 注册专用执行器

直接装配低层注册表时可按以下步骤操作。

1. 选择稳定的 `executorId`，业务扩展可自行定义；
2. 实现 `PhysicalExecutor`；
3. 注册到 `PhysicalExecutorRegistry`；
4. 由改写规则生成相同的 `executorId`；
5. 在执行前通过 `PhysicalExecutorRegistry.validate(plan)` 校验。

不得为每个业务优化向 `DagRuntime` 增加方法或 switch 分支。`DagRuntime` 只识别
`ExecutorType.SPECIALIZED`，再按 `executorId` 路由到注册执行器。

执行器的 `validate` 应校验必需 config 和下游 Provider，错误应在计划开始执行前暴露。

## 6. 注册序列索引

等值序列索引统一使用：

- `SequenceKeyDomain`：逻辑字段域，例如 `event.industry`；
- `SequenceKeyExtractor`：从 `SequenceBlock + baseIndex` 提取 key（事件为不可变 Map，按名取列）；
- `SequenceIndexProvider`：绑定 keyDomain、提取器和查询 key 归一化；
- `SequenceIndexRegistry`：按 keyDomain 注册 Provider；
- `SequenceKeyIndex`：通用构建 `key -> baseIndex[]`；
- `IndexValue`：通用索引值。

新增 category 索引时只注册 Provider：

```java
indexRegistry.register(
        new SequenceKeyDomain("event.category"),
        (block, index) -> block.columnValueAt("category", index),
        String::valueOf);
```

不得新增与算法完全相同、仅字段不同的 `SequenceCategoryIndex`、`SequenceTagIndex` 等类。
只有时间范围索引、倒排索引、空间索引等数据结构或查询语义明显不同的场景，才应新增独立 Provider 实现。

索引 key 与查询 key 必须使用同一归一化器：`SequenceIndexProvider.build` 默认在构建索引时对
extractor 结果应用 `normalizeQueryKey`，`SequenceKeyCountExecutor` 对查询 key 同样调用
`normalizeQueryKey`，保证类型与 null 语义对称（例如标准 Provider 的 `String.valueOf` 会把
字段缺失的 null 与查询 null 统一归一化为字符串 `"null"`；若需要区分缺失与 null，应由 Provider
自定义归一化规则）。

索引必须遍历 `SequenceValue` 的逻辑下标并调用 `baseIndexAt`，不得直接扫描整个 `baseBlock`，否则会破坏
`SequenceView` 的选择边界。

## 7. 缓存推导与执行

### 7.1 一次 DAG 执行内的复用

逻辑 canonical 去重和物理 slot 已保证同一个节点只计算一次。`referenceCount > 1` 用于判断共享和融合安全，
不代表应再次添加节点结果缓存。ONLINE 的 `REQUEST_SHARED` 节点只执行一次，结果保存在请求级
`ExecutionContext.resultSlots` 中；规划器为其标记 `CachePolicy.REQUEST`（预留语义），运行时通过共享
slot 自然复用，不产生真实缓存 lookup，因此不计入 `RuntimeCache` 的命中率。

### 7.2 候选批内复用

原生 Batch 可以按输入对象身份复用。接入位置复用的原生内核实现 `PositionBatchKernel`，
只有开启开关且内核声明确定、无副作用并支持序列视图时，注册表才向原生内核传入 `reuseEnabled=true`。
在一次调用内创建 `BatchPositionReuse`，将已校验的序列端口排在前面，
稳定参数放在后面。实现 `BatchPositionReuse.Rows` 提供整行回退和 `bindPositions`。
原生内核可用实现 `BatchPositionReuse.ValueParameter` 的不可变配置键按值匹配。
`equals` 和 `hashCode` 须覆盖全部影响结果的配置。原始配置 Map 和普通列表仍按引用匹配。
按位置计算必须读取回调传入的当前行，不能捕获首行或复用的参数数组。
`tryAligned` 返回 null 时仍由原生内核执行原有逻辑。逐行适配器中，支持借用参数和视图的纯逐元素算子可显式实现
`PositionReusableOperator`，在同一节点内按历史位置复用成功结果。扩展需要保证普通列表结果可稳定按下标读取，
同类型同值的基础数值包装参数可互换。用 `standalonePositionReuseEnabled` 独立控制。接入条件和回退规则见
[独立逐元素算子](operator-single-batch-execution.md#41-独立逐元素算子)。跨节点复用见 7.5 节。
`CachePolicy.CANDIDATE_KEY`/`ExecutionMode.CANDIDATE_KEY`
仅保留供融合改写（`CountAfterKeyedSequenceFilterRule`，默认不注册）标注融合执行器节点，不再由
Planner 授予普通算子。非确定性或有副作用算子仍必须使用 `CachePolicy.NONE`。

### 7.3 索引缓存

序列索引缓存 key 至少包含：

```text
keyDomain + concrete SequenceValue
```

按 key 聚合结果至少包含：

```text
keyDomain + concrete SequenceValue + normalizedKey
```

当前使用具体 `SequenceValue` 对象身份区分不同 `SequenceView`。若未来引入跨等价视图复用，必须先为
`SequenceSelection` 定义稳定、不可冲突的内容指纹。

### 7.4 缓存生命周期

当前 `ExecutionContext` 生命周期等于一次 `generate`：

- `REQUEST` 为规划期预留标记，运行时一期不消费；融合改写节点保留 `CANDIDATE_KEY` 标注；
- 不允许跨请求持有 `SequenceValue`；
- `USER_GROUP` 需要单独的离线批上下文和明确清理边界，未实现前不得声称具有跨行缓存能力。

请求级缓存通过 `ExecutionContext.runtimeCache()` 记录 lookup/hit/miss/put。独立位置表在批次结束时一次性汇总到 `STANDALONE_POSITION`。运行时观测契约见 `runtime-observability.md`。

### 7.5 在线逐元素复用

开启 `fusionEnabled(true)`，显式装配时包含 `SequenceTransformFusion`。例如下面两个输出使用相同的计算链，筛选下标不同。

```
to_bigint(div(mul(add(slice_by_indices(xs,a),1),factor),2))
to_bigint(div(mul(add(slice_by_indices(xs,b),1),factor),2))
```

若 `xs` 为 USER 序列，`factor` 为 SCENE 标量，`a` 和 `b` 为 ITEM 的 INT 序列，则每组内相同历史位置可共享。下标为 `[2,0,2]` 和 `[1,2]` 时，两条链按原顺序输出 5 个值，仅首次填充 3 个位置。最终节点仍在 `CANDIDATE_BATCH`。既有的共享槽和 canonical 去重继续生效。

**标准算子如何接入**

1. 标准算子在 `InitialBusinessOperators.definitions()` 注册一次，`OperatorRegistry.standard()` 会装配它。在线、离线共用同一个清单。仅当某个引擎实例需要额外的业务扩展时使用 `addOperatorExtension`，同名重复注册会报错。
2. 只有确定、无副作用、等长保序、元素独立且结果能安全共享的算子才能继承 `AbstractElementWiseOperator<P>`。模板默认提供数值广播、按输入类型提升、长度校验和异常位置包装。输出类型或形状有额外约束时覆盖 `infer`。以包内的 `MaxOperator` 为例，普通调用和融合调用共用一份标量函数。已有算子的默认类型规则覆盖了这个例子。

```java
public final class MaxOperator extends AbstractElementWiseOperator<Void> {
    public MaxOperator() {
        super("max", 2, Integer.MAX_VALUE);
    }

    @Override protected Object compute(List<Object> arguments, Void prepared, int index) {
        return OperatorSupport.selectExtreme(arguments, false, name());
    }
}
```

3. 需要共享参数时声明 `argumentRole(int)`，并实现 `prepare`。模板在普通调用中按次准备参数，在在线融合路径中对每个物理节点、每个实际进入求值的请求组绑定一次。空切片同样校验共享参数，缺失短路的行跳过执行。`prepare` 可以读取广播标量和共享实参，不能依赖逐元素序列的长度或内容，融合入口用空列表占位。它的返回值只属于该次调用或该组，不能保存到共享算子实例中。`compute` 接收当前元素及准备结果，下标仅用于定位错误。模板借用参数列表，不允许保存、返回、修改列表或让其引用逃逸。
4. 已有 `OperatorDefinition` 扩展可继续使用 `granularity()`、`evaluateElement` 和旧的 `supportsElementWiseInput` 端口限制。默认 `bindElement` 保留原扩展的参数所有权和空切片语义。新模板统一生成绑定后的 `ElementKernel`，无需为每个算子实现单独的融合规则、批缓存或执行器。`ElementWiseReuseTest.Scale` 展示了完整扩展及调用计数。

**参数用途与数据形状**

| 参数角色 | 普通调用 | 在线逐元素复用 |
|---|---|---|
| `ELEMENT` | 序列按位置取值，标量广播 | 仅一条由 ITEM 下标筛选的数据序列可变化，其余值须是共享标量 |
| `SHARED` | 整个参数传给算子，可为序列、对象或标量 | 须在组内稳定，完整输入槽参与缓存键 |
| `ALIGNED_SEQUENCE` | 例如 `zip_concat` 的多列序列需要相互对齐 | 融合规则保留专用路径。独立 ZIP 在所有列下标一致时可用多列位置表 |

- `discrete(slice_by_indices(xs,a), boundaries)` 的边界列是共享序列。`prepare` 一次校验排序并解析精确分桶边界，边界个数无需等于切片长度。`list_concat` 的后缀序列也作为整体输入，取第一个元素及分隔符。两者的共享序列若依赖 ITEM 则不做这一级改写。
- `calc_delta_seq` 绑定配置和基准时间，普通序列执行保留 `double[]` 存储。`log_base` 提前校验上限，固定底数在首个元素求值时才校验和计算对数，序列底数仍逐元素处理。这样空切片不会额外触发底数错误。
- 单组内同一阶段共用准备结果。后段参数准备失败时，先处理已绑定的前段，按原算子顺序和切片内下标报告最早错误。不同请求、不同组和并发调用不共享参数缓冲区。

**规划与执行**

- `SequenceElementWiseRule` 从输出沿唯一一个依赖 ITEM 的逐元素输入回溯。切片的原始序列不依赖 ITEM，下标是依赖 ITEM 的 INT 序列。事件序列、具名输出边界和多消费者中间节点不会被吞掉。无法合并完整链时，仍可能合并安全的前缀。
- 已接入 13 个标准算子，包括 `add`、`sub`、`mul`、`div`、`min`、`max`、`to_int`、`to_bigint`、`lower`、`log_base`、`calc_delta_seq`、`discrete` 和 `list_concat`。默认 `GENERAL` 保留普通执行或已有专用规则。`slice_by_indices` 提供 `GATHER` 和 `SLICE` 语义。依赖相邻位置、整段序列、下标集合或聚合状态的算子不能直接声明为逐元素独立。
- 通用规则优先级为 175，[时间分桶](../performance/time-bucket.md) 保留 200 的专用内核，原切片与时间差融合保留 170 的回退路径。可执行的性能对照见[逐元素参数绑定基准](../performance/element-binding.md)。
- `ElementWisePlan` 保存执行顺序、参数端口和类型。`ElementWiseRows` 在本次调用中绑定组内参数，独占可变缓冲区。`ElementWiseCache` 通过 `RuntimeCache` 查表，键包含组号、类别、具体序列和共享参数的槽、按顺序排列的算子名、参数个数、序列端口及输出类型。只排除下标槽。同一公式的不同筛选可共享表，参数交换、配置变化和不同视图各自隔离。
- 只保存整条链在该位置的最终结果。缓存不跨请求，序列长度不超过 4096 时用数组，更长时用稀疏映射。区分尚未计算、合法 null 和失败标记。校验全部切片下标，按阶段和当前切片内顺序选择第一个错误。若下标变化影响错误文本，仅重算该坏元素定位错误。各候选仍独立应用 dft。零命中不建位置表。
- 用 `describePhysicalPlan()` 查找 `rewriteRuleId=sequence-element-wise`。启用追踪后，`elementPositions` 是实际访问的位置数，`elementComputed` 是首次填充数，包含失败标记，不含重定位错误的重算。分桶保留原指标。`cacheHit` 仅表示本节点找到了已有位置表，并不代表每一个位置都已计算。
- `fusionEnabled(false)` 关闭整个融合扩展。离线不启用此规则。构建使用 JDK 21，新增接口方法均有默认实现，已有算子无须修改。

## 8. 新增优化的标准流程

1. 为算子实现正确的推断和普通 Runtime evaluator；普通路径必须先可执行。
2. 注册确定性、纯度和逻辑语义。
3. 判断现有通用改写规则能否匹配；能匹配时不要新增规则。
4. 若算法等价关系不同，新增独立 `PhysicalRewriteRule`。
5. 优先复用现有专用执行器；确需新算法时注册新的 `PhysicalExecutor`。
6. 优先复用 `SequenceKeyIndex`；确需新索引结构时注册新的 `SequenceIndexProvider`。
7. 增加计划、运行时、失败边界和 ONLINE/OFFLINE 测试。
8. 更新本文档和 C1–C10 相关中文注解。

## 9. 必测边界

每个新增优化至少覆盖：

- 使用不同算子名但相同语义仍可匹配；
- 名称相似但未注册语义时不匹配；
- ONLINE/ OFFLINE 行为；
- 根节点与共享中间节点不被错误消费；
- 直接嵌套和 FeatureOutput 中转；
- 空序列、空候选、重复 key；
- SequenceView 选择范围；
- 不同 keyDomain 不发生缓存碰撞；
- 缺失 executor 或 Provider 时 fail-fast；
- 确定性算子去重，非确定性算子不缓存；
- 逻辑输出与未优化普通执行路径一致。
- 恢复路径下通用与融合执行的失败隔离范围一致。不得复用候选的失败结果或默认值。逐元素复用仅记录确定性的失败阶段与原因，按当前候选重新定位。

## 10. 禁止事项

- 禁止在 `LogicalDagOptimizer`、`PhysicalPlanner`、`DagRuntime` 中新增业务算子名判断。
- 禁止让 `OperatorSemantic` 引用物理或运行时类型。
- 禁止规则直接修改逻辑节点或逻辑拓扑。
- 禁止创建计划声明了缓存、运行时却完全不消费且未标注为预留的缓存策略。
- 禁止以候选下标代替业务输入值构造任何缓存 key，否则重复 key 无法复用。
- 禁止让索引缓存跨越其声明的请求或批次生命周期。
