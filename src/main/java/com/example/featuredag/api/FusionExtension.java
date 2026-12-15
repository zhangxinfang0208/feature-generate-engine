package com.example.featuredag.api;

import com.example.featuredag.physical.rewrite.PhysicalRewriteRule;
import com.example.featuredag.runtime.PhysicalExecutor;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * C8–C10：一个扩展将一组规划规则绑定到一个专用执行器。
 * 引擎只在初始化时读取扩展。规则应检查执行环境并只读匹配逻辑 DAG，
 * 所有匹配结果必须指向本扩展的 executorId。执行器在请求间并发复用，不能保存请求状态。
 */
public interface FusionExtension {
    /** 标准融合清单。每条规则自行检查适用环境和子图安全条件。 */
    static List<FusionExtension> standard() {
        return Collections.unmodifiableList(Arrays.<FusionExtension>asList(
                new SequenceMatchFusion(), new SequenceFirstMatchFusion(), new SequenceTransformFusion()));
    }

    List<PhysicalRewriteRule> rules();
    String executorId();
    PhysicalExecutor executor();

    /** 仅当执行器及其结果不会在本次同步调用后保留输入序列或视图时，才可声明支持借用。 */
    default boolean supportsBorrowedSequences() { return false; }
}
