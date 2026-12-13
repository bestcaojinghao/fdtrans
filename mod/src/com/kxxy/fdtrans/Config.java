package com.kxxy.fdtrans;

/**
 * 开关的运行时状态。
 * 持久化在 F-Droid 自己的 SharedPreferences（fdtrans-hook），
 * 由设置页发显式广播推送变更——跨 uid 读模块 prefs 会被权限/SELinux 拦，
 * ContentResolver 跨包查询又受 package visibility 限制，广播是最稳的路。
 */
public final class Config {

    public static final String ACTION = "com.kxxy.fdtrans.CFG";
    /** 目标应用 -> 设置页：统计/进度上报 */
    public static final String STAT = "com.kxxy.fdtrans.STAT";
    public static final String PROBE = "com.kxxy.fdtrans.PROBE";
    public static final String SELF = "com.kxxy.fdtrans";
    public static final String REMOTE_PKG = "org.fdroid.fdroid";
    public static final String PREFS = "fdtrans-hook";

    private static volatile boolean enabled = true;
    /** 暂时撤回：为 true 时 hook 一律放行原文（不翻译、不改文案），但翻译服务与缓存继续工作。 */
    private static volatile boolean paused = false;
    private static volatile String engine = "bing";
    private static volatile long clearCacheAt;
    /** true = 保留应用/项目英文原名（不翻译单个词）；false = 全都翻 */
    private static volatile boolean skipNames = true;
    /** 诊断日志：被规则挡下的文本 / 扫描到的 Compose 类名 */
    private static volatile boolean debug;
    /** 并行翻译：多引擎同时跑（默认开）。关掉只走 Bing，便于对照排查 */
    private static volatile boolean parallel = true;
    /** 双语对照：译文下面再挂一行原文（默认关）。 */
    private static volatile boolean bilingual = false;

    private Config() {}

    public static boolean bilingual() {
        return bilingual;
    }

    public static void setBilingual(boolean v) {
        bilingual = v;
    }

    public static boolean debug() {
        return debug;
    }

    public static void setDebug(boolean v) {
        debug = v;
    }

    public static boolean parallel() {
        return parallel;
    }

    public static void setParallel(boolean v) {
        parallel = v;
    }

    public static boolean paused() {
        return paused;
    }

    public static void setPaused(boolean v) {
        paused = v;
    }

    public static boolean enabled() {
        return enabled;
    }

    public static String engine() {
        return engine;
    }

    public static long clearCacheAt() {
        return clearCacheAt;
    }

    public static void setEnabled(boolean v) {
        enabled = v;
    }

    public static void setEngine(String e) {
        if (e != null) engine = e;
    }

    public static void setClearCacheAt(long t) {
        clearCacheAt = t;
    }

    public static boolean skipNames() {
        return skipNames;
    }

    public static void setSkipNames(boolean v) {
        skipNames = v;
    }

    /** 主引擎 Bing（免费网页接口，质量高、吞吐大）；engine=="mymemory" 时走老接口。 */
    public static boolean useBing() {
        return !"mymemory".equals(engine);
    }

    private static volatile boolean llm = false;
    private static volatile String llmBase = "https://api.4600655.xyz/v1";
    private static volatile String llmKey = "";
    private static volatile String llmModel = "deepseek-flash";

    public static boolean llm() { return llm; }
    public static void setLlm(boolean v) { llm = v; }
    public static String llmBase() { return llmBase; }
    public static void setLlmBase(String v) { llmBase = v; }
    public static String llmKey() { return llmKey; }
    public static void setLlmKey(String v) { llmKey = v; }
    public static String llmModel() { return llmModel; }
    public static void setLlmModel(String v) { llmModel = v; }
}
