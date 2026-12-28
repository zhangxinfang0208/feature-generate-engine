package com.example.featuredag.api;

import com.example.featuredag.definition.EntityScope;
import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.operator.OperatorDefinition;
import com.example.featuredag.physical.ExecutionEnvironment;
import com.example.featuredag.runtime.ObservabilityOptions;
import com.example.featuredag.runtime.RuntimeObservabilityController;
import com.example.featuredag.runtime.RuntimeObserver;
import com.example.featuredag.runtime.RuntimeTraceObserver;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class InitOptions {
    private final boolean propagateMissingInputs;
    private final boolean fusionEnabled;
    private final boolean standalonePositionReuseEnabled;
    private final boolean onlineSequenceFusion;
    private final ExecutionEnvironment environment;
    private final String planId;
    private final Set<String> targetFeatures;
    private final Map<String, Set<EntityScope>> rawFeatureScopes;
    private final Set<EntityScope> defaultRawFeatureScopes;
    private final RuntimeObservabilityController observabilityController;
    private final RuntimeObserver runtimeObserver;
    private final RuntimeTraceObserver runtimeTraceObserver;
    private final List<OperatorDefinition> operatorExtensions;
    private final List<FusionExtension> fusionExtensions;
    private final List<FusionExtension> resolvedFusionExtensions;

    private InitOptions(Builder builder) {
        this.propagateMissingInputs = builder.propagateMissingInputs;
        this.standalonePositionReuseEnabled = builder.standalonePositionReuseEnabled;
        this.onlineSequenceFusion = builder.onlineSequenceFusion;
        this.environment = Objects.requireNonNull(builder.environment, "environment");
        this.planId = blankToNull(builder.planId);
        this.targetFeatures = Collections.unmodifiableSet(
                new LinkedHashSet<>(builder.targetFeatures));
        Map<String, Set<EntityScope>> scopes = new LinkedHashMap<>();
        for (Map.Entry<String, Set<EntityScope>> entry : builder.rawFeatureScopes.entrySet()) {
            String name = requireText(entry.getKey(), "raw feature scope name");
            scopes.put(name, Collections.unmodifiableSet(
                    new LinkedHashSet<>(Objects.requireNonNull(entry.getValue(), "scope set"))));
        }
        this.rawFeatureScopes = Collections.unmodifiableMap(scopes);
        this.defaultRawFeatureScopes = immutableNonEmptyScopes(
                builder.defaultRawFeatureScopes, "default raw feature scopes");
        this.observabilityController = Objects.requireNonNull(
                builder.observabilityController, "observabilityController");
        this.runtimeObserver = Objects.requireNonNull(builder.runtimeObserver, "runtimeObserver");
        this.runtimeTraceObserver = Objects.requireNonNull(
                builder.runtimeTraceObserver, "runtimeTraceObserver");
        this.operatorExtensions = Collections.unmodifiableList(
                new ArrayList<OperatorDefinition>(builder.operatorExtensions));
        boolean useDefaults = builder.fusionExtensions == null;
        this.fusionExtensions = useDefaults
                ? Jdk8Compat.<FusionExtension>listOf()
                : Jdk8Compat.copyOfList(builder.fusionExtensions);
        // 未设置总开关时保留旧调用的行为。显式关闭始终优先，与 Builder 调用顺序无关。
        this.fusionEnabled = builder.fusionEnabled != null
                ? builder.fusionEnabled : onlineSequenceFusion || !fusionExtensions.isEmpty();
        this.resolvedFusionExtensions = resolveFusionExtensions(useDefaults);
    }

    private List<FusionExtension> resolveFusionExtensions(boolean useDefaults) {
        if (!fusionEnabled) return Jdk8Compat.<FusionExtension>listOf();
        if (onlineSequenceFusion) {
            // 兼容原开关只追加在线计数和存在性规则的约定，保留重复注册校验。
            if (environment != ExecutionEnvironment.ONLINE) return fusionExtensions;
            List<FusionExtension> extensions = new ArrayList<>();
            extensions.add(new SequenceMatchFusion());
            extensions.addAll(fusionExtensions);
            return Jdk8Compat.copyOfList(extensions);
        }
        return useDefaults ? FusionExtension.standard() : fusionExtensions;
    }

    public static Builder builder() { return new Builder(); }

    public static InitOptions offline(String planId) {
        return builder().environment(ExecutionEnvironment.OFFLINE).planId(planId).build();
    }

    public static InitOptions online(String planId) {
        return builder().environment(ExecutionEnvironment.ONLINE).planId(planId).build();
    }

    public ExecutionEnvironment environment() { return environment; }
    public boolean fusionEnabled() { return fusionEnabled; }
    public boolean standalonePositionReuseEnabled() { return standalonePositionReuseEnabled; }

    /** @deprecated 仅反映旧选项。请使用 {@link #fusionEnabled()} 和 {@link #resolvedFusionExtensions()}。 */
    @Deprecated
    public boolean onlineSequenceFusion() { return onlineSequenceFusion; }
    public boolean propagateMissingInputs() { return propagateMissingInputs; }
    public String planId() { return planId; }
    public Set<String> targetFeatures() { return targetFeatures; }
    public Map<String, Set<EntityScope>> rawFeatureScopes() { return rawFeatureScopes; }
    public Set<EntityScope> defaultRawFeatureScopes() { return defaultRawFeatureScopes; }
    public RuntimeObservabilityController observabilityController() {
        return observabilityController;
    }
    public RuntimeObserver runtimeObserver() { return runtimeObserver; }
    public RuntimeTraceObserver runtimeTraceObserver() { return runtimeTraceObserver; }
    public List<OperatorDefinition> operatorExtensions() { return operatorExtensions; }

    /** 仅返回显式配置的扩展，关闭融合时仍保留该配置。 */
    public List<FusionExtension> fusionExtensions() { return fusionExtensions; }

    /** 当前引擎实际装配的不可变清单。是否匹配具体节点由规则决定。 */
    public List<FusionExtension> resolvedFusionExtensions() { return resolvedFusionExtensions; }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String result = value.trim();
        return result.isEmpty() ? null : result;
    }

    private static String requireText(String value, String field) {
        String result = blankToNull(value);
        if (result == null) throw new IllegalArgumentException(field + " must not be blank");
        return result;
    }

    private static Set<EntityScope> immutableNonEmptyScopes(
            Set<EntityScope> values, String field) {
        Objects.requireNonNull(values, field);
        LinkedHashSet<EntityScope> result = new LinkedHashSet<>();
        for (EntityScope value : values) {
            result.add(Objects.requireNonNull(value, field + " must not contain null"));
        }
        if (result.isEmpty()) throw new IllegalArgumentException(field + " must not be empty");
        return Collections.unmodifiableSet(result);
    }

    public static final class Builder {
        private boolean propagateMissingInputs;
        private Boolean fusionEnabled;
        private boolean standalonePositionReuseEnabled;
        private boolean onlineSequenceFusion;

        /**
         * 控制本次初始化的全部融合。单独开启时使用标准清单，显式指定扩展时只装配指定项。
         * 关闭后跳过所有融合扩展。未设置时沿用旧选项和显式注册行为，默认无融合。
         */
        public Builder fusionEnabled(boolean enabled) {
            this.fusionEnabled = enabled;
            return this;
        }

        /**
         * 控制在线候选批中独立节点的位置复用，含原生时间差、类型转换和对齐 ZIP，默认关闭。
         * 关闭后不改变序列视图输入策略。calc_delta_seq 在线和离线仍直接读取数值视图。
         */
        public Builder standalonePositionReuseEnabled(boolean enabled) {
            this.standalonePositionReuseEnabled = enabled;
            return this;
        }

        /** @deprecated 仅追加在线计数与存在性融合。新代码请使用 {@link #fusionEnabled(boolean)}。 */
        @Deprecated
        public Builder onlineSequenceFusion(boolean enabled) {
            this.onlineSequenceFusion = enabled;
            return this;
        }

        private ExecutionEnvironment environment;

        /** 模型级策略：缺失 BASE 短路，成功得到的空序列保留；默认沿用历史回退。 */
        public Builder propagateMissingInputs(boolean enabled) {
            this.propagateMissingInputs = enabled;
            return this;
        }

        private String planId;
        private final Set<String> targetFeatures = new LinkedHashSet<>();
        private final Map<String, Set<EntityScope>> rawFeatureScopes = new LinkedHashMap<>();
        private final Set<EntityScope> defaultRawFeatureScopes = new LinkedHashSet<>(
                Jdk8Compat.setOf(EntityScope.USER));
        private RuntimeObservabilityController observabilityController =
                new RuntimeObservabilityController(ObservabilityOptions.builder().build());
        private RuntimeObserver runtimeObserver = RuntimeObserver.noop();
        private RuntimeTraceObserver runtimeTraceObserver = RuntimeTraceObserver.noop();
        private final List<OperatorDefinition> operatorExtensions = new ArrayList<>();
        // null 表示未指定清单，区别于调用方显式指定空清单。
        private List<FusionExtension> fusionExtensions;

        public Builder environment(ExecutionEnvironment value) {
            this.environment = value;
            return this;
        }

        public Builder planId(String value) {
            this.planId = value;
            return this;
        }

        public Builder targetFeatures(Set<String> values) {
            this.targetFeatures.clear();
            if (values != null) this.targetFeatures.addAll(values);
            return this;
        }

        public Builder rawFeatureScopes(Map<String, Set<EntityScope>> values) {
            this.rawFeatureScopes.clear();
            if (values != null) this.rawFeatureScopes.putAll(values);
            return this;
        }

        public Builder defaultRawFeatureScopes(Set<EntityScope> values) {
            this.defaultRawFeatureScopes.clear();
            if (values != null) this.defaultRawFeatureScopes.addAll(values);
            return this;
        }

        public Builder runtimeObserver(RuntimeObserver value) {
            this.runtimeObserver = Objects.requireNonNull(value, "runtimeObserver");
            return this;
        }

        /**
         * 开启包含原始特征和中间值的同步 trace；只应在本地调测时使用。
         */
        public Builder runtimeTraceObserver(RuntimeTraceObserver value) {
            this.runtimeTraceObserver = Objects.requireNonNull(value, "runtimeTraceObserver");
            return this;
        }

        /** 为当前引擎创建固定初始策略；运行中热更新请传入 observabilityController。 */
        public Builder observabilityOptions(ObservabilityOptions value) {
            this.observabilityController = new RuntimeObservabilityController(
                    Objects.requireNonNull(value, "observabilityOptions"));
            return this;
        }

        public Builder observabilityController(RuntimeObservabilityController value) {
            this.observabilityController = Objects.requireNonNull(
                    value, "observabilityController");
            return this;
        }

        /**
         * 在标准清单之外注册业务算子；每个引擎实例持有独立注册表，扩展不会污染全局状态。
         */
        public Builder addOperatorExtension(OperatorDefinition value) {
            this.operatorExtensions.add(Objects.requireNonNull(value, "operatorExtension"));
            return this;
        }

        public Builder operatorExtensions(List<? extends OperatorDefinition> values) {
            this.operatorExtensions.clear();
            if (values != null) {
                for (OperatorDefinition value : values) {
                    addOperatorExtension(value);
                }
            }
            return this;
        }

        /** 追加到显式清单。若需在标准清单上扩展，先调用 fusionExtensions(FusionExtension.standard())。 */
        public Builder addFusionExtension(FusionExtension value) {
            Objects.requireNonNull(value, "fusionExtension");
            if (fusionExtensions == null) fusionExtensions = new ArrayList<>();
            fusionExtensions.add(value);
            return this;
        }

        /** 替换显式注册的融合扩展，传入 null 或空列表可清空。 */
        public Builder fusionExtensions(List<? extends FusionExtension> values) {
            fusionExtensions = new ArrayList<>();
            if (values != null) values.forEach(this::addFusionExtension);
            return this;
        }

        public InitOptions build() { return new InitOptions(this); }
    }
}
