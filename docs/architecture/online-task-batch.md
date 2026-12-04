# 一个用户、多个 task 的特征计算

使用在线引擎 `generateTaskBatch` 一次执行多个请求组。一个组对应一份 USER/SCENE 快照，每个 task 有自己的 TASK 值及候选。BASE 特征按实际输入层配置，DERIVED 可以省略实体域，由引擎推断。

| 特征 | 定义 | 输入位置或在线计算次数 |
|---|---|---|
| user_history | BASE，STRING 序列，USER | 每组一份 |
| task_weight | BASE，BIGINT，TASK | 每个 task 一份 |
| item_score | BASE，BIGINT，ITEM | 每个候选一份 |
| user_stat | count_distinct(user_history) | 每组一次 |
| task_factor | add(user_stat, task_weight) | 每个 task 一次 |
| final_score | mul(task_factor, item_score) | 每个候选一次 |

例如，将 final_score 设为目标后，调用方可按下面的方式送入两组候选。

```java
var a = new OnlineTaskInput("A", Map.of("task_weight", List.of(10L)),
        List.of(Map.of("item_score", List.of(3L)), Map.of("item_score", List.of(5L))));
var b = new OnlineTaskInput("B", Map.of("task_weight", List.of(20L)),
        List.of(Map.of("item_score", List.of(3L))));
var group = new OnlineTaskGroupInput("user-1",
        Map.of("user_history", List.of("a", "b", "a")), List.of(a, b));
var result = engine.generateTaskBatch(new OnlineTaskBatchGenerateRequest("request-1", List.of(group)));
var tasks = result.groupResults().get(0).taskResults();
// A 的候选输出 36、60，B 的候选输出 66。
var firstCandidate = tasks.get(0).candidateFeatureValues().get(0);
```

组与 task 的 featureValues() 分别承载请求级、task 级目标输出，候选结果按输入顺序返回。taskId 必须非空白，允许重复。实际归属取决于所在组及 task 的位置。零候选 task 仍可产出 task 级目标。

普通请求对特征输入做快照。同步热路径可使用 OnlineTaskBatchGenerateRequest.borrowed(executionId, groups)，从请求构造到最后一次执行返回期间，调用方须保持所有借用数据稳定。分层入口一期使用行式输入。可通过 requiredSharedInputNames()、requiredTaskInputNames()、requiredCandidateInputNames() 查询本计划读取的特征键。旧在线入口收到依赖 TASK 的计划会给出入口提示。

离线沿用 OfflineGenerateRequest 或 OfflineBatchGenerateRequest，每个 item 样本行带齐它所属快照的 user_history、task_weight、item_score，输出按样本行对齐。分表数据应在样本构建阶段按归属及样本时点关联。

扩展 Batch Kernel 接入分层请求前应支持 BatchDomain.ONLINE_TASK。task 行的 groupIndexAt 返回所属请求组，indexInGroupAt 返回组内 task 下标。对 BatchDomain 作穷尽 switch 的扩展需要补齐分支并重新编译。
