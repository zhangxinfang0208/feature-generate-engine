# 在线序列查询与执行计划绑定

## 如何启用

引擎初始化后应在请求间复用。在线计划会自动绑定槽位和执行器。批内位置索引也自动生效。在线序列融合需要在初始化时单独打开，默认关闭。

```java
InitOptions options = InitOptions.builder()
        .environment(ExecutionEnvironment.ONLINE)
        .onlineSequenceFusion(true)
        .build();
FeatureDagEngine engine = FeatureDagEngine.init(json, options);
```

已有服务应在原有 builder 上设置该选项，沿用目标特征、缺失传播和观测配置。使用 `engine.describePhysicalPlan()` 检查是否出现 `SPECIALIZED/sequence-match`。开关仅影响本次构建的在线计划。关闭开关并重建引擎即可回退融合，回退数组索引和预绑定需切回旧制品。

## 什么时候融合

`SequenceMatchRule` 按算子声明的 `SequenceMatchSemantic` 以及引用关系匹配。首期仅接受一条请求共享的 STRING BASE 序列和一个 ITEM 域的 STRING BASE 标量。被合并的算子必须确定、无副作用，中间节点必须非根且只有一个消费者。规则不穿过中间特征的默认值边界。

| 表达式或约束 | 执行结果 |
|---|---|
| `get_seq_length(find_indices(s, k))` | 返回整个序列中 k 的出现次数 |
| `min(get_seq_length(find_indices(s, k)), 1)` | 右操作数必须为 INT 常量 1。如果计数没有其他消费者，直接返回 0 或 1 |
| 计数有多个消费者 | 只融合到计数根，其他消费者共享该输出槽 |
| 下标另有消费者、序列随 ITEM 变化、离线计划或类型不匹配 | 保留通用链路 |

若 s 为 `["a","b","a"]`，k 为 `"a"`，下标为 `[0,2]`、次数为 2、命中为 1。输出下标的截断策略不会缩短计数范围。键的比较不隐式转换类型，接入端需保证离在线原始字段映射和 ID 类型一致。

## 内存与并发

- C9 保留物理计划的命名槽。绑定阶段按拓扑顺序分配整数槽，验证输入已产生、输出唯一及根输出可达。每个请求单独分配值数组。扩展执行器如需访问 `ExecutionContext.resultSlots()`，运行时会把已产生的结果按原顺序写入 Map，此后复用同一份 Map。
- C10 在初始化时绑定物理计划指定的 Single、Batch 内核和专用执行器。运行时仍按请求输入域选择单行或批量求值，保留参数数量、结果行数、逐行失败和观测检查。直接调用低层 `DagRuntime.execute` 仍可执行未绑定计划。
- `find_indices` 批内按请求组和具体序列对象隔离。首个健康候选直接扫描，第二次查询才建索引。位置模式通过原生整数数组保存前一个逻辑下标，首次查询某个键时才按原顺序生成不可变列表。计数和命中模式不存下标。
- 数组表使用乘法混合和线性探测，最多 16,384 个槽，每次最多探测 16 次，剩余冲突交给局部 HashMap。槽值为 0 表示空槽，键可为 null。位置链和结果引用数组按序列长度分配，容量上限仅针对哈希表。没有跨请求缓存或请求内并行。

## 验证

```bash
mvn -Dtest=SequenceMatchIndexTest,PositionIndexIsolationTest,OnlineSequenceFusionTest,BoundOnlinePlanTest test
./scripts/run-self-test.sh
```

灰度对照时固定到达速率、CPU 配额和其他业务负载，分别比较进程 CPU 毫秒/请求、分配量、错误率、吞吐、GC 暂停及调度延迟。单独记录输入转换、引擎、回写和端到端 P99。低负载与饱和档都需验证，不能将各阶段的分位数相加。
