package com.example.featuredag.api;

import com.example.featuredag.definition.EntityScope;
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

    private InitOptions(Builder builder) {
        this.propagateMissingInputs = builder.propagateMissingInputs;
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
        this.fusionExtensions = List.copyOf(builder.fusionExtensions);
    }

    public static Builder builder() { return new Builder(); }

    public static InitOptions offline(String planId) {
        return builder().environment(ExecutionEnvironment.OFFLINE).planId(planId).build();
    }

    public static InitOptions online(String planId) {
        return builder().environment(ExecutionEnvironment.ONLINE).planId(planId).build();
    }

    public ExecutionEnvironment environment() { return environment; }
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

    /** 仅返回显式注册的扩展，不含由内置开关启用的规则。 */
    public List<FusionExtension> fusionExtensions() { return fusionExtensions; }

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
        private boolean onlineSequenceFusion;

        /** 默认关闭。仅在线计划可融合安全的等值序列计数和命中表达式。 */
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
                Set.of(EntityScope.USER));
        private RuntimeObservabilityController observabilityController =
                new RuntimeObservabilityController(ObservabilityOptions.builder().build());
        private RuntimeObserver runtimeObserver = RuntimeObserver.noop();
        private RuntimeTraceObserver runtimeTraceObserver = RuntimeTraceObserver.noop();
        private final List<OperatorDefinition> operatorExtensions = new ArrayList<>();
        private final List<FusionExtension> fusionExtensions = new ArrayList<>();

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

        /** 注册当前引擎的融合扩展。与内置序列开关独立，适用环境由每条规则判断。 */
        public Builder addFusionExtension(FusionExtension value) {
            fusionExtensions.add(Objects.requireNonNull(value, "fusionExtension"));
            return this;
        }

        /** 替换显式注册的融合扩展，传入 null 或空列表可清空。 */
        public Builder fusionExtensions(List<? extends FusionExtension> values) {
            fusionExtensions.clear();
            if (values != null) values.forEach(this::addFusionExtension);
            return this;
        }

        public InitOptions build() { return new InitOptions(this); }
    }
}
