# 在线序列时间分桶共享

通过 `InitOptions.builder().environment(ExecutionEnvironment.ONLINE).fusionEnabled(true)` 装配标准融合规则。已显式指定融合扩展时，扩展清单需要包含 `SequenceTransformFusion`。旧的 `onlineSequenceFusion(true)` 仅开启匹配类融合。配置表达式、字段类型、缺失策略和时间单位保持原样。

时间分桶使用与[通用逐元素复用](../architecture/operator-optimization-extension.md#75-在线逐元素复用)相同的 `ElementWisePlan`、`ElementWiseRows` 和 `ElementWiseCache`。专用 `TimeBucketKernel` 负责常量预计算和数值快路径。原 `TimeBucketRows` 已移除。原规则名、分桶指标和 ZIP 优化保持不变。

## 如何共享

规则 `sequence-time-bucket` 按注册的算子语义识别下列模式。历史时间列与时钟在请求组内不随 ITEM 变化，筛选条件可以随 ITEM 变化。增量、底数和上限为数值常量，差值选项可省略或使用对象字面量。下标来自等值查找或两个查找结果的有序交集。共享的逻辑中间节点保留原有消费者。

```
to_bigint(log_base(add(calc_delta_seq(slice_by_indices(times, positions),
    clock, {"divisor":3600,"need_ceil":1}), 1), 1.3, 8760))
```

1. 下标在融合外计算，供切片、计数、交集和其他特征复用。切片先完成下标校验。
2. 在当前 ExecutionContext 的 RuntimeCache 内，用请求组号、缓存类别、计算链签名、时间序列槽、时钟槽、加数槽、底数槽、上限槽、可选差值配置槽组成键。筛选条件不同也可以共用同一张表。不同组、不同执行、不同槽互相隔离。
3. 命中位置才建表。长度至多 4096 的序列用数组直接寻址，更长的序列用稀疏映射，避免少量命中就分配整列缓存。4096 是内部存储选择阈值，和特征的输出上限无关。
4. 每个位置记录 Long 或失败阶段及原因。新候选按自身命中顺序读取，错误按算子阶段优先、阶段内按切片顺序选择。某个非法时间在不同切片里的下标变动时，仅重查该元素的报错位置。每行保留自己的失败位置与回退，未选中该位置的候选不受影响。
5. 对两列共享字符串和时间桶使用同一下标的默认 ZIP，按两个字符串输入槽和历史位置复用字符串。超过 4096 的序列跳过字符串缓存。只对独占的最终输出限制字符串生成长度，完整检查下标、时间与尾部类型。原始值追踪或下游仍需读取时保留完整序列。

## 其他改动

- `group-count-zip` 处理两条共享 STRING 源列的默认 `group_count_concat(zip_concat(a,b))`，按首次出现顺序计数。已保留分组在尾部出现仍会累加。含 # 的值、空元素或非常规输入回原算子，避免不同二元组拼成同一串时分组错误。
- 加法仅在 Double 是整数、另一侧是普通整型且两者绝对值均不超过 2^52 时走精确的整数求和并返回 Double。其余输入沿用原计算。该基础算子优化也适用于未融合的调用。

## 观测和回归

`describePhysicalPlan()` 中检查 `rewriteRuleId=sequence-time-bucket`、`rewriteRuleId=group-count-zip` 和 `terminalLimit`。原值追踪会关闭前缀优化，耗时对照时应关闭追踪。RuntimeTracePrinter 为实际查询过位置表的节点输出 `timeBucketPositions` 和 `timeBucketComputed`，分别对应 RuntimeNodeState 的 dedupInputCount 与 uniqueInputCount。前者是访问次数，后者是写入新位置的次数，含失败标记。零命中时不建表。cacheHit 表示本节点查询到已有表，表内元素的复用可通过两项计数之差判断。

用例见 TimeBucketFusionTest。设置 `fusionEnabled(false)` 即可关闭融合，独立的加法快路径继续生效。完整回退需使用改动前的构建。
