# Feature DAG Engine

这是一个三层特征表达式 DAG 引擎参考实现。引擎将特征定义转换为不可变逻辑 DAG，经只读规划分析生成物理计划，再由 Runtime 执行。

项目整体以 **Java 8（JDK 1.8）** 为源码与字节码基线，同时适配离线 JDK 1.8 与在线 JDK 21 运行环境：在 JDK 1.8 下直接使用 `source/target=1.8` 构建；在 JDK 9+（含 JDK 21）下自动激活 `jdk9-plus-release-8` profile 以 `-release 8` 严格拦截高版本 API 误用。依赖 `jdk.jfr.*` 的离线剖析基准隔离在 `src/perf-jdk21/java`，需显式执行 `mvn -Pjdk21-benchmarks test-compile` 才纳入编译。首期内置算子源码位于 `operator.builtin`，不依赖 `internal` 兼容工具类，保持可独立抽取。

跨 JDK 部署时，`BaseInputAdapter` 对浮点输入及数值型 `missing_value` 统一使用 JDK 21 的十进制文本规则。
将 `Float` 输入转换为 `DOUBLE` 无法找回已丢失的精度。时间戳和大整数 ID 建议直接传入 `Long` 或精确的十进制字符串。

从使用 Java record 的版本升级时，请重新编译依赖这些类型的调用方，并将 `getRecordComponents()` 等反射逻辑改为访问公开方法。
默认 Jackson 可读写 `ExecutionDiagnostics`、`NodeExecutionSnapshot`、`CacheStats`、`AsyncObserverStats`、`FeatureOutputDescriptor` 和 `SourceSpan`。
这些类通过 `@ConstructorProperties` 映射构造参数，使用裁剪版 JDK 运行时需保留 `java.desktop` 模块才能使用此映射。

在线新增独立列式入口 `generateColumnar(OnlineColumnarGenerateRequest)`，支持
`price: [99, 50]` 这类按候选顺序排列的特征列；旧 `generate()` / `generateBatch()`
调用保持不变。输入、默认值和借用约束见 [列式在线输入](docs/architecture/online-columnar-input.md)。

在 `InitOptions.Builder` 上设置 `.fusionEnabled(true)` 即可启用标准融合。在线支持序列计数、命中、首项匹配，以及[有序下标求交、切片时间差和多列拼接](docs/architecture/online-sequence-execution.md#有序下标求交和序列拼接)。
通过 `.fusionExtensions(list)` 或 `.addFusionExtension(...)` 可以指定要装配的扩展。
设置 `.fusionEnabled(false)` 并重建引擎可关闭全部融合。未配置任何融合选项时默认关闭。
[接入示例与扩展约束](docs/architecture/operator-optimization-extension.md#融合扩展入口)。

## 标准算子

`OperatorRegistry.standard()` 注册以下 32 个算子：

| 算子 | 签名 | 结果 |
| --- | --- | --- |
| `discrete` | `discrete(value, boundaries)` | 对数值标量/序列分桶；序列元素共享同一组边界 |
| `log_base` | `log_base(value, base, maxValue)` | value/base 支持等长序列与标量广播，maxValue 保持共享标量 |
| `slice_by_indices` | `slice_by_indices(sequence, indices)` | 按下标选取序列元素，引擎快照可自动使用[只读切片视图](docs/architecture/online-sequence-execution.md#普通列表的切片视图) |
| `find_indices` | `find_indices(sequence, target)` | 返回所有匹配元素的下标 |
| `find_indices_any` | `find_indices_any(sequence, targets)` | 返回命中任一目标值的全部下标并保持源顺序 |
| `compare_smaller` | `compare_smaller(sequence, value)` | 返回严格小于数值阈值的全部零基下标，保持顺序 |
| `compare_greater` | `compare_greater(sequence, value)` | 返回严格大于数值阈值的全部零基下标，保持顺序 |
| `concat_seq` | `concat_seq(left, right)` | 连接两个序列，保留顺序和重复项 |
| `calc_seq_sub` | `calc_seq_sub(sequence)` | 后一个元素减前一个元素，返回相邻差值序列 |
| `mean` | `mean(sequence)` | 数值序列算术平均值，输出 DOUBLE；空序列报错 |
| `get_seq_length` | `get_seq_length(sequence)` | 返回序列长度 |
| `first_element` | `first_element(sequence)` | 返回首元素并保留类型；空序列抛出异常，可通过衍生特征默认值回退 |
| `count_distinct` | `count_distinct(sequence)` | 返回不同元素个数 |
| `zip_concat` | `zip_concat(sequence1, sequence2, ...)` | 按位置使用 `#` 拼接等长序列 |
| `lower` | `lower(x)` | 字符串标量或字符串序列逐元素转小写，如 `COM.WA.YY` → `com.wa.yy`；保持序列长度和顺序 |
| `concat` | `concat(value1, value2, ...)` | 使用可配置分隔符拼接两个或更多标量 |
| `intersection` | `intersection(left, right)` | 两序列交集，去重并保持左侧顺序；详见 [使用说明](docs/architecture/intersection.md) |
| `append` | `append(valueOrSequence1, valueOrSequence2)` | 按参数顺序把两个标量或序列合并为一个序列 |
| `join` | `join(sequence, delimiter?)` | 使用默认 `#` 或指定字符串分隔符把序列折叠为字符串 |
| `list_concat` | `list_concat(sequence, suffixSequence, config?)` | 将后缀序列首元素广播并逐元素拼接 |
| `hit` | `hit(eventSequence, keys)` | 按 key 集合过滤事件序列 |
| `group_count_concat` | `group_count_concat(sequence, {"delimiter":"#"})` | 按首次出现顺序输出“值 + 分隔符 + 频次”序列 |
| `calc_delta_seq` | `calc_delta_seq(sequence, baseline)` | 默认逐元素计算 `baseline - value`，可[配置方向和单位换算](docs/architecture/calc-delta-seq.md) |
| `to_int` | `to_int(value)` | 数值或十进制数字字符串标量/序列转 32 位 int 载体；序列逐元素转换并保序，小数向零截断，超范围失败 |
| `date_format` | `date_format(to_bigint(timestamp_s), "yyMMddHH"[, zone])` | INT/BIGINT 毫秒时间戳保留毫秒精度，按 Java DateTimeFormatter 模式输出 STRING（如 SSS 输出毫秒）。默认 Asia/Shanghai，可传 "UTC"、"America/New_York" 或 "+08:00" |
| `to_bigint` | `to_bigint(value)` | 数值或十进制数字字符串标量/序列转 64 位 bigint 载体；序列逐元素转换并保序，小数向零截断，超范围失败 |
| `min` | `min(value1, value2, ...)` | 数值标量/等长序列逐元素最小值；标量广播，相等保留最左输入 |
| `max` | `max(value1, value2, ...)` | 数值标量/等长序列逐元素最大值；标量广播，相等保留最左输入 |
| `add` | `add(value1, value2)` | 数值标量/等长序列逐元素加法；标量广播 |
| `sub` | `sub(value1, value2)` | 数值标量/等长序列逐元素减法；标量广播 |
| `mul` | `mul(value1, value2)` | 数值标量/等长序列逐元素乘法；标量广播 |
| `div` | `div(value1, value2)` | 数值标量/等长序列逐元素除法；标量广播，分母为 0 返回 0.0 |

`lower(x)` 使用 `Locale.ROOT`，转换结果不受服务器默认语言影响；保留空串、数字、标点和空白，不修改原始输入。仅接受 STRING 标量/序列，非字符串、null 或含非法元素的序列会报错，并沿用引擎既有失败回退机制。表达式示例：`lower(package_name)`。

序列比较、连接、相邻差和均值的示例与边界规则见 [使用说明](docs/architecture/sequence-comparison-and-statistics.md)。

每个算子都拥有独立的 `.java` 实现类，负责自己的元数据、类型/shape 推断和单值求值。`InitialBusinessOperators` 是唯一的标准算子清单，`OperatorRegistry.standard()` 直接注册该清单。

`find_indices`、`find_indices_any`、`hit`、`intersection`、`count_distinct`、`zip_concat`、`calc_delta_seq` 提供批内复用。`to_int` 和 `to_bigint` 按列转换。其余标准算子由 `SCALAR_ADAPTER` 逐行适配。

`find_indices_any` 和 `hit` 可以复用同组内连续候选共享的源序列索引。`intersection` 支持任意一侧共享，始终保留左侧的原值和首次出现顺序。启用条件与验证方式见 [批量执行说明](docs/architecture/operator-single-batch-execution.md)。

## 算子异常与衍生默认值

`first_element(["A", "B"])` 返回 `"A"`；
`first_element(auid_hwdsp_clk_ts_seq_time_365d)` 在首元素为 `1791281209` 时返回该时间戳。
输入支持基础类型的 `List` 或 `OperatorSequence`（包括序列视图），只读取逻辑下标 0，
不排序、不跳过 null；首元素为 null 时返回 null。输出为标量，继承有类型输入的元素类型和实体域。
序列字面量在逻辑层标记为 `OBJECT`，因此首元素类型暂推断为 `UNKNOWN`，由衍生特征声明确定边界类型。
空序列、null 输入、非序列输入及结构化首元素会抛出异常；不支持 `EVENT_SEQUENCE`。
Batch 使用 `SCALAR_ADAPTER`，保持逐行等价及原行序。

在特征 DAG 内执行时，所有已注册算子（包括公共扩展入口注册的算子）的 Kernel 若抛出
`RuntimeException`，运行时会把失败传递到所属衍生特征的 `FEATURE_OUTPUT` 边界：

- 特征配置了非空 `dft`：Single 使用一次默认值；Batch 只替换失败的 row、request group 或
  candidate，健康单元保持原顺序和值并继续执行；
- 特征未配置非空 `dft`：本次生成仍失败，公共 `FeatureGenerationException` 保留特征名和原始 cause；
- 嵌套表达式中的失败单元会短路后续算子。短路只跳过该失败单元，不会终止进程，也不会阻止
  其他健康 Batch 单元或无关 DAG 分支执行；
- 引擎不会重试失败算子。直接调用 `OperatorRegistry.evaluate/evaluateBatch` 仍保持 fail-fast。

该能力只覆盖算子 Kernel 内的运行期异常。配置、表达式解析/推断、RAW 解码与绑定、DAG/物理计划、
Batch 协议、缓存类型、输出编码错误以及 `Error` 不会被衍生 `dft` 掩盖。完整边界和扩展兼容规则见
[`docs/architecture/operator-failure-default-fallback.md`](docs/architecture/operator-failure-default-fallback.md)。

数值极值和四则运算的序列契约见
[`docs/architecture/numeric-sequence-operators.md`](docs/architecture/numeric-sequence-operators.md)。

## 目录结构

```text
src/main/java/com/example/featuredag/
├── api          # 公共 init/generate API
├── config       # JSON 配置加载与映射
├── definition   # 特征定义和值类型
├── expression   # 表达式 AST 与解析
├── internal     # Java 8 标准库兼容支撑（不反向依赖任何业务层）
├── demo         # 首期 8 个算子的公共 API 调测入口
├── logical      # 逻辑 DAG 构建
├── planning     # 只读规划分析
├── physical     # 物理计划与改写规则
├── runtime      # 计划执行
└── operator
    └── builtin  # 标准算子独立实现与显式注册清单
```

仓库不包含依赖非首期算子的 Demo 或 JMH 基准代码。

## 构建与验证

环境要求：JDK 8（1.8）或更高版本（推荐在离线 JDK 1.8 与在线 JDK 21 双环境验证），以及 Maven（已在 Maven 3.8.4 + JDK 1.8 / JDK 21 双环境实测通过）。

改动后可从仓库根目录单独跑[端到端回归](docs/testing/end-to-end-regression.md)。这组测试会校验业务结果、标准算子的实际执行路径、标准融合规则和各类运行时缓存的命中情况，也会随 `mvn test` 自动运行。

```bash
mvn "-Dtest=*EndToEndTest" test
```

全量构建与自测

```bash
mvn clean package
./scripts/run-self-test.sh
```

`mvn clean package` 会生成 thin JAR，以及包含并重定位 Jackson 的 `target/feature-dag-engine-1.0.0-SNAPSHOT-all.jar`。这两个产物都是库文件，不包含 Demo `Main-Class`。

自测试使用 Java `assert`，覆盖标准算子的注册清单、独立实现类与参数数量，以及首期 8 个算子的求值、异常校验、Batch 路由和 DAG 类型/shape 推断。

设计压测或评审性能改动时，按[性能用例规范](docs/performance/benchmark-contract.md)验证目标分支和实际处理量。[多特征拼接用例](docs/performance/zip-fanout.md)提供过滤后命中数、表达式复用、两版对照和火焰图的复现命令。

## 调测 Demo

三个 Demo 都通过公共 `FeatureDagEngine.init/generate` API 执行，并共用
[`src/main/resources/demo/initial-operators.json`](src/main/resources/demo/initial-operators.json)：

- `ScalarOperatorsDemo`：调测 `discrete`、`log_base`、`get_seq_length`、`count_distinct`；
- `SequenceOperatorsDemo`：调测 `slice_by_indices`、`find_indices`、`zip_concat`、`calc_delta_seq`；
- `OfflineBatchOperatorsDemo`：用两行输入一次调测全部 8 个算子的 Batch 适配路径。

Windows PowerShell 一键运行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File ./scripts/run-initial-operator-demos.ps1 all
powershell -NoProfile -ExecutionPolicy Bypass -File ./scripts/run-initial-operator-demos.ps1 scalar
powershell -NoProfile -ExecutionPolicy Bypass -File ./scripts/run-initial-operator-demos.ps1 sequence
powershell -NoProfile -ExecutionPolicy Bypass -File ./scripts/run-initial-operator-demos.ps1 batch
```

Bash 一键运行：

```bash
./scripts/run-initial-operator-demos.sh all
```

也可以在 IDE 中直接运行三个 Demo 的 `main` 方法。每个 Demo 都会先校验预期结果，再打印输出；
修改调测数据时可直接编辑对应 Demo 中的 `row.put(...)`，修改表达式或元数据时编辑共享 JSON 配置。
Demo 与整仓均支持在 JDK 1.8 和 JDK 21 上直接运行。

## 架构约束

- 定义层、逻辑层、规划/物理层、运行时保持单向依赖。
- 逻辑 DAG 按目标特征逆向构建，并执行环检测、canonical 节点去重和声明/推断一致性校验。
- 规划器只读逻辑 DAG；通用规划事实保存在外置元数据中。
- 物理优化依赖注册的算子语义和改写规则，核心规划与运行时代码不按业务算子名分支。
- 单值语义由 `SingleOperatorKernel` 定义；未实现 Native Batch 的算子由框架逐行适配。

详细设计见：

- [`docs/architecture/calc-delta-seq.md`](docs/architecture/calc-delta-seq.md)
- [`docs/architecture/append-and-join.md`](docs/architecture/append-and-join.md)
- [`docs/architecture/operator-optimization-extension.md`](docs/architecture/operator-optimization-extension.md)
- [`docs/architecture/operator-single-batch-execution.md`](docs/architecture/operator-single-batch-execution.md)
- [`docs/architecture/operator-failure-default-fallback.md`](docs/architecture/operator-failure-default-fallback.md)
- [`docs/architecture/online-grouped-batch-execution.md`](docs/architecture/online-grouped-batch-execution.md)
- [`docs/architecture/runtime-observability.md`](docs/architecture/runtime-observability.md)
- [`docs/architecture/physical-node-fusion.md`](docs/architecture/physical-node-fusion.md)
