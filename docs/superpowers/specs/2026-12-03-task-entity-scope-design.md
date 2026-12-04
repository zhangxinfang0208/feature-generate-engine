# TASK 实体域与在线、离线 DAG 执行方案

状态：评审稿。本文中的 `TASK`、`TASK_BATCH` 和分层请求入口为拟新增能力。

## 1. 一期范围

同一份特征配置生成一张逻辑 DAG。在线使用一次引擎调用处理多个 task 及其 items，在请求、task、item 三个粒度上分别求值。离线沿用按样本行计算的物理计划，使用同一份配置、算子和默认值规则。

设计假设是每个在线请求组持有一份 USER/SCENE 快照，每个 task 实例属于一个组，每个候选行属于一个 task。一次批调用可以有多个组。离线一期假设引擎收到的是已关联 user、task、item 原始值的 item 样本宽表；如果实际输入是三份独立数据，接入方式见第 4 节。

## 2. 配置与逻辑 DAG

在 `definition/EntityScope.java` 增加 `TASK`。task 的 BASE 特征显式配置 `"entity_scopes": ["TASK"]`。DERIVED 沿用算子的实体域推断；显式声明时仍与推断集合做一致性校验。按节点的依赖决定执行粒度，因此嵌套表达式中仅依赖上层输入的子表达式也能独立求值。

| 特征 | 来源或表达式 | 逻辑域 | 在线存放位置 |
|---|---|---|---|
| `user_history` | 原始点击序列 | USER | 每个请求组一份 |
| `task_weight` | 原始任务权重 | TASK | 每个 task 一份 |
| `item_score` | 原始候选分 | ITEM | 每个候选一份 |
| `user_stat` | `count_distinct(user_history)` | USER | 请求组 |
| `task_factor` | `add(user_stat, task_weight)` | USER、TASK | task |
| `final_score` | `mul(task_factor, item_score)` | USER、TASK、ITEM | 候选 |

配置映射沿用 `FeatureConfigMapper` 的枚举解析。逻辑节点保存完整依赖域，由物理规划器选择阶段，符合 C6、C8、C10。此变更无需新增业务算子。

## 3. 在线执行

### 3.1 请求与返回

一期新增 `FeatureDagEngine.generateTaskBatch(OnlineTaskBatchGenerateRequest)`，返回 `OnlineTaskBatchGenerateResult`。沿用现有的 List 值编码。以下为拟定的公共类型和字段。

| 层级 | 请求类型及字段 | 结果类型及字段 |
|---|---|---|
| 批 | `OnlineTaskBatchGenerateRequest(executionId, groups)` | `OnlineTaskBatchGenerateResult(executionId, groupResults)` |
| 组 | `OnlineTaskGroupInput(executionId, sharedValues, tasks)` | `OnlineTaskGroupResult(executionId, featureValues, taskResults)` |
| task | `OnlineTaskInput(taskId, taskValues, candidates)` | `OnlineTaskResult(taskId, featureValues, candidateFeatureValues)` |

两个 `executionId` 和 `taskId` 均为非空白 String。组和 task 的归属按输入位置确定，允许不同组或同一组出现相同的 `taskId`，结果逐条保留。三层列表允许为空。零 task 的组仍能返回组级目标；零候选的 task 仍能返回 task 级目标。特征集合沿用 `Map<String, List<?>>`，候选输入、输出按行排列，输出键沿用配置的 `storeName`。

**输入所有权。** 一期提供行式快照构造器和同签名静态工厂 `OnlineTaskBatchGenerateRequest.borrowed(executionId, groups)`。组和 task 的 input 对象是装配载体，集中在最外层构造请求时决定所有权，避免逐层重复复制。普通构造器对输入的 Map/List 容器（含嵌套序列、事件字段）快照一次；borrowed 保存分组顺序、下标及必要只读视图，借用特征 Map、值列表和嵌套数据。调用方从构造至最后一次同步调用返回保持输入稳定。解码、类型转换及结果物化仍有分配；结果遵守独立不可变契约。首版交付行式分层入口；分层列式输入输出延期，后续以生产输入形态及分配剖析决定优先级。现有列式入口继续服务其支持的计划。

下面用标量简写展示归属。

```text
请求组 R1    user_history = [a, b, a]
  task A    task_weight = 10
    item X  item_score = 3
    item Y  item_score = 5
  task B    task_weight = 20
    item X  item_score = 3
```

返回按组、task、候选的输入顺序组织。显式请求的 USER/SCENE、TASK、ITEM 输出分别写入对应层。模型消费 TASK 级特征时，可在组装 item 模型输入时按 task 下标广播已算好的值。两个 task 下的同名 item 各自保留一行。

### 3.2 规划与运行时改动

| 位置 | 改动 |
|---|---|
| `api/FeatureInputDecoder`、`api/FeatureDagEngine` | 将在线输入及输出分类从“shared / candidate”扩展为“shared / task / candidate”；同步更新必需输入名、输入解码与输出路由。 |
| `physical/PhysicalPlanner`、`ExecutionStage` | 统一在线粒度判定：含 ITEM 走 `CANDIDATE_BATCH`，其次含 TASK 走新增的 `TASK_BATCH`，其余沿用请求共享阶段。含 USER 和 TASK 的节点只保留一份 task 级输出。 |
| `runtime/ExecutionContext` | 每次调用建立 `taskToGroup`、`candidateToTask` 和各层起止偏移。映射的是当前批次中的下标；相同业务 ID 在不同组或任务下仍可独立取值。 |
| `runtime/DagRuntime`、`operator/BatchDomain`、`BatchLayout` | 新增 `TaskBatchValue` 和 `BatchDomain.ONLINE_TASK`。task 行通过 `taskToGroup` 读请求值；item 行通过 `candidateToTask` 读 task 值，直接通过现有 `candidateGroupIndex` 读请求值。 |
| `physical/rewrite/CountAfterKeyedSequenceFilterRule` | 在 `match` 中检查序列输入节点的完整域集合，只要包含 TASK 或 ITEM 即返回 `Optional.empty()`，包括 USER+TASK 序列。key 仍须具有 ITEM 域并按候选行提供。标准物理改写注册表默认空；显式注册本规则的调用方也受同一守卫保护。规划期拒绝匹配后执行原始节点，不依赖运行期回退。 |

每个逻辑节点按自己的粒度生产结果，广播只在读取参数时做下标映射。对于上例，`user_stat` 为 2，`task_factor` 为 [12, 22]，item 结果按任务分别为 [36, 60]、[66]。整个过程只遍历一次物理计划。

### 3.3 批布局、句柄与失败语义

- **执行阶段。** `TASK_BATCH` 只在 ONLINE 合法，`ExecutionMode.BATCH`、`CachePolicy.NONE`。`DagRuntime.validateExecutionStages` 校验在线和离线两侧。task 中间值随本次计划的输出槽复用。
- **批域与广播。** 在线组合按候选、task、请求的次序选择最细输入域；字面量可广播。离线行批、旧单请求候选向量与分层在线批沿用各自的布局约束。列长分别校验组数、task 数或候选数。task 行的 `groupIndexAt` 返回所属组，`indexInGroupAt` 返回组内 task 下标；候选行的后者继续返回组内候选下标。过滤失败行后，二者都先还原至原始行。原生 Kernel 按原键语义复用。例如 `find_indices` 对同一组同一序列实例首次扫描，再次出现时建索引，后续 target 分别查询；组间隔离。
- **穷尽分派。** 对 sealed `ValueHandle` 的批域分类、列长验证、逐行取参、特征默认值、整型提升、公共物化与输出路由采用穷尽分派。可通过一个穷尽分类函数供多个调用点复用。为普通单值、失败和不支持的句柄显式保留各自语义。新增 permitted 子类型必须触发编译期补全。只改 `switch` 已有的 `default` 仍会漏掉 `instanceof` 链及 `raw()` 兜底。
- **失败和类型。** `ExecutionContext.firstBatchFailure` 纳入 task 批值并保留每句柄一次的扫描记忆；`applyFeatureDefault` 按 task 行应用已有空值/失败规则。无 dft 时按现有特征边界语义抛出，保留失败来源及特征名。task 来源给出组标识、组下标、taskId 和组内 task 下标；item 来源还给出 task 内候选下标。开启整型提升时，`normalizeIntegralFeatureOutput` 同时覆盖 task 标量及序列元素，分别检查 BIGINT 的 Long、DOUBLE 的 Double 载体。
- **输出路由。** 分层编码器校验 task 批长度等于 task 总数，按组与组内 task 下标逐元素调用输出编码器，沿用单元素的 shape 和截断规则。旧在线批编码器显式拒绝 task 批句柄。当前旧编码器的兜底会调用 `ExternalValueMaterializer`，它会对未知句柄抛错；仅适配物化器而遗漏路由才会把整列当成共享值。
- **观测和协议。** 在 `ExecutionDiagnostics` 增加非负 `taskCount`，分层调用计入所有 task（含零候选 task），旧调用填 0；采集源序列指标时按 task 元素遍历。保留原诊断构造签名，由兼容构造器委托并填 0。`BatchDomain` 属于公共算子协议，发布说明列出 `ONLINE_TASK`。使用穷尽 switch 的扩展算子须在接入新批域前补分支并重新编译验证；未处理该常量的旧二进制在收到它时可能运行失败。

### 3.4 旧入口和输入名

初始化时遍历目标可达图一次，缓存 `requiresTaskLayout`。检查可达节点完整域是否含 TASK，覆盖 TASK 源、混合域及扩展算子的推断域；未选中目标引用的 TASK 特征不会触发。调用期在解码、执行前只读此布尔值，并沿用公共异常及观测路径，提示使用 `generateTaskBatch`。明确覆盖 `generate(OnlineGenerateRequest)` 所走的在线分支、`generateColumnar`、`generateColumnarResult` 和 `generateBatch(OnlineBatchGenerateRequest)`。离线单行、离线批照常接收含 TASK 的计划。

同次遍历按实际读取层归集全部可达源名。含 ITEM 的源进入 `requiredCandidateInputNames()`；余下含 TASK 的源进入新增的 `requiredTaskInputNames()`；其余进入 `requiredSharedInputNames()`。包含默认值的可达源也纳入对应集合。`requiredInputNames()` 返回三者并集。

## 4. 离线执行

**已有 item 样本宽表。** 每行包含该样本时点对应的 USER/SCENE、TASK、ITEM 原始值。例如上例展开为 (R1, A, X)、(R1, A, Y)、(R1, B, X) 三行，`task_weight` 分别为 10、10、20。离线单行和批量解码继续从样本行读取全部可达源，`PhysicalPlanner` 继续选择 `OFFLINE_BATCH`，按原行序输出 36、60、66。TASK 属于配置及逻辑域；不要求训练样本按 task 排序。代价是同一 task 的表达式在多行上可能重复计算。

**上游分表。** 如果用户快照、task 快照和 item 样本分别存放，一期可在样本构建阶段按业务归属键及样本时点关联，再送入同一离线入口。关联应能区分同名 task 在不同请求、不同快照下的取值，并保持一条 item 样本对应一行结果。

**离线也需要按 task 复用时。** 作为独立扩展，接收显式的请求快照、task 实例、item 样本和归属下标，复用分层广播，并按原始样本下标回填。是否纳入一期取决于离线输入是否能提供这些边界，以及逐行计算是否已成为瓶颈。

## 5. 验收与实施顺序

1. **公共语义与离线基线。** 验证 TASK 配置解析、混合域推断、错误声明、离线单行与批量结果。固定上述三行样本作为在线对照。
2. **布局与数值。** 覆盖零组、空组（零 task）、零候选 task、组内/跨组重复 taskId、跨 task 重复 itemId。用两个序列长度分别为 0 和 3 的 task 验证 `get_seq_length` 逐 task 得到 0、3。检查 task 输入缺失、特征 dft、无 dft 的失败定位、失败行过滤后的布局、标量及序列定宽、输出截断与 `taskCount`。验证复制模式下输入快照以及 borrowed 模式下的等价输出与输出独立性。
3. **注册扩展。** 显式开启序列融合，用 TASK/USER+TASK 序列配 ITEM key，断言计划保留通用路径且结果正确；用请求序列构造仍能融合的正例。原生 batch 测试对同一有可观测读取次数的序列设置同组多个 task 和跨组输入，分别验证实际索引复用、组间隔离及不同 target 的结果。
4. **对照与兼容。** 同一快照逐 item 对比离线行结果。另建等价旧配置，把 TASK 源映射为 SCENE，衍生域重新推断，表达式、输出名和 dft 保持一致；每个 task 单独发一次旧请求，与新入口的组、task、item 输出按层对齐比较。对原 TASK 配置验证四个旧在线入口均提前拒绝；仅不可达分支含 TASK 时四个入口仍可用。离线两入口均可用。
5. **执行量和热路径基线。** 1 个组、10 个 task、1,000 个 item，示例三个衍生节点分别处理 1、10、1,000 行。在相同 JVM、预热、候选数、输入值和输出集合下，对比单 task 新旧入口、多 task 新入口与逐 task 多次旧调用、两阶段方案；分别记录快照/borrowed 的端到端延迟（含请求构造，p50/p99）与每个业务请求的分配量。验收先验证输出等价，再报告耗时。
6. 新增独立的 JUnit 4 `*Test.java`。实施后显式执行 `./scripts/run-self-test.sh`，同时验证存量自测和 JUnit。本评审稿只记录代码走查和验收目标。
