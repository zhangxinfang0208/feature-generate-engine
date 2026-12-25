# 在线序列查询与执行计划绑定

## 如何启用

引擎初始化后应在请求间复用。在线计划会自动绑定槽位和执行器。批内位置索引也自动生效。未配置任何融合选项时默认关闭。单独打开融合总开关即可启用在线序列计数、命中、首项匹配、有序下标求交、切片时间差和多列拼接。

```java
InitOptions options = InitOptions.builder()
        .environment(ExecutionEnvironment.ONLINE)
        .fusionEnabled(true)
        .standalonePositionReuseEnabled(true)
        .build();
FeatureDagEngine engine = FeatureDagEngine.init(json, options);
```

独立逐元素算子的位置复用默认开启。设置 `.standalonePositionReuseEnabled(false)` 并重建引擎，可关闭独立节点的位置复用，包括原生 Batch 中的时间差、转 bigint 和拼接。已融合节点和原生整行缓存仍按各自的规则执行。

已有服务应在原有 builder 上设置选项，沿用目标特征、缺失传播和观测配置。通过 `engine.describePhysicalPlan()` 检查是否出现 `SPECIALIZED/sequence-match`、`SPECIALIZED/sequence-first-match` 或 `SPECIALIZED/sequence-transform`。设置 `.fusionEnabled(false)` 并重建引擎即可回退全部融合，包含业务扩展。总开关不影响批内索引和预绑定。显式扩展清单和旧开关的兼容规则见[融合扩展入口](operator-optimization-extension.md#融合扩展入口)。

## 同步在线请求借用共享序列和 ITEM 序列

如果从构造请求到最后一次调用返回期间，所有线程都保持输入及嵌套数据不变，可以使用借用入口。

```java
OnlineGenerateRequest request = OnlineGenerateRequest.borrowed(requestId, sharedValues, candidates);
GenerateResult result = engine.generate(request);
```

列式请求可以用同一份输入调用 `generateColumnar` 获取行式结果，或调用 `generateColumnarResult` 获取列式结果。

```java
OnlineColumnarGenerateRequest columns = OnlineColumnarGenerateRequest.borrowed(
        requestId, sharedValues, candidateIds, candidateColumns);
OnlineColumnarGenerateResult result = engine.generateColumnarResult(columns);
```

USER、SCENE 等共享序列和每个 ITEM 的普通随机访问序列（如 `ArrayList`）可直接供算子和切片读取。例如 `tags = [["a","b","c"],["x","y","z"]]`，执行 `first_element(slice_by_indices(tags,[2,0,2]))` 时，每个候选只读取一次下标 2，输出列为 `["c","z"]`。输出编码与输入分离，最后一次调用返回后可以复用输入容器。

列式输入的序列列按候选顺序解码一次，记录每个单元的只读视图和缺失位置。无缺失或开启缺失传播时，运行时可直接复用解码列。需要填入源默认值时，另建结果列，原始数据保持不变。`null` 表示缺失单元，`[]` 表示显式空序列。列式请求仍保存候选 ID 快照。

普通构造器仍会快照输入。非随机访问的普通序列会先转成快照，以免按下标读取链表产生平方级开销。开启 `runtimeTraceObserver` 或注册扩展算子时，保留共享和 ITEM 序列快照，避免同步调用结束后仍持有借用列表。BIGINT 保留逐项校验和必要转换，事件序列仍走专用解码。分组批和离线请求沿用原有约定。

## 普通列表的切片视图

在线和离线的 `slice_by_indices` 会自动识别只读 `SequenceList`，无需修改表达式或开启融合。解码和运行时包装可以沿用同一份快照或在有效期内借用底表。算子直接收到未经包装的普通列表时，仍会复制选中的元素引用。

例如 `first_element(slice_by_indices(times, find_indices(ids, app_id)))` 在命中多条记录时只读取选中的第一个时间值。批内索引产生的升序下标由独立的 `int[]` 保存，末项在目标长度内时，切片可以直接共享下标。其他来源的下标逐项校验并保留顺序和重复项。即使下游只读取首项，非法后缀也会让本行按原规则失败。嵌套切片直接映射到原始快照。

非空视图同时实现 `List` 和 `OperatorSequence`。通用节点沿用规划阶段根据 `supportsSequenceView()` 选择的输入策略。支持视图的算子可直接读取，不支持的算子在调用前收到物化列表。公开输出只复制需要保留的切片前缀，完整的不可变匹配下标可直接复用。切片视图在存活期间会引用原始快照，低层调用方应避免长期保留运行时跟踪结果。

## 什么时候融合

标准清单中的 `SequenceMatchFusion` 在初始化时注册两条独立规则。两条规则共用 `SequenceMatchSupport`，按算子声明的 `SequenceMatchSemantic` 和节点引用关系匹配。首期仅接受一条请求共享的 STRING BASE 序列和一个 ITEM 域的 STRING BASE 标量。被合并的算子必须确定、无副作用，中间节点必须非根且只有一个消费者。规则不穿过中间特征的默认值边界。

| 规则类 | 规则 ID | 优先级 | 计划中的 matchMode |
|---|---|---:|---|
| `SequencePresenceRule` | `sequence-presence` | 210 | `PRESENCE` |
| `SequenceFrequencyRule` | `sequence-frequency` | 200 | `FREQUENCY` |

同一条链同时满足两条规则时，规划器优先选择存在性融合，跳过与它重叠的计数融合。互不重叠的链可以在同一计划中使用不同模式。两条规则生成的物理节点共用 `SequenceMatchExecutor`。首个有效候选的扫描和后续建表都使用节点配置中的 `SequenceMatchMode` 枚举。可在 `engine.describePhysicalPlan()` 中查看 `rewriteRuleId` 和 `matchMode`，业务表达式和开关保持不变。

| 表达式或约束 | 执行结果 |
|---|---|
| `get_seq_length(find_indices(s, k))` | 返回整个序列中 k 的出现次数 |
| `min(get_seq_length(find_indices(s, k)), 1)` | 右操作数必须为 INT 常量 1。如果计数没有其他消费者，直接返回 0 或 1 |
| 计数有多个消费者，或 `min` 的上限不满足存在性规则（如整数 2） | 只融合到计数根，保留完整次数供下游使用 |
| 下标另有消费者、序列随 ITEM 变化、离线计划或类型不匹配 | 保留通用链路 |

若 s 为 `["a","b","a"]`，k 为 `"a"`，下标为 `[0,2]`、次数为 2、命中为 1。输出下标的截断策略不会缩短计数范围。键的比较不隐式转换类型，接入端需保证离在线原始字段映射和 ID 类型一致。

低层调用方传入的 `OperatorSequence` 按逻辑下标扫描和建表。绑定时检查生产者，未绑定执行时也会验证输入槽。缺少生产者属于计划错误，不能使用业务默认值掩盖。

## 可选的首项匹配

标准清单已包含 `SequenceFirstMatchFusion`。若只需首项匹配，可调用 `.fusionEnabled(true).addFusionExtension(new SequenceFirstMatchFusion())`。重新初始化后检查计划中的 `executor=SPECIALIZED/sequence-first-match`。旧开关 `.onlineSequenceFusion(true)` 单独使用时仍只启用计数和存在性规则。

```text
first_element(slice_by_indices(times, find_indices(tags, key)))
```

当 `tags = ["a","b","a"]`，`times = [100,200,300]`，`key = "a"` 时，结果为 100。首项由输入顺序决定。序列按时间倒序排列时，它代表最近一次匹配。若 `times` 缩短为 `[100,200]`，命中下标 2 越界，整行仍按切片失败处理。没有命中时沿用空序列取首项的错误语义。有输出默认值时按行回退，缺失传播沿用原配置。

- `SequenceFirstMatchRule` 优先级为 230。规则只匹配在线直接匿名链，标签和目标键满足上文 STRING 约束，取值列为请求共享的数值、字符串或布尔 BASE 序列。下标或切片被其他分支使用时保留原链路。
- 首个有效候选完整扫描标签，之后按组建立位置索引并按需取下标。升序下标通过末项校验后只读取目标序列的第一个命中元素。组间、请求间不共享查询状态。
- 该扩展支持借用输入。外部自定义融合默认采用快照，具体契约见[融合扩展入口](operator-optimization-extension.md#融合扩展入口)。

## 有序下标求交和序列拼接

`SequenceTransformFusion` 随标准清单启用，也可以单独通过 `.addFusionExtension(new SequenceTransformFusion())` 选择。旧开关 `onlineSequenceFusion(true)` 单独使用时不包含这些规则。离线执行仍使用原算子。

初始化时，`SequenceTransformFusion.rules()` 注册四个独立的规则类。引擎根据表达式和下游引用关系自动选择规则，选中的规则将执行模式写进物理计划。业务侧沿用原来的表达式和融合开关。

| 规则类 | 规则 ID | 优先级 | 执行模式 | 匹配示例 |
|---|---|---:|---|---|
| `PositionIntersectionCountRule` | `position-intersection-count` | 190 | `IntersectionMode.COUNT` | `get_seq_length(intersection(find_indices(a,x),find_indices(b,y)))` |
| `PositionIntersectionRule` | `position-intersection` | 180 | `IntersectionMode.POSITIONS` | `intersection(find_indices(a,x),find_indices(b,y))` |
| `SliceDeltaRule` | `slice-delta` | 170 | `ProjectionMode.DELTA` | `calc_delta_seq(slice_by_indices(ts,idx),base,{"divisor":3600,"need_ceil":1})` |
| `SequenceZipRule` | `sequence-zip` | 170 | `ProjectionMode.ZIP` | `zip_concat(zip_concat(slice_by_indices(a,idx),slice_by_indices(b,idx)),c)` |

通过 `describePhysicalPlan()` 查看同一行的 `rewriteRuleId` 和 `transform` 中的 `mode`。只有长度节点使用交集时，优先选用 `COUNT`，双指针直接计数，省去交集列表。切片也需要同一个交集时，选用 `POSITIONS`，保留完整的有序下标。

手动注册时，按上表选择规则并使用无参构造器。旧的带参规则构造器和布尔模式接口已移除，直接调用这些接口的扩展需要迁移并重新编译。构造 `SequenceTransform.Intersection` 或调用 `PositionIntersection.merge` 时传入 `IntersectionMode`，构造 `SequenceTransform.Projection` 时传入 `ProjectionMode`。从计划对象的 `mode()` 读取执行模式。

求交规则只接受直接来自两个 `POSITIONS` 算子的严格递增 INT 下标。保留这两个生产者，便于多个条件复用相同的匹配结果。普通 INT 序列仍保留通用交集的左序去重语义。计数和切片共享交集时，计划会包含一个 `position-intersection` 和一个独立的长度节点。单独替换求交内核只对应一个逻辑节点，因而不计入 `fusedPhysicalNodeCount`。

有序求交在 `POSITIONS` 模式首次命中时，按 `min(Positions.Builder.INITIAL_CAPACITY, 较短输入长度)` 分配下标数组。初始容量上限为 8，数组写满后按需倍增，最多分配到较短输入长度。例如较短输入有 20 个位置时，容量依次可达 8、16、20。输出只保留实际命中的下标。`COUNT` 模式和零命中都不分配交集下标数组。

拼接和时间差规则只消费同一执行域内的独占中间节点。共享前缀、其他目标输出、具名特征默认值边界和带配置对象的拼接保留各自输出槽。下标越界、长度不等或非法时间差按原特征的 `dft` 恢复。候选缺失遵循 `propagateMissingInputs`，失败不会跨行或跨请求组传播。

单请求中，如果请求级上游算子失败且当前节点没有缺失行，`SequenceTransformFusion` 沿用通用路径的失败传播方式。即使下游依赖 ITEM，特征的 `dft` 也只回退一次，写入共享结果。存在部分候选缺失时仍逐行处理。分组批请求的候选输出按组隔离，失败组不会影响其他组。

## 关闭融合时的独立算子

当 `fusionEnabled(false)` 时，每个逻辑算子仍独立求值。通用逐元素模板先绑定序列参数的位置，按原参数顺序读取等长序列。广播标量无需逐项判断。内部数值列实现只读 List。同组候选可按下标读取同一节点的结果数组，不跨请求保存输入。

- 多个候选的切片访问同一历史位置时，`min`、`max`、`discrete` 等算子可在各自的 Batch 调用内复用该位置的成功值。详见[独立逐元素算子](operator-single-batch-execution.md#41-独立逐元素算子)。
- `calc_delta_seq` 在 Single 和原生 Batch 中直接读取数值序列视图，省去逐行列表复制。在原生 Batch 中按请求组和配置对象引用复用最近一次成功解析的配置。不同基准时间仍分别计算。输出为原生 double 列。
- `add` 对原生 double 列与整数标量的正反向广播逐项判断精确范围。两个操作数都是绝对值不超过 2 的 52 次方的整数时，先用 long 求和再返回 Double。整数值的 `1.0` 也符合条件。遇到小数、非有限值和范围外的值仍走原有十进制计算与校验。
- `log_base` 对原生 double 列和固定底数缓存分母，非空序列先按原顺序校验首项和底数。空序列不触发底数校验。`to_bigint` 在安全区间内直接向零截断，保留大数的十进制语义和溢出检查。
- `zip_concat` 可直接读取内部切片和原生 long 列。外部对象同时实现 List 和 OperatorSequence 时仍优先调用 `elementAt`。对齐切片可按底表位置复用字符串。嵌套拼接仍会分别生成中间结果，输出长度限制仅在最终编码时生效。

验证用例见 [StandaloneSequenceOperatorTest](../../src/test/java/com/example/featuredag/operator/builtin/StandaloneSequenceOperatorTest.java)。

## 内存与并发

- C9 保留物理计划的命名槽。绑定阶段按拓扑顺序分配整数槽，验证输入已产生、输出唯一及根输出可达。每个请求单独分配值数组。扩展执行器如需访问 `ExecutionContext.resultSlots()`，运行时会把已产生的结果按原顺序写入 Map，此后复用同一份 Map。
- 单请求在线执行时，运行时独占或内核已冻结的逐候选结果列可以直接传递给下游，避免为每个中间序列再复制一份候选引用数组。公开的 `CandidateVectorValue` 构造器仍为调用方的普通列表创建快照。
- C10 在初始化时绑定物理计划指定的 Single、Batch 内核和专用执行器。运行时仍按请求输入域选择单行或批量求值，保留参数数量、结果行数、逐行失败和观测检查。直接调用低层 `DagRuntime.execute` 仍可执行未绑定计划。
- `find_indices` 批内按请求组和具体序列对象隔离。当下一行属于同组且引用同一序列，首个查询键及历史元素都为字符串或 null 时，首行直接建位置索引。其余情况首行使用等值扫描，同组再次查询时建索引。仅按引用比较视图，首行不要求外部对象实现可用的哈希函数。位置模式通过原生整数数组保存前一个逻辑下标，首次查询某个键时才按原顺序生成不可变列表。计数和命中模式不存下标。
- 数组表使用乘法混合和线性探测，最多 16,384 个槽，每次最多探测 16 次，剩余冲突交给局部 HashMap。槽值为 0 表示空槽，键可为 null。位置链和结果引用数组按序列长度分配，容量上限仅针对哈希表。没有跨请求缓存或请求内并行。

## 验证

```bash
mvn -Dtest=StandaloneSequenceOperatorTest,FusionSwitchTest,SequenceTransformModeTest,SequenceTransformRulesTest,SequenceTransformFusionTest,SequenceTransformFailureRoutingTest,PositionIntersectionTest,FusionExtensionTest,SequenceFirstMatchFusionTest,OnlineItemSequenceTest,CandidateVectorOwnershipTest,OnlineColumnarInputTest,OnlineColumnarOutputTest,OnlineBorrowedSequenceTest,OnlineBorrowedInputTest,ListSliceViewTest,PositionOutputReuseTest,SequenceFusionRulesTest,SequenceMatchInputTest,SequenceMatchIndexTest,PositionIndexIsolationTest,OnlineSequenceFusionTest,BoundOnlinePlanTest test
bash scripts/run-self-test.sh
```

灰度对照时固定到达速率、CPU 配额和其他业务负载，分别比较进程 CPU 毫秒/请求、分配量、错误率、吞吐、GC 暂停及调度延迟。单独记录输入转换、引擎、回写和端到端 P99。低负载与饱和档都需验证，不能将各阶段的分位数相加。
