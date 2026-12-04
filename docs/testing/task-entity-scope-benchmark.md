# TASK 在线执行压测

本次测量使用基于 `43d28fe` 的本 PR 实现，Windows、Microsoft OpenJDK 21.0.12、固定 512 MiB 堆。每个场景使用一份 USER 快照，用户历史为 [1, 2, 1]。三个工作负载分别为单 task × 100 候选、10 个 task × 100 候选、单 task × 1,000 候选。

每种路径预热 200 次、测量 300 次。测量包含从同一份业务数据构造请求、计算以及编码全部结果。字节数来自当前线程分配计数器。新入口与旧的逐 task 入口均测快照和借用；两阶段先计算共享特征，再用一次旧分组批调用完成全部 task。测量前对照组、task 和所有候选输出。本地单 JVM 顺序微基准的尾延迟受 JIT、GC 和调度影响。

## 复现

在仓库根目录的 PowerShell 中执行以下命令。

```powershell
mvn -q -DskipTests test-compile dependency:build-classpath "-Dmdep.outputFile=target/test-classpath.txt"
$taskClasspath = "target/test-classes;target/classes;" + (Get-Content -Raw target/test-classpath.txt).Trim()
java -Xms512m -Xmx512m -cp $taskClasspath com.example.featuredag.performance.TaskEntityScopeBenchmark
```

## 结果

| 工作负载和入口 | p50（µs） | p99（µs） | 每请求分配（B） |
|---|---:|---:|---:|
| new-snapshot-single-100 | 106.1 | 334.2 | 90429 |
| new-borrowed-single-100 | 71.3 | 196.6 | 60673 |
| old-repeated-snapshot-single-100 | 61.9 | 157.5 | 79579 |
| old-repeated-borrowed-single-100 | 48.1 | 125.3 | 55752 |
| old-two-stage-single-100 | 60.6 | 190.0 | 101824 |
| new-snapshot-ten-1000-total | 333.4 | 948.1 | 757552 |
| new-borrowed-ten-1000-total | 152.2 | 358.2 | 467192 |
| old-repeated-snapshot-ten-1000-total | 290.1 | 678.2 | 780985 |
| old-repeated-borrowed-ten-1000-total | 160.7 | 415.0 | 548467 |
| old-two-stage-ten-1000-total | 207.9 | 501.2 | 851901 |
| new-snapshot-single-1000 | 159.3 | 366.8 | 739864 |
| new-borrowed-single-1000 | 117.8 | 320.9 | 454560 |
| old-repeated-snapshot-single-1000 | 117.9 | 246.6 | 667744 |
| old-repeated-borrowed-single-1000 | 91.4 | 244.8 | 443256 |
| old-two-stage-single-1000 | 151.7 | 308.8 | 821712 |
