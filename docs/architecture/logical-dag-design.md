# 逻辑 DAG 构建、静态推断与校验设计

本文用图示说明逻辑 DAG（L1 层）如何从目标特征逆向构建出来，如何保证无环、消除重复计算、完成静态类型/形状/实体域校验，以及为什么必须为每个具名特征保留独立的输出边界节点。

## 1. C3：目标驱动逆向构图

构建器从配置或请求指定的 `targetFeatures` 出发**逆向追踪依赖**；不可达特征不会进入逻辑 DAG 或物理计划，也不会参与请求解码与执行。（注意：在更早的配置映射阶段，`FeatureConfigMapper` 仍会解析全部启用的衍生表达式，以检查是否引用了禁用特征。）

```mermaid
flowchart LR
    subgraph Reachable["可达子图（入图、解码、执行）"]
        T1["目标特征 f_out"] --> OP["OperatorNode: hit_count"]
        OP --> S1["源特征: user_tags"]
        OP --> S2["源特征: item_tag"]
    end

    subgraph Unreachable["不可达特征（不入逻辑图、不解码、不执行）"]
        D1["特征 unused_f"] --> D2["源特征: unused_raw"]
    end

    style Reachable fill:#eef7ee,stroke:#4a8c4a
    style Unreachable fill:#f4f4f4,stroke:#999999,stroke-dasharray: 5 5
```

引擎启动时还会直接遍历这张已裁剪的逻辑图，预先算出 `requiredInputNames`、`requiredSharedInputNames`（不含 `ITEM` 域）与 `requiredCandidateInputNames`（含 `ITEM` 域），供调用侧在输入转换前过滤无关字段。详见 [按目标图过滤输入与开启诊断](input-filtering-and-diagnostics.md)。

> **举例（大幅裁剪运行期依赖）**：假设模型特征集有 100 个启用特征，本次只请求 `targetFeatures = ["hit_count"]`。配置映射期仍会检查全部 100 个启用衍生表达式的语法与禁用特征引用（若某未请求特征写了 `add(1,)` 会直接初始化失败）；但逻辑构图只构建 `hit_count` 及依赖的 `user_tags`、`item_tag`，其余 97 个特征不建逻辑/物理节点，请求层也不需要准备它们的原始字段。

## 2. C4：双重环检测与确定性拓扑序

引擎通过前后两道独立防线保证逻辑图严格无环：

```mermaid
flowchart LR
    Start["逆向展开特征"] --> DFS["防线一：特征级三色 DFS"]
    DFS -->|"再次遇到 VISITING"| Err1["报错：输出完整环路（如 a → b → c → a）"]
    DFS -->|"全部标记 VISITED"| Nodes["得到全图节点集合"]
    Nodes --> Kahn["防线二：节点级 Kahn 拓扑排序"]
    Kahn -->|"已排序数 < 总节点数"| Err2["报错：逻辑图存在环并列出未解节点"]
    Kahn -->|"全部出队"| Order["确定性拓扑执行序（生产者在前）"]
```

> **举例（精确环路报错）**：如果配置了 `f_a = add(f_b, 1)`、`f_b = add(f_c, 1)`、`f_c = add(f_a, 1)`，DFS 在展开 `f_c` 时再次撞上处于 `VISITING` 的 `f_a`，立即报错 `"Feature dependency cycle detected: f_a -> f_b -> f_c -> f_a"`。

## 3. C5：公共子表达式去重（CSE）

相同源特征、相同字面量、相同算子与相同输入组合会被合并为唯一节点；但**具名特征的输出边界节点永不合并**。

```mermaid
flowchart TD
    subgraph Before["去重前（等价子表达式重复计算）"]
        BF1["f1（dft = 0）"] --> BA1["add(a, b)"]
        BF2["f2（dft = -1）"] --> BA2["add(a, b)"]
    end

    subgraph After["去重后（共享算子节点，保留独立边界）"]
        AF1["FeatureOutputNode: f1（dft = 0）"] --> Shared["共享 OperatorNode: add"]
        AF2["FeatureOutputNode: f2（dft = -1）"] --> Shared
        Shared --> A["源特征 a"]
        Shared --> B["源特征 b"]
    end

    Before -.->|"canonical 签名合并"| After
```

### 3.1 为什么签名要采用「长度前缀」编码

为了避免字符串直接拼接造成碰撞或顺序敏感，canonical 签名给每个值加上类型标签与长度前缀：

- **空值**：固定标记为 `N0:`。
- **列表**：保留元素顺序与重复项（`[1, 2]` 与 `[2, 1]` 不同）。
- **对象 Map**：先按键排序再编码（`{"b":2,"a":1}` 与 `{"a":1,"b":2}` 生成**完全相同**的签名）。
- **原子标量**：同时携带 Java 类型名与文本值，因此整型 `1`、长整型 `1L` 与字符串 `"1"` 绝不会撞车。

### 3.2 为什么 `FeatureOutputNode` 必须各自保留

即使 `f1` 和 `f2` 的表达式完全相同，它们的边界节点仍独立存在，原因有三点：

1. 两者可能配置了不同的默认值 `dft`，失败时须各自按自身默认值恢复；
2. 两者可能声明了不同的宽化目标类型（如一个为 `BIGINT`，另一个为 `DOUBLE`）；
3. 各自代表独立的输出根或具名融合安全边界，防止物理优化误吞默认边界。

> **举例（去重与不合并）**：
> - `f1 = add(a, b)`（`dft = 0`）与 `f2 = add(a, b)`（`dft = -1`）共享同一个 `add` 节点只算一次；若某行发生溢出，失败传递到各自输出边界后，`f1` 返回 `0`、`f2` 返回 `-1`。
> - 两个算子分别写了配置 `{"b":2,"a":1}` 和 `{"a":1,"b":2}`，合并为**1 个**字面量节点；而字面量 `1`（`INT`）、`1L`（`BIGINT`）与 `"1"`（`STRING`）保持为 **3 个**独立节点。

## 4. 逻辑图节点模型与实例拓扑（C7）

逻辑图包含 4 类不可变节点，所有依赖只通过「上游节点 ID + 输入端口号」引用，绝不直接持有上游对象引用：

| 节点类型 | 节点 ID 规则 | 职责与核心特性 |
| --- | --- | --- |
| `SOURCE` | `source:<特征名>` | 源特征绑定节点，保存 `sourceBinding` 与 **RAW 的 `dft`** |
| `LITERAL` | `literal:<序号>` | 常量节点（含已折叠的数组/对象字面量），无实体域 |
| `OPERATOR` | `operator:<算子名>:<序号>` | 算子计算节点，按端口 `0..N-1` 连接输入 |
| `FEATURE_OUTPUT` | `feature:<特征名>` | 特征边界节点，保存输出角色、边界类型与 **DERIVED 的 `dft`** |

下面以 `hit_count = get_seq_length(find_indices(user_tags, item_tag))` 为例展示完整的逻辑 DAG 结构（箭头标注 `输入端口`，括号内为推断出的 `类型 / 形状 / 实体域`）：

```mermaid
flowchart LR
    S1["SOURCE: user_tags\n（STRING / SEQUENCE / USER）"] -->|"port 0"| FO1["FEATURE_OUTPUT: user_tags\n（STRING / SEQUENCE / USER）"]
    S2["SOURCE: item_tag\n（STRING / SCALAR / ITEM）"] -->|"port 0"| FO2["FEATURE_OUTPUT: item_tag\n（STRING / SCALAR / ITEM）"]
    FO1 -->|"port 0"| OP1["OPERATOR: find_indices\n（INT / SEQUENCE / USER,ITEM）"]
    FO2 -->|"port 1"| OP1
    OP1 -->|"port 0"| OP2["OPERATOR: get_seq_length\n（INT / SCALAR / USER,ITEM）"]
    OP2 -->|"port 0"| FO3["FEATURE_OUTPUT: hit_count [Root]\n（INT / SCALAR / USER,ITEM）"]
```

输出角色（`OutputRole`）映射关系：模型输入特征 → `MODEL_INPUT`；中间角色或 `INTERNAL_ONLY` → `INTERNAL`；其余对外输出特征 → `TRANSFORM_OUTPUT`。

> **举例（沿端口走一遍数据）**：输入 `user_tags = ["数码", "美妆", "数码"]`、`item_tag = "数码"`。`find_indices` 从 `port 0` 拿到序列、从 `port 1` 拿到目标键，输出 `[0, 2]`（`USER,ITEM` 合并域）；`get_seq_length` 从 `port 0` 接到 `[0, 2]`，输出 `2` 给根特征 `hit_count`。

## 5. C6：静态类型、形状与实体域校验

| 节点类别 | 类型推断规则 | 形状推断规则 | 实体域规则 |
| --- | --- | --- | --- |
| `SOURCE` | 取特征声明类型 | 有显式声明用声明值；否则事件序列→`SEQUENCE`、对象→`OBJECT`、其余→`SCALAR` | 取特征声明实体域 |
| `LITERAL` | 空→`UNKNOWN`；长整数→`BIGINT`；短/普通整数→`INT`；小数→`DOUBLE`；字符串/布尔原样；其余→`OBJECT` | 列表→`SEQUENCE`；对象→`OBJECT`；其余→`SCALAR` | 空集合 |
| `OPERATOR` | 委托对应算子的推断逻辑 | 委托对应算子的推断逻辑 | 标准算子均为全部输入实体域的并集 |

构图期对每个非 `SOURCE` 特征执行声明与推断的一致性核对：

- **类型校验**：任一侧为 `UNKNOWN` 时直接放行；否则两者必须相等，或满足安全宽化方向 `INT → BIGINT → DOUBLE`；其他差异直接构图失败。
- **形状与实体域校验**：若衍生特征显式声明了形状或非空实体域，必须与推断结果完全一致。
- **边界类型确定**：特征若显式声明了非 `UNKNOWN` 类型，输出边界采用声明类型（使数值宽化生效），否则沿用上游推断类型。

> **举例（合法宽化与拦截反例）**：
> - **放行**：`get_seq_length(user_tags)` 推断为 `INT`，衍生特征声明为 `BIGINT` → 允许（安全宽化）。
> - **拦截类型窄化**：`mean(scores)` 推断为 `DOUBLE`，声明为 `INT` → 构图报错。
> - **拦截形状/域不符**：`find_indices(...)` 推断为 `SEQUENCE` 且域为 `[USER, ITEM]`，若声明为 `SCALAR` 或只写 `[USER]` → 构图报错。

> 诊断小技巧：调用 `engine.describeLogicalDag()` 可直接打印按拓扑序排列的全图节点、端口连线、类型、实体域与形状。

## 6. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 逻辑图构建（C3–C7） | [`logical/LogicalDagBuilder.java`](../../src/main/java/com/example/featuredag/logical/LogicalDagBuilder.java) |
| 不可变逻辑图与引用完整性校验 | [`logical/LogicalDag.java`](../../src/main/java/com/example/featuredag/logical/LogicalDag.java) |
| 逻辑节点基类与 4 类节点 | [`logical/LogicalNode.java`](../../src/main/java/com/example/featuredag/logical/LogicalNode.java) / [`SourceNode.java`](../../src/main/java/com/example/featuredag/logical/SourceNode.java) / [`LiteralNode.java`](../../src/main/java/com/example/featuredag/logical/LiteralNode.java) / [`OperatorNode.java`](../../src/main/java/com/example/featuredag/logical/OperatorNode.java) / [`FeatureOutputNode.java`](../../src/main/java/com/example/featuredag/logical/FeatureOutputNode.java) |
| 端口边、节点类型与输出角色 | [`logical/NodeInput.java`](../../src/main/java/com/example/featuredag/logical/NodeInput.java) / [`NodeType.java`](../../src/main/java/com/example/featuredag/logical/NodeType.java) / [`OutputRole.java`](../../src/main/java/com/example/featuredag/logical/OutputRole.java) |
| 文本打印与异常 | [`logical/LogicalDagPrinter.java`](../../src/main/java/com/example/featuredag/logical/LogicalDagPrinter.java) / [`DagBuildException.java`](../../src/main/java/com/example/featuredag/logical/DagBuildException.java) |
