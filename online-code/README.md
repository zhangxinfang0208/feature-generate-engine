# 在线接入 BASE 缺失传播

使用 #59 的引擎 JAR。将 `DagEngineBridgeInputs.java` 放入在线工程，与 `DagEngineBridge` 使用同一包名。训练端与在线端按同一模型版本开启缺失传播，两个开关默认关闭。

## AdsSysConfig.init 与 PreparedPlan

模型加载时只构造一次 `InitOptions`。把同一个对象交给引擎和桥接计划，沿用现有的实体域、观测选项与输出绑定。以下变量沿用业务侧已有配置，`defaultSequenceSeparator` 与 Spark 的 `sequenceSep` 使用同一值（默认 `^`）。

```java
InitOptions options = optionsBuilder.propagateMissingInputs(enabledForModel).build();
FeatureDagEngine engine = FeatureDagEngine.init(modelJson, options);
DagEngineBridge.PreparedPlan plan = dagBridge.prepare(
        engine, FeatureConfigLoader.load(modelJson), options, inputKeyByName,
        listSplitByName, typeByName, dftByName, defaultSequenceSeparator);
```

在现有的 `DagEngineBridge.prepare` 里完成以下接入。

1. 沿用 `mapped.outputs()` 和逻辑 DAG 构造输出绑定。给 `PreparedPlan` 增加只读字段 `DagEngineBridgeInputs missingAwareInputs`，和对应引擎一起发布到 `DagConfiguration`。
2. 当 `options.propagateMissingInputs()` 为 true，用 `new DagEngineBridgeInputs(config, engine, inputKeyByName, defaultSequenceSeparator)` 构造该字段，两组旧输入绑定使用空列表。开关关闭时沿用原来的 `prepareInputs`，该字段设为 null。计划里的共享与候选输入数量可从引擎的两个 `required*InputNames()` 集合获取。
3. 保留原有七参数 `prepare` 入口，将它委托给带默认分隔符的新重载，默认传 `"^"`。自定义分隔符的模型调用八参数重载。字段级 `list_separator` 和 `sequence_sep` 由公共适配器从特征集读取。

## FeatureGenerateTaskImpl.doExecute

保留从 `snapshot.getPreparedPlan()` 取计划及调用 `dagBridge.toOnlineRequest(..., plan)` 的代码。在现有的 `DagEngineBridge.toOnlineRequest` 内校验本次计划和候选列表后，加入以下分支，其余逻辑继续服务于关闭开关的模型。

```java
if (plan.missingAwareInputs != null) {
    return plan.missingAwareInputs.toOnlineRequest(
            executionId, userFeatures, itemFeatures, candidateSet);
}
```

新路径在组装请求时检查每个候选 ID，并保留原始 ID 和位置。共享输入和候选输入均读取原始业务字段，映射方向为 DAG 名称到业务字段名。同步 `generate` 返回前保持借用的输入只读。继续使用现有 `mergeResultInPlace` 和 `writeBackFeatures`，以 `store_name` 写回标量和完整序列。

## 输入约定

- 字段缺失、原值为 null、空字符串、标量空列表都会省略 key。有效空序列保留为 `[]`。标量字符串整体传递，序列按字段的 `list_separator`、`sequence_sep` 或默认分隔符拆分。
- BASE 上的 `missing_value` 声明字段占位，例如 `"missing_value": -1`。两端在标量或单元素序列上检查占位。已有 `"dft":"missing"` 的字段默认识别字符串 `"missing"`，显式 `"missing_value":null` 可以关闭该隐式约定。其他默认值仅在明确配置为占位时才当作缺失，真实的 0 能继续参与计算。
- 严格模式保留分隔符之间的位置。数值 token 非法时抛出带字段名和位置的转换错误。若某字段约定整条数据不可用，可显式配置 `"invalid_input_as_missing":true`。两端都应传入未经历史兜底或拆分的原值。
- 任一 BASE 缺失时，只跳过依赖该值的行。对外输出取当前特征自己的 dft。需要输出的特征没有 dft 时，异常指出输出特征和行位置。正常未匹配的序列保留为空，即使单独定义成一个带 dft 的中间特征也是如此。
- 公共输出的 `seq_max_length` 是长度上限。例如上限为 3 时，`[7]` 输出为 `[7]`，合法空序列输出为 `[]`。
- 使用 `find_indices` 比对整数 ID 时，请将历史序列和候选 ID 声明为同一整数类型。适配器将 `INT` 转为 `Integer`，将 `BIGINT` 转为 `Long`。已有混合类型模型可在表达式中将 `INT` 侧显式转为 `BIGINT`，如 `find_indices(to_bigint(history_int), item_bigint)`。
