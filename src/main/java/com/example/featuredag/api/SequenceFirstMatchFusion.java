package com.example.featuredag.api;

import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.physical.rewrite.SequenceFirstMatchRule;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.SequenceFirstMatchExecutor;

import java.util.List;

/** 显式注册的在线融合示例，按匹配下标选取另一条共享序列中的首项。 */
public final class SequenceFirstMatchFusion implements FusionExtension {
    @Override public List<PhysicalRewriteRule> rules() { return List.of(new SequenceFirstMatchRule()); }
    @Override public String executorId() { return SequenceFirstMatchRule.EXECUTOR_ID; }
    @Override public PhysicalExecutor executor() { return new SequenceFirstMatchExecutor(); }
    @Override public boolean supportsBorrowedSequences() { return true; }
}
