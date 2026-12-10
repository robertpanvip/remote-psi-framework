package com.intellij.platform.testFramework.teamCity;

import kotlin.jvm.functions.Function0;

import java.util.List;

/**
 * 仅供本地 IDEA 2026.2 (262.8665.258) 测试框架使用的 no-op stub。
 *
 * <p>该平台版本 test-framework jar 的 ErrorLogReportingKt 引用了
 * com.intellij.platform.testFramework.teamCity.TeamCityReporter，但 jar 未打包此类，
 * 导致 BasePlatformTestCase tearDown 上报日志时抛 NoClassDefFoundError。
 * 本 stub 只满足符号解析，reportTestLifecycle 为空实现——不影响测试断言本身。
 * 生产代码与插件均不引用此类。
 */
public final class TeamCityReporter {
    public static final TeamCityReporter INSTANCE = new TeamCityReporter();

    public enum TestOutcome { FAILED, PASSED, SKIPPED }
    public enum SyntheticTestKind { IDE_EXCEPTION }

    /** 与 ErrorLogReportingKt 字节码引用的签名一致；no-op。 */
    public static void reportTestLifecycle$default(
            TeamCityReporter reporter,
            String name,
            TestOutcome outcome,
            String message,
            String details,
            String stackTrace,
            List<?> attachments,
            boolean isSynthetic,
            String testClassName,
            SyntheticTestKind syntheticKind,
            Function0<?> beforeTest,
            int mask,
            Object marker) {
        // no-op
    }
}
