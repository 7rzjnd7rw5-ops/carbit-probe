package io.carbit.probe;

/**
 * 构建渠道：beta=测试版，prod=正式版。
 *
 * 隔离方式（轻量方案）：包名、签名保持一致，仅热更新清单与下载目录按渠道分开——
 * beta 读 dist/beta/carbit-version.json，prod 读 dist/prod/carbit-version.json，互不串推。
 * 渠道值由 build.sh 按 CHANNEL 环境变量在编译前注入；缺省 beta。
 */
public final class BuildChannel {

    /** 当前包渠道：beta 或 prod。 */
    public static final String CHANNEL = "beta";

    /** 是否正式版渠道。 */
    public static final boolean IS_PROD = "prod".equals(CHANNEL);

    /** 渠道展示名，便于在日志/关于里一眼区分。 */
    public static String label() {
        return IS_PROD ? "正式版" : "测试版";
    }

    private BuildChannel() {}
}
