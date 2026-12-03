# 在线接入 BASE 缺失传播

训练与服务使用同一版引擎 JAR。启用缺失传播时，在离线适配层设置 `dagPropagateMissingInputs=true`，在在线初始化中设置 `propagateMissingInputs(true)`。两端默认关闭。将本目录的 `DagEngineBridgeInputs.java` 复制到在线工程并补上业务包名。

在 `AdsSysConfig.init` 加载模型时，将开关加到现有的 `InitOptions.Builder`，保留原有的 planId、实体域和观测配置。用同一份特征集 JSON 建立桥接对象，随引擎一起发布。

```java
FeatureDagEngine engine = FeatureDagEngine.init(modelJson,
        optionsBuilder.propagateMissingInputs(true).build());
DagEngineBridgeInputs bridgeInputs = new DagEngineBridgeInputs(
        FeatureConfigLoader.load(modelJson), engine, reverseFeatureNameMapping, "^");
```

`reverseFeatureNameMapping` 的方向是 DAG 的 `name → 业务 fieldName`。第四个参数是默认序列分隔符，须与离线 `sequenceSep` 一致。在 `doExecute` 中把原始共享特征、候选特征和稳定候选顺序传给新入口。同步 `generate` 返回前保持这些输入只读。原有的结果合并可继续使用。

```java
OnlineGenerateRequest request = bridgeInputs.toOnlineRequest(
        executionId, userFeatures, itemFeatures, candidateSet);
GenerateResult result = engine.generate(request);
```

## 输入约定

- 字段缺失、原值为 null、空字符串、标量空列表都会省略 key。有效空序列保留为 `[]`。标量字符串整体传递，序列按字段的 `list_separator`、`sequence_sep` 或默认分隔符拆分。
- BASE 上的 `missing_value` 声明字段占位，例如 `"missing_value": -1`。两端在标量或单元素序列上检查占位。已有 `"dft":"missing"` 的字段默认识别字符串 `"missing"`，显式 `"missing_value":null` 可以关闭该隐式约定。其他默认值仅在明确配置为占位时才当作缺失，真实的 0 能继续参与计算。
- 严格模式保留分隔符之间的位置。数值 token 非法时抛出带字段名和位置的转换错误。若某字段约定整条数据不可用，可显式配置 `"invalid_input_as_missing":true`。两端都应传入未经历史兜底或拆分的原值。
- 任一 BASE 缺失时，只跳过依赖该值的行。对外输出取当前特征自己的 dft。需要输出的特征没有 dft 时，异常指出输出特征和行位置。正常未匹配的序列保留为空，即使单独定义成一个带 dft 的中间特征也是如此。
- 公共输出的 `seq_max_length` 是长度上限。例如上限为 3 时，`[7]` 输出为 `[7]`，合法空序列输出为 `[]`。
- 使用 `find_indices` 比对整数 ID 时，请将历史序列和候选 ID 声明为同一整数类型。适配器将 `INT` 转为 `Integer`，将 `BIGINT` 转为 `Long`。已有混合类型模型可在表达式中将 `INT` 侧显式转为 `BIGINT`，如 `find_indices(to_bigint(history_int), item_bigint)`。
