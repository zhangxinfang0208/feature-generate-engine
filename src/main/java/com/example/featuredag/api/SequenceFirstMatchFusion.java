package com.example.featuredag.api;

import com.example.featuredag.internal.Jdk8Compat;
import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.physical.rewrite.SequenceFirstMatchRule;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.SequenceFirstMatchExecutor;

import java.util.List;

/** 标准在线首项融合，按匹配下标选取另一条共享序列中的首项。 */
public final class SequenceFirstMatchFusion implements FusionExtension {
    @Override public List<PhysicalRewriteRule> rules() {
        return Jdk8Compat.<PhysicalRewriteRule>listOf(new SequenceFirstMatchRule());
    }
    @Override public String executorId() { return SequenceFirstMatchRule.EXECUTOR_ID; }
    @Override public PhysicalExecutor executor() { return new SequenceFirstMatchExecutor(); }
    @Override public boolean supportsBorrowedSequences() { return true; }
}
