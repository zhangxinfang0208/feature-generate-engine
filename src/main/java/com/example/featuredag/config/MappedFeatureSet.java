package com.example.featuredag.config;

import com.example.featuredag.definition.FeatureDefinition;
import com.example.featuredag.internal.Jdk8Compat;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class MappedFeatureSet {
    private final String featureSetName;
    private final String version;
    private final List<FeatureDefinition> definitions;
    private final Set<String> targetFeatures;
    private final List<FeatureOutputDescriptor> outputs;

    public MappedFeatureSet(
            String featureSetName,
            String version,
            List<FeatureDefinition> definitions,
            Set<String> targetFeatures,
            List<FeatureOutputDescriptor> outputs) {
        definitions = Jdk8Compat.copyOfList(definitions);
        targetFeatures = Collections.unmodifiableSet(new LinkedHashSet<>(targetFeatures));
        outputs = Jdk8Compat.copyOfList(outputs);
        this.featureSetName = featureSetName;
        this.version = version;
        this.definitions = definitions;
        this.targetFeatures = targetFeatures;
        this.outputs = outputs;
    }

    public String featureSetName() {
        return featureSetName;
    }

    public String version() {
        return version;
    }

    public List<FeatureDefinition> definitions() {
        return definitions;
    }

    public Set<String> targetFeatures() {
        return targetFeatures;
    }

    public List<FeatureOutputDescriptor> outputs() {
        return outputs;
    }

    public String getFeatureSetName() { return featureSetName; }
    public String getVersion() { return version; }
    public List<FeatureDefinition> getDefinitions() { return definitions; }
    public Set<String> getTargetFeatures() { return targetFeatures; }
    public List<FeatureOutputDescriptor> getOutputs() { return outputs; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof MappedFeatureSet)) return false;
        MappedFeatureSet that = (MappedFeatureSet) o;
        return Objects.equals(featureSetName, that.featureSetName)
                && Objects.equals(version, that.version)
                && Objects.equals(definitions, that.definitions)
                && Objects.equals(targetFeatures, that.targetFeatures)
                && Objects.equals(outputs, that.outputs);
    }

    @Override
    public int hashCode() {
        return Objects.hash(featureSetName, version, definitions, targetFeatures, outputs);
    }

    @Override
    public String toString() {
        return "MappedFeatureSet[featureSetName=" + featureSetName
                + ", version=" + version
                + ", definitions=" + definitions
                + ", targetFeatures=" + targetFeatures
                + ", outputs=" + outputs + "]";
    }
}
