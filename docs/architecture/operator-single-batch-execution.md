# 算子 Single/Batch 双执行契约

## 1. 目标

逻辑 DAG 的算子仍表达单值语义；运行时批维度位于 `ValueShape` 之外。每个算子必须具备
`SingleOperatorKernel`，可以选择实现原生 `BatchOperatorKernel`。未提供原生 Batch 的算子由
`SingleLoopBatchOperatorKernel` 逐行适配，因此新增算子无需复制两套实现。

物理节点融合仍由 `PhysicalRewriteRule` 在初始化阶段完成。请求执行阶段只调用物理计划已经声明的
Single、Batch 或 SPECIALIZED 执行器，不重新匹配规则、不修改 DAG（C9/C10）。

## 2. 执行契约

Batch Kernel 必须满足逐行等价：

```text
batch(arguments)[i] == single(arguments[i])
```

同时满足：

- 输出行数等于输入行数，零行 Batch 返回零行结果；
- 不改变行顺序，不把运行时 Batch 维度混入逻辑 `ValueShape`；
- 可恢复调用通过 `BatchOperatorResult.rowFailures()` 按行报告 Kernel `RuntimeException`；
- 直接 fail-fast 调用把最小失败行转换为携带 Batch 内行号的 `BatchOperatorEvaluationException`；
- Kernel 实例无请求状态并可被并发复用。

`BatchLayout` 描述 `OFFLINE_ROW`、`ONLINE_REQUEST`、`ONLINE_CANDIDATE` 三种批域，在线候选行
可以映射回 group 和组内 candidate 下标。输入通过只读 `BatchColumn` 暴露；标量广播以及
request-to-candidate 广播由运行时虚拟列完成，不复制展开后的值。

## 3. 规划期选择

普通算子物理节点记录：

```text
singleKernelId
batchKernelId
batchKernelKind = NATIVE | SCALAR_ADAPTER
invocationPolicy = OperatorInvocationPolicy.SINGLE_OR_BATCH_BY_INPUT_DOMAIN
sequenceViewInputMode = DIRECT | MATERIALIZE
```

规划器只为未被 Rewrite 消费的逻辑算子生成上述配置。命中融合规则时仍生成
`ExecutorType.SPECIALIZED` 节点，并记录全部 consumed logical node IDs。

`invocationPolicy` 使用物理层枚举，`DagRuntime` 必须读取后执行对应分派，不能只把它作为计划打印配置。
运行时无批值输入时调用 Single Kernel；存在 `OfflineBatchValue`、`RequestBatchValue`、
`CandidateVectorValue` 或 `CandidateBatchValue` 时调用计划声明的 Batch Kernel。这是对输入载体的
固定分派，不是运行时物理改写。

`NodePlanningMetadata.failureRecoveryRequired` 表示节点可到达至少一个具有非空 `dft` 的衍生特征
边界。恢复路径选择 Batch Kernel 时，只有实现 `RecoverableBatchOperatorKernel` 的 Native Kernel
仍使用 `NATIVE`；旧扩展 Native Kernel 自动改用 `SCALAR_ADAPTER`，其普通 fail-fast 路径不受影响。
这使旧扩展无需立即修改，也避免无法定位行号的 Native 异常扩大成整批失败。

`sequenceViewInputMode` 由 `OperatorDefinition.supportsSequenceView()` 推导并固化。`DIRECT` 表示
Single 与 Native Batch Kernel 可以直接消费 operator 层的 `OperatorSequence`；`MATERIALIZE`
表示运行时在 Kernel 边界按视图逻辑范围转换为只读 `List`。Batch 的适配发生在 Native Kernel 与
`SingleLoopBatchOperatorKernel` 的共同入口之前，同一 group 内重复的具体视图按对象身份只物化一次。
完整契约见[序列视图支持](sequence-view-operator-support.md)。

### `calc_delta_seq` 的输入策略与兼容性

未融合的 `calc_delta_seq` 仍使用原生 Batch 内核，物理计划中的 `sequenceViewInputMode`
从 `MATERIALIZE` 改为 `DIRECT`。在线和离线的 Single、Batch 都直接读取传入的数值视图。
当输入同时实现 `List` 和 `OperatorSequence` 时，按 `elementAt` 的逻辑顺序读取。
普通列表仍按 `List` 读取。关闭 `standalonePositionReuseEnabled` 只停用独立节点的位置复用，
不会恢复视图物化。对比开关两侧的性能时，两侧都已省去物化成本。

这项变化会影响视图读取异常的处理。旧路径在进入内核前物化视图，读取异常可能中断整批。
现在，内核读取视图元素时抛出的 `RuntimeException` 按[算子失败回退规则](operator-failure-default-fallback.md)
处理。例如，两个候选分别选择 `[0,1]`、`[0,2]`，只有位置 1 无法读取。有 `dft` 时仅第一个候选
使用默认值。无 `dft` 时请求失败，异常保留候选位置、切片内下标与原始原因。
在输入解码或快照阶段发生的异常仍会中断请求。

回归用例见 [DeltaSequenceViewRecoveryTest](../../src/test/java/com/example/featuredag/api/DeltaSequenceViewRecoveryTest.java)。

## 4. 缓存与批内复用

普通算子由各自的 Batch Kernel 或逐行适配器管理批内复用。复用要求算子确定且无副作用。

### 4.1 独立逐元素算子

`min`、`max`、`discrete`、`add`、`sub`、`mul`、`div`、`log_base`、`list_concat` 和 `lower`
通过 `PositionReusableOperator` 显式接入。关闭融合或节点未被融合时，物理计划仍显示
`SCALAR_ADAPTER`，运行时观测为 `BATCH_SCALAR_ADAPTER`。位置表只属于当前节点的一次 Batch 调用。

例如，同组的两个候选用 `[2,0,2]` 和 `[1,2]` 访问同一条长度为 3 的历史序列。
执行 `min(slice_by_indices(xs,idx),80)` 时，只计算位置 2、0、1 各一次，按两行原有下标返回 5 个值。
输出沿用已校验的下标，后续独立的 `max`、`discrete` 可以各建自己的位置表。不同节点之间不共享表。

- 仅在多行 `ONLINE_CANDIDATE` 批内尝试。走逐行适配器的算子须声明 `ELEMENT_WISE`、支持序列视图和借用参数，
  并保证 `bindElement` 与 Single 等价。切片内下标仅可用于报错，成功值必须可安全共享。
- 用 `InitOptions.builder().standalonePositionReuseEnabled(true)` 开启这条路径。默认关闭，
  与 `fusionEnabled` 独立。修改开关后需要重新初始化引擎。离线、单行及已融合节点不受影响。
- 逐行适配器只接受一个逐元素端口上的非空引擎切片。绑定要求请求组、底表引用和端口一致。
  其余参数默认要求同一引用。Byte、Short、Integer、Long、Float、Double 允许同类型同值，
  浮点数比较原始位，区分正负零。边界列表、配置和其他对象不会做深比较。
- 历史长度最多为 4096。长历史按当前切片宽度乘以整组 Batch 行数估算，超过历史长度才开始探测。
  计算组大小时只查布局，前置空切片不影响判断。短历史仍按剩余行数估算。
  对长度超过 64 的历史，同一绑定下保留互不重叠的非空成功切片及结果引用。每行至少增加一个新位置，
  因此记录数不超过底表长度。后续行变窄或剩余行变少时保留已有记录，失败行不加入。
  当任一位置再次出现时，累加所有已记录切片、当前行和组内后续已生成的同源切片长度，
  超过历史长度才建位置表。例如 365 项历史中有 9 组各 16 个位置，200 行轮换时只需计算 144 项。
  若累计访问量不足，同一绑定按完整下标复用整行，无需分配整张位置表。查询时先比对探测链头部，
  命中则直接复用；未命中时少量映射扫描剩余探测链，超过上限再迁入下标哈希索引，哈希相同时仍核对顺序和重复次数。首次重叠后出现的新切片
  也在求值成功后加入索引。探测行和新增映射的下标总数
  不超过历史长度，超出预算的切片仍按普通路径计算，已有映射继续复用。失败行不占用预算。
  例如 1000 项历史、200 个候选中只有 40 行命中，4 个标签各对应 16 项。无论前两行是否同标签，
  或这 40 行集中在组首还是组尾，均只需计算 64 项。
- 每组最多做一次这样的长度检查。检查只估算访问量，不读取历史元素，也不代替参数匹配。
  扩展列的 `BatchColumn.selectionSizeAt` 默认返回 0，避免提前访问虚拟列。
  建表后，探测行和后续行都按原下标投影，保证下游算子仍可按位置复用。
- 历史长度不超过 64 时，一个 long 就能标记所有位置，允许首行直接建表，复用行内重复下标。
  若该绑定尚未再次成功使用，后来重复且重叠的另一套绑定可替换它一次。
  每组最多建立一张长表，短表最多多建一张。确认绑定后其余输入逐行求值，换组重置。
- 逐行适配器遇到普通列表、空切片和多序列时沿用 Single。失败位置不写表，下一行按自身切片内下标报错。
  缺失传播和 `dft` 仍由运行时处理。

#### 原生节点如何延续下标

`calc_delta_seq → add → log_base → to_bigint` 可以连续传递 `SequenceList.Selection`。
每层产出新的结果底表，沿用输入的不可变下标。下游按直接输入的底表身份绑定，
所以两个不同的时间基准或分桶配置不会混用结果。已计算标记和绑定只由本次 Batch 持有，
只读投影不持有计算回调。建表时搬运本轮已记录的所有成功结果，不再执行公式。

- `calc_delta_seq` 按 Single 顺序先解析配置再校验时间基准，再用基准的双精度值和解析后的选项绑定。
  整行缓存和位置表都按 `direction`、`divisor`、`need_ceil` 的解析值比较配置。
  例如同组候选按 A、A、B、A 使用两种除数，最后一行仍能命中已确认的 A 表，即使传入了新的配置对象。
  `add` 的 double 列与小整数标量广播、固定底数的 `log_base` 以及 `to_bigint` 可在原语数组上读写。
  其余允许复用但类型不固定的逐元素算子仍可使用对象数组。
- `zip_concat` 逐行核对各列的完整下标，包括重复与顺序。每列底表按端口匹配，分隔符按文本匹配。
  同一行的下标只要有一列不同，就使用普通 ZIP 路径。多列和嵌套 ZIP 均保留长度检查与原有格式。
  建表前后成功生成的字符串投影都可复用。同一绑定连续遇到相同下标时直接返回上次投影，
  出现第二种映射才建立索引，最多保留与底表长度相同的映射数。超出上限时仍可复用已算出的字符串。
  同一字符串投影只缓存最近一次对外输出的只读快照，长度相同时直接复用，长度变化时重新截取。
  快照只持有独立字符串数组。普通切片和借用输入仍按原来的规则物化。
- 只要一个节点走普通列表回退，下游就不能假设仍有下标。不会根据值相等反推位置。
  位置表只计算实际访问的元素，完整保留尾部校验和输出截断规则。

用同组的三行 `[0,1,3]`、`[0,2,3]`、`[0,1,2,3]` 访问长度为 5 的历史。
每层共访问 10 项，计算 4 项，未访问的位置 4 即使非法也不读取。示例与参数隔离测试见
[ContinuousPositionReuseTest](../../src/test/java/com/example/featuredag/operator/ContinuousPositionReuseTest.java)。

#### 如何验证位置复用

直接调用算子时，`BatchOperatorResult` 保留 `values` 和 `rowFailures` 两个 record 组件，
已有的双组件解构仍可使用。通过 `positionReuseStats()` 读取内置结果列附带的统计，未收集时返回 `null`。

在 `RuntimeObserver` 的节点快照中查看 `inputCount()` 和 `uniqueInputCount()`，分别对应访问位置数和实际计算数。
两者之差为省去的计算数。开启位置复用时，统计覆盖已接入的原生 Batch 和逐行适配器，
包括探测、普通列表和回退路径成功返回的序列元素。表内失败计至出错位置。
普通路径抛错时没有逐元素进度，该失败行不计入两项。
`CacheKind.STANDALONE_POSITION` 的 `puts` 为建表次数，`lookups`、`hits`、`misses` 只覆盖位置表查询。
未建表时没有该类缓存统计。节点和请求只汇总计数，缓存内容不写入请求级存储。

调试追踪会打印 `standalonePositions`、`standaloneComputed`、`standaloneTables` 和 `standaloneRowHits`。
最后一项表示未经位置表而整行复用所节省的**元素数**。位置表内复用完整投影仍按行宽计入位置命中。
两者不会重复计数。例如两个时间基准交替使用同一份 50 项切片，100 行共访问 5000 项，
原生缓存只需计算两行共 100 项，整行复用节省 4900 项，即使没有建表也会记录。

例如，100 行各访问相同的 50 个位置，历史长度为 1000。若首行的阈值与后 99 行不同，
会访问 5000 个位置，计算 100 个，命中 4900 个，建表一次。调换特殊行到末尾时计数相同。

验证见 [BatchPositionReuseTest](../../src/test/java/com/example/featuredag/operator/BatchPositionReuseTest.java)、
[StandalonePositionReuseTest](../../src/test/java/com/example/featuredag/api/StandalonePositionReuseTest.java)
和 [PositionReuseReviewTest](../../src/test/java/com/example/featuredag/api/PositionReuseReviewTest.java)。

### 4.2 原生 Batch

`find_indices`、`find_indices_any`、`hit`、`intersection`、`count_distinct`、`zip_concat` 和
`calc_delta_seq` 在 Kernel 内部按 `(group, sequence, 参数)` 身份键缓存。其中 `calc_delta_seq` 的参数键
覆盖 `base`、`direction`、`divisor` 和 `need_ceil`。`zip_concat` 的键按顺序包含各列身份和分隔符。
这两个算子在位置表未命中时仍走原生整行缓存，包括首次探测和已有位置表但参数不同的行。
短表首次成功且仍可能被替换时，也将这次投影保存在原生整行缓存中。以 A、B、B、A 为例，
当 B 取代 A 的位置表，末行仍可按原键取得第一行的结果。绑定确认后，位置命中无需再构造整行键。
只有成功行能成为后续建表的输入。

`find_indices_any`、`hit` 和 `intersection` 在同组连续至少 4 行引用同一个长度至少为 32 的序列时，可以建一次索引。短序列和独立行走扫描路径。每个 Batch 调用仅保留各输入列当前一段的索引，切换组或序列引用时丢弃。不同视图即使共享底层块也分别处理。

前两个算子按源序列的逻辑位置建立索引。每行先清空位图，再合并目标命中的位置，从低到高输出，保留重复事件。`intersection` 记录归一化键首次出现的位置，详见 [交集规则](intersection.md)。三者都逐行捕获求值异常，后续行继续执行。参见 [性能数据与复测方法](../performance/shared-sequence-batch.md)。

专用序列索引缓存仍由注册式 `PhysicalExecutor` 管理。跨 group 不得共享请求级序列、索引或
计数缓存。

## 5. 与融合的关系

```text
初始化：Logical DAG → Rewrite 选择 → PhysicalPlan
调用：  PhysicalPlan → Single/Batch/SPECIALIZED Kernel
```

逐行 Native Batch 使用同一个 `RowEvaluator` 同时生成 Single 与 Batch 路径，Batch 侧通过可移动
行视图访问列值，不创建逐行参数 List。它减少逐行调度和参数对象，但不自动减少逐行业务计算；
批内重复计算可由 Native Batch 的身份键或适配器的位置表消除。Rewrite 仍负责跨节点消除中间物化和改变算法复杂度，例如
把“按 key 过滤序列后 count”转换为“一次建索引后按 key 查询”。两者是互补能力。

Single 恢复调用使用 `OperatorEvaluationResult` 表示成功值或 Kernel `RuntimeException`。Batch 恢复调用
使用 `BatchOperatorResultBuilder` 保持结果行和失败行一一对齐；原生 Batch 若要在恢复路径继续走
`NATIVE`，必须实现 `RecoverableBatchOperatorKernel` 并返回每个失败行。运行时先排除已经从上游继承失败
的行，只把健康行投影给 Kernel，再按原始 row/group/candidate 位置散射结果。失败单元不会重试，失败
对象不会进入缓存。

运行时对没有上游失败的批次使用连续行布局，不构造健康行下标列表。只有发现上游失败时才投影
健康行；Kernel 新产生的失败仍按原始 row/group/candidate 位置恢复。全成功的内置不可变
`ListBatchColumn` 可直接只读共享，扩展 Kernel 返回的其他列仍立即复制，保持结果快照语义。
失败 Map 在第一次失败时分配；`DIRECT` 输入直接使用参数列，`MATERIALIZE` 的缓存在首次
访问序列视图时创建，同组同视图复用，不跨组或跨调用共享。

融合改写还必须用 `PhysicalRewrite.failureRecoverySupported` 声明专用执行器是否具有等价的隔离能力。
恢复必需路径不会选择未声明能力的 Rewrite；声明支持后，专用执行器必须逐 group/candidate 隔离失败，
并保持融合前后的影响范围一致。

## 6. 运行时观测

`RuntimeNodeState` 与 `ObservationDetailLevel.NODE` 下的 `NodeExecutionSnapshot` 记录
`OperatorInvocationKind`：

```text
SINGLE
BATCH_NATIVE
BATCH_SCALAR_ADAPTER
SPECIALIZED
```

Batch 路径同时记录 `batchDomain` 和 `batchRowCount`。`batchRowCount` 表示该节点在原始运行域中的
求值单元数；恢复路径即使只把健康投影行提交给 Kernel，也保持原始 row/group/candidate 规模。
Single、SPECIALIZED 和非算子节点不携带 Batch 域，行数为零。
失败节点保留失败前已经确定的调用路径，便于判断问题发生在 Single、Native Batch、Adapter 还是融合执行器。
成功恢复的节点通过 `operatorFailureCount` 和 `fallbackCount` 记录 Kernel 失败数与实际默认值替换数；
快照不包含结果值、异常消息或 `Throwable`。

## 7. 测试要求

- 首期 8 个算子中 `find_indices`、`count_distinct`、`zip_concat`、`calc_delta_seq` 提供原生 Batch（批内按 identity 键复用）；`discrete`、`log_base`、`slice_by_indices`、`get_seq_length` 不提供原生 Batch（复用收益不足以覆盖批开销，实测劣化约 0.1x~0.3x），由 `SCALAR_ADAPTER` 逐行适配；
- `find_indices_any`、`hit`、`intersection` 验证分组、连续复用、独立输入、异常隔离以及具体视图的逻辑顺序。
- 每个标准 Native Batch 使用相同输入逐行对比 Single 结果；
- `SCALAR_ADAPTER` 保持行序和异常语义。未接入位置复用时保持 Single 调用次数，接入后核对实际访问的位置数。
- `DIRECT` 保留具体 `OperatorSequence`，`MATERIALIZE` 只包含视图 selection 内的元素；
- Single、Native Batch 与 `SCALAR_ADAPTER` 的视图输入逐行等价；
- 零行、单行、多行 Batch；
- request-to-candidate 广播及多 group 隔离；
- Batch 错误映射到 offline row 或 online group/candidate；
- 恢复路径只调用健康行，失败行短路且后续健康行继续执行；
- 旧 Native 扩展在恢复路径改用 Adapter，带恢复标记的 Native 保持原生路由；
- 原生 Batch 按 identity 键复用与 Single 逐行结果一致；
- 命中 Rewrite 时仍执行 SPECIALIZED 物理节点，未命中时才走普通 Batch Kernel；
- 节点诊断准确区分 Single、Native Batch、Adapter Batch 和 SPECIALIZED，并记录批实际行数。
