package com.example.featuredag.api;

import com.example.featuredag.physical.PhysicalExecutorIds;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.physical.rewrite.SequenceFrequencyRule;
import com.example.featuredag.physical.rewrite.SequencePresenceRule;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.SequenceMatchExecutor;

import java.util.List;

/** 内置等值序列融合，由 onlineSequenceFusion(true) 在在线引擎初始化时启用。 */
public final class SequenceMatchFusion implements FusionExtension {
    @Override public List<PhysicalRewriteRule> rules() {
        return List.of(new SequencePresenceRule(), new SequenceFrequencyRule());
    }

    @Override public String executorId() { return PhysicalExecutorIds.SEQUENCE_MATCH; }
    @Override public PhysicalExecutor executor() { return new SequenceMatchExecutor(); }
    @Override public boolean supportsBorrowedSequences() { return true; }
}
