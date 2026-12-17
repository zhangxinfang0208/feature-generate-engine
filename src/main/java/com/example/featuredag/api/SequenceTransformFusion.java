package com.example.featuredag.api;

import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.physical.rewrite.GroupCountZipRule;
import com.example.featuredag.physical.rewrite.SequenceTimeBucketRule;
import com.example.featuredag.physical.rewrite.SequenceElementWiseRule;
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

/** 在线有序下标求交、交集计数、逐元素复用、时间分桶、切片时间差、多列拼接与分组计数。 */
public final class SequenceTransformFusion implements FusionExtension {
    @Override public List<PhysicalRewriteRule> rules() {
        return Collections.unmodifiableList(Arrays.<PhysicalRewriteRule>asList(
                new SequenceTimeBucketRule(),
                new GroupCountZipRule(),
                new PositionIntersectionCountRule(),
                new PositionIntersectionRule(),
                new SequenceElementWiseRule(),
                new SliceDeltaRule(),
                new SequenceZipRule()));
    }
    @Override public String executorId() { return SequenceTransform.EXECUTOR_ID; }
    @Override public PhysicalExecutor executor() { return new SequenceTransformExecutor(); }
    @Override public boolean supportsBorrowedSequences() { return true; }
}
