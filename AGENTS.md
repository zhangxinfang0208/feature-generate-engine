# Feature DAG Engine

分析问题时，用目标分支的代码、样例或实测数据解释原因，区分事实和推测。用户要求改动时，自主选择方案，完成实现和验证。把用户提出的根因和自己的初始判断都当作待验证的假设。证据有变化就调整方案，遇到阻碍就尝试其他可行路径。

在任务范围内自行决定可逆的实现细节。只有缺失的信息会实质改变业务语义、兼容性或交付范围，且无法从项目中确认时，才请用户决策。先完成不依赖该决策的部分。

## 定位代码

源码位于 `src/main/java/com/example/featuredag/`，公共入口是 `api/FeatureDagEngine`。可以跨层追踪和修复根因。历史设计、算子清单和已有优化方式只描述当时的实现。

- 标准算子以 `InitialBusinessOperators.definitions()` 为准，由 `OperatorRegistry.standard()` 注册。每个算子独立实现元数据、推断和求值。增删时同步注册测试、行为测试和使用文档。
- `InitOptions.resolvedFusionExtensions()` 反映实际装配的扩展，`describePhysicalPlan()` 显示具体表达式是否命中融合。扩展见 [算子优化与融合](docs/architecture/operator-optimization-extension.md)。
- 排查结果差异时，用同一组输入找到首个分歧节点，区分输入缺失、合法空序列、未命中和算子失败。按配置核对缺失传播和各特征的 `dft`。参见 [列式输入](docs/architecture/online-columnar-input.md) 和 [失败回退](docs/architecture/operator-failure-default-fallback.md)。

## 需要保持的工程契约

默认保持下列契约。任务本身涉及契约演进时，说明兼容性影响，并用测试和文档明确新行为。

- **分层与定义** 定义、表达式和配置 → 逻辑 DAG → 规划与物理计划 → 运行时，保持单向分层。算子语义不依赖物理层和运行时（C1）。特征定义构造后不可变。RAW 声明实体域且无表达式，DERIVED 必须有表达式（C2）。
- **逻辑 DAG** 从目标逆向构建可达子图，计划不保留 AST（C3）。检测环（C4），按 canonical 签名合并等价节点（C5）。校验类型、形状和实体域，数值提升遵循 INT → BIGINT → DOUBLE（C6）。逻辑节点不可变，依赖通过节点 ID 和端口引用（C7）。
- **规划与执行** 规划只读逻辑 DAG，分析结果放在外部元数据中（C8）。未融合节点各有一个输出槽。融合记录消费的逻辑节点，保护根输出和共享依赖（C9）。按语义、环境、数据域、形状和注册能力选择执行路径，核心层不按业务算子名分支。运行时执行已生成的计划（C10）。
- **执行等价性** 以 Single 为语义基准。[Batch](docs/architecture/operator-single-batch-execution.md) 和融合路径保持逐行结果、行序、分组边界和失败隔离。Kernel 和执行器可并发复用，不持有请求状态。
- **缓存与观测** 只缓存确定且无副作用的计算，键覆盖域、具体视图及所有变化输入，复用不超出声明的生命周期。诊断优先使用已有观测接口，避免在请求热路径逐行打印日志。
- 当前整仓仍用 JDK 21 和 Maven 构建。为后续迁移到 JDK 1.8，新增和修改的 Java 代码（含测试）使用 Java 8 语法和标准库 API。标准内置算子、共用的 `operator.builtin` 支撑代码和标准算子 Demo 继续保持可独立抽取。

## 如何验证

按改动风险选择验证。纯文档改动核对引用、命令和差异即可。

- 新增单测写在 `src/test/java` 下独立的 JUnit 4 `*Test.java` 中，保留冻结的 `DagEngineSelfTest.java`。例如，改动融合开关可运行 `mvn -Dtest=FusionSwitchTest test`。
- 改动算子语义、规划规则、融合执行器或特征输出边界后，运行 `mvn -Dtest=EndToEndRegressionTest test`。该套件位于 `src/test/java/com/example/featuredag/e2e/`，用不依赖引擎的参考实现对拍在线行式、列式、分组批和离线单行、批的全部输出，并固定每个特征上游命中的融合规则。新增规则或改变路由时同步更新 `EndToEndReference` 的目录。
- Java 或构建改动提交前运行 `bash scripts/run-self-test.sh`。脚本先用 `java -ea` 执行存量自测，再执行 `mvn test`。若前段失败，单独运行相关 JUnit 测试，核对基线并说明未通过的部分。
- 设计或修改性能用例时遵循[性能用例规范](docs/performance/benchmark-contract.md)。先写清目标路径和预期工作量，在计时外核对结果、实际分支、调用次数与处理元素数。路径未命中、计数不符或关键对照缺失时，修正用例后再给出该场景的性能结论。
- 序列场景分别控制过滤后命中数、具名输出数和去重后实际执行的表达式数。覆盖共享与独立计算、相同总量不同分布、零命中与缺失、热点类型与回退路径。参考[多特征拼接用例](docs/performance/zip-fanout.md)。
- 用相同环境和输入做前后对照。每个场景报告样本数、P50/P95/P99、CPU 和分配量。注明尾部样本不足、分轮方向不一致和未验证的线上条件。单线程结果只说明所测入口。

交付时说明实际变化、验证结果和仍影响判断的限制。
