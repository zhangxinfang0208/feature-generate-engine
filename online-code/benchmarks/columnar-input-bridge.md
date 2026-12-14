# 在线列式输入桥接性能记录

测试日期：2026-12-11。桥接实现为 PR #60 的 `79a7db5c`，引擎为 `main@209ff8c`。本次提交新增基准、复跑脚本和记录，桥接实现保持该版本。

## 结果

本合成负载下，`toOnlineColumnarRequest` 减少分配，但构造请求的线程 CPU 明显高于 `toOnlineRequest`。桥接后仍返回行式结果时，线程 CPU 同样增加；改成列入列出可以进一步减少分配，缺失场景的线程 CPU 和 P99 有小幅改善。

所有表格的每项指标均取三个独立 JVM 的中位数。P50/P99 先在每个 JVM 中按 nearest-rank 计算，再取三轮中位数；没有把三轮延迟混合计算。一次调用含 300 个候选。

### 仅构造请求

| 场景 | 路径 | 线程 CPU ms/次 | 进程 CPU ms/次 | 分配 MiB/次 | P50 ms | P99 ms |
|---|---|---:|---:|---:|---:|---:|
| CLEAN | 行式桥接 | 3.335 | 4.483 | 5.310 | 2.986 | 6.534 |
| CLEAN | 列式桥接 | 6.184 | 6.847 | 4.260 | 5.981 | 10.075 |
| MISSING50 | 行式桥接 | 1.775 | 2.270 | 2.680 | 1.633 | 3.685 |
| MISSING50 | 列式桥接 | 2.349 | 2.643 | 2.246 | 2.095 | 4.872 |

- CLEAN，行式 → 列式：线程 CPU +85.4%，分配量 -19.8%，P99 +54.2%。
- MISSING50，行式 → 列式：线程 CPU +32.3%，分配量 -16.2%，P99 +32.2%。

### 构造请求并执行引擎

| 场景 | 路径 | 线程 CPU ms/次 | 进程 CPU ms/次 | 分配 MiB/次 | P50 ms | P99 ms |
|---|---|---:|---:|---:|---:|---:|
| CLEAN | 行式输入 → 行式结果 | 21.947 | 34.220 | 39.695 | 21.185 | 35.538 |
| CLEAN | 列式输入 → 行式结果 | 23.838 | 32.520 | 35.654 | 23.059 | 36.867 |
| CLEAN | 列式输入 → 列式结果 | 22.034 | 28.700 | 27.523 | 20.921 | 35.359 |
| MISSING50 | 行式输入 → 行式结果 | 18.726 | 28.780 | 36.903 | 17.974 | 31.037 |
| MISSING50 | 列式输入 → 行式结果 | 20.514 | 28.560 | 35.595 | 19.673 | 33.128 |
| MISSING50 | 列式输入 → 列式结果 | 17.927 | 23.530 | 28.429 | 17.078 | 29.052 |

- CLEAN，保持行式结果时，列式输入相对行式输入的线程 CPU +8.6%，分配量 -10.2%，P99 +3.7%。
- CLEAN，列入列出相对行入行出的线程 CPU +0.4%，分配量 -30.7%，P99 -0.5%。
- MISSING50，保持行式结果时，列式输入相对行式输入的线程 CPU +9.6%，分配量 -3.5%，P99 +6.7%。
- MISSING50，列入列出相对行入行出的线程 CPU -4.3%，分配量 -23.0%，P99 -6.4%。

## 方法与口径

- Temurin OpenJDK 21.0.13.1+2，Linux，单个请求线程。JVM 参数为 `-Xms1g -Xmx1g -XX:+UseZGC -XX:ActiveProcessorCount=4`。所有进程串行运行。
- 五种路径、两个场景、三轮，共 30 个独立 JVM。各进程预热 5 秒；纯桥接测 3,000 次，桥接加执行测 1,000 次。第二轮交换路径顺序。
- 模型 320 BASE、320 DERIVED。BASE 含 160 个 USER 序列、40 个 USER 标量、40 个 SCENE 标量、80 个 ITEM 标量，全部参与目标输出。历史长度为 365，每次接口调用 300 个候选。
- 共享历史为 `List<Integer>`；共享及 ITEM 标量为单元素 `List<String>`。桥接真实执行 `raw_bN → bN` 字段映射及字符串到 INT 的规范化。DERIVED 包含查找下标、切片、长度、去重计数和算术表达式；有 40 个序列输出。
- 四套预建原始请求循环使用，包含命中和未命中。CLEAN 所有输入完整；MISSING50 的 150 个候选省略全部 80 个 ITEM 字段，保留候选位置及其他共享输入。两边都开启 `propagateMissingInputs(true)`，缺失输出取各自的 `dft=-999`。
- 每个 JVM 先通过独立 Java 公式逐项检查四套请求的全部行式与列式输出，再计时。原始数据构造、配置加载、初始化和校验在计时外；桥接构造和指定的引擎调用在计时内。用 volatile 引用保留返回对象。
- 线程 CPU 和分配量来自 `ThreadMXBean`，分配量不是存活堆大小；进程 CPU 包含 GC、JIT 等 JVM 线程，不能与调用线程 CPU 混用。P50/P99 是每次被测调用的墙钟耗时。
- 原始数据中的 `zgc_cycles` 和 `zgc_cycle_ms` 来自 ZGC Cycles MXBean；后者含并发周期历时，不是 STW 暂停时间。

## 限制

这是固定宽模型、INT 转换和单请求线程下的接口比较，未测生产并发、业务取数、结果合并写回或完整服务延迟。列入列出改变了结果格式，业务侧的列式消费成本需另计。每轮端到端测量 1,000 次，P99 取自尾部约 10 个样本，存在尾延迟波动；原始逐轮数据保留了这些波动。

本次没有对构造 CPU 回退做采样归因，也没有修改桥接算法。列优先遍历、数值规范化和 JIT 行为需要分别验证，不能仅凭该对照确定根因。

## 验证与复跑

以下命令对应 [2f72f89 的五种模式](https://github.com/zhangxinfang0208/feature-generate-engine/tree/2f72f89b66fc89976858722ec0992401510450c5/online-code)。复现历史数据时请在该提交运行。当前分支新增原生列和融合对照，使用含 #65 的引擎，见[新版运行方法](../README.md#桥接性能用例)。

- 10 项桥接 JUnit 测试通过；所有 30 个基准进程的独立输出校验通过。
- 显式执行根目录 `scripts/run-self-test.sh`，仍停在冻结的 `Expected 20 operators, got 25` 断言，与上次已对照的 PR 基线一致；全仓未标记为全绿。
- `bash -n scripts/run-online-input-bridge-benchmark.sh` 与 `git diff --check` 通过。

```bash
bash scripts/run-online-input-bridge-benchmark.sh \
    /path/to/main-209ff8c/target/feature-dag-engine-1.0.0-SNAPSHOT-all.jar \
    online-code/target/bridge-benchmark-new
```

基准源码：[DagEngineBridgeInputsBenchmark.java](https://github.com/zhangxinfang0208/feature-generate-engine/blob/2f72f89b66fc89976858722ec0992401510450c5/online-code/src/test/java/DagEngineBridgeInputsBenchmark.java)。逐轮数据：[columnar-input-bridge.csv](columnar-input-bridge.csv)。引擎 JAR SHA-256：`e9819b42e34d3534aa940dcc7bd941d862155b1a7cd80d3cbc1339cd18a8fb58`。
