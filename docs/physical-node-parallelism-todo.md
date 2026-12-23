# 物理节点并行执行

已实现按依赖分层的可选并行执行。默认串行，切换并行度需要重新初始化引擎。

## 背景
默认路径由 `DagRuntime.execute` 按物理计划的拓扑顺序逐个调用 `executeNode`。不保留中间值时，按计划回收中间槽。离线 `ScalarOperatorsDemo` 有 17 个物理节点，其中只有 4 个算子，另有 3 个输入源、3 个字面量、7 个特征输出节点。输入解码在节点调度前完成。小请求中，跨线程调度可能比节点本身更耗时。

## 使用

```java
InitOptions options = InitOptions.builder()
        .environment(ExecutionEnvironment.OFFLINE)
        .nodeParallelism(4)
        .build();
FeatureDagEngine engine = FeatureDagEngine.init(configJson, options);
```

- `nodeParallelism` 必须为正数。默认值 1 保留原串行顺序和回收计划。大于 1 时，在线、列式、离线和分组批入口共用同一调度逻辑。没有可并行层的计划继续串行。低层接口可使用 `runtime.bind(plan, 4).execute(context, retainIntermediateValues)`。
- 并行度包含调用线程。同一引擎的所有并发请求共享至多 `nodeParallelism - 1` 个辅助线程名额。提交前须同时获得本引擎和共享池的名额。任一名额不足时，调用线程继续计算，不等待名额。已获得名额的任务通过有界队列交接，队列中的任务也占用名额。调用方自身的请求并发数由调用方控制。
- 优先在有多条独立、计算量较大的分支且 CPU 有余量时试用。只开启输入绑定并行没有独立开关。并行配置不改变融合、批内行序、分组、缺失传播或每个输出的 `dft`。借用输入在调用返回前需保持只读，支持并发读取。

## 调度与隔离

1. 初始化阶段，`PhysicalNodeSchedule` 从融合后的输入、输出槽计算层级。同层节点不相互依赖。多个源可以同时绑定。每层全部完成后再启动下一层，较慢的分支可能让已就绪的下游多等一段时间。
2. 只有 Single 和 Batch 对应定义均声明确定、无副作用的通用算子才能与其他节点并行。扩展须能被并发调用，不能依赖调用线程的局部状态。
3. 专用执行器默认独占一层。只有实际注册实例的 `PhysicalExecutor.supportsNodeParallelism(node)` 返回 true 时，该节点才可与其他独立节点并行。此时只能读取已发布的输入、访问只读上下文并更新自身节点状态。标准 `sequence-match` 的匹配索引局限于一次执行，支持并行。访问请求级缓存、获取可变槽表或依赖执行顺序的执行器须保持默认独占，包括使用逐位置共享表的序列变换。
4. 各节点只写自己的运行状态。缺失位图按槽并发发布，批失败检查缓存按请求同步。调用线程在层结束后统一发布输出槽，按原计划顺序收集输出和诊断。跟踪回调仍在调用线程执行。
5. 离线无需保留中间值时，按所有消费者中的最大层级回收，根输出始终保留。按层释放可能提高同时存活的槽位峰值。在线预绑定路径沿用原有中间值保留策略。

## 线程池和部署

同一类加载器内的引擎共享标准 `ThreadPoolExecutor`。初始化时按配置并行度和计划最大层宽中较小的值减一，预启动所需的辅助线程。共享池按已绑定计划的最大需求扩容，上限为 `max(1, 可用处理器数 - 1)`。例如两份计划分别需要 1 和 3 个辅助线程，CPU 充足时共享池共保留 3 个。串行计划不触发建池。

**在不携带请求上下文的启动线程中初始化引擎，包括后续可能扩容的引擎。** 工作线程使用普通 `Thread` 构造器，会继承创建者的 `InheritableThreadLocal`，上下文类加载器明确设置为引擎类加载器。池在绑定计划时调用 `prestartAllCoreThreads()`，核心线程为守护线程，空闲期间不超时回收，避免由首个请求或空闲后的请求创建工作线程。扩展如果自行写入线程局部变量，须在本次调用的 `finally` 中清理。

线程池组件在 JDK 8 和 21 上走同一实现。整个项目仍按 JDK 21 构建，当前整仓产物不能直接部署到 JDK 8。

## 失败与取消

可恢复的算子失败仍按行传递到特征边界。节点抛出未恢复异常时停止领取新工作，不启动下一层，在途节点结束后再发布失败跟踪并抛错。同层多个在途节点失败时，优先传递 `Error`，同类按物理计划下标选取。遇到多个独立错误时，串行和并行可能先遇到不同的失败节点。节点抛出 `Error` 时，记录节点失败并原样抛出。开启观测时，请求状态为 `FAILED`、阶段为 `RUNTIME`。开启原值跟踪时，在调用线程发布一次失败快照。

并行路径响应调用线程中断，停止后续调度并等待在途计算退出，保留调用线程的中断标志。没有节点异常时低层抛出 `CancellationException`，公共推理入口按既有约定包装为 `FeatureGenerationException`。不会强制终止执行中的算子，返回时间取决于在途算子何时结束。

## 验证
```bash
mvn -Dtest=NodeParallelismTest,NodeWorkersTest,ElementWiseReuseTest test
```

单独验证线程池在 JDK 8 上的实际执行时，保留 Maven 的 JDK 21 环境，将 `JDK8_HOME` 指向本机 JDK 8 目录，再运行以下命令。

```bash
mvn -q dependency:build-classpath -Dmdep.outputFile=target/node-workers-classpath.txt
cp_jars="$(cat target/node-workers-classpath.txt)"
sep=:
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) sep=';' ;; esac
mkdir -p target/node-workers-jdk8
"$JDK8_HOME/bin/javac" -encoding UTF-8 -cp "$cp_jars" -d target/node-workers-jdk8 \
  src/main/java/com/example/featuredag/runtime/NodeWorkers.java \
  src/test/java/com/example/featuredag/runtime/NodeWorkersTest.java
"$JDK8_HOME/bin/java" -cp "target/node-workers-jdk8${sep}${cp_jars}" \
  org.junit.runner.JUnitCore com.example.featuredag.runtime.NodeWorkersTest
```

专项测试用同步屏障检查通用节点和融合匹配节点的真实重叠，覆盖共享依赖、分支汇合、槽位回收、并发复用、分组、列式、缺失与失败回退、扩展缓存、跨引擎资源耗尽、线程上下文隔离、异常和中断。性能评估按[性能用例规范](performance/benchmark-contract.md)同时比较请求耗时、所有参与线程的 CPU 和分配、并发吞吐，不能仅看单请求耗时。
