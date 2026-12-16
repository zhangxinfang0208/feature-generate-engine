# 过滤后有效长度与多特征拼接性能

本用例固定一个用户、200 个候选、365 个历史位置，调用行式 `FeatureDagEngine.generate(OnlineGenerateRequest.borrowed(...))`。它用于检查历史过滤后还剩多少个位置，以及一份位置列表被多少条不同的拼接表达式消费。

本用例落实[性能用例规范](benchmark-contract.md)中的序列与多特征对照。只测单组行式请求的嵌套拼接。合法空输入、非法值、宽列、不同实体组、列式、融合和并发服务需要另外验证。

## 如何判断是否压到目标分支

| 每个有效候选命中数 | 输出数 | 独立表达式数 | 有效输出位置 / 请求 | 外层拼接位置 / 请求 | 非空请求中的 zipPair 调用 / 请求 |
|---:|---:|---:|---:|---:|---:|
| 16 | 20 | 1 | 64,000 | 3,200 | 200 |
| 16 | 20 | 5 | 64,000 | 16,000 | 1,000 |
| 16 | 20 | 20 | 64,000 | 64,000 | 4,000 |
| 64 | 5 | 5 | 64,000 | 64,000 | 1,000 |
| 16，半数候选缺键 | 20 | 20 | 32,000 | 32,000 | 2,000 |
| 365 | 20 | 20 | 1,460,000 | 1,460,000 | 4,000 |

前三行隔离 DAG 复用。第三行和第四行的外层拼接位置总数相同，但有不同的列数、切片和调用频率。只看 365 条历史或输出位置总数会漏掉这些差异。

## 运行

需要 Linux、JDK 21、Maven、Python 3、NumPy 和 taskset。用同一份基准代码加载两个源码目录，各自包含待比较的引擎。两边应使用兼容的 API 与依赖。仓库根目录下运行以下命令，输出目录应为新目录。

```bash
python3 -B -m unittest discover -s scripts/zip-fanout
python3 scripts/zip-fanout/check_workload.py scripts/zip-fanout/matrix.csv --full
SMOKE=1 BENCH_CPUS=2,3,4,5 bash scripts/run-zip-fanout.sh /path/base /path/candidate /tmp/zip-check
PROFILE=1 BENCH_CPUS=2,3,4,5 bash scripts/run-zip-fanout.sh /path/base /path/candidate /tmp/zip-run
```

- `SMOKE=1` 用四份输入校验每个场景，再以很小的样本检查整个流程。不要使用冒烟结果作性能判断。
- `PROFILE=1` 在正常计时结束后另开两个 JVM，单独采集 16 命中、20 条独立表达式的 JFR 执行样本和分配估算。浏览 `profile/flames.html` 可搜索和缩放。汇总在 `profile/hotspots.csv`。仅导出 measure 调用下的栈，分配权重和包含子调用的百分比不能相加。
- `BENCH_CPUS` 指定本机可用的四个逻辑 CPU。默认 2,3,4,5。两版使用相同的 2 GiB 堆和非分代 ZGC。对 CPU 调度敏感，避免和其他重负载并发。
- 用 `MATRIX=/path/plan.csv` 选择子集或调整规模。默认配置为 `scripts/zip-fanout/matrix.csv`，启动时按参数组合核对 19 组关键对照。显式传入自定义矩阵允许只跑子集，`coverage.txt` 会记录缺少多少组对照。场景名使用字母、数字、连字符或下划线，保持唯一。若只测单轮，可指定 `SEEDS=42`。

## 成本拆解

共用查询条件、标签切片、时差，切换创意 ID 输入列形成不同表达式。重复相同的输入列会生成完全相同的表达式，具名输出分别保留。时间差取整由 ceil 参数决定。显式关闭算子融合、开启缺失传播。每个种子把等量目标标签确定性打散到整段历史，超长序列无法容纳多个完整键时减少键数。

```text
idx = find_indices(tags,to_bigint(item_tag))
dt = calc_delta_seq(slice_by_indices(times,idx),div(now_ms,1000),{"divisor":3600,"need_ceil":1})
out_f = zip_concat(zip_concat(to_bigint(slice_by_indices(ids_k,idx)),slice_by_indices(tags,idx)),dt)
k = f % distinct
```

| CSV 字段 | 含义 |
|---|---|
| hits | 每个有效候选命中 0 到 365 个位置。-1 表示 0、1、16、64 各占四分之一 |
| outputs | 输出给调用方的特征数 |
| distinct | 不同的拼接表达式数量，取 1 到 outputs。主干按表达式签名消除重复计算 |
| missing50 | 为 1 时一半候选省略键，校验结果为 fallback。合法零命中校验空列表 |
| ceil | 为 1 时向上取整，为 0 时保留浮点小时差 |
| warm、n | 每轮每版额外预热次数和测量次数 |
| burst、block | 随机先后顺序的小批量和统计分块大小，分别按每版请求数计。block 是 burst 的整数倍，n 是 block 的整数倍 |

诊断脚本只修改临时目录的算子源码副本。它在两个独立 JVM 中分别验证四份输入的全部输出。计时前，`check_workload.py` 对每份输入检查位置数、Double 拼接次数、取整快路径、调用次数和缓存记账。非空且无零命中的场景还检查两条 zip 路径各执行一次的行数。零命中和混合场景允许空列表复用。插桩匹配主干 8d2450d 和引入整数路径的实现。两版都可以包含整数路径，候选版必须有该路径。源码结构变化时应更新插桩点和断言。目标是让没有实际覆盖热路径的测试明确失败，避免静默计为 0。诊断类目录不进入性能测量的 classpath。此用例预期每条独立表达式为每个有效候选产生不同的拼接输入，成功外层拼接位置数等于有效命中数之和乘以 distinct。若后续优化允许对这些输入再做复用，需复核计数预期。

`counts-*.csv` 中 output_positions 是具名输出展开后的有效位置数，排除 fallback。double_joins 是外层字符串与 Double 拼接的位置数，integer_fast_path 是其中走整数文本路径的位置数。pair_calls 按方法调用计，包含空序列，general_calls 是走通用列逻辑的次数。cache_hits、cache_misses 统计两层 zip 的批内对象身份缓存，和 DAG 的表达式复用分别统计。

## 计时与分析

两个引擎各用独立类加载器，在同一线程随机交换小批次先后。第 2 轮反转加载和场景次序。两版共享堆和 GC，适合在近似相同调度条件下对比，不能从单一请求窗口归因某一版导致的 GC。预热、请求构造、输出断言、文件写入均在计时外。`environment.txt` 按基线、候选、基准代码的顺序记录版本及环境。输出文件 raw/p*.csv 每条请求的 version 取 0 为主干，1 为补丁，时间单位为纳秒，分配量是请求线程上的字节数。

```bash
python3 scripts/zip-fanout/analyze.py /tmp/zip-run
```

`report/summary.csv` 合并原始请求取 nearest-rank 分位数。变化按（候选 / 基线 − 1）× 100% 计算。每版至少 1,000 个样本且每轮至少 10 个分块才报告 P99 相对变化的 95% 分块重采样区间，按 JVM 分层，在每层对两版成对重采样 5,000 次。该区间只反映本次样本内的不确定性。

| p99_status | 解读 |
|---|---|
| max_only / low_sample | 每版少于 100 次时 P99 为最大值。100 到 999 次标记为小样本。两者都只用于观察压力和资源消耗 |
| few_blocks / single_round | 分块太少，或没有第二轮验证方向 |
| inconclusive / inconsistent | 区间包含零，或分轮结果没有一致支持区间的方向 |
| lower / higher | 区间完全低于或高于零，并且各轮方向一致。只描述本次实验 |

另看 `report/per_run.csv` 核对分轮方向、最慢 1% 中和 GC、编译、安全点时间窗口重叠的请求数。时间重叠不证明因果。单线程闭环计时不包含排队，也不能直接换算为服务 P99。

## 2026-12-16 核心场景复测

基线 `8d2450d` 与优化版 `6fe5fb6` 使用本目录所述基准，Linux x86_64、OpenJDK 21、4 个逻辑 CPU、2 GiB ZGC。两轮共 12,000 次正式请求，每个场景每版 2,000 次。下表按基线 → 优化版展示。

| 场景 | P50 ms | P95 ms | P99 ms | 最大值 ms | 平均线程 CPU ms | 平均分配 MiB |
|---|---:|---:|---:|---:|---:|---:|
| 16 命中，20 输出共享 1 条表达式 | 1.07 → 0.51 | 1.48 → 0.73 | 2.05 → 1.20 | 17.70 → 11.09 | 1.15 → 0.55 | 2.60 → 1.27 |
| 16 命中，20 条独立表达式 | 9.52 → 6.12 | 12.31 → 8.14 | 15.79 → 11.43 | 23.66 → 29.66 | 9.90 → 6.45 | 23.92 → 14.79 |
| 64 命中，5 条独立表达式 | 8.19 → 5.18 | 10.46 → 6.98 | 13.89 → 10.04 | 20.10 → 18.51 | 8.52 → 5.45 | 20.96 → 12.44 |

16 命中、20 条独立表达式的 P99 两轮分别为 16.03 → 11.93 ms 和 15.66 → 11.02 ms。合并 P99 变化 −27.62%，本轮样本的 95% 分块重采样区间为 −32.83% 到 −21.78%。最大值上升，两版最慢请求都没有与日志中的 GC 暂停、安全点或分配停顿重叠。尚不能确定最大值变化的原因。

另开 JVM 采集该场景每版 800 次请求，`zipPair` 的分配采样权重占比为 47.73% → 41.88%。优化版仍需创建结果字符串。执行采样为 913 和 244 个，样本量有限。结果包含整个补丁的影响，不能把所有收益归到整数格式化，也不代表线上服务 P99。

在包含基准的分支上运行以下命令可复现这三组的输入与采样设置。请为基线准备独立目录。

```bash
work=$(mktemp -d)
git worktree add --detach "$work/base" 8d2450d
cat > "$work/core.csv" <<'CSV'
scenario,hits,outputs,distinct,missing50,ceil,warm,n,burst,block
h16_share1,16,20,1,0,1,180,1000,4,40
h16_f20,16,20,20,0,1,100,1000,2,20
h64_f5,64,5,5,0,1,100,1000,2,20
CSV
MATRIX="$work/core.csv" SEEDS="82 83" PROFILE=1 OPENBLAS_NUM_THREADS=1 \
  bash scripts/run-zip-fanout.sh "$work/base" . "$work/run"
git worktree remove "$work/base"
```
