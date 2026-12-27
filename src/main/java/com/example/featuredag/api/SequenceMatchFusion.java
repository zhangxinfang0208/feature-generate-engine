package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.physical.rewrite.SequenceFrequencyRule;
import com.example.featuredag.physical.rewrite.SequencePresenceRule;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.SequenceMatchExecutor;

import java.util.List;

/** 标准在线等值序列融合，计数和存在性规则共用执行器。 */
public final class SequenceMatchFusion implements FusionExtension {
    @Override public List<PhysicalRewriteRule> rules() {
        return Jdk8Compat.<PhysicalRewriteRule>listOf(
                new SequencePresenceRule(), new SequenceFrequencyRule());
    }

    @Override public String executorId() { return PhysicalExecutorIds.SEQUENCE_MATCH; }
    @Override public PhysicalExecutor executor() { return new SequenceMatchExecutor(); }
    @Override public boolean supportsBorrowedSequences() { return true; }
}
