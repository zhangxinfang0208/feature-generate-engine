package com.example.featuredag.e2e;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * 端到端回归用例共用的特征集配置、确定性输入和独立参考实现。
 *
 * <p>参考实现只读取请求输入，按文档化的算子语义用普通 Java 计算，不调用引擎的算子、内核或规划器。
 * 因此它既能发现融合路径与普通路径的差异，也能发现两边共享的算子实现同时变化的情况。</p>
 *
 * <p>目录里的输出分三类：标准在线融合清单里每条规则对应的形态；受 C9 保护而保持普通执行的共享链、
 * 具名输出和 ITEM 标量参数；以及只差一项的逐元素链对，用来核对在线逐元素计算表的复用键。
 * 新增输出时在 static 块里登记表达式、参考实现和 {@link Output#fusedRules}。</p>
 *
 * <p>数值载体与公共输出一致：整型算术、to_bigint 产出 Long，div、log_base、calc_delta_seq 产出 Double，
 * to_int、discrete、计数产出 Integer；声明为 BIGINT / DOUBLE 的输出在特征边界定宽为 Long / Double，
 * 在线行式和列式入口的序列特征是例外，见 {@link #hasUnwidenedSequenceCarrier}。</p>
 *
 * <p>序列输入刻意取整数和二进制分数，使精确十进制求和与二进制求和结果相同，避免参考实现因表示差异
 * 产生伪差异。十进制语义另由 {@link EndToEndRegressionTest} 的锚点单独覆盖。</p>
 */
final class EndToEndReference {
    private EndToEndReference() {}

    private static final String POSITIONS_TAG = "find_indices(tag,k)";
    private static final String POSITIONS_POS = "find_indices(pos,k2)";
    private static final String BUCKET =
            "to_bigint(log_base(add(calc_delta_seq(slice_by_indices(ts,%s),clock),1),2,1000))";

    /** 标准在线融合清单里的规则标识。 */
    static final String TIME_BUCKET = "sequence-time-bucket";
    static final String ELEMENT_WISE = "sequence-element-wise";
    static final String ZIP = "sequence-zip";
    static final String GROUP_COUNT_ZIP = "group-count-zip";
    static final String SLICE_DELTA = "slice-delta";
    static final String INTERSECTION = "position-intersection";
    static final String INTERSECTION_COUNT = "position-intersection-count";
    static final String FREQUENCY = "sequence-frequency";
    static final String PRESENCE = "sequence-presence";
    static final String FIRST_MATCH = "sequence-first-match";

    /** 参考实现中的算子失败，对应引擎里由衍生特征 dft 恢复的 RuntimeException。 */
    static final class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Failure() {
            super(null, null, false, false);
        }
    }

    /** 一个请求组：组内共享的 USER / SCENE 输入，以及按候选顺序排列的行。 */
    static final class Group {
        final String id;
        final Map<String, Object> shared = new LinkedHashMap<String, Object>();
        final List<Row> rows = new ArrayList<Row>();

        Group(String id) {
            this.id = id;
        }
    }

    /** 一行候选的 ITEM 输入。单元缺失时不放对应的键。 */
    static final class Row {
        final Map<String, Object> item = new LinkedHashMap<String, Object>();

        Row(Object... nameValues) {
            for (int index = 0; index < nameValues.length; index += 2) {
                item.put((String) nameValues[index], nameValues[index + 1]);
            }
        }
    }

    private interface Expression {
        List<Object> eval(Inputs inputs) throws Failure;
    }

    /** 一个 DERIVED 输出：配置、参考实现，以及它依赖的 BASE 和具名中间特征。 */
    static final class Output {
        final String name;
        final String type;
        final String shape;
        final String dftJson;
        final int maxLength;
        /**
         * 在线开启融合时，该输出上游（含产出节点）应出现的全部 rewriteRuleId；空数组表示全程普通执行。
         * 共享依赖和具名输出受 C9 保护，所以同样的表达式在不同特征下路由可以不同。
         */
        final String[] fusedRules;
        final String[] baseInputs;
        final String[] namedInputs;
        final boolean candidateLevel;
        private final Expression reference;

        Output(String name, String type, String shape, String dftJson, int maxLength, String expression,
                String[] fusedRules, String[] baseInputs, String[] namedInputs, Expression reference) {
            this.name = name;
            this.type = type;
            this.shape = shape;
            this.dftJson = dftJson;
            this.maxLength = maxLength;
            this.fusedRules = fusedRules;
            this.baseInputs = baseInputs;
            this.namedInputs = namedInputs;
            this.reference = reference;
            boolean item = false;
            for (String base : baseInputs) item |= isItemBase(base);
            for (String named : namedInputs) item |= output(named).candidateLevel;
            this.candidateLevel = item;
            DERIVED_JSON.add("{\"name\":\"" + name + "\",\"definition_type\":\"DERIVED\",\"type\":\"" + type
                    + "\",\"value_shape\":\"" + shape + "\",\"dft\":" + dftJson
                    + (maxLength > 0 ? ",\"seq_max_length\":" + maxLength : "")
                    // 表达式里的配置对象字面量自带双引号，进入 JSON 字符串前需要转义。
                    + ",\"expression\":\"" + expression.replace("\"", "\\\"") + "\"}");
            BY_NAME.put(name, this);
            OUTPUTS.add(this);
        }

        List<Object> defaults() {
            Object value;
            if ("INT".equals(type)) {
                value = Integer.valueOf((int) Long.parseLong(dftJson));
            } else if ("BIGINT".equals(type)) {
                value = Long.valueOf(Long.parseLong(dftJson));
            } else if ("DOUBLE".equals(type)) {
                value = Double.valueOf(Double.parseDouble(dftJson));
            } else {
                value = dftJson.substring(1, dftJson.length() - 1);
            }
            return new ArrayList<Object>(Collections.singletonList(value));
        }

        /** 输出长度上限先截断，再按声明类型做数值定宽，与特征边界的顺序一致。 */
        List<Object> normalize(List<Object> value) {
            List<Object> result = new ArrayList<Object>(value);
            if (maxLength > 0 && result.size() > maxLength) {
                result = new ArrayList<Object>(result.subList(0, maxLength));
            }
            for (int index = 0; index < result.size(); index++) {
                Object valueAtIndex = result.get(index);
                if ("BIGINT".equals(type) && valueAtIndex instanceof Integer) {
                    result.set(index, Long.valueOf(((Integer) valueAtIndex).longValue()));
                } else if ("DOUBLE".equals(type)
                        && (valueAtIndex instanceof Integer || valueAtIndex instanceof Long)) {
                    result.set(index, Double.valueOf(((Number) valueAtIndex).doubleValue()));
                }
            }
            return result;
        }
    }

    private static final List<Output> OUTPUTS = new ArrayList<Output>();
    private static final Map<String, Output> BY_NAME = new LinkedHashMap<String, Output>();
    private static final List<String> DERIVED_JSON = new ArrayList<String>();
    private static final String[] ITEM_BASES = {"k", "k2", "a", "b", "c", "item_cap"};

    /** BASE 原始特征：名称、类型、值形状、实体域。 */
    private static final String[][] BASES = {
        {"xs", "BIGINT", "SEQUENCE", "USER"}, {"ts", "DOUBLE", "SEQUENCE", "USER"},
        {"tag", "STRING", "SEQUENCE", "USER"}, {"pos", "STRING", "SEQUENCE", "USER"},
        {"names", "STRING", "SEQUENCE", "USER"},
        {"clock", "DOUBLE", "SCALAR", "SCENE"}, {"factor", "BIGINT", "SCALAR", "SCENE"},
        {"factor2", "BIGINT", "SCALAR", "SCENE"},
        {"dx", "DOUBLE", "SCALAR", "SCENE"}, {"dy", "DOUBLE", "SCALAR", "SCENE"},
        {"k", "STRING", "SCALAR", "ITEM"}, {"k2", "STRING", "SCALAR", "ITEM"},
        {"a", "INT", "SEQUENCE", "ITEM"}, {"b", "INT", "SEQUENCE", "ITEM"},
        {"c", "INT", "SEQUENCE", "ITEM"}, {"item_cap", "BIGINT", "SCALAR", "ITEM"}};

    private static final String[] NONE = new String[0];
    private static final String[] K_INPUTS = {"tag", "k", "ts", "clock"};
    private static final String[] A_DATA = {"xs", "tag", "a"};

    static {
        String sliceXs = "slice_by_indices(xs,a)";
        String positionsK2 = "find_indices(pos,k2)";
        String[] aInputs = {"xs", "a"};
        String[] aFactorInputs = {"xs", "a", "factor"};
        String[] bFactorInputs = {"xs", "b", "factor"};
        String[] discreteExpression = {"discrete(max(10,min(" + sliceXs + ",900)),[10,100,500,900])"};
        // 与 bucket_zip 共用同一条分桶链，共享依赖受保护，只有独占的时间差前缀被逐元素规则接走。
        new Output("bucket_k", "BIGINT", "SEQUENCE", "-1", 0, String.format(BUCKET, POSITIONS_TAG),
                new String[] {ELEMENT_WISE}, K_INPUTS, NONE,
                inputs -> timeBuckets(inputs, find(inputs.list("tag"), inputs.string("k"))));
        // 分桶链整体独占；下标 find_indices(pos,k2) 另被交集特征读取，规则允许这种共享。
        new Output("bucket_pos", "BIGINT", "SEQUENCE", "-1", 0, String.format(BUCKET, POSITIONS_POS),
                new String[] {TIME_BUCKET}, new String[] {"pos", "k2", "ts", "clock"}, NONE,
                inputs -> timeBuckets(inputs, find(inputs.list("pos"), inputs.string("k2"))));
        new Output("bucket_zip", "STRING", "SEQUENCE", "\"missing\"", 3,
                "zip_concat(zip_concat(slice_by_indices(tag," + POSITIONS_TAG
                        + "),slice_by_indices(pos," + POSITIONS_TAG + "))," + String.format(BUCKET, POSITIONS_TAG) + ")",
                new String[] {ELEMENT_WISE, ZIP}, new String[] {"tag", "pos", "k", "ts", "clock"}, NONE, inputs -> {
            List<?> tag = inputs.list("tag");
            List<?> pos = inputs.list("pos");
            List<?> ts = inputs.list("ts");
            double clock = inputs.realInput("clock");
            List<Object> result = new ArrayList<Object>();
            for (int position : find(tag, inputs.string("k"))) {
                result.add(tag.get(position) + "#" + pos.get(position) + "#"
                        + timeBucket(real(ts.get(position)), clock));
            }
            return result;
        });
        // 切片 xs[a] 被十几个特征共享，受保护的共享链不会被任何规则接走。
        new Output("delta_a", "BIGINT", "SEQUENCE", "-7", 0,
                "to_bigint(calc_delta_seq(" + sliceXs + ",clock,"
                + "{\"direction\":\"BASE_MINUS_ELEMENT\",\"divisor\":2,\"need_ceil\":1}))",
                NONE, new String[] {"xs", "a", "clock"}, NONE, inputs -> {
            double clock = inputs.realInput("clock");
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                double converted = Math.ceil((clock - real(value)) / 2.0);
                if (converted == 0.0) converted = 0.0;
                result.add(toBigint(Double.valueOf(finite(converted))));
            }
            return result;
        });
        new Output("arith_a", "BIGINT", "SEQUENCE", "-1", 0,
                "to_bigint(mul(add(" + sliceXs + ",1),factor))",
                NONE, aFactorInputs, NONE, inputs -> {
            Long factor = Long.valueOf(inputs.integral("factor"));
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                result.add(toBigint(multiply(add(value, Integer.valueOf(1)), factor)));
            }
            return result;
        });
        // 第二条筛选使用同一条计算链和相同的共享参数，整条链独占，在线时整体逐元素执行。
        new Output("arith_b", "BIGINT", "SEQUENCE", "-1", 0,
                "to_bigint(mul(add(slice_by_indices(xs,b),1),factor))",
                new String[] {ELEMENT_WISE}, bFactorInputs, NONE, inputs -> {
            Long factor = Long.valueOf(inputs.integral("factor"));
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("xs"), inputs.list("b"))) {
                result.add(toBigint(multiply(add(value, Integer.valueOf(1)), factor)));
            }
            return result;
        });
        // ITEM 标量随候选变化，逐元素复用规则必须放弃这条链。
        new Output("arith_cap", "BIGINT", "SEQUENCE", "-1", 0,
                "to_bigint(mul(add(" + sliceXs + ",1),item_cap))",
                NONE, new String[] {"xs", "a", "item_cap"}, NONE, inputs -> {
                    Long cap = Long.valueOf(inputs.integral("item_cap"));
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(toBigint(multiply(add(value, Integer.valueOf(1)), cap)));
                    }
                    return result;
                });
        new Output("sub_a", "BIGINT", "SEQUENCE", "-1", 0,
                "sub(factor," + sliceXs + ")",
                NONE, aFactorInputs, NONE, inputs -> {
                    Long factor = Long.valueOf(inputs.integral("factor"));
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(toBigint(subtract(factor, value)));
                    }
                    return result;
                });
        // 在线逐元素计算表按“请求组 + 非下标输入槽 + 阶段签名”复用。下面三条链分别与 arith_b、
        // bucket_k 的时间差前缀构成只差一项的链对，缓存键漏掉任何一项都会在这里串值。
        // 与 arith_b 阶段签名完全相同（乘数同为 BIGINT），只有共享参数（factor2 对 factor）和
        // 下标来源不同。换成 DOUBLE 的乘数会改变阶段签名，就测不到共享参数这一项了。
        new Output("arith_c", "BIGINT", "SEQUENCE", "-1", 0,
                "to_bigint(mul(add(slice_by_indices(xs,c),1),factor2))",
                new String[] {ELEMENT_WISE}, new String[] {"xs", "c", "factor2"}, NONE, inputs -> {
            Long factor = Long.valueOf(inputs.integral("factor2"));
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("xs"), inputs.list("c"))) {
                result.add(toBigint(multiply(add(value, Integer.valueOf(1)), factor)));
            }
            return result;
        });
        // 与 arith_b 只差下标来源（a∩b 对 b），共享参数完全相同。
        new Output("arith_ab", "BIGINT", "SEQUENCE", "-1", 0,
                "to_bigint(mul(add(slice_by_indices(xs,intersection(a,b)),1),factor))",
                new String[] {ELEMENT_WISE}, new String[] {"xs", "a", "b", "factor"}, NONE, inputs -> {
            Long factor = Long.valueOf(inputs.integral("factor"));
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("xs"),
                    intersection(indices(inputs.list("a")), indices(inputs.list("b"))))) {
                result.add(toBigint(multiply(add(value, Integer.valueOf(1)), factor)));
            }
            return result;
        });
        // 与 bucket_k 的时间差前缀共享同一组槽（ts、clock），只有阶段不同。
        new Output("ts_add", "DOUBLE", "SEQUENCE", "-1.0", 0,
                "add(slice_by_indices(ts,intersection(a,b)),clock)",
                new String[] {ELEMENT_WISE}, new String[] {"ts", "a", "b", "clock"}, NONE, inputs -> {
            Double clock = Double.valueOf(inputs.realInput("clock"));
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("ts"),
                    intersection(indices(inputs.list("a")), indices(inputs.list("b"))))) {
                result.add(add(value, clock));
            }
            return result;
        });
        new Output("extrema_a", "BIGINT", "SEQUENCE", "-1", 0,
                "to_bigint(min(max(" + sliceXs + ",3),factor))",
                NONE, aFactorInputs, NONE, inputs -> {
                    Long factor = Long.valueOf(inputs.integral("factor"));
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(toBigint(extreme(Arrays.asList(extreme(Arrays.asList(value, Integer.valueOf(3)), false),
                                factor), true)));
                    }
                    return result;
                });
        // 声明 DOUBLE 而算出整数载体：特征边界定宽为 Double。
        new Output("min_a_d", "DOUBLE", "SEQUENCE", "-1.0", 0,
                "min(" + sliceXs + ",100)",
                NONE, aInputs, NONE, inputs -> {
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(extreme(Arrays.asList(value, Integer.valueOf(100)), true));
                    }
                    return result;
                });
        new Output("div_a", "DOUBLE", "SEQUENCE", "-1.0", 0,
                "div(" + sliceXs + ",factor)",
                NONE, aFactorInputs, NONE, inputs -> {
                    Long factor = Long.valueOf(inputs.integral("factor"));
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(quotient(value, factor));
                    }
                    return result;
                });
        // div 对零除数返回 0.0，不触发 dft。
        new Output("div_zero", "DOUBLE", "SEQUENCE", "-1.0", 0,
                "div(" + sliceXs + ",0)",
                NONE, aInputs, NONE, inputs -> {
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(quotient(value, Integer.valueOf(0)));
                    }
                    return result;
                });
        new Output("discrete_a", "INT", "SEQUENCE", "-1", 0,
                discreteExpression[0],
                NONE, aInputs, NONE, inputs -> discreteValues(inputs));
        new Output("text_a", "STRING", "SEQUENCE", "\"missing\"", 0,
                "lower(list_concat(" + sliceXs.replace("xs", "tag") + ",names,{\"delimiter\":\"/\"}))",
                new String[] {ELEMENT_WISE}, A_DATA, NONE, inputs -> {
            List<?> names = inputs.list("names");
            if (names.isEmpty() || names.get(0) instanceof Map<?, ?>) throw new Failure();
            String suffix = "/" + String.valueOf(names.get(0));
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("tag"), inputs.list("a"))) {
                if (value instanceof Map<?, ?>) throw new Failure();
                result.add((String.valueOf(value) + suffix).toLowerCase(Locale.ROOT));
            }
            return result;
        });
        new Output("toint_a", "INT", "SEQUENCE", "-1", 0,
                "to_int(div(mul(" + sliceXs + ",3),2))",
                NONE, aInputs, NONE, inputs -> {
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(toInt(quotient(multiply(value, Integer.valueOf(3)), Integer.valueOf(2))));
                    }
                    return result;
                });
        new Output("log_a", "DOUBLE", "SEQUENCE", "-1.0", 0,
                "log_base(" + sliceXs + ",2,1000)",
                NONE, aInputs, NONE, inputs -> {
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                result.add(Double.valueOf(logBase(real(value), 2.0, 1000.0)));
            }
            return result;
        });
        // 具名中间特征被下游读取，融合不能吞掉它的输出边界。
        new Output("named_mid", "BIGINT", "SEQUENCE", "-1", 0,
                "add(" + sliceXs + ",1)",
                NONE, aInputs, NONE, inputs -> {
                    List<Object> result = new ArrayList<Object>();
                    for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
                        result.add(add(value, Integer.valueOf(1)));
                    }
                    return result;
                });
        new Output("twice_named", "BIGINT", "SEQUENCE", "-1", 0,
                "mul(named_mid,2)",
                NONE, NONE, new String[] {"named_mid"}, inputs -> {
            List<Object> result = new ArrayList<Object>();
            for (Object value : inputs.named("named_mid")) {
                result.add(multiply(value, Integer.valueOf(2)));
            }
            return result;
        });
        new Output("group_shared", "STRING", "SEQUENCE", "\"missing\"", 0,
                "group_count_concat(zip_concat(tag,pos))",
                new String[] {GROUP_COUNT_ZIP}, new String[] {"tag", "pos"}, NONE,
                inputs -> groupCount(zip(inputs.list("tag"), inputs.list("pos"), "#"), "#"));
        // 下标 find_indices(tag,k) 被多个特征共享，计数规则只接受独占下标。
        new Output("strength_k", "STRING", "SEQUENCE", "\"missing\"", 0,
                "group_count_concat(slice_by_indices(tag," + POSITIONS_TAG + "),{\"delimiter\":\"#\"})",
                NONE, new String[] {"tag", "k"}, NONE,
                inputs -> groupCount(asStrings(gather(inputs.list("tag"),
                        find(inputs.list("tag"), inputs.string("k")))), "#"));
        new Output("count_k", "INT", "SCALAR", "-1", 0,
                "get_seq_length(" + POSITIONS_TAG + ")",
                NONE, new String[] {"tag", "k"}, NONE,
                inputs -> Collections.singletonList((Object) Integer.valueOf(
                        find(inputs.list("tag"), inputs.string("k")).size())));
        new Output("distinct_pos_k", "INT", "SCALAR", "-1", 0,
                "count_distinct(slice_by_indices(pos," + POSITIONS_TAG + "))",
                NONE, new String[] {"tag", "pos", "k"}, NONE,
                inputs -> Collections.singletonList((Object) Integer.valueOf(
                        new LinkedHashSet<Object>(gather(inputs.list("pos"),
                                find(inputs.list("tag"), inputs.string("k")))).size())));
        // 现网形态的标量链：筛选 → 三列拼接 → 计数 → 分桶 → 对数。显式分隔符的拼接保持普通执行。
        new Output("bucket_log_k", "DOUBLE", "SCALAR", "-9.0", 0,
                "log_base(discrete(get_seq_length(zip_concat(slice_by_indices(tag," + POSITIONS_TAG
                        + "),slice_by_indices(pos," + POSITIONS_TAG
                        + "),calc_delta_seq(slice_by_indices(ts," + POSITIONS_TAG
                        + "),clock),{\"delimiter\":\"|\"})),[-1,0,1,5,10]),2,32)",
                new String[] {ELEMENT_WISE}, new String[] {"tag", "pos", "k", "ts", "clock"}, NONE, inputs -> {
                    List<Integer> positions = find(inputs.list("tag"), inputs.string("k"));
                    double clock = inputs.realInput("clock");
                    List<?> ts = inputs.list("ts");
                    // zip 逐行求值，任一位置的非有限时间都会让整个拼接失败。
                    for (int position : positions) finite(clock - real(ts.get(position)));
                    int count = bucket(Integer.valueOf(positions.size()), new long[] {-1, 0, 1, 5, 10});
                    return Collections.singletonList((Object) Double.valueOf(logBase(count, 2.0, 32.0)));
                });
        // ---- 其余标准融合规则各自对应的形态 ----
        // 独占的等值计数：sequence-frequency。
        new Output("freq_k2", "INT", "SCALAR", "-1", 0,
                "get_seq_length(find_indices(tag,k2))",
                new String[] {FREQUENCY}, new String[] {"tag", "k2"}, NONE,
                inputs -> Collections.singletonList((Object) Integer.valueOf(
                        find(inputs.list("tag"), inputs.string("k2")).size())));
        // 以 1 为上限的独占等值计数：sequence-presence。
        new Output("present_k2", "INT", "SCALAR", "-1", 0,
                "min(get_seq_length(find_indices(names,k2)),1)",
                new String[] {PRESENCE}, new String[] {"names", "k2"}, NONE,
                inputs -> Collections.singletonList((Object) Integer.valueOf(Math.min(
                        find(inputs.list("names"), inputs.string("k2")).size(), 1))));
        // 按匹配下标取另一条共享序列的首项：sequence-first-match。未命中时切片为空，first_element 失败。
        new Output("first_xs", "BIGINT", "SCALAR", "-1", 0,
                "first_element(slice_by_indices(xs,find_indices(names,k)))",
                new String[] {FIRST_MATCH}, new String[] {"xs", "names", "k"}, NONE, inputs -> {
            List<Integer> positions = find(inputs.list("names"), inputs.string("k"));
            if (positions.isEmpty()) throw new Failure();
            return Collections.singletonList(gather(inputs.list("xs"), positions.subList(0, 1)).get(0));
        });
        // 有序交集及其独占计数：position-intersection、position-intersection-count。参数顺序不同，是两个节点。
        new Output("inter_k", "INT", "SEQUENCE", "-1", 0,
                "intersection(" + POSITIONS_TAG + "," + positionsK2 + ")",
                new String[] {INTERSECTION}, new String[] {"tag", "k", "pos", "k2"}, NONE, inputs -> {
            List<Object> result = new ArrayList<Object>();
            for (Integer position : intersection(find(inputs.list("tag"), inputs.string("k")),
                    find(inputs.list("pos"), inputs.string("k2")))) {
                result.add(position);
            }
            return result;
        });
        new Output("inter_count", "INT", "SCALAR", "-1", 0,
                "get_seq_length(intersection(" + positionsK2 + "," + POSITIONS_TAG + "))",
                new String[] {INTERSECTION_COUNT}, new String[] {"pos", "k2", "tag", "k"}, NONE,
                inputs -> Collections.singletonList((Object) Integer.valueOf(intersection(
                        find(inputs.list("pos"), inputs.string("k2")),
                        find(inputs.list("tag"), inputs.string("k"))).size())));
        // 独占切片加时间差：序列参数逐元素变化的链优先由逐元素规则整体接走。
        new Output("delta_first", "DOUBLE", "SEQUENCE", "-1.0", 0,
                "calc_delta_seq(slice_by_indices(ts,a),first_element(ts),"
                        + "{\"direction\":\"ELEMENT_MINUS_BASE\",\"divisor\":4,\"need_ceil\":1})",
                new String[] {ELEMENT_WISE}, new String[] {"ts", "a"}, NONE, inputs -> {
            List<?> ts = inputs.list("ts");
            if (ts.isEmpty()) throw new Failure();
            double base = real(ts.get(0));
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(ts, inputs.list("a"))) {
                double converted = Math.ceil((real(value) - base) / 4.0);
                if (converted == 0.0) converted = 0.0;
                result.add(Double.valueOf(finite(converted)));
            }
            return result;
        });
        // 基准值是随候选变化的 ITEM 标量，逐元素规则放弃这条链，由 slice-delta 接手独占切片。
        new Output("delta_cap", "DOUBLE", "SEQUENCE", "-1.0", 0,
                "calc_delta_seq(slice_by_indices(ts,b),item_cap,"
                        + "{\"direction\":\"BASE_MINUS_ELEMENT\",\"divisor\":2,\"need_ceil\":1})",
                new String[] {SLICE_DELTA}, new String[] {"ts", "b", "item_cap"}, NONE, inputs -> {
            double base = inputs.integral("item_cap");
            List<Object> result = new ArrayList<Object>();
            for (Object value : gather(inputs.list("ts"), inputs.list("b"))) {
                double converted = Math.ceil((base - real(value)) / 2.0);
                if (converted == 0.0) converted = 0.0;
                result.add(Double.valueOf(finite(converted)));
            }
            return result;
        });
        // 与 discrete_a 同一表达式、声明为 BIGINT：INT 结果在特征边界定宽为 Long。
        new Output("discrete_big", "BIGINT", "SEQUENCE", "-1", 0,
                discreteExpression[0], NONE, aInputs, NONE, inputs -> discreteValues(inputs));
        new Output("dec_add", "DOUBLE", "SCALAR", "-1.0", 0, "add(dx,dy)",
                NONE, new String[] {"dx", "dy"}, NONE,
                inputs -> Collections.singletonList((Object) add(inputs.scalar("dx"), inputs.scalar("dy"))));
        new Output("dec_sub", "DOUBLE", "SCALAR", "-1.0", 0, "sub(dx,dy)",
                NONE, new String[] {"dx", "dy"}, NONE,
                inputs -> Collections.singletonList((Object) subtract(inputs.scalar("dx"), inputs.scalar("dy"))));
        new Output("dec_mul", "DOUBLE", "SCALAR", "-1.0", 0, "mul(dx,dy)",
                NONE, new String[] {"dx", "dy"}, NONE,
                inputs -> Collections.singletonList((Object) multiply(inputs.scalar("dx"), inputs.scalar("dy"))));
        new Output("dec_div", "DOUBLE", "SCALAR", "-1.0", 0, "div(dx,dy)",
                NONE, new String[] {"dx", "dy"}, NONE,
                inputs -> Collections.singletonList(quotient(inputs.scalar("dx"), inputs.scalar("dy"))));
        new Output("dec_min", "DOUBLE", "SCALAR", "-1.0", 0, "min(dx,dy)",
                NONE, new String[] {"dx", "dy"}, NONE,
                inputs -> Collections.singletonList(extreme(Arrays.asList(inputs.scalar("dx"), inputs.scalar("dy")), true)));
        new Output("dec_max", "DOUBLE", "SCALAR", "-1.0", 0, "max(dx,dy)",
                NONE, new String[] {"dx", "dy"}, NONE,
                inputs -> Collections.singletonList(extreme(Arrays.asList(inputs.scalar("dx"), inputs.scalar("dy")), false)));
    }

    private static List<Object> discreteValues(Inputs inputs) {
        List<Object> result = new ArrayList<Object>();
        for (Object value : gather(inputs.list("xs"), inputs.list("a"))) {
            result.add(bucket(extreme(Arrays.asList(extreme(Arrays.asList(value, Integer.valueOf(10)), false),
                    Integer.valueOf(900)), true), new long[] {10, 100, 500, 900}));
        }
        return result;
    }

    /** 具名特征按定义顺序先于消费者登记。 */
    private static Output output(String name) {
        Output output = BY_NAME.get(name);
        if (output == null) throw new IllegalStateException("Unknown output " + name);
        return output;
    }

    static boolean isItemBase(String name) {
        return Arrays.asList(ITEM_BASES).contains(name);
    }

    /** 全部 ITEM 域 BASE，按声明顺序。列式请求为它们各建一列。 */
    static String[] itemBases() {
        return ITEM_BASES.clone();
    }

    static List<Output> outputs() {
        return Collections.unmodifiableList(OUTPUTS);
    }

    /** 完整的特征集配置：BASE 原始特征加目录中的 DERIVED 输出。 */
    static String config() {
        StringBuilder json = new StringBuilder("{\"feature_set_name\":\"e2e-regression\",\"version\":\"1\",\"features\":[");
        for (String[] base : BASES) {
            json.append("{\"name\":\"").append(base[0]).append("\",\"definition_type\":\"BASE\",\"type\":\"")
                    .append(base[1]).append("\",\"value_shape\":\"").append(base[2])
                    .append("\",\"entity_scopes\":[\"").append(base[3]).append("\"]},");
        }
        for (String derived : DERIVED_JSON) json.append(derived).append(',');
        json.setLength(json.length() - 1);
        return json.append("]}").toString();
    }

    // ---------------------------------------------------------------- 输入

    /** 两个请求组，共享输入不同，用于核对组间隔离。所有候选的输入完整。 */
    static List<Group> completeGroups() {
        List<Group> groups = new ArrayList<Group>();
        Group first = new Group("alpha");
        first.shared.put("xs", longs(3, -1, 0, 7, 7, Long.MAX_VALUE - 5, 5, 2));
        // 非有限和超出基准的时间放在键 B 的位置上，键 A 的 4 次命中保持合法。
        first.shared.put("ts", doubles(10.0, Double.NaN, 12.5, 7.0, -3.0, 1.0E300, 40.0, 63.5));
        first.shared.put("tag", strings("A", "B", "A", "C", "A", "B", "A", "C"));
        first.shared.put("pos", strings("x", "x", "y", "y", "x", "z", "z", "z"));
        // 第二个元素起供 first_xs（等于 k）和 present_k2（等于 k2）命中：只有精确相等的元素才算命中。
        first.shared.put("names", strings("AbC", "A", "x", "ignored"));
        first.shared.put("clock", Double.valueOf(100.0));
        first.shared.put("factor", Long.valueOf(6));
        first.shared.put("factor2", Long.valueOf(7));
        first.shared.put("dx", Double.valueOf(0.1));
        first.shared.put("dy", Double.valueOf(0.2));
        first.rows.addAll(completeRows(20261217L));

        Group second = new Group("beta");
        second.shared.put("xs", longs(2, 4, 4, 9, 100, 500, 900, 1000));
        // 与基准 128 的时间差依次为 0、3、7、15、28、126.5、95、57.5：加 1 后恰好跨过 2 的幂，
        // 融合的时间分桶内核如果漏掉常数、取错底数或改动截断，分桶结果都会变。
        second.shared.put("ts", doubles(128.0, 125.0, 121.0, 113.0, 100.0, 1.5, 33.0, 70.5));
        second.shared.put("tag", strings("C", "A", "C", "B", "B", "A", "B", "A"));
        second.shared.put("pos", strings("y", "z", "y", "x", "z", "x", "y", "z"));
        second.shared.put("names", strings("XyZ", "C", "A", "x"));
        // 基准时间大于全部时间，时间分桶在三个键上都有实值。
        second.shared.put("clock", Double.valueOf(128.0));
        second.shared.put("factor", Long.valueOf(-3));
        second.shared.put("factor2", Long.valueOf(-5));
        second.shared.put("dx", Double.valueOf(-1.5));
        second.shared.put("dy", Double.valueOf(0.75));
        second.rows.addAll(completeRows(20261218L));
        groups.add(first);
        groups.add(second);
        return groups;
    }

    /**
     * 输入完整的候选：手写边界行覆盖零命中、空下标、重复下标、越界下标、负数对数真数、非有限时间、
     * 整型溢出和零乘数，其余由固定种子的随机行补充。
     */
    private static List<Row> completeRows(long seed) {
        List<Row> rows = new ArrayList<Row>();
        rows.add(row("A", "x", integers(2, 0, 2), integers(2, 1, 2), integers(0, 3), 5));
        // 零命中且下标为空：k2 也不命中。
        rows.add(row("Z", "zz", integers(), integers(), integers(), 100000));
        // 键 B 的两个位置上时间非有限或超出基准。
        rows.add(row("B", "y", integers(3, 3, 4), integers(0, 5), integers(4, 5), 100000));
        rows.add(row("C", "z", integers(5), integers(7, 1), integers(1, 7, 5, 3), 100000));
        rows.add(row("A", "x", integers(1, 0), integers(2), integers(0, 0, 7), 7));
        rows.add(row("A", "y", integers(7), integers(5, 5), integers(7, 5), 0));
        rows.add(row("B", "z", integers(6, 7, 5, 5), integers(6), integers(3, 6), 1));
        rows.add(row("C", "x", integers(0, 1, 2, 3, 4, 5, 6, 7), integers(0, 1, 2, 3, 4, 5, 6, 7),
                integers(5, 5, 5), 1000000));
        // 下标 8 越界：所有读取 xs[a] 的算子失败。
        rows.add(row("A", "y", integers(8), integers(), integers(), 3));
        rows.add(row("B", "x", integers(-1), integers(1), integers(-1, 2), 3));
        // 第一个下标越界，其后还有合法下标：整行仍按失败处理。
        rows.add(row("C", "z", integers(3, 8), integers(2, 2), integers(2, 3, 8), 3));
        Random random = new Random(seed);
        String[] keys = {"A", "B", "C", "Z", "A "};
        String[] keys2 = {"x", "y", "z"};
        for (int index = 0; index < 16; index++) {
            rows.add(row(keys[random.nextInt(keys.length)], keys2[random.nextInt(keys2.length)],
                    randomIndices(random), randomIndices(random), randomIndices(random), random.nextInt(9) - 2));
        }
        return rows;
    }

    private static Row row(String key, String key2, List<Integer> a, List<Integer> b, List<Integer> c, long cap) {
        return new Row("k", key, "k2", key2, "a", a, "b", b, "c", c, "item_cap", Long.valueOf(cap));
    }

    private static List<Integer> randomIndices(Random random) {
        int length = random.nextInt(7);
        List<Integer> values = new ArrayList<Integer>();
        for (int index = 0; index < length; index++) values.add(Integer.valueOf(random.nextInt(8)));
        return values;
    }

    /** 带 ITEM 缺失单元的候选，只在 propagateMissingInputs(true) 下合法。第 2 行只缺 a，供默认策略的报错锚点使用。 */
    static List<Row> missingRows() {
        List<Row> rows = new ArrayList<Row>();
        rows.add(new Row("a", integers(0), "b", integers(1), "c", integers(1), "item_cap", Long.valueOf(4)));
        rows.add(new Row("k", "A", "k2", "x", "b", integers(1), "c", integers(1), "item_cap", Long.valueOf(4)));
        rows.add(new Row("k", "A", "k2", "x", "a", integers(0), "b", integers(1), "c", integers(0)));
        rows.add(new Row("k", "B", "a", integers(4, 4), "item_cap", Long.valueOf(4)));
        rows.add(new Row("k", "C", "a", integers(0, 1), "b", integers(1), "c", integers(0),
                "item_cap", Long.valueOf(3)));
        rows.add(new Row());
        return rows;
    }

    // ---------------------------------------------------------------- 参考求值

    /**
     * 按目录顺序求值。每个特征的边界值供下游使用：算子失败换成自己的 dft；默认策略下空序列也换成
     * dft；propagateMissingInputs(true) 下空序列保留，缺失的 BASE 沿具名输出传播并让下游使用各自的 dft。
     */
    static Map<String, List<Object>> evaluate(Group group, Row row, boolean propagate) {
        Map<String, List<Object>> boundary = new LinkedHashMap<String, List<Object>>();
        Map<String, Boolean> tainted = new LinkedHashMap<String, Boolean>();
        Map<String, List<Object>> values = new LinkedHashMap<String, List<Object>>();
        for (Output output : OUTPUTS) {
            Inputs inputs = new Inputs(group.shared, row.item, boundary);
            boolean missing = false;
            if (propagate) {
                for (String base : output.baseInputs) missing |= inputs.missing(base);
                for (String named : output.namedInputs) missing |= tainted.get(named);
            }
            List<Object> raw = null;
            if (!missing) {
                try {
                    raw = output.reference.eval(inputs);
                } catch (Failure expected) {
                    raw = null;
                }
            }
            boolean useDefault = raw == null || (raw.isEmpty() && !propagate);
            List<Object> value = output.normalize(useDefault ? output.defaults() : raw);
            tainted.put(output.name, Boolean.valueOf(missing));
            boundary.put(output.name, value);
            values.put(output.name, value);
        }
        return values;
    }

    /** 某个特征是否依赖 ITEM 输入；在线结果按它区分共享值和候选值。 */
    static boolean candidateLevel(String feature) {
        return output(feature).candidateLevel;
    }

    /**
     * 声明为 BIGINT / DOUBLE 的序列输出。在线行式和列式入口按候选逐个求值，这类输出的整数载体目前
     * 不在特征边界定宽（min_a_d 输出 Long，discrete_big 输出 Integer），与在线分组批和离线入口
     * （Double / Long）不同。对拍时只比较它们的整数值，不把任一载体固定成期望。
     */
    static boolean hasUnwidenedSequenceCarrier(String feature) {
        Output output = output(feature);
        return "SEQUENCE".equals(output.shape)
                && ("BIGINT".equals(output.type) || "DOUBLE".equals(output.type));
    }

    private static final class Inputs {
        private final Map<String, Object> shared;
        private final Map<String, Object> item;
        private final Map<String, List<Object>> boundary;

        Inputs(Map<String, Object> shared, Map<String, Object> item, Map<String, List<Object>> boundary) {
            this.shared = shared;
            this.item = item;
            this.boundary = boundary;
        }

        boolean missing(String name) {
            return !item.containsKey(name) && !shared.containsKey(name);
        }

        Object scalar(String name) {
            return missing(name) ? null : item.containsKey(name) ? item.get(name) : shared.get(name);
        }

        List<?> list(String name) {
            Object value = scalar(name);
            if (!(value instanceof List)) throw new Failure();
            return (List<?>) value;
        }

        String string(String name) {
            Object value = scalar(name);
            if (!(value instanceof String)) throw new Failure();
            return (String) value;
        }

        long integral(String name) {
            Object value = scalar(name);
            if (!(value instanceof Integer) && !(value instanceof Long)) throw new Failure();
            return ((Number) value).longValue();
        }

        double realInput(String name) {
            return real(scalar(name));
        }

        List<Object> named(String name) {
            List<Object> value = boundary.get(name);
            if (value == null) throw new IllegalStateException("Named feature not evaluated: " + name);
            return value;
        }
    }

    // ---------------------------------------------------------------- 算子语义

    private static double real(Object value) {
        if (value instanceof Double) return finite(((Double) value).doubleValue());
        if (value instanceof Integer || value instanceof Long) return ((Number) value).doubleValue();
        throw new Failure();
    }

    private static double finite(double value) {
        if (!Double.isFinite(value)) throw new Failure();
        return value;
    }

    private static List<Integer> find(List<?> sequence, Object key) {
        if (key == null) throw new Failure();
        List<Integer> positions = new ArrayList<Integer>();
        for (int index = 0; index < sequence.size(); index++) {
            if (sequence.get(index).equals(key)) positions.add(Integer.valueOf(index));
        }
        return positions;
    }

    private static List<Object> gather(List<?> sequence, List<?> indices) {
        List<Object> values = new ArrayList<Object>(indices.size());
        for (Object raw : indices) {
            if (!(raw instanceof Integer)) throw new Failure();
            int index = ((Integer) raw).intValue();
            if (index < 0 || index >= sequence.size()) throw new Failure();
            values.add(sequence.get(index));
        }
        return values;
    }

    /** 有序交集：保留左侧首次出现的顺序与元素，每个元素只输出一次。 */
    private static List<Integer> intersection(List<Integer> left, List<Integer> right) {
        List<Integer> result = new ArrayList<Integer>();
        for (Integer position : left) {
            if (right.contains(position) && !result.contains(position)) result.add(position);
        }
        return result;
    }

    private static List<Integer> indices(List<?> values) {
        List<Integer> result = new ArrayList<Integer>(values.size());
        for (Object value : values) {
            if (!(value instanceof Integer)) throw new Failure();
            result.add((Integer) value);
        }
        return result;
    }

    private static List<String> asStrings(List<?> values) {
        List<String> result = new ArrayList<String>();
        for (Object value : values) {
            if (value instanceof Map<?, ?>) throw new Failure();
            result.add(String.valueOf(value));
        }
        return result;
    }

    private static long timeBucket(double time, double clock) {
        // calc_delta_seq 默认方向和除数，再加常数 1，取以 2 为底、上限 1000 的对数后向零截断。
        double adjusted = ((Number) add(Double.valueOf(finite(clock - time)), Integer.valueOf(1))).doubleValue();
        return toBigint(Double.valueOf(logBase(adjusted, 2.0, 1000.0))).longValue();
    }

    private static List<Object> timeBuckets(Inputs inputs, List<Integer> positions) {
        List<?> ts = inputs.list("ts");
        double clock = inputs.realInput("clock");
        List<Object> result = new ArrayList<Object>(positions.size());
        for (int position : positions) {
            result.add(Long.valueOf(timeBucket(real(ts.get(position)), clock)));
        }
        return result;
    }

    private static boolean integralCarrier(Object value) {
        return value instanceof Integer || value instanceof Long;
    }

    private static BigDecimal operand(Object value) {
        if (integralCarrier(value)) return BigDecimal.valueOf(((Number) value).longValue());
        if (value instanceof Double) return BigDecimal.valueOf(finite(((Double) value).doubleValue()));
        throw new Failure();
    }

    private static Number carrier(BigDecimal result, Object left, Object right) {
        if (integralCarrier(left) && integralCarrier(right)) {
            try {
                return Long.valueOf(result.longValueExact());
            } catch (ArithmeticException overflow) {
                throw new Failure();
            }
        }
        return Double.valueOf(finite(result.doubleValue()));
    }

    /** 两侧都是整型载体时先走精确 long 运算，溢出再落到精确十进制路径。 */
    private static Number add(Object left, Object right) {
        if (integralCarrier(left) && integralCarrier(right)) {
            try {
                return Long.valueOf(Math.addExact(((Number) left).longValue(), ((Number) right).longValue()));
            } catch (ArithmeticException overflow) {
                // 与引擎一致：继续按精确十进制求和，仍超出 long 则失败。
            }
        }
        return carrier(operand(left).add(operand(right)), left, right);
    }

    private static Number multiply(Object left, Object right) {
        if (integralCarrier(left) && integralCarrier(right)) {
            try {
                return Long.valueOf(Math.multiplyExact(((Number) left).longValue(), ((Number) right).longValue()));
            } catch (ArithmeticException overflow) {
                // 同上。
            }
        }
        return carrier(operand(left).multiply(operand(right)), left, right);
    }

    private static Number subtract(Object left, Object right) {
        return carrier(operand(left).subtract(operand(right)), left, right);
    }

    /** 精确十进制比较，相等时保留靠前的参数及其载体。 */
    private static Number extreme(List<Object> values, boolean minimum) {
        Number winner = null;
        BigDecimal extreme = null;
        for (Object value : values) {
            BigDecimal decimal = operand(value);
            if (extreme == null || (minimum ? decimal.compareTo(extreme) < 0 : decimal.compareTo(extreme) > 0)) {
                extreme = decimal;
                winner = (Number) value;
            }
        }
        return winner;
    }

    /** 除数为零返回 0.0；其余按 DECIMAL64 求商，超出 Double 范围视为溢出。 */
    private static Double quotient(Object dividend, Object divisor) {
        BigDecimal numerator = operand(dividend);
        BigDecimal denominator = operand(divisor);
        if (denominator.signum() == 0) return Double.valueOf(0.0);
        return Double.valueOf(finite(numerator.divide(denominator, MathContext.DECIMAL64).doubleValue()));
    }

    private static double logBase(double value, double base, double upper) {
        if (base <= 0.0 || base == 1.0 || value <= 0.0 || upper <= 0.0) throw new Failure();
        return Math.log(Math.min(value, upper)) / Math.log(base);
    }

    private static Long toBigint(Object value) {
        if (integralCarrier(value)) return Long.valueOf(((Number) value).longValue());
        if (value instanceof Double) {
            double number = finite(((Double) value).doubleValue());
            if (Math.abs(number) < 0x1.0p53) return Long.valueOf((long) number);
            try {
                return Long.valueOf(BigDecimal.valueOf(number).setScale(0, RoundingMode.DOWN).longValueExact());
            } catch (ArithmeticException overflow) {
                throw new Failure();
            }
        }
        throw new Failure();
    }

    private static Integer toInt(Object value) {
        long integer = toBigint(value).longValue();
        if (integer < Integer.MIN_VALUE || integer > Integer.MAX_VALUE) throw new Failure();
        return Integer.valueOf((int) integer);
    }

    /** 分桶序号：value 不小于的边界各计一次。 */
    private static Integer bucket(Object value, long[] boundaries) {
        BigDecimal number = operand(value);
        int result = 0;
        for (long boundary : boundaries) {
            if (number.compareTo(BigDecimal.valueOf(boundary)) >= 0) result++;
        }
        return Integer.valueOf(result);
    }

    /** 等长逐位置拼接；事件元素不被支持。 */
    private static List<String> zip(List<?> left, List<?> right, String delimiter) {
        if (left.size() != right.size()) throw new Failure();
        List<String> joined = new ArrayList<String>(left.size());
        for (int index = 0; index < left.size(); index++) {
            if (left.get(index) instanceof Map<?, ?> || right.get(index) instanceof Map<?, ?>) throw new Failure();
            joined.add(left.get(index) + delimiter + right.get(index));
        }
        return joined;
    }

    /** 按首次出现顺序输出 value + 分隔符 + 次数。 */
    private static List<Object> groupCount(List<String> values, String delimiter) {
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (String value : values) counts.put(value, Integer.valueOf(counts.containsKey(value)
                ? counts.get(value).intValue() + 1 : 1));
        List<Object> result = new ArrayList<Object>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            result.add(entry.getKey() + delimiter + entry.getValue());
        }
        return result;
    }

    // ---------------------------------------------------------------- 小工具

    private static List<Object> longs(long... values) {
        List<Object> result = new ArrayList<Object>(values.length);
        for (long value : values) result.add(Long.valueOf(value));
        return result;
    }

    private static List<Object> doubles(double... values) {
        List<Object> result = new ArrayList<Object>(values.length);
        for (double value : values) result.add(Double.valueOf(value));
        return result;
    }

    private static List<Object> strings(String... values) {
        return new ArrayList<Object>(Arrays.asList((Object[]) values));
    }

    private static List<Integer> integers(int... values) {
        List<Integer> result = new ArrayList<Integer>(values.length);
        for (int value : values) result.add(Integer.valueOf(value));
        return result;
    }
}
