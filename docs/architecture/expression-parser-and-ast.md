# 表达式解析器与 AST 设计

本文说明表达式前端的设计：如何把纯函数调用文本解析为不可变 AST，AST 的节点结构与源码定位机制，以及它如何在逻辑构图阶段完成一次性降级并被立即丢弃（C3）。

## 1. 表达式编译与降级管线

引擎表达式是**纯函数调用语言**——没有 `+`、`-`、`*`、`&&` 或三目运算符，所有计算都通过算子调用表达。

```mermaid
flowchart LR
    Text["表达式字符串"] --> Lex["词法分析（13 种 Token）"]
    Lex --> Parse["递归下降解析（深度上限 200）"]
    Parse --> AST["不可变 AstNode 树（含 SourceSpan）"]
    AST --> Check["柯里化校验与命名参数归一化"]
    AST --> Fold["数组/对象字面量常量折叠"]
    Check --> DAG["LogicalNode 逻辑节点"]
    Fold --> DAG
    AST -.->|"构图完成后丢弃（C3）"| Gone["不进入逻辑/物理计划"]
```

> **举例（合法与非法写法）**：要计算价格加 10，必须写函数调用 `add(price, 10)`；写成中缀表达式 `price + 10` 会直接报语法错。`add(price, 10)` 解析出的 `AstCall` 在构图完成后即刻释放，不会留在内存计划中。

## 2. 不可变 AST 节点模型

```mermaid
classDiagram
    class AstNode {
        <<sealed interface>>
        +sourceSpan() SourceSpan
    }
    class SourceSpan {
        +int startOffset
        +int endOffset
    }
    class AstFeatureRef {
        +String featureName
    }
    class AstLiteral {
        +Object value
    }
    class AstArrayLiteral {
        +List~AstNode~ elements
    }
    class AstObjectLiteral {
        +Map~String, AstNode~ fields
    }
    class AstCall {
        +String functionName
        +List~AstNode~ arguments
        +Map~Integer, String~ argumentNames
        +int invocationCount
    }

    AstNode <|.. AstFeatureRef
    AstNode <|.. AstLiteral
    AstNode <|.. AstArrayLiteral
    AstNode <|.. AstObjectLiteral
    AstNode <|.. AstCall
    AstNode --> SourceSpan : "记录源码区间"
```

- **不可变性**：数组节点与对象节点在构造期分别做不可变拷贝，保留原始插入顺序。
- **友好报错定位**：所有词法与语法错误统一附带出错偏移量，并截取出错点前后各 80 个字符的上下文摘录（超边界加省略号）。

> **举例（尾逗号报错定位）**：配置了 `add(price, [1, 2,])` 时，解析器消费下标 `16` 的 `,` 后在下标 `17` 遇到 `]`，报错 `"Expected expression but found RBRACKET at offset 17 near: add(price, [1, 2,])"`，方便在长表达式里秒定位。

## 3. 具体表达式 AST 树与降级示例

以典型特征表达式为例：

`group_count_concat(slice_by_indices(user_seq, find_indices(tags, item_tag)), {"delimiter":"#"})`

```mermaid
flowchart TD
    Root["AstCall: group_count_concat"] --> Slice["AstCall: slice_by_indices"]
    Root --> Cfg["AstObjectLiteral: delimiter = '#'"]
    Slice --> USeq["AstFeatureRef: user_seq"]
    Slice --> Find["AstCall: find_indices"]
    Find --> Tags["AstFeatureRef: tags"]
    Find --> Key["AstFeatureRef: item_tag"]

    Cfg -.->|"常量折叠"| Lit["LiteralNode（OBJECT）"]
    USeq -.->|"递归展开"| S1["FeatureOutputNode: user_seq"]
    Tags -.->|"递归展开"| S2["FeatureOutputNode: tags"]
    Key -.->|"递归展开"| S3["FeatureOutputNode: item_tag"]
    Find -.->|"降级"| Op1["OperatorNode: find_indices"]
    Slice -.->|"降级"| Op2["OperatorNode: slice_by_indices"]
    Root -.->|"降级"| Op3["OperatorNode: group_count_concat"]
```

> **举例（整棵树跑一组数据）**：输入 `user_seq = ["A", "B", "A"]`、`tags = ["x", "y", "x"]`、`item_tag = "x"` → `find_indices` 得到 `[0, 2]` → `slice_by_indices` 切出 `["A", "A"]` → `group_count_concat` 按默认 `#` 输出 **`["A#2"]`**。

## 4. 词法与语法核心规则

### 4.1 词法分类（13 种 Token）

| 分类 | Token | 关键规则与示例 |
| --- | --- | --- |
| 标识符与关键字 | `IDENTIFIER` | 以字母或下划线开头；续字符支持字母、数字、下划线和点号（如 `Item.i2i_top5_cluster_id`）。**特例**：纯数字紧跟左括号时也识别为函数名（如 `100(a, b)`，不含数字后接字母的 `2d(a, b)`） |
| 数值字面量 | `NUMBER` | 可选负号 + 数字 + 至多一个小数点；**不支持科学计数法**。无小数点优先按 32 位整数解析，溢出回退 64 位整数；有小数点按双精度浮点解析 |
| 字符串字面量 | `STRING` | 支持单引号 `'...'` 与双引号 `"..."`；合法转义仅 `\n`、`\r`、`\t`、`\\`、`\"`、`\'`，其他转义或未闭合直接报错 |
| 结构分隔符 | `LPAREN`/`RPAREN`、`LBRACE`/`RBRACE`、`LBRACKET`/`RBRACKET`、`COMMA`、`COLON`、`EQUAL` | 分别是 `()`、`{}`、`[]`、`,`、`:`、`=`；数组和对象**禁止尾逗号** |
| 结束标记 | `EOF` | 要求整段输入恰好构成一个完整表达式，末尾不能有多余符号 |

### 4.2 语法约束与特性

- **关键字字面量**：仅当 `true`、`false`、`null` 后面**不跟左括号**时解析为布尔或空字面量，否则视为普通特征引用或函数调用。
- **命名参数**：支持 `hit(seq_kv=sliced_seq_kv, seq_key=seq_key)` 写法。等号左侧必须是简单特征名；一旦出现命名参数，后面**禁止**再出现位置参数。
- **链式/柯里化调用**：语法层支持 `f(a)(b, c)` 形式并把参数展平、记录调用组数（`invocationCount`）；是否真正允许则留给构图期按算子声明把关（当前 32 个标准算子均不支持）。
- **对象与数组字面量**：对象键支持字符串或标识符，禁止重复键；嵌套值在构图降级时执行递归常量折叠，**禁止在数组/对象字面量中嵌套特征引用或函数调用**。
- **深度保护**：递归解析层数达到 **200** 时主动报错，防止异常超深配置触发栈溢出。

> **举例（常见语法特例一览）**：
> - `Item.i2i_top5_cluster_id` → 识别为单个带点特征引用；`100(a, b)` → 识别为名为 `"100"` 的函数调用（注意 `2d(a, b)` 不是纯数字紧跟 `(`，会解析失败）。
> - `3000000000` → 超出 32 位整数上限，自动解析为 64 位 `Long`；`1e5` → 不支持科学计数法，报错。
> - `true` → 布尔字面量 `true`；`true(x)` → 名为 `"true"` 的函数调用。
> - `hit(events, seq_key=keys)` → 合法（`hit` 声明了 `["seq_kv", "seq_key"]`，且命名参数在后）；`hit(seq_kv=events, keys)` → 报错（位置参数不能跟在命名参数后）；注意 `join` 未声明参数名，`join(seq, delimiter=",")` 会在构图期失败。
> - `{"delimiter": "#"}` → 合法；`{"delimiter": sep}` → 构图期报错（对象值不能是特征引用）。

## 5. 降级期的命名参数归一化

在把函数调用降级为逻辑算子节点时，构图器会把所有命名参数按算子声明的 `parameterNames` 映射回标准位置顺序，并拦截以下错误：

- 算子未声明参数名却使用了命名参数；
- 实参数量超过算子上限；
- 出现未知参数名或重复传入同一参数；
- 缺少必填参数；
- 跳过了中间某个可选参数却传了后面的可选参数。

> **举例（参数重排与拦截）**：`find_indices_any` 声明的参数名顺序是 `["sequence", "targets"]`。写成 `find_indices_any(targets=t, sequence=s)` 会被自动归一化为位置调用 `[s, t]`；若误写成 `find_indices_any(seq=s, targets=t)`，则因未知参数名 `"seq"` 在构图期被直接拦截。

## 6. 源码对照索引

| 模块 | 文件 |
| --- | --- |
| 词法与递归下降解析器 | [`expression/ExpressionParser.java`](../../src/main/java/com/example/featuredag/expression/ExpressionParser.java) |
| 密封 AST 接口与 5 种节点 | [`expression/AstNode.java`](../../src/main/java/com/example/featuredag/expression/AstNode.java) / [`AstFeatureRef.java`](../../src/main/java/com/example/featuredag/expression/AstFeatureRef.java) / [`AstLiteral.java`](../../src/main/java/com/example/featuredag/expression/AstLiteral.java) / [`AstArrayLiteral.java`](../../src/main/java/com/example/featuredag/expression/AstArrayLiteral.java) / [`AstObjectLiteral.java`](../../src/main/java/com/example/featuredag/expression/AstObjectLiteral.java) / [`AstCall.java`](../../src/main/java/com/example/featuredag/expression/AstCall.java) |
| 源码偏移与异常 | [`expression/SourceSpan.java`](../../src/main/java/com/example/featuredag/expression/SourceSpan.java) / [`ExpressionParseException.java`](../../src/main/java/com/example/featuredag/expression/ExpressionParseException.java) |
| AST 降级与命名参数绑定 | [`logical/LogicalDagBuilder.java`](../../src/main/java/com/example/featuredag/logical/LogicalDagBuilder.java) |
