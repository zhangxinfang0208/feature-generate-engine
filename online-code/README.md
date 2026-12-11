# 在线接入 BASE 缺失传播

使用 #59 或更新版本的引擎 JAR。将 `DagEngineBridgeInputs.java` 放入在线工程，与 `DagEngineBridge` 使用同一包名。该桥接提供行式 `toOnlineRequest` 和列式 `toOnlineColumnarRequest`，两者共用 `BaseInputAdapter`。训练端与在线端按同一模型版本开启缺失传播，两个开关默认关闭。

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

### 行式接入

保留从 `snapshot.getPreparedPlan()` 取计划及调用 `dagBridge.toOnlineRequest(..., plan)` 的代码。在现有的 `DagEngineBridge.toOnlineRequest` 内校验本次计划和候选列表后，加入以下分支，其余逻辑继续服务于关闭开关的模型。

```java
if (plan.missingAwareInputs != null) {
    return plan.missingAwareInputs.toOnlineRequest(
            executionId, userFeatures, itemFeatures, candidateSet);
}
```

新路径在组装请求时检查每个候选 ID，并保留原始 ID 和位置。共享输入和候选输入均读取原始业务字段，映射方向为 DAG 名称到业务字段名。同步 `generate` 返回前保持借用的输入只读。继续使用现有 `mergeResultInPlace` 和 `writeBackFeatures`，以 `store_name` 写回标量和完整序列。

### 列式接入

已采用列式接口的服务，在 `doExecute` 取得同一个 `PreparedPlan` 后调用新增的 `toOnlineColumnarRequest`。输入仍是原始的共享字段、按 item ID 索引的字段 Map 和有序候选 ID 列表；桥接按特征直接构造列，不先生成候选特征 Map 再转置。

下例使用 `generateColumnar` 返回 `GenerateResult`，因此可继续使用现有行式结果合并和 `store_name` 写回。变量和 `toOnlineRequest` 的参数沿用业务侧已有调用：

```java
GenerateResult result;
if (plan.missingAwareInputs != null) {
    OnlineColumnarGenerateRequest request = plan.missingAwareInputs.toOnlineColumnarRequest(
            executionId, userFeatures, itemFeatures, candidateSet);
    result = engine.generateColumnar(request);
} else {
    result = engine.generate(dagBridge.toOnlineRequest(
            executionId, userFeatures, itemFeatures, candidateSet, plan));
}
// result 继续交给现有 mergeResultInPlace 和 writeBackFeatures。
```

如果服务已有列式结果合并逻辑，同一请求可直接调用 `engine.generateColumnarResult(request)`。该方法返回 `OnlineColumnarGenerateResult`：按 `candidateIds()` 对齐 `candidateFeatureColumns()`，标量结果单元直接是值，序列结果单元是完整 List。它不能直接传给接收 `GenerateResult` 的旧合并方法。

列式输入遵守以下约定：

- 标量列为 `key=["A", null, "B"]`，不再给每个标量套单元素 List。序列列为 `tags=[["x","y"], null, []]`；单元素序列仍是 List。
- 形状按模型的 `value_shape`、`seq_max_length` 及 EVENT_SEQUENCE 类型确定，与公共 BASE 适配器一致；不按当前值的长度推断。共享输入仍使用原有 `Map<String,List<?>>` 契约。
- 字段缺失、候选 Map 缺失或规范化返回 null 时，该候选单元保留为 null；整列缺失时省略列。有效空序列保留为 `[]`。候选数量与顺序始终由 `candidateSet` 决定，原始 ID 不 trim、不排序、不去重。
- 列式请求同样使用初始化时的 `propagateMissingInputs(true)`。共享 BASE 缺失影响本次请求中依赖它的所有候选，ITEM BASE 缺失只影响对应候选。桥接不提前填 dft。
- 输入采用同步只读借用；从构造请求到 `generateColumnar` 或 `generateColumnarResult` 返回前，原始字段及嵌套 Map/List 均须保持不变。
- 此入口对应单个共享上下文及其候选，不包含 TASK 分层或多 group 列式批请求。如果业务逐 task 调用，继续为每个 task 构造自己的请求。

## 输入约定

- 字段缺失、原值为 null、空字符串、标量空列表都会省略 key。有效空序列保留为 `[]`。标量字符串整体传递，序列按字段的 `list_separator`、`sequence_sep` 或默认分隔符拆分。
- BASE 上的 `missing_value` 声明字段占位，例如 `"missing_value": -1`。两端在标量或单元素序列上检查占位。已有 `"dft":"missing"` 的字段默认识别字符串 `"missing"`，显式 `"missing_value":null` 可以关闭该隐式约定。其他默认值仅在明确配置为占位时才当作缺失，真实的 0 能继续参与计算。
- 严格模式保留分隔符之间的位置。数值 token 非法时抛出带字段名和位置的转换错误。若某字段约定整条数据不可用，可显式配置 `"invalid_input_as_missing":true`。两端都应传入未经历史兜底或拆分的原值。
- 任一 BASE 缺失时，只跳过依赖该值的行。对外输出取当前特征自己的 dft。需要输出的特征没有 dft 时，异常指出输出特征和行位置。正常未匹配的序列保留为空，即使单独定义成一个带 dft 的中间特征也是如此。
- 公共输出的 `seq_max_length` 是长度上限。例如上限为 3 时，`[7]` 输出为 `[7]`，合法空序列输出为 `[]`。
- 使用 `find_indices` 比对整数 ID 时，请将历史序列和候选 ID 声明为同一整数类型。适配器将 `INT` 转为 `Integer`，将 `BIGINT` 转为 `Long`。已有混合类型模型可在表达式中将 `INT` 侧显式转为 `BIGINT`，如 `find_indices(to_bigint(history_int), item_bigint)`。

## 运行桥接测试

本分支根工程仍是旧引擎快照，桥接使用独立的 Maven 工程测试。先在另一个 #59 或更新版本的引擎 checkout 中安装依赖，再在本 PR checkout 中运行：

```bash
mvn -f /path/to/current-engine/pom.xml -DskipTests install
mvn -f online-code/pom.xml test
```

第二条命令编译实际的 `DagEngineBridgeInputs.java` 并通过 Surefire 执行 `src/test/java/DagEngineBridgeInputsTest.java`。默认依赖 `com.example:feature-dag-engine:1.0.0-SNAPSHOT`，其他已发布版本可通过 `-Dfeaturedag.version=...` 指定。`-DskipTests install` 仅用于准备引擎依赖，不代表引擎全量测试通过。

测试对照行式、列入行出和列入列出结果，覆盖混合缺失、跨中间特征传播、实际算子调用次数、整列缺失、合法空序列、数值类型与非法数值策略、字段映射与分隔符、模型形状、候选顺序与 ID 校验、零候选、共享特征计划、关闭传播及借用输入生命周期。

## 桥接性能用例

使用同一个 #59 或更新版本的引擎 `-all.jar`，对照实际 `toOnlineRequest` 与 `toOnlineColumnarRequest`，并测量从桥接到引擎结果返回的耗时：

```bash
bash scripts/run-online-input-bridge-benchmark.sh \
    /path/to/current-engine/target/feature-dag-engine-1.0.0-SNAPSHOT-all.jar
```

需要完整 JDK 21（含 `javac`）。脚本直接编译本分支的桥接源码和独立基准，无需把旧根工程安装为引擎依赖。默认结果写到 `online-code/target/bridge-benchmark/`；第二个参数可指定新的结果目录，已有 `raw.csv` 时拒绝覆盖。

- 320 BASE、320 DERIVED、300 个候选、160 条长度 365 的共享历史序列；共享序列为 `List<Integer>`，共享和 ITEM 标量均为单元素 `List<String>`，桥接会执行实际的数值转换与字段映射。
- `CLEAN` 为完整输入；`MISSING50` 中 150 个候选的 80 个 ITEM 字段全部缺失。两条调用路径均开启 `propagateMissingInputs(true)`。
- 五种模式分别测行式/列式桥接构造、桥接后行式输入/列式输入返回行式结果、桥接后列入列出。每个样本是一轮公共接口调用，含 300 个候选。
- 默认三轮独立 JVM，各模式预热 5 秒；桥接构造测 3,000 次，桥接加执行测 1,000 次。第二轮交换调用顺序；各进程串行运行。通过 `ROUNDS`、`WARMUP_SECONDS`、`BRIDGE_REQUESTS`、`END_TO_END_REQUESTS` 可调整。
- 每个 JVM 在计时前对四套输入的全部输出逐项核对独立 Java 期望值。原始输入构造、初始化、校验、业务字段获取和结果写回均不计入测量。
- `raw.csv` 保存每轮线程 CPU、进程 CPU、请求线程分配量、P50/P99、测量时长与 ZGC 周期；`environment.txt` 记录 JVM 参数、依赖 JAR 校验和及桥接提交。返回对象通过 volatile 引用保留，避免构造结果被优化掉。

本次测量方法、结果和限制见 [列式输入桥接性能记录](benchmarks/columnar-input-bridge.md)。
