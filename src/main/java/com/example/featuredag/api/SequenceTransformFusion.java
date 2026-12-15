package com.example.featuredag.api;

import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.physical.rewrite.PositionIntersectionCountRule;
import com.example.featuredag.physical.rewrite.PositionIntersectionRule;
import com.example.featuredag.physical.rewrite.SequenceTransform;
import com.example.featuredag.physical.rewrite.SequenceZipRule;
import com.example.featuredag.physical.rewrite.SliceDeltaRule;
import com.example.featuredag.runtime.PhysicalExecutor;
import com.example.featuredag.runtime.SequenceTransformExecutor;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 在线有序下标求交、交集计数、切片时间差和多列拼接。 */
public final class SequenceTransformFusion implements FusionExtension {
    @Override public List<PhysicalRewriteRule> rules() {
        return Collections.unmodifiableList(Arrays.<PhysicalRewriteRule>asList(
                new PositionIntersectionCountRule(),
                new PositionIntersectionRule(),
                new SliceDeltaRule(),
                new SequenceZipRule()));
    }
    @Override public String executorId() { return SequenceTransform.EXECUTOR_ID; }
    @Override public PhysicalExecutor executor() { return new SequenceTransformExecutor(); }
    @Override public boolean supportsBorrowedSequences() { return true; }
}
