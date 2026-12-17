package com.example.featuredag;

import com.example.featuredag.api.FeatureValueCodecSelfTest;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * 存量自测的 JUnit 入口。
 *
 * <p>{@link FeatureValueCodecSelfTest} 和 {@link ModelFeatureSetInitialOperatorsSelfTest} 没有注解方法，
 * 文件名又被 surefire 排除，原先只由已删除的 DagEngineSelfTest.main 调用。这里接上执行入口，
 * 使它们随 {@code mvn test} 运行。两个类只用 Java assert 断言，依赖 surefire 默认开启的断言。</p>
 */
public class LegacySelfTestsTest {
    @Test public void assertionsAreEnabled() {
        // 断言被关闭时，下面两个存量自测会静默变成空跑。
        assertTrue(LegacySelfTestsTest.class.desiredAssertionStatus());
    }

    @Test public void featureValueCodec() {
        FeatureValueCodecSelfTest.run();
    }

    @Test public void modelFeatureSetInitialOperators() {
        ModelFeatureSetInitialOperatorsSelfTest.run();
    }
}
