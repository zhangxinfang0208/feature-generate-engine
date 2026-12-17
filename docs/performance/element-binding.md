# 在线逐元素参数绑定基准

[ElementBindingBenchmark](../../src/test/java/com/example/featuredag/performance/ElementBindingBenchmark.java) 比较 #72 上版 `0b7dc34` 和引入参数角色、组内预处理的版本。两版开启标准融合和缺失传播。入口为 `generateColumnarResult`，单个请求组，USER 历史长度 1000，两个 ITEM 下标列各自筛选并输出一列。两列对应两个独立物理节点。计时前用独立参考值核对每个位置，检查带追踪与计时计划。旧版未融合的末级算子按实际输出长度统计处理量，融合链用访问量和首次填表量验证实际计算量。

| 场景 | 公式或输入 | 候选 × 每列命中 | 两列访问 | 上版处理量 | 本版处理量 |
|---|---|---:|---:|---:|---:|
| bucket | `discrete(max(10,min(slice,900)),[10,100,500,900])` | 100 × 50 | 10000 | 10000 | 1000 |
| text | `lower(list_concat(slice,suffix))`，共享后缀首元素为 AbC | 100 × 50 | 10000 | 10000 | 1000 |
| delta | `to_bigint(calc_delta_seq(slice,1001,{"divisor":2,"need_ceil":1}))` | 100 × 50 | 10000 | 1000 | 1000 |
| unique | 同 bucket，两个筛选无重叠 | 1 × 500 | 1000 | 1000 | 1000 |
| empty | 同 bucket，两个筛选均为空 | 100 × 0 | 0 | 0 | 0 |
| dense | 同 bucket，集中访问 200 个位置 | 100 × 200 | 40000 | 40000 | 200 |

`delta` 两版均命中通用链，访问与计算位置完全相同，本版减少了重复的参数解析。`unique` 用于检查无重复输入时的整链成本，仍包含融合减少的中间序列分配。`empty` 校验零命中，不建立位置表。不同共享参数、缺失、非法边界、失败阶段、请求组、并发和列式借用的正确性见 [ElementWiseReuseTest](../../src/test/java/com/example/featuredag/api/ElementWiseReuseTest.java)。

## 复现

在本版仓库根目录用 JDK 21 和 Maven 构建。基线使用单独的工作树。两版共用本版的基准入口，基线类路径先加载旧的生产代码。`before` 和 `after` 还会断言实际执行分支。最后两个参数为每场景样本数和 CSV 路径，样本数填 0 时仅检查工作量。

```bash
set -e
git worktree add --detach ../element-binding-base 0b7dc3480ff46de5848912cfa53db260796dd096
mvn -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=target/test-classpath.txt
mvn -q -f ../element-binding-base/pom.xml -DskipTests compile
run_binding() {
    java -Xms2g -Xmx2g -XX:+UseZGC -XX:ConcGCThreads=2 -XX:ParallelGCThreads=4 \
        -Xlog:gc:file=target/gc-"$1"-"$2".log \
        -cp "$3:target/test-classes:$(cat target/test-classpath.txt)" \
        com.example.featuredag.performance.ElementBindingBenchmark \
        "$1" "$2" 500 "target/$1-$2.csv"
}
run_binding before 1 ../element-binding-base/target/classes
run_binding after 1 target/classes
run_binding after 2 target/classes
run_binding before 2 ../element-binding-base/target/classes
```

## 本地观测

JDK 21，固定 2 GiB 堆，ZGC。单调用线程，独立 JVM 换序执行，第二轮反向执行场景。每轮先混合预热 5 秒，随后每场景再预热 125 次、记录 500 次。数据确定，无随机种子。构建、输入生成、逐值校验、计数与 CSV 写出均在计时外。合并两轮的原始请求后按最近秩法取分位数，每版每场景 1000 个请求。CPU 与分配量为调用线程每请求平均值。数值以“上版 → 本版”排列。

| 场景 | P50 ms | P95 ms | P99 ms | 最大 ms | CPU ms | 分配 MiB |
|---|---:|---:|---:|---:|---:|---:|
| bucket | 1.246 → 0.281 | 1.861 → 0.513 | 2.852 → 0.783 | 4.117 → 3.044 | 1.340 → 0.327 | 1.973 → 0.266 |
| text | 0.697 → 0.271 | 1.046 → 0.467 | 1.485 → 0.609 | 3.378 → 1.205 | 0.760 → 0.305 | 1.974 → 0.348 |
| delta | 0.416 → 0.237 | 0.641 → 0.410 | 0.802 → 0.585 | 1.716 → 1.233 | 0.452 → 0.275 | 0.282 → 0.228 |
| unique | 0.122 → 0.081 | 0.213 → 0.154 | 0.316 → 0.279 | 1.086 → 0.651 | 0.139 → 0.092 | 0.196 → 0.112 |
| empty | 0.063 → 0.020 | 0.113 → 0.028 | 0.172 → 0.080 | 0.779 → 0.121 | 0.072 → 0.023 | 0.222 → 0.038 |
| dense | 4.897 → 0.930 | 7.177 → 2.265 | 9.297 → 3.491 | 19.240 → 5.057 | 5.175 → 1.116 | 7.036 → 0.548 |

两轮 P95 变化方向一致。数值分桶两轮 P95 分别为 1.850 → 0.584 和 1.864 → 0.412 ms，字符串链为 1.154 → 0.448 和 0.903 → 0.478 ms，时间差为 0.648 → 0.440 和 0.623 → 0.386 ms。机器未确认 CPU 独占配额，每版合并后的 P99 以上只有约 10 个样本。这里测的是合成引擎请求，不能推断现网端到端 P99，也不能把全部变化归因于缓存命中。
