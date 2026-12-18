# 端到端回归

在仓库根目录用 JDK 21 和 Maven 运行。Bash 和 PowerShell 都可以使用同一条命令。

```bash
mvn "-Dtest=*EndToEndTest" test
```

主要的 JUnit 4 用例从 `FeatureDagEngine.init` 加载模型，调用生成接口，逐项核对外部可见的输出。它们随 `mvn test` 自动执行。如果 `scripts/run-self-test.sh` 在前面的 `java -ea` 自测阶段退出，仍可用上面的命令独立检查端到端结果。

| 模型 | 校验内容 |
| --- | --- |
| [推荐](external-golden-cases.md)和[广告](advertising-golden-cases.md) | 每套 5 行固定输入和预期结果，分别跑离线单条和整批。核对位置、去重、分桶、对数和分数差值 |
| [综合业务](../../src/test/resources/model-feature-set-business-comprehensive.json) | 从[原始样例](../../src/test/resources/model-feature-set-business-comprehensive-sample-input.json)选取 8 个目标输出。批次按原始行、变更行、原始行排列，核对点击率、时间差拼接、商品频次、乱序重复切片和嵌套算术 |
| [排序](../../src/test/resources/external-golden-cases/ranking-model-feature-set.json) | 同一份[分组样例](../../src/test/resources/external-golden-cases/ranking-cases.json)跑离线单条和批量、在线单请求和分组批量、列式输入返回行和列。分别关闭和开启融合，在线计划检查时间分桶融合是否命中 |
| [标准算子](../../src/test/resources/external-golden-cases/catalog-model-feature-set.json) | [三行样例](../../src/test/resources/external-golden-cases/catalog-cases.json)覆盖重复标签、零命中、事件序列、毫秒日期、统计和算术。另用两组各 4 个候选、长度 64 的历史，同时改变匹配位置、标签集合和事件内容，检查跨组索引隔离 |
| [共享计算](../../src/test/resources/external-golden-cases/scope-model-feature-set.json) | 在测试算子入口记录 USER、SCENE 和 ITEM 的 Single 次数、Batch 次数和传入行数。覆盖缺失、继承失败、部分短路和全量短路 |
| [长序列](../../src/test/java/com/example/featuredag/blackbox/SharedHistoryEndToEndTest.java) | 在 365、730、1000 个元素的共享历史上用 512 个候选检查结果和实际读取量 |
| [标准融合](../../src/test/resources/external-golden-cases/fusion-model-feature-set.json) | [两组样例](../../src/test/resources/external-golden-cases/fusion-cases.json)复用历史，改变时钟和费用，对比融合开关、普通请求和分组、列式输出。另测稀疏位置表、失败位置、重试和同一引擎并发 |
| [按键计数扩展](../../src/test/resources/external-golden-cases/keyed-model-feature-set.json) | [事件样例](../../src/test/resources/external-golden-cases/keyed-cases.json)验证行业和地域的索引隔离、过滤视图、重复候选、跨组隔离、失败索引不写缓存以及非确定性算子禁用复用 |

## 自动检查哪些覆盖范围

[EndToEndTrace](../../src/test/java/com/example/featuredag/blackbox/EndToEndTrace.java) 通过 `runtimeTraceObserver` 读取物理节点状态。节点必须成功且至少有一个有效输出才计入覆盖。批次外层的 null 与失败标记会被排除，合法空序列仍计入。仅转发上游失败时，即使物理节点状态为 SUCCESS，也不会计入。原始值追踪会影响在线序列借用和截断优化，因此标准算子和融合模型还会关闭追踪重新核对结果。预期值来自固定样例，不能用当前引擎输出批量刷新。

- [标准算子测试](../../src/test/java/com/example/featuredag/blackbox/OperatorEndToEndTest.java) 以 `InitialBusinessOperators.definitions()` 为准。当前 32 个算子逐次核对离线单行、离线批量、在线单请求、在线分组、列转行和列转列的执行记录。新增算子后，在 `catalog` 模型中加入可达表达式，并在每行补充手算结果。
- [原生批处理检查](../../src/test/java/com/example/featuredag/blackbox/NativeBatchDispatch.java) 独立维护 9 个原生内核的参数样例，对照计划中的分派类型。另在隔离注册表中包装这些标准实现，分别验证离线直接调用和在线预绑定调用。每次必须进入一次真实的 `evaluateBatch`，落入逐行适配器即失败。新增原生能力时同步补充参数。
- [标准融合测试](../../src/test/java/com/example/featuredag/blackbox/FusionEndToEndTest.java) 比较标准规则清单、`resolvedFusionExtensions()` 和实际执行的规则集合。关闭时集合应为空。新增规则时补充模型和预期结果，同步规则清单。若规则不命中，先用 `describePhysicalPlan()` 检查子表达式是否被其他输出共享。
- [缓存测试](../../src/test/java/com/example/featuredag/blackbox/KeyedCacheEndToEndTest.java) 将实际产生过命中的类别和 `CacheKind` 全集比较。新缓存必须有能触发真实命中的请求。按键过滤和基数算子由测试通过公开扩展接口提供，使用引擎已有的 `CountAfterKeyedSequenceFilterRule` 和 `SequenceKeyCountExecutor`，不计入标准算子和标准融合数量。

### 计算次数与读取量

[共享计算测试](../../src/test/java/com/example/featuredag/blackbox/ExecutionScopeEndToEndTest.java) 为每个测试单独创建计数器，不改动线上算子。单请求有 512 个候选时，USER 和 SCENE 各触发一次 Single，ITEM 触发一次包含 512 行的 Batch。分为 365 和 147 个候选的两个请求组后，USER 和 SCENE 各触发一次包含 2 行的 Batch，ITEM 仍处理 512 行。当 4 行中有一行缺少输入、一行因空序列取首元素失败时，只有 2 行到达下游。所有行都被短路时，下游调用次数为 0。

长序列测试关闭融合和原始值追踪，使用借用入口统计历史列表的 `get` 次数。单独请求每个目标，逐行核对重复命中、单次命中和零命中。长度为 N 时，`find_indices` 允许首次扫描和随后建索引，最多读取 2N 次。`find_indices_any` 和 `intersection` 的共享历史各读 N 次。行式、列转行、列转列分别统计。这些断言用于检测重复工作，无法推算线上耗时。

### 融合路径

| 规则 | 直接验证的特征 |
| --- | --- |
| `sequence-frequency`、`sequence-presence`、`sequence-first-match` | `frequency`、`present`、`first` |
| `position-intersection`、`position-intersection-count` | `joint`、`joint_count` |
| `sequence-element-wise` | `price`、`channel_price`、`other_fee`、`reverse_price` |
| `sequence-time-bucket`、`sequence-zip` | `by_history`、`by_channel` |
| `slice-delta`、`group-count-zip` | `age`、`summary` |

### 缓存计数

下表以各模型首组的单次在线请求为准。位置表每次查询可以服务多个元素，缓存表命中次数和元素复用次数分开统计。

| 类别 | 查询 | 命中 | 未命中 | 写入 | 业务校验 |
| --- | ---: | ---: | ---: | ---: | --- |
| `TIME_BUCKET` | 2 | 1 | 1 | 1 | 两种过滤共访问 10 个位置，只计算 3 个 |
| `ELEMENT_WISE` | 4 | 1 | 3 | 3 | 访问 18 个位置，计算 9 个。更换加数、反转源视图分别建表 |
| `SEQUENCE_INDEX` | 4 | 1 | 3 | 3 | 两个行业查询共享索引，子视图和地域另建索引 |
| `SEQUENCE_COUNT` | 8 | 1 | 7 | 7 | 四个计数节点的 12 个候选键各自去重后共查询 8 次，左右查询共享一个键 |

并发用例用 4 个线程共用引擎和执行 ID，每线程交替发送 32 次请求，逐行校验结果。覆盖数字针对当前注册项和上述场景，不代表所有数据类型、参数组合、内部代码分支或线上并发规模。

## 排序结果怎么核对

每组有一份共享输入 `shared` 和一份共享期望 `expectedShared`。每个候选在 `items` 中声明 `id`、`input`、`expected`。重复 ID 仍按候选位置对齐。离线行合并共享和候选字段。列式标量去掉单元素数组，序列保留数组，缺失字段转为 `null` 单元。

主用例开启 `propagateMissingInputs`。原有的 `HwdspClick365dFullRegistryTest` 和 `TransformTestExtendedOperatorsTest` 也显式启用该开关，以保留输入完整时的零命中空序列。排序模型另用同一条零命中数据对照两种模式。开关打开时输出 `[]`，下游计数为 0。关闭时输出 `["unavailable"]`，下游计数为 1。

以 `warm` 组为例，`books` 命中位置 0、2、3。时间桶按 `log2(now - time + 1)` 向零截断，得到 1、3、0。具名特征 `contexts` 对外存为 `recent_actions`，最多展示两项，下游 `context_count` 读取完整序列。

| 情况 | `match_count` | `recent_actions` | `context_count` |
| --- | ---: | --- | ---: |
| 三次命中 | 3 | `["view#1", "cart#3"]` | 3 |
| 历史为空或未命中 | 0 | `[]` | 0 |
| 缺少类目或历史 | -1 | `["unavailable"]` | -2 |
| 第三次命中的时间为 11，当前时间为 10，对数真数为 0 | 3 | `["unavailable"]` | 1 |

最后一行的算子失败触发序列默认值，下游读到单元素序列。同组的 `games` 仍成功。下一组只改变时钟就能重新计算出有效时间桶。另有独立用例关闭缺失传播、只请求计数，验证基础默认类目 `books` 参与计算。只请求无默认值的 `first_action` 时，未命中会抛出带特征名的异常，复用同一引擎的后续正常请求仍可成功。

## 定位和补充用例

例如 `columnar/warm/item[0]/same/recent_actions` 指向列式输入、`warm` 组、第一个候选和出错的存储名。先看测试名中的 `fusion` 开关，再对照同一行的 `match_count`、`recent_actions` 和 `context_count`，区分匹配位置、序列计算和最终截断的问题。

复现新问题时，可直接在排序样例中追加一个组或候选。保留可复现问题的最小输入，按业务表达式独立计算预期结果。变更输出字段时同步检查 [RankingEndToEndTest](../../src/test/java/com/example/featuredag/blackbox/RankingEndToEndTest.java) 的目标集合、列名和标量或序列形状。离线模型由 [OfflineEndToEndTest](../../src/test/java/com/example/featuredag/blackbox/OfflineEndToEndTest.java) 执行。
