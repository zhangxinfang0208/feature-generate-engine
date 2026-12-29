# 特征配置、定义模型与类型系统设计

本文说明引擎最前端的配置与类型模型：JSON 配置如何经过防呆加载与映射转化为不可变特征定义，类型系统如何执行安全数值提升，以及默认值 `dft` 在源特征与衍生特征上的不同归属。

## 1. 配置加载与映射管线

```mermaid
flowchart TD
    JSON["模型特征集 JSON"] --> Load["1. 语法与防呆加载"]
    Load -->|"拒绝尾随字符、废弃键、疑似拼写错误、空元素"| RawCfg["FeatureSetConfig"]
    RawCfg --> Filter["2. 启用过滤与重名检查"]
    Filter -->|"to_use 为 false"| Disabled["记录禁用特征名（不入定义）"]
    Filter -->|"启用特征"| Split{"3. 特征类别分流"}
    Split -->|"BASE"| BaseMap["源特征映射：必填实体域、无表达式、sourceBinding 恒等于 name"]
    Split -->|"DERIVED"| DerivedMap["衍生特征映射：必填表达式、保留输出策略与描述"]
    BaseMap --> Dft["4. 按声明类型转换默认值 dft"]
    DerivedMap --> Dft
    Dft --> CheckDis["5. 检查启用表达式是否引用禁用特征"]
    Disabled -.->|"禁用名集合"| CheckDis
    CheckDis --> Target["6. 目标特征筛选与 order 排序"]
    Target --> Unique["7. 校验 store_name 唯一性"]
    Unique --> Out["不可变 MappedFeatureSet"]
```

> **举例（3 条配置进 → 映射产物出）**：输入 JSON 含 3 条特征：启用的源特征 `user_tags`（`BASE`）、启用的衍生特征 `hit_count`（`DERIVED`）、禁用的旧特征 `old_feat`（`to_use: false`）。映射后得到的 `MappedFeatureSet` 只包含 **2 条**不可变定义（`user_tags`、`hit_count`）、目标特征 `[hit_count]`；同时记下禁用名 `{old_feat}`，若 `hit_count` 表达式里不小心引用了 `old_feat`，启动期会立即报错。

## 2. 配置与特征定义领域模型

```mermaid
erDiagram
    FEATURE_SET_CONFIG ||--o{ FEATURE_CONFIG : "包含"
    MAPPED_FEATURE_SET ||--|{ FEATURE_DEFINITION : "输出定义"
    MAPPED_FEATURE_SET ||--|{ FEATURE_OUTPUT_DESCRIPTOR : "输出描述"
    FEATURE_DEFINITION }o--|| DATA_TYPE : "声明类型"
    FEATURE_DEFINITION }o--|| FEATURE_ROLE : "角色（C2 约束）"
    FEATURE_DEFINITION }o--|| OUTPUT_POLICY : "输出策略"
    FEATURE_DEFINITION }o--o{ ENTITY_SCOPE : "实体域"
    FEATURE_DEFINITION }o--o| VALUE_SHAPE : "可选声明形状"

    FEATURE_SET_CONFIG {
        string feature_set_name
        string version
        list features
    }
    FEATURE_CONFIG {
        string name
        string type
        string definition_type
        string expression
        object dft
        int seq_max_length
    }
    FEATURE_DEFINITION {
        string name
        string expressionContent
        object defaultValue
        string sourceBinding
    }
    FEATURE_OUTPUT_DESCRIPTOR {
        string featureName
        string storeName
        int order
        int sequenceMaxLength
    }
```

### 2.1 核心枚举一览

| 枚举 | 全部取值 | 设计用途 |
| --- | --- | --- |
| `DataType` | `INT`、`BIGINT`、`DOUBLE`、`STRING`、`BOOLEAN`、`OBJECT`、`EVENT_SEQUENCE`、`UNKNOWN` | 逻辑类型；前三种为数值型 |
| `EntityScope` | `USER`、`SCENE`、`ITEM` | 在线环境下，含 `ITEM` 为候选级，否则为请求共享级 |
| `FeatureRole` | `RAW`、`DERIVED`、`INTERMEDIATE`、`MODEL_INPUT` | 配置映射产出 `RAW` 与 `DERIVED`，编程建模也支持中间/模型输入角色 |
| `OutputPolicy` | `OUTPUT`、`INTERNAL_ONLY` | 前者可成为最终输出根，后者仅参与中间计算 |
| `ValueShape` | `SCALAR`、`SEQUENCE`、`CANDIDATE_VECTOR`、`OBJECT`、`INDEX` | 逻辑值形状；批处理维不混入 `ValueShape` |

### 2.2 不可变特征定义与 C2 约束

每个特征定义在构造完成后完全不可变（内部的默认值 `Map` 与 `List` 都会被递归深拷贝为只读容器），并立即执行 C2 角色校验：

| 特征角色 | 实体域要求 | 表达式要求 |
| --- | --- | --- |
| 源特征（`RAW`） | 至少声明一个实体域 | 必须为空（不允许写表达式） |
| 非源特征（`DERIVED` / `INTERMEDIATE` / `MODEL_INPUT`） | 允许留空（由上游推断） | 必须提供非空表达式 |

> **举例（C2 正反例）**：合法源特征 `price`（`role=RAW`、`entityScopes=[ITEM]`、无表达式）；若误把 `price` 配上表达式 `add(a, 1)`，或漏配 `entityScopes` 为空集合，构造期都会被 C2 直接拦截。

## 3. 安全数值宽化与默认值归属

引擎只允许安全的宽化方向 **`INT → BIGINT → DOUBLE`**，绝不做隐式窄化或字符串与数值间的隐式互转。同一套规则在编译、推断和运行三个阶段协同工作：

```mermaid
flowchart LR
    subgraph Widen["安全数值宽化（三个阶段协同）"]
        W1["逻辑 DAG 静态校验：只放行 INT → BIGINT → DOUBLE"] --> W2["算子类型推断：混合数值按 DOUBLE > BIGINT > INT"]
        W2 --> W3["输出边界归一化：写时复制宽化，批内按序列身份去重"]
    end

    subgraph DefaultFlow["默认值 dft 双路径归属"]
        D1["BASE 的 dft"] --> SNode["存入源节点 SourceNode（用于输入缺失回填）"]
        D2["DERIVED 的 dft"] --> FNode["存入输出节点 FeatureOutputNode（用于空值与算子失败回退）"]
    end
```

> **举例（宽化与默认值各司其职）**：
> - **宽化**：`add(1, 2)` 推断为 `INT`/`Long` 整数结果，若目标衍生特征声明为 `DOUBLE`，输出边界会自动宽化为 `3.0`；反之若把 `log_base(...)`（推断 `DOUBLE`）声明为 `INT`，构图期直接报错。
> - **默认值**：源特征 `price`（`BASE`）的 `dft` 用于源输入缺失回填（默认模式下）；衍生特征 `ratio`（`DERIVED`）的 `dft` 不仅在算子异常时回退，在默认模式下遇到空值或合法空序列（如 `find_indices` 未命中）也会回退。

### 3.1 默认值 `dft` 完整处理矩阵

`propagateMissingInputs`（默认 `false`）直接影响输入缺失与合法空序列是否触发 `dft` 回退：

| 场景 | 实测示例 | `propagateMissingInputs = false`（默认） | `propagateMissingInputs = true` |
| --- | --- | --- | --- |
| **BASE 输入缺失** | `price.dft = 0`，`result = add(price, 1)`，`result.dft = -1`，请求未传 `price` | 先回填 `price.dft = 0` 再计算，结果 **`1`** | 跳过源 `dft` 并传播缺失短路 `add`，在输出边界回退 `result.dft = -1`（无输出 `dft` 则报缺源错误） |
| **合法空序列** | `find_indices(["a"], "b")` 未命中产出 `[]`，衍生特征配 `dft = -1` | 空序列被 `dft` 替换为 **`[-1]`**（离线/在线一致） | 保留合法空序列 **`[]`**（不被 `dft` 覆盖） |
| **算子运行期异常** | `first_element([])` 抛异常 | 在所属衍生特征边界回退非空 `dft`；无 `dft` 则报错 | 同左 |
| **正常非空结果** | 正常标量或非空序列 | 原样输出（标量 `null` 或空字符串按空值规则受 `dft` 替换） | 同左（若来源为缺失则按缺失分支回退） |

## 4. JSON 配置规范与防呆校验

### 4.1 顶层与特征条目字段（共 15 个特征字段）

顶层必填 `feature_set_name`、`version`，以及 `features` 数组；其余业务扩展属性会原样保留但会接受拼写防呆检查。

| JSON 字段 | 必填 / 默认规则 | 语义说明 |
| --- | --- | --- |
| `name` | 启用特征必填 | 特征逻辑名，同时也是运行时请求输入键 |
| `raw_name` | 可选 | **仅作历史字段保留**，映射时被忽略，不再影响 `sourceBinding` |
| `store_name` | 默认回退为 `name` | 输出结果 Map 中的键名，在所选输出之间必须唯一 |
| `type` | 无显式 `definition_type` 且为空时取 `UNKNOWN`；否则严格解析 | 声明数据类型（大小写不敏感） |
| `definition_type` | 空白默认 `BASE` | 取值 `BASE` 或 `DERIVED` |
| `expression` | `DERIVED` 必填；显式 `BASE` 必须为空 | 衍生特征表达式文本 |
| `output_policy` | 空白默认 `OUTPUT` | 取值 `OUTPUT` 或 `INTERNAL_ONLY`；显式 `BASE` 仅允许 `OUTPUT` |
| `dft` | 默认为空（表示无非空默认值） | 默认值，转换规则见第 5 节 |
| `to_use` | 空值视为启用 | 启用/禁用开关（兼容字符串 `"true"`/`"false"` 和空白→`false`） |
| `order` | 空值视为最大整数 | 输出排序优先级（升序；平手按声明顺序） |
| `is_feedback` | 可选 | 业务元数据标记（同 `to_use` 兼容字符串布尔） |
| `entity_scopes` | 默认空列表，禁止含 `null` | `USER`、`SCENE`、`ITEM` |
| `value_shape` | 可选 | **仅接受 `SCALAR`、`SEQUENCE`、`VECTOR`**（映射为候选向量）；不接受 `OBJECT`/`INDEX` |
| `seq_max_length` | 非空时必须为正整数 | 在线输出序列长度**上限**（只截断前缀，**不补齐**） |
| `description` | 可选 | 衍生特征描述 |

> [!IMPORTANT]
> **没有 `seq_fill_value` 配置项**：当前实现只把 `seq_max_length` 当作输出截断上限，短序列按实际长度返回，不做自动补齐。

### 4.2 加载期的防呆保护

- **拒绝脏尾巴与废弃键**：JSON 尾部多出非法字符会报错；顶层若出现已废弃的 `derivedFeatures` 字段会立即拦截。
- **拼写错误智能识别**：使用 Levenshtein 编辑距离把未知字段与已知字段表比对。已知字段长度 ≥ 8 时容忍距离 ≤ 2，短字段容忍距离 ≤ 1，命中即疑似拼写错误并报错；与已知字段差异较大的合法业务扩展字段正常放行。
- **下标级空值报错与禁用豁免**：启用特征的 `entity_scopes` 或顶层 `features` 出现 `null` 元素时精确报出下标；`to_use = false` 的禁用条目跳过空值与拼写检查。

### 4.3 映射期关键规则

- **历史宽表兼容**：既无显式 `definition_type` 又无 `name` 的旧宽表元数据行会静默跳过。
- **实体域解析优先级**：对于 `BASE` 特征，启动选项传入的 `rawFeatureScopes` 覆盖 JSON 中的 `entity_scopes`；两者都为空时回退到 `defaultRawFeatureScopes`（默认 `USER`）。`DERIVED` 特征不受覆盖表影响。
- **源特征形状自动推断**：若 `BASE` 未显式声明 `value_shape` 但 `seq_max_length > 1`，自动推断为 `SEQUENCE`。
- **禁止引用禁用特征**：映射阶段会解析每条启用 `DERIVED` 表达式，确保不会引用任何已禁用的特征名。
- **目标选择与排序**：未显式指定目标集合时，自动选中全部启用的 `DERIVED` 且 `OUTPUT` 特征，按 `order` 升序（平手按声明顺序）排列，并要求 `store_name` 全局唯一。

> **举例（防呆、布尔兼容与截断）**：
> - 把 `entity_scopes` 误写成 `entity_scops`（编辑距离 1）→ 加载直接报错；附加业务字段 `biz_owner_team`（距离远）→ 正常保留放行。
> - 历史配置 `to_use: ""` → 按 `false`（禁用）解析。
> - 序列输出配 `seq_max_length: 3` → 实际 5 元素 `[1,2,3,4,5]` 截断返回 `[1,2,3]`；实际 2 元素 `[1,2]` 原样返回 `[1,2]`，不会补零。

## 5. 默认值 `dft` 解析兼容矩阵

`BASE` 与 `DERIVED` 共享同一套按声明类型转换规则（详见 [数值默认值的前台兼容](../numeric-default-compatibility.md)）：

| 声明类型 | 字符串形式 `dft`（兼容前台配置） | 非字符串 JSON `dft` | 结果与边界 |
| --- | --- | --- | --- |
| `INT` | 去空白后空串→`0`；其余须为精确整数（支持小数点零和科学计数法） | 须为不越界整数数值 | 输出 32 位整型；小数或溢出报错 |
| `BIGINT` | 去空白后空串→`0`；其余须为精确整数 | 须为不越界整数数值 | 输出 64 位整型；小数或溢出报错 |
| `DOUBLE` | 去空白后空串→`0.0`；其余须为有限浮点数 | 须为数值 | 输出双精度浮点；字符串路径拦截无穷大 |
| `STRING` | 原样保留（空串仍是 `""`） | 报错 | 输出字符串 |
| `BOOLEAN` | 报错 | 须为布尔值 | 输出布尔值 |
| `OBJECT` | 报错 | 须为 JSON 对象 | 深拷贝为不可变 Map |
| `EVENT_SEQUENCE` | 报错 | 报错 | **禁止配置非空 `dft`** |
| `UNKNOWN` 或 `null` | 原样返回 | 原样返回 | `null` 表示未配置默认值 |

> **举例（前台配置实测效果）**：
> - `INT` 配 `""` → `0`；配 `" 2.0 "` → `2`；配 `"2.5"` → 报错（非精确整数）。
> - `STRING` 配 `""` → 保留空字符串 `""`（不会变成 `0`）。
> - `EVENT_SEQUENCE` 配 `[]` 或 `{}` → 报错（事件序列不支持非空默认值）。

## 6. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 类型与枚举 | [`definition/DataType.java`](../../src/main/java/com/example/featuredag/definition/DataType.java) / [`EntityScope.java`](../../src/main/java/com/example/featuredag/definition/EntityScope.java) / [`ValueShape.java`](../../src/main/java/com/example/featuredag/definition/ValueShape.java) / [`FeatureRole.java`](../../src/main/java/com/example/featuredag/definition/FeatureRole.java) / [`OutputPolicy.java`](../../src/main/java/com/example/featuredag/definition/OutputPolicy.java) |
| 不可变特征定义 | [`definition/FeatureDefinition.java`](../../src/main/java/com/example/featuredag/definition/FeatureDefinition.java) |
| JSON 模型与反序列化 | [`config/FeatureSetConfig.java`](../../src/main/java/com/example/featuredag/config/FeatureSetConfig.java) / [`FeatureConfig.java`](../../src/main/java/com/example/featuredag/config/FeatureConfig.java) / [`FlexibleBooleanDeserializer.java`](../../src/main/java/com/example/featuredag/config/FlexibleBooleanDeserializer.java) |
| 防呆加载器 | [`config/FeatureConfigLoader.java`](../../src/main/java/com/example/featuredag/config/FeatureConfigLoader.java) |
| 映射与默认值解析 | [`config/FeatureConfigMapper.java`](../../src/main/java/com/example/featuredag/config/FeatureConfigMapper.java) / [`FeatureOutputDescriptor.java`](../../src/main/java/com/example/featuredag/config/FeatureOutputDescriptor.java) / [`MappedFeatureSet.java`](../../src/main/java/com/example/featuredag/config/MappedFeatureSet.java) |
