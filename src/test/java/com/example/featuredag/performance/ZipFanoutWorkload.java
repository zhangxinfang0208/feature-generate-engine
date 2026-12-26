package com.example.featuredag.performance;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.GenerateResult;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineGenerateRequest;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Vary matches per candidate, named outputs and distinct zip expressions independently. */
public final class ZipFanoutWorkload implements Supplier<Object> {
    private static final int HISTORY = 365;
    private static final int ITEMS = 200;
    private static final long NOW = 1795900000L;
    private static final int[] MIXED = {0, 1, 16, 64};
    private static final String IDX = "find_indices(tags,to_bigint(item_tag))";
    private final OnlineGenerateRequest[] requests = new OnlineGenerateRequest[4];
    private final FeatureDagEngine engine;
    private final int hits;
    private final int outputs;
    private final int distinct;
    private final boolean missing;
    private final boolean ceil;
    private final boolean grouped;
    private int cursor;

    /** -1 selects a balanced 0/1/16/64 mix. Missing rows omit the key entirely. */
    public ZipFanoutWorkload(int hits, int outputs, int distinct, boolean missing, boolean ceil)
            throws Exception {
        this(hits, outputs, distinct, missing, ceil, Boolean.getBoolean("zip.fusion"));
    }

    public ZipFanoutWorkload(int hits, int outputs, int distinct, boolean missing, boolean ceil,
                             boolean fusion) throws Exception {
        this(hits, outputs, distinct, missing, ceil, fusion, false);
    }

    /** Timed and diagnostic JVMs must construct exactly the same input order. */
    public static ZipFanoutWorkload fromRow(String[] row) throws Exception {
        return new ZipFanoutWorkload(Integer.parseInt(row[1]), Integer.parseInt(row[2]),
                Integer.parseInt(row[3]), "1".equals(row[4]), "1".equals(row[5]),
                Boolean.getBoolean("zip.fusion"), row.length > 10 && "1".equals(row[10]));
    }

    private ZipFanoutWorkload(int hits, int outputs, int distinct, boolean missing, boolean ceil,
                              boolean fusion, boolean grouped) throws Exception {
        this.grouped = grouped;
        if (hits < -1 || hits > HISTORY || distinct <= 0 || distinct > outputs) {
            throw new IllegalArgumentException("Bad hit count or fanout");
        }
        this.hits = hits;
        this.outputs = outputs;
        this.distinct = distinct;
        this.missing = missing;
        this.ceil = ceil;
        Set<String> targets = new LinkedHashSet<String>();
        String config = config(targets);
        InitOptions.Builder options = InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true)
                .fusionEnabled(fusion).targetFeatures(targets);
        // 同一份压测代码也会在尚无该开关的旧版引擎上运行。只在初始化时探测一次。
        try {
            InitOptions.Builder.class.getMethod("standalonePositionReuseEnabled", boolean.class)
                    .invoke(options, true);
        } catch (NoSuchMethodException legacy) {
            // 旧版使用其原生执行路径。
        }
        engine = FeatureDagEngine.init(config, options.build());
        // Verify the actual rewrite outside the timed request, including in the timing JVM.
        String plan = engine.describePhysicalPlan();
        int zipNodes = 0;
        for (String line : plan.split("\n")) {
            if (line.contains("rewriteRuleId=sequence-zip")) zipNodes++;
        }
        if (zipNodes != (fusion ? distinct : 0)) {
            throw new AssertionError("Unexpected number of fused zip nodes: " + zipNodes + "\n" + plan);
        }
        for (int seed = 0; seed < requests.length; seed++) requests[seed] = input(seed);
    }

    private static Map<String, Object> base(String name, String type, String shape, String scope) {
        Map<String, Object> f = new LinkedHashMap<String, Object>();
        f.put("definition_type", "BASE");
        f.put("name", name);
        f.put("type", type);
        f.put("value_shape", shape);
        f.put("entity_scopes", Collections.singletonList(scope));
        return f;
    }

    private String config(Set<String> targets) throws Exception {
        List<Map<String, Object>> fields = new ArrayList<Map<String, Object>>();
        fields.add(base("tags", "BIGINT", "SEQUENCE", "USER"));
        fields.add(base("times", "DOUBLE", "SEQUENCE", "USER"));
        fields.add(base("now_ms", "BIGINT", "SCALAR", "SCENE"));
        fields.add(base("item_tag", "STRING", "SCALAR", "ITEM"));
        for (int k = 0; k < distinct; k++) fields.add(base("ids" + k, "DOUBLE", "SEQUENCE", "USER"));
        // Every chain reuses the same positions, tag slice and time deltas. Only the
        // creative ID source differs. Repeated source IDs intentionally test DAG sharing.
        String delta = "calc_delta_seq(slice_by_indices(times," + IDX + "),div(now_ms,1000),"
                + "{\"divisor\":3600,\"need_ceil\":" + (ceil ? 1 : 0) + "})";
        for (int k = 0; k < outputs; k++) {
            String ids = "to_bigint(slice_by_indices(ids" + (k % distinct) + "," + IDX + "))";
            String prefix = "zip_concat(" + ids + ",slice_by_indices(tags," + IDX + "))";
            Map<String, Object> f = new LinkedHashMap<String, Object>();
            f.put("definition_type", "DERIVED");
            f.put("name", "out" + k);
            f.put("type", "STRING");
            f.put("value_shape", "SEQUENCE");
            f.put("expression", "zip_concat(" + prefix + "," + delta + ")");
            f.put("dft", "fallback");
            f.put("output_policy", "OUTPUT");
            fields.add(f);
            targets.add("out" + k);
        }
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("feature_set_name", "zip_fanout");
        root.put("version", "1");
        root.put("features", fields);
        return new ObjectMapper().writeValueAsString(root);
    }

    private int keys() {
        return hits == -1 ? MIXED.length : hits == 0 ? 4 : Math.min(4, HISTORY / hits);
    }

    private int matches(int key) {
        return hits == -1 ? MIXED[key] : hits;
    }

    private OnlineGenerateRequest input(int seed) {
        List<Long> tags = new ArrayList<Long>();
        List<Double> times = new ArrayList<Double>();
        for (int key = 0; key < keys(); key++) {
            for (int j = 0; j < matches(key); j++) tags.add((long) key);
        }
        while (tags.size() < HISTORY) tags.add(1000L + tags.size());
        // Deterministic permutation. Matches are scattered, not a contiguous prefix.
        Collections.shuffle(tags, new java.util.Random(7253L + seed));
        for (int j = 0; j < HISTORY; j++) times.add((double) (NOW - 901L * j - seed - 1));
        Map<String, List<?>> shared = new HashMap<String, List<?>>();
        shared.put("tags", tags);
        shared.put("times", times);
        shared.put("now_ms", Collections.singletonList(NOW * 1000));
        for (int k = 0; k < distinct; k++) {
            List<Double> ids = new ArrayList<Double>();
            for (int j = 0; j < HISTORY; j++) ids.add(8000000000.75 + k * 100000 + seed * HISTORY + j);
            shared.put("ids" + k, ids);
        }
        List<Map<String, List<?>>> items = new ArrayList<Map<String, List<?>>>();
        // When three keys fit, 200 is not divisible by six. Alternate single
        // rows in that case so the missing half still contains exactly 100 rows.
        int group = ITEMS % (2 * keys()) == 0 ? keys() : 1;
        for (int row = 0; row < ITEMS; row++) {
            Map<String, List<?>> item = new HashMap<String, List<?>>();
            int key = (row + seed) % keys();
            if (!missing || ((row / group + seed) & 1) == 0) {
                item.put("item_tag", Collections.singletonList(Integer.toString(key)));
            }
            items.add(item);
        }
        if (grouped) {
            // Only permute the rows. Match counts, missing cells and per-key frequencies stay fixed.
            items.sort(java.util.Comparator.comparing(item -> String.valueOf(item.get("item_tag"))));
        }
        return OnlineGenerateRequest.borrowed("zip-" + seed, shared, items);
    }

    /** Independent oracle from raw input, checked for every candidate and output. */
    public long verify(int seed) {
        OnlineGenerateRequest input = requests[seed];
        Map<String, List<?>> raw = input.sharedValues();
        List<?> tags = raw.get("tags");
        List<?> times = raw.get("times");
        GenerateResult result = engine.generate(input);
        List<Map<String, List<?>>> rows = result.candidateFeatureValues();
        if (rows.size() != ITEMS) throw new AssertionError("Wrong candidate count");
        long positions = 0;
        Map<Integer, List<String>> oracle = new HashMap<Integer, List<String>>();
        for (int row = 0; row < ITEMS; row++) {
            Map<String, List<?>> actual = rows.get(row);
            if (actual.size() != outputs) throw new AssertionError("Wrong output count");
            List<?> lookup = input.candidates().get(row).get("item_tag");
            int key = lookup == null ? -1 : Integer.parseInt((String) lookup.get(0));
            for (int f = 0; f < outputs; f++) {
                int source = f % distinct;
                int code = key * distinct + source;
                List<String> want = oracle.get(code);
                if (want == null) {
                    want = new ArrayList<String>();
                    if (key == -1) {
                        want.add("fallback");
                    } else {
                        List<?> ids = raw.get("ids" + source);
                        for (int j = 0; j < tags.size(); j++) {
                            if (((Number) tags.get(j)).intValue() != key) continue;
                            double hours = (NOW - (Double) times.get(j)) / 3600.0;
                            want.add(((Double) ids.get(j)).longValue() + "#" + key + "#"
                                    + Double.toString(ceil ? Math.ceil(hours) : hours));
                        }
                        if (want.size() != matches(key)) throw new AssertionError("Bad input selectivity");
                    }
                    oracle.put(code, want);
                }
                if (!want.equals(actual.get("out" + f))) {
                    throw new AssertionError("Output mismatch, seed " + seed + ", row " + row + ", out" + f);
                }
                if (key != -1) positions += want.size();
            }
        }
        return positions;
    }

    public Object get() {
        return engine.generate(requests[cursor++ & 3]);
    }
}
