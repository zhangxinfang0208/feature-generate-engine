# 在线服务接入行式、列式与算子融合

使用含 [#65](https://github.com/zhangxinfang0208/feature-generate-engine/pull/65) 的主干引擎 JAR 和 JDK 21。将 [DagEngineBridge.java](DagEngineBridge.java) 和 [DagEngineBridgeInputs.java](DagEngineBridgeInputs.java) 放在在线工程的同一个包中，按业务仓调整包名。此分支根工程是旧引擎快照。业务类 `AdsSysConfig` 和 `FeatureGenerateTaskImpl` 在服务仓，下面给出两个调用点。

| 业务侧的 ITEM 数据 | 调用方式 | 引擎入口 | 写回方式 |
|---|---|---|---|
| 现有 `itemId → 字段 Map` | `generateAndMerge(..., plan, false)` | `generate` | 原行式 `MergeOutcome` |
| 仍按 ID 存储，桥接组装列 | `generateAndMerge(..., plan, true)` | `generateColumnar` | 原行式 `MergeOutcome` |
| 上下游均为 `字段 → 候选列` | `generateColumnsInPlace(..., plan)` | `generateColumnarResult` | 按位置整列写回 |

建议现有行式服务先保留行式输入，单独验证融合。按 ID 存储时，切换引擎列式输入仍要收集每个候选的字段。上游已提供列时，直接用第三条路径可以省掉这一步。

## AdsSysConfig.init

在原有 `InitOptions.Builder` 上配置，保留原来的 `planId`、目标特征、实体域、观测和业务扩展。示例中的布尔值均由服务的模型配置提供。

```java
InitOptions options = optionsBuilder
        .environment(ExecutionEnvironment.ONLINE)
        .propagateMissingInputs(enabledForModel)
        .fusionEnabled(fusionEnabled)
        .build();

DagEngineBridge.PreparedPlan plan = dagBridge.prepare(
        modelJson, options, inputKeyByName, listSplitByName,
        typeByName, dftByName, defaultSequenceSeparator);
```

- `prepare` 初始化引擎并绑定输入与输出。已有代码若先调用了 `FeatureDagEngine.init`，继续用七参数 `prepare(engine, config, options, inputKeyByName, listSplitByName, typeByName, dftByName)`，默认分隔符为 `^`。第八个参数可指定分隔符。两种方式选一种，避免初始化两次。
- 启用缺失传播时使用 `BaseInputAdapter`，同一模型的 Spark 参数 `dagPropagateMissingInputs` 和 `sequenceSep` 要与在线一致。关闭时沿用原有类型、拆串和数值兜底规则。两种策略都支持行式、列式。
- `fusionEnabled(true)` 单独使用时注册标准融合。迁移时去掉旧的 `onlineSequenceFusion(true)`。显式提供融合清单会替换标准清单，追加业务融合可用 `fusionExtensions(FusionExtension.standard()).addFusionExtension(customFusion)`。显式 `false` 会关闭全部融合，含自定义扩展。已有服务如需保持旧选项的行为，可以不设置总开关。
- 修改上述模型选项后重建计划，初始化成功后将整个 `PreparedPlan` 一次性发布到 `DagConfiguration`。每次请求只获取一次快照。无需逐请求构图、注册执行器或手工缓存匹配下标。

### 检查融合是否命中

在模型加载或调试时检查 `plan.getEngine().describePhysicalPlan()`。#63 的算子优化与 #64 的在线计划预绑定自动生效。#65 的总开关控制规则注册，具体表达式是否改写取决于类型、域和节点引用关系。

| 表达式 | 计划中应检查的内容 |
|---|---|
| `get_seq_length(find_indices(history, key))` | `SPECIALIZED/sequence-match` 和 `matchMode=FREQUENCY` |
| `min(get_seq_length(find_indices(history, key)), 1)` | `SPECIALIZED/sequence-match` 和 `matchMode=PRESENCE` |
| `first_element(slice_by_indices(times, find_indices(history, key)))` | `SPECIALIZED/sequence-first-match` |

标准规则要求共享的 STRING BASE 序列和 ITEM 域的 STRING BASE 标量。首项匹配的取值序列也要是共享 BASE。若历史和键为 INT、下标要单独输出或被其他表达式复用，相关节点可能保留通用执行路径。勿为命中规则改变 ID 类型或缺失值约定。排查算子回退时，#61 在已有值 trace 中提供 `operatorFailureCount`、`firstFailureLocation` 和 `cause`，仅在受控调试时开启原始值 trace。

## FeatureGenerateTaskImpl.doExecute

保留无 DERIVED 时直接返回、读取请求数据、异常处理及现有监控逻辑。以下调用使用同一份计划和本次请求的有序候选 ID 列表。

### 现有行式业务 Map

```java
DagEngineBridge.PreparedPlan plan = snapshot.getPreparedPlan();
if (plan == null) return true;
DagEngineBridge.MergeOutcome merged = dagBridge.generateAndMerge(
        executionId, userFeatures, itemFeatures, candidateSet, plan, columnarInput);
// 继续通过原有 writeBackFeatures 写回 merged.getUserFeatures() 和 merged.getItemFeatures()。
```

`columnarInput` 只选择引擎输入布局，默认可传 `false`。原有分段打点也可保留，将上面的 `generateAndMerge` 展开为以下步骤。

```java
GenerateResult result;
if (columnarInput) {
    var request = dagBridge.toOnlineColumnarRequest(executionId, userFeatures, itemFeatures, candidateSet, plan);
    result = plan.getEngine().generateColumnar(request);
} else {
    var request = dagBridge.toOnlineRequest(executionId, userFeatures, itemFeatures, candidateSet, plan);
    result = plan.getEngine().generate(request);
}
var merged = dagBridge.mergeResultInPlace(result, userFeatures, itemFeatures, candidateSet, plan);
```

`itemFeatures` 为 `Map<String, Map<String, Object>>`。合并前校验结果行数、候选 ID、输出名和标量长度。按照逻辑图推断的形状解包，使用 `store_name` 写入标量或完整序列，原始字段保留，同名输出覆盖。相同 ID 指向同一行，若需区分同一 ID 在不同位置的值，使用原生列。

### 原生列式输入和输出

```java
DagEngineBridge.PreparedPlan plan = snapshot.getPreparedPlan();
if (plan == null) return true;
// itemColumns 为 Map<String, List<?>>，以原始业务字段名为键，外层 List 按 candidateSet 对齐。
dagBridge.generateColumnsInPlace(executionId, userFeatures, itemColumns, candidateSet, plan);
// 共享输出已写入 userFeatures，ITEM 输出已按 store_name 写入 itemColumns。
```

例如 `candidateSet=["i2","i2","i3"]`，`history=["A","B","A"]`，业务列 `raw_key=["B","A",null]`，`inputKeyByName` 将 `key` 映射到 `raw_key`。开启缺失传播后，计数输出 `cnt` 配置 `dft=-1`，结果是 `[1,2,-1]`。两个 `i2` 独立保留。

- 需要分开计时或只读结果时，使用 `dagBridge.fromColumns(..., plan)`、`plan.getEngine().generateColumnarResult(request)`。结果的 `candidateFeatureColumns()` 按位置返回标量或序列单元，`sharedFeatureValues()` 沿用 List 编码。需要原地合并时再调用 `dagBridge.mergeColumnarResultInPlace(result, userFeatures, itemColumns, candidateSet, plan)`。
- 每个输入列长度都必须等于候选数，缺失单元填 `null`，序列列例如 `[["x","y"],null,[]]`。全缺失列可以省略。候选 ID 不裁剪、不排序、不去重。输出合并前检查 ID 和顺序是否一致。
- 上游仍按 ID 存储、下游需要列时，用 `toOnlineColumnarRequest` 构造请求，调用 `generateColumnarResult`，向单独的可写列 Map 合并即可。

所有路径都只读借用输入，最后一次同步执行返回前请保持相关 Map、List 及嵌套对象不变。原地合并要求业务容器可写、由请求独占，勿修改引擎返回的只读列。每次调用对应一个共享上下文和有序候选。逐 task 调用时分别传入该 task 的数据，本接入不依赖未合入主干的 #62 分层接口。

## 开启缺失传播时的输入约定

- 字段缺失、原值为 null、空字符串、标量空列表都会省略 key。有效空序列保留为 `[]`。标量字符串整体传递，序列按字段的 `list_separator`、`sequence_sep` 或默认分隔符拆分。
- BASE 上的 `missing_value` 声明字段占位，例如 `"missing_value": -1`。两端在标量或单元素序列上检查占位。已有 `"dft":"missing"` 的字段默认识别字符串 `"missing"`，显式 `"missing_value":null` 可以关闭该隐式约定。其他默认值仅在明确配置为占位时才当作缺失，真实的 0 能继续参与计算。
- 严格模式保留分隔符之间的位置。数值 token 非法时抛出带字段名和位置的转换错误。若某字段约定整条数据不可用，可显式配置 `"invalid_input_as_missing":true`。两端都应传入未经历史兜底或拆分的原值。
- 任一 BASE 缺失时，只跳过依赖该值的行。对外输出取当前特征自己的 dft。需要输出的特征没有 dft 时，异常指出输出特征和行位置。正常未匹配的序列保留为空，即使单独定义成一个带 dft 的中间特征也是如此。
- 公共输出的 `seq_max_length` 是长度上限。例如上限为 3 时，`[7]` 输出为 `[7]`，合法空序列输出为 `[]`。
- 使用 `find_indices` 比对整数 ID 时，请将历史序列和候选 ID 声明为同一整数类型。适配器将 `INT` 转为 `Integer`，将 `BIGINT` 转为 `Long`。已有混合类型模型可在表达式中将 `INT` 侧显式转为 `BIGINT`，如 `find_indices(to_bigint(history_int), item_bigint)`。

## 运行桥接测试

本分支根工程仍是旧引擎快照，桥接使用独立的 Maven 工程测试。先在另一个 #65 或更新版本的引擎 checkout 中安装依赖，再在本 PR checkout 中运行：

```bash
mvn -f /path/to/current-engine/pom.xml -DskipTests install
mvn -f online-code/pom.xml test
```

第二条命令编译两个桥接类并执行 `DagEngineBridgeTest` 和 `DagEngineBridgeInputsTest`。默认依赖 `com.example:feature-dag-engine:1.0.0-SNAPSHOT`，其他已发布版本可通过 `-Dfeaturedag.version=...` 指定。`-DskipTests install` 仅用于准备引擎依赖，不代表引擎全量测试通过。

测试在融合和缺失传播的四种开关组合下对照行式、列入行出和列入列出的业务写回，检查三种实际融合计划。另覆盖混合缺失、跨中间特征传播、实际算子调用次数、整列缺失、合法空序列、数值类型与非法数值策略、字段映射与分隔符、模型形状、候选顺序与 ID 校验、零候选、共享特征计划、关闭传播及借用输入生命周期。

## 桥接性能用例

使用同一个 #65 或更新版本的引擎 `-all.jar`，对照行式、按 ID 组装列和原生列。验证融合收益时固定模型，只改变开关。

```bash
jar=/path/to/current-engine/target/feature-dag-engine-1.0.0-SNAPSHOT-all.jar
MATCH_KEY_TYPE=STRING FUSION_ENABLED=false bash scripts/run-online-input-bridge-benchmark.sh "$jar" /tmp/bridge-off
MATCH_KEY_TYPE=STRING FUSION_ENABLED=true  bash scripts/run-online-input-bridge-benchmark.sh "$jar" /tmp/bridge-on
```

需要完整 JDK 21（含 `javac`）。脚本直接编译本分支的桥接源码和独立基准，无需把旧根工程安装为引擎依赖。默认结果写到 `online-code/target/bridge-benchmark/`；第二个参数可指定新的结果目录，已有 `raw.csv` 时拒绝覆盖。

- 320 BASE、320 DERIVED、300 个候选、160 条长度 365 的共享历史序列。行式 ITEM 标量为单元素字符串 List，原生列单元为字符串。桥接负责实际的字段映射及类型转换。
- 默认 `MATCH_KEY_TYPE=INT`、`FUSION_ENABLED=false`。INT 模型打开融合也没有计数改写。STRING 模型将 40 条计数链的共享序列及对应的 20 个 ITEM 键改为 STRING，算术分支显式使用 `to_int`。计时前校验计数融合节点数，STRING 开启时应为 40，其余为 0。
- `CLEAN` 为完整输入；`MISSING50` 中 150 个候选的 80 个 ITEM 字段全部缺失。各路径均开启 `propagateMissingInputs(true)`。
- 七种模式覆盖三种桥接构造和四种桥接加执行组合。新增的 `NATIVE_COLUMN_BRIDGE` 和 `NATIVE_COLUMN_RESULT_END_TO_END` 以原生业务列为起点。每个样本是一轮公共接口调用，含 300 个候选。
- 默认三轮独立 JVM，各模式预热 5 秒；桥接构造测 3,000 次，桥接加执行测 1,000 次。第二轮交换调用顺序；各进程串行运行。通过 `ROUNDS`、`WARMUP_SECONDS`、`BRIDGE_REQUESTS`、`END_TO_END_REQUESTS` 可调整。
- 每个 JVM 在计时前对四套输入的全部输出逐项核对独立 Java 期望值。原始输入构造、初始化、校验、业务字段获取和结果写回均不计入测量。
- `raw.csv` 保存每轮线程 CPU、进程 CPU、请求线程分配量、P50/P99、测量时长与 ZGC 周期；`environment.txt` 记录 JVM 参数、依赖 JAR 校验和及桥接提交。返回对象通过 volatile 引用保留，避免构造结果被优化掉。

原五种模式的历史数据见 [列式输入桥接性能记录](benchmarks/columnar-input-bridge.md)。
