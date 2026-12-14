package com.kxxy.fdtrans;

import android.app.Activity;
import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.lang.ref.WeakReference;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * F-Droid 实时翻译：hook Compose 文本层，把英文 AnnotatedString 换成中文。
 * 无悬浮窗、无附加 UI。
 *
 * 流程：构造 AnnotatedString -> 查缓存 -> 命中则改写 / 未命中则排队翻译
 *      -> 翻译完成后限流触发当前 Activity 重建，让已渲染的英文变中文。
 */
public class Main implements IXposedHookLoadPackage {

    private static final String TAG = "FDTrans";
    private static final String SELF = "com.kxxy.fdtrans";
    /** 不碰的包：系统/桌面/输入法这类改文本容易搞坏系统的，以及自家其它模块 */
    private static final java.util.Set<String> SKIP = new java.util.HashSet<String>(
            java.util.Arrays.asList(
                    SELF, "android", "com.android.systemui", "com.android.settings",
                    "com.android.phone", "com.android.bluetooth", "com.android.inputmethod.latin",
                    "com.android.providers.media", "com.android.packageinstaller"));
    private static final String AST = "androidx.compose.ui.text.AnnotatedString";
    private static final java.util.concurrent.atomic.AtomicInteger SKIPPED =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 安静期：最后一条译文到达后再等这么久才重建，避免连续刷新闪烁 */
    private static final long DEBOUNCE_MS = 700L;
    /** 一直有新译文时，最多等这么久就强制刷一次 */
    private static final long MAX_WAIT_MS = 6000L;
    /** 用户在输入框里打字时，推迟重建的最大时间 */
    private static final long TYPING_DEFER_MS = 120000L;

    /** 预编译：shouldTranslate 每次文本构造都会调用，不能反复编译正则 */
    private static final java.util.regex.Pattern ASCII_ONLY =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_.\\-/:@+]+$");
    private static final java.util.regex.Pattern HAS_SEP =
            java.util.regex.Pattern.compile(".*[.:@/].*");
    private static final java.util.regex.Pattern VERSION =
            java.util.regex.Pattern.compile("^[vV]?\\d+(\\.\\d+)+.*");
    /** 13 MB / 4.2 GiB 这类大小串，翻了反而看不懂 */
    /** 体积/数量这类值不该翻：13 MB / 99k / 1.2M / 3.4GB */
    private static final java.util.regex.Pattern SIZE =
            java.util.regex.Pattern.compile("^[\\d.,]+\\s*[kKMGT]?i?[bB]?\\s*(free|可用|B)?$");
    /** 单独的数值+单位后缀（99k → 9.9万 这种误翻） */
    private static final java.util.regex.Pattern NUM_UNIT =
            java.util.regex.Pattern.compile("^[\\d.,]+\\s*[kKMGT]?$");

    /** 懒创建：模块类在 zygote fork 早期就被加载，那时 main Looper 还不存在。 */
    private static volatile Handler uiHandler;

    private static Handler ui() {
        Handler h = uiHandler;
        if (h != null) return h;
        synchronized (Main.class) {
            if (uiHandler == null) {
                Looper l = Looper.getMainLooper();
                if (l == null) return null;
                uiHandler = new Handler(l);
            }
            return uiHandler;
        }
    }
    private static volatile WeakReference<Activity> cur = new WeakReference<Activity>(null);
    private static volatile long lastRefresh;
    private static volatile long startAt;
    private static volatile Application app;
    private static volatile int lastSeen = -1;
    /**
     * 用户最后一次触摸屏幕的时间。recreate() 会让 Compose 重建整棵树（实测 Dolphy 单帧 1654ms），
     * 滚动中重建就是"一卡一卡"的直接来源，所以在触摸结束后静默一段时间才允许重建。
     */
    private static volatile long lastTouchAt;
    private static volatile long lastMaybeAt;
    /** 每个界面类的刷新预算：{次数, 上次时间}。防止"译文不断到达 → 无限重建"导致页面来回乱动。 */
    private static final java.util.Map<String, long[]> REFRESH = new java.util.HashMap<String, long[]>();
    private static final int MAX_REFRESH_PER_PAGE = 12;
    /** recreate 在 Compose 页面上的代价是"整棵树重建"，实测单帧可达 1.6s，所以间隔放宽到 8s。 */
    private static final long PAGE_MIN_GAP_MS = 8000L;
    /** 至少累积这么多条新译文才值得重建一次（避免为 1~2 条译文让整页闪一下）。 */
    private static final int RECREATE_MIN_NEW = 6;
    /** 触摸结束后静默多久才允许重建（滚动跟手期间绝不重建）。 */
    private static final long TOUCH_QUIET_MS = 3000L;
    private static final long PAGE_RESET_MS = 45000L;
    /** 页面静置多久后允许补一次重建额度（毫秒）。 */
    private static final long IDLE_REFILL_MS = 6000L;
    /** debounce 状态：首次待刷新时间 + 译文序号 */
    private static volatile long firstPendingAt;
    private static volatile int pendingSeq;

    /** 调试用静态字典，优先于网络 */
    private static final java.util.Map<String, String> DICT = new java.util.HashMap<String, String>();

    static {
        DICT.put("Latest", "最新");
        DICT.put("Nearby", "附近");
        DICT.put("Search", "搜索");
        DICT.put("Anti-Features", "负面特征");
        DICT.put("Versions", "版本");
        DICT.put("Description", "描述");
        DICT.put("Permissions", "权限");
        // 专有名词/技术名：翻成中文就是错的（Dart → 飞镖），映射到自己 = 跳过
        String[] keep = {
                "Dart", "Kotlin", "Java", "Rust", "Go", "Python", "Ruby", "PHP", "Swift", "Scala",
                "Flutter", "Compose", "Gradle", "Maven", "Node", "npm", "Deno", "Bun", "React",
                "Vue", "Svelte", "Angular", "JavaScript", "TypeScript", "HTML", "CSS", "JSON",
                "YAML", "TOML", "SQL", "SQLite", "Redis", "Docker", "Kubernetes", "Git", "GitHub",
                "GitLab", "Gitee", "Linux", "Unix", "macOS", "Windows", "Android", "iOS", "Chrome",
                "Firefox", "Safari", "Edge", "WebView", "Electron", "Unity", "Unreal", "Godot",
                "RustDesk", "Termux", "Magisk", "LSPosed", "Xposed", "Shizuku", "Root", "ADB",
                "SDK", "NDK", "APK", "IPA", "API", "GPU", "CPU", "RAM", "HTTP", "HTTPS", "TCP",
                "UDP", "DNS", "VPN", "SSH", "FTP", "TLS", "SSL", "Socket", "Proxy", "Tor",
                "Bluetooth", "WiFi", "NFC", "USB", "OTG", "LLM", "GPT", "AI", "ML", "NLP",
                "WSL", "GPL", "MIT", "Apache", "BSD", "FOSS", "OSS", "PR", "CI", "CD", "DevOps",
                "CMake", "Makefile", "Rust", "Golang", "Node.js", "Next.js", "Nuxt", "Vite",
                "Webpack", "Babel", "ESLint", "Prettier", "Jest", "Pytest", "Cargo", "Pip"
        };
        for (String k : keep) DICT.put(k, k);
        // 高频界面词：翻成中文、不加括号（比 MT 准，也不该保留英文）
        String[][] ui = {
                {"Home", "首页"}, {"Apps", "应用"}, {"App", "应用"}, {"Privacy", "隐私"},
                {"History", "历史"}, {"Settings", "设置"}, {"Search", "搜索"},
                {"Install", "安装"}, {"Installed", "已安装"}, {"Update", "更新"},
                {"Updates", "更新"}, {"Open", "打开"}, {"Close", "关闭"}, {"Back", "返回"},
                {"Next", "下一步"}, {"Done", "完成"}, {"Cancel", "取消"}, {"OK", "确定"},
                {"More", "更多"}, {"All", "全部"}, {"New", "新增"}, {"Free", "免费"},
                {"Paid", "付费"}, {"Pro", "专业版"}, {"Beta", "测试版"}, {"Add", "添加"},
                {"Edit", "编辑"}, {"Delete", "删除"}, {"Share", "分享"}, {"Save", "保存"},
                {"Login", "登录"}, {"Logout", "退出登录"}, {"Sign in", "登录"},
                {"Sign up", "注册"}, {"Skip", "跳过"}, {"Continue", "继续"},
                {"Active", "活跃"}, {"Inactive", "未启用"}, {"Enabled", "已启用"},
                {"Disabled", "已停用"}, {"Loading", "加载中"}, {"Retry", "重试"},
                {"Refresh", "刷新"}, {"Copy", "复制"}, {"Paste", "粘贴"}, {"Undo", "撤销"},
                {"Safe", "安全"}, {"Unsafe", "不安全"}, {"Block", "屏蔽"}, {"Allow", "允许"},
                {"Download", "下载"}, {"Upload", "上传"}, {"Size", "大小"},
                {"Version", "版本"}, {"About", "关于"}, {"Help", "帮助"},
                {"Notifications", "通知"}, {"Language", "语言"}, {"Theme", "主题"}
        };
        for (String[] kv : ui) DICT.put(kv[0], kv[1]);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        String pkg = lp.packageName;
        if (pkg == null) return;
        if (SKIP.contains(pkg)) return;
        if (pkg.startsWith("com.kxxy.")) return;   // 自家模块不互相 hook
        Log("module loaded in " + pkg);
        final boolean launcherHost = pkg.toLowerCase().contains("launcher");
        final ClassLoader cl = lp.classLoader;
        startAt = System.currentTimeMillis();

        // Application 创建后才知道 filesDir
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass("android.app.Application", lp.classLoader),
                    "onCreate", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Application a = (Application) p.thisObject;
                                app = a;
                                loadPrefs(a);
                                if (launcherHost) {
                                    // 桌面进程只装「长按菜单加一项」，绝不翻译桌面本身：
                                    // 桌面大改会触发整树重建，用户会看到图标闪烁。
                                    installLauncherHooks(a, cl);
                                    Log("launcher host ready");
                                    return;
                                }
                                File dir = a.getFilesDir();
                                Translator.init(a, dir);
        startRemotePump();
                                installComposeHooks(a, cl);
                                Prewarm.resumeIfNeeded(a);
                                registerCfgReceiver(a);
                                Log("cache dir = " + dir + " enabled=" + Config.enabled());
                            } catch (Throwable t) {
                                Log("init err " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            Log("app hook err " + t);
        }
        if (launcherHost) return;   // 桌面：只有上面那条 onCreate hook 需要，翻译通路全部跳过

        // 记录前台 Activity，供翻译完成后刷新
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass("android.app.Activity", lp.classLoader),
                    "onResume", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            cur = new WeakReference<Activity>((Activity) p.thisObject);
                        }
                    });
            // 触摸/滚动时间戳：滚动期间不重建，避免 Compose 整树重建造成的掉帧
            XposedBridge.hookAllMethods(XposedHelpers.findClass("android.app.Activity", lp.classLoader),
                    "dispatchTouchEvent", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            lastTouchAt = System.currentTimeMillis();
                        }
                    });
        } catch (Throwable t) {
            Log("activity hook err " + t);
        }

        Translator.setListener(new Translator.Listener() {
            @Override
            public void onTranslated(String src, String dst) {
                // 先把译文直接塞回当初要它的那个控件：不重建 Activity 就不会闪、不会掉滚动位置。
                if (applyWaiter(src, dst)) return;
                maybeRefresh();
            }
        });

        installNotificationHooks(lp.classLoader);
        installToastHooks(lp.classLoader);
        installCanvasHooks(lp.classLoader);
        installWebViewHooks(lp.classLoader);

        // 通用路径：View 体系的 app（RecyclerView / 普通 TextView）全部走这里。
        // 只替换纯 String 文本，带 span 的一律放过，避免区间越界崩溃。
        try {
            Class<?> tvCls = XposedHelpers.findClass("android.widget.TextView", lp.classLoader);
            XC_MethodHook tvHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!Config.enabled() || Config.paused()) return;
                    try {
                        Object o = param.args[0];
                        if (!(o instanceof CharSequence)) return;
                        CharSequence cs = (CharSequence) o;
                        // 带区间的富文本一动就 setSpan 越界崩溃，只放行纯文本
                        if (!plainText(cs)) return;
                        String src = cs.toString();
                        if (src.length() < 2 || src.length() > 2000) return;
                    String tr = translate(src, "ast");
                    if (tr == null) {
                        // 还没译文：记住是哪个控件要的，翻好之后直接回填，不用重建整屏
                        Object self = param.thisObject;
                        if (self instanceof android.widget.TextView && src.length() <= 300) {
                            tvWait.put(src, new java.lang.ref.WeakReference<android.widget.TextView>(
                                    (android.widget.TextView) self));
                        }
                        return;
                    }
                        param.args[0] = rebuild(cs, wrap(src, tr));
                        Log("TVIEW: [" + clip(src) + "] -> [" + clip(tr) + "]");
                    } catch (Throwable ignore) { }
                }
            };
            XposedHelpers.findAndHookMethod(tvCls, "setText", CharSequence.class,
                    "android.widget.TextView$BufferType", tvHook);
            XposedHelpers.findAndHookMethod(tvCls, "setText", CharSequence.class, tvHook);
                tvOk = true;
            Log("TextView hook ok");
        } catch (Throwable t) {
            Log("TextView hook skip: " + t);
        }

        // Compose 文本层无 Context 时也得装（真正安装挪到 Application.onCreate，见 installComposeHooks）
    }

    /** 翻译完成 -> 安静期后重建当前 Activity，让英文变中文。 */
    private static void maybeRefresh() {
        final Handler h = ui();
        if (h == null) return;
        // 每来一批译文都往主线程投一次 Runnable，密集时会把主线程时间片吃掉；
        // 500ms 内的重复请求直接合并。
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastMaybeAt < 500L) return;
        lastMaybeAt = nowMs;
        final int mySeq;
        synchronized (Main.class) {
            if (firstPendingAt == 0L) firstPendingAt = System.currentTimeMillis();
            mySeq = ++pendingSeq;
        }
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    long now = System.currentTimeMillis();
                    boolean quiet;
                    synchronized (Main.class) {
                        quiet = (mySeq == pendingSeq);
                    }
                    boolean overdue = (now - firstPendingAt) >= MAX_WAIT_MS;
                    if (!quiet && !overdue) {
                        // 还在陆续来新译文，稍后再看，避免刷到一半又变
                        h.postDelayed(this, 400L);
                        return;
                    }
                    doRefresh();
                } catch (Throwable t) {
                    Log("refresh err " + t);
                }
            }
        }, DEBOUNCE_MS);
    }

    /** 真正重建界面；被打断的条件都记录日志，方便现场判断。 */
    private static void doRefresh() {
        Activity a = cur.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        if (isUserTyping(a)) {
            // 输入中不重建：recreate 会清空搜索框、收掉键盘
            Log("skip refresh: user typing");
            synchronized (Main.class) {
                if (System.currentTimeMillis() - firstPendingAt >= TYPING_DEFER_MS) firstPendingAt = 0L;
            }
            return;
        }
        int n = Translator.doneCount();
        if (n == lastSeen) {
            synchronized (Main.class) { firstPendingAt = 0L; }
            return;
        }
        long nowTouch = System.currentTimeMillis();
        if (nowTouch - lastTouchAt < TOUCH_QUIET_MS) {
            // 用户正在滑动/点按：重建会让整页跳一下并掉帧，等手停下来再说
            Log("skip refresh: user interacting (" + (nowTouch - lastTouchAt) + "ms)");
            synchronized (Main.class) { firstPendingAt = 0L; }
            return;
        }
        if (lastSeen >= 0 && n - lastSeen < RECREATE_MIN_NEW) {
            // 只多了几条译文不值得闪一下整页；这些串会在下次自然重绘时由 hook 直接替换
            Log("skip refresh: only " + (n - lastSeen) + " new");
            synchronized (Main.class) { firstPendingAt = 0L; }
            return;
        }
        // 同一界面类的重建次数/间隔限制：超过预算就只用缓存，不再重建（下次进页面直接是中文）
        String key = a.getClass().getName();
        long now = System.currentTimeMillis();
        long[] st = REFRESH.get(key);
        if (st == null) {
            st = new long[]{0L, 0L};
            REFRESH.put(key, st);
        }
        if (now - st[1] > PAGE_RESET_MS) st[0] = 0L;
        // 页面静置一段时间后补一次额度：详情页刚打开时译文往往晚 1~3 秒才到，
        // 额度用完后如果再没有一次重建，用户就一直看到英文（这正是"介绍还是英文"的成因）。
        if (st[0] >= MAX_REFRESH_PER_PAGE && (now - st[1]) > IDLE_REFILL_MS) {
            st[0] = MAX_REFRESH_PER_PAGE - 1;
            Log("refresh budget refilled after idle " + ((now - st[1]) / 1000L) + "s");
        }
        if (st[0] >= MAX_REFRESH_PER_PAGE) {
            Log("skip refresh: budget used up for " + key + " (" + st[0] + ")");
            synchronized (Main.class) { firstPendingAt = 0L; }
            lastSeen = n;
            return;
        }
        if (now - st[1] < PAGE_MIN_GAP_MS) {
            Log("skip refresh: too soon for " + key);
            synchronized (Main.class) { firstPendingAt = 0L; }
            return;
        }
        st[0]++;
        st[1] = now;
        lastSeen = n;
        lastRefresh = System.currentTimeMillis();
        synchronized (Main.class) { firstPendingAt = 0L; }
        Log("refresh UI, translated=" + n);
        a.recreate();
    }

    /** 键盘弹起或有 EditText 持有焦点时，认为用户在输入。 */
    /** 只放行纯文本；带 span 的富文本改长度会让 setSpan 越界崩溃。 */
    static boolean plainText(CharSequence cs) {
        try {
            if (cs instanceof android.text.Spanned) {
                android.text.Spanned sp = (android.text.Spanned) cs;
                return sp.getSpans(0, cs.length(), Object.class).length == 0;
            }
        } catch (Throwable ignore) { }
        return true;
    }

    /**
     * 按原参数的真实类型重建 CharSequence（照抄 AllTrans 的 SetTextHookHandler）。
     * 直接塞 String 会丢掉类型，个别控件（AlteredCharSequence / CharBuffer）会崩。
     */
    static CharSequence rebuild(CharSequence orig, String dst) {
        try {
            if (orig == null) return dst;
            Class<?> c = orig.getClass();
            // 先按 instanceof 抓"子类可能不同"的几种（CharBuffer.wrap 返回的是 HeapCharBuffer）
            if (c == String.class) return dst;
            if (orig instanceof java.nio.CharBuffer) {
                java.nio.CharBuffer cb = java.nio.CharBuffer.allocate(dst.length() + 1);
                cb.append(dst);
                return cb;
            }
            if (orig instanceof android.text.SpannableStringBuilder) return new android.text.SpannableStringBuilder(dst);
            if (orig instanceof android.text.SpannableString) return new android.text.SpannableString(dst);
            if (orig instanceof android.text.SpannedString) return new android.text.SpannedString(dst);
            if (orig instanceof StringBuffer) return new StringBuffer(dst);
            if (orig instanceof StringBuilder) return new StringBuilder(dst);
            if (orig instanceof android.text.AlteredCharSequence) {
                return android.text.AlteredCharSequence.make(dst, null, 0, 0);
            }
            return new android.text.SpannableString(dst);
        } catch (Throwable t) {
            return dst;
        }
    }

    /** 双语模式：译文下面再挂一行原文。 */
    static String wrap(String src, String dst) {
        if (!Config.bilingual() || src == null || dst == null) return dst;
        if (dst.equals(src) || dst.contains(src)) return dst;
        return dst + "\n" + src;
    }

    /** 命中就替换、未命中就排队：通知/Toast/画布这类不能等网络的地方统一走这里。 */
    static void inline(Object[] args, int idx) {
        if (args == null || idx >= args.length) return;
        Object o = args[idx];
        if (!(o instanceof CharSequence)) return;
        CharSequence cs = (CharSequence) o;
        String src = cs.toString();
        if (src.length() < 2 || src.length() > 2000) return;
        if (!plainText(cs)) return;
        String tr = Translator.get(src);
        if (tr == null) {
            if (shouldTranslate(src)) Translator.submit(src);
            return;
        }
        if (tr.equals(src)) return;
        String out = wrap(src, tr);
        args[idx] = (o instanceof String) ? out : rebuild(cs, out);
    }

    /** Toast：一闪而过的提示也必须中文。 */
    private static void installToastHooks(ClassLoader cl) {
        try {
            Class<?> tc = XposedHelpers.findClass("android.widget.Toast", cl);
            XposedHelpers.findAndHookMethod(tc, "setText", CharSequence.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (!Config.enabled() || Config.paused()) return;
                    try { inline(p.args, 0); } catch (Throwable ignore) { }
                }
            });
            Log("toast hooks ok");
        } catch (Throwable t) {
            Log("toast hooks skip: " + t);
        }
    }

    /** 网页里的文字：注入一段 JS，把正文文本节点换成缓存里的译文（通路口令 <-> 页面）。 */
    public static class WebBridge {
        @android.webkit.JavascriptInterface
        public String t(String s) {
            try {
                if (!Config.enabled() || Config.paused() || s == null || s.length() > 500) return "";
                String tr = Translator.get(s.trim());
                if (tr == null || tr.equals(s)) return "";
                return Config.bilingual() ? wrap(s.trim(), tr) : tr;
            } catch (Throwable t) {
                return "";
            }
        }

        @android.webkit.JavascriptInterface
        public void q(String s) {
            try {
                if (!Config.enabled() || Config.paused() || s == null) return;
                String k = s.trim();
                if (k.length() < 2 || k.length() > 500) return;
                if (shouldTranslate(k)) Translator.submit(k);
            } catch (Throwable ignore) { }
        }
    }

    private static final String JS_WEB =
        "(function(){try{var B=window.__fdtr_bridge;if(!B)return;" +
        "var w=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false),n,c=0;" +
        "while((n=w.nextNode())&&c<800){var t=n.nodeValue;if(!t)continue;t=t.replace(/^\\s+|\\s+$/g,'');" +
        "if(t.length<2||t.length>300)continue;if(!/[A-Za-z]{3}/.test(t))continue;c++;" +
        "var v=B.t(t);if(v&&v.length>0){n.nodeValue=v;}else{B.q(t);}}" +
        "try{if(document.title){var tv=B.t(document.title);if(tv&&tv.length>0)document.title=tv;}}catch(e2){}" +
        "}catch(e){}})();";

    private static void installWebViewHooks(ClassLoader cl) {
        try {
            Class<?> wc = XposedHelpers.findClass("android.webkit.WebViewClient", cl);
            XposedHelpers.findAndHookMethod(wc, "onPageFinished",
                    android.webkit.WebView.class, String.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (!Config.enabled() || Config.paused()) return;
                    final android.webkit.WebView wv = (android.webkit.WebView) p.args[0];
                    final Handler h = ui();
                    if (wv == null || h == null) return;
                    for (int k = 0; k < 3; k++) {
                        final int delay = 500 + k * 1600;
                        h.postDelayed(new Runnable() {
                            @Override public void run() {
                                try {
                                    if (!Config.enabled() || Config.paused()) return;
                                    wv.addJavascriptInterface(new WebBridge(), "__fdtr_bridge");
                                    wv.evaluateJavascript(JS_WEB, null);
                                } catch (Throwable ignore) { }
                            }
                        }, delay);
                    }
                }
            });
            Log("webview hooks ok");
        } catch (Throwable t) {
            Log("webview hooks skip: " + t);
        }
    }

    /** 等译文的控件：译文一到就直接 setText 回去，免去 a.recreate() 的闪烁与掉滚动位置。 */
    private static final java.util.Map<String, java.lang.ref.WeakReference<android.widget.TextView>> tvWait
            = new java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<android.widget.TextView>>();

    /** 把译文回填到等待中的控件；返回 true 表示已经处理（不需要再重建界面）。 */
    private static boolean applyWaiter(final String src, final String dst) {
        final java.lang.ref.WeakReference<android.widget.TextView> ref = tvWait.remove(src);
        if (ref == null) return false;
        final android.widget.TextView tv = ref.get();
        if (tv == null) return false;
        final Handler h = ui();
        if (h == null) return false;
        h.post(new Runnable() {
            @Override public void run() {
                try {
                    CharSequence cur = tv.getText();
                    if (cur != null && !cur.toString().equals(src) && cur.toString().indexOf(src) < 0) return;
                    tv.setText(rebuild(cur, wrap(src, dst)));
                } catch (Throwable ignore) { }
            }
        });
        return true;
    }

    /** 通知栏标题/正文：用户看不到中文的一个大缺口。 */
    private static void installNotificationHooks(ClassLoader cl) {
        try {
            final XC_MethodHook h = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (!Config.enabled() || Config.paused()) return;
                    try {
                        Object o = p.args[0];
                        String src = (o instanceof CharSequence) ? o.toString() : null;
                        inline(p.args, 0);
                        if (src != null && p.args[0] != o) Log("NOTIF: [" + clip(src) + "] -> [" + clip(String.valueOf(p.args[0])) + "]");
                    } catch (Throwable ignore) { }
                }
            };
            Class<?> b = XposedHelpers.findClass("android.app.Notification$Builder", cl);
            String[] setters = {"setContentTitle", "setContentText", "setSubText", "setTicker", "setContentInfo"};
            for (String m : setters) {
                try { XposedHelpers.findAndHookMethod(b, m, CharSequence.class, h); } catch (Throwable ignore) { }
            }
            try {
                Class<?> rv = XposedHelpers.findClass("android.widget.RemoteViews", cl);
                XposedHelpers.findAndHookMethod(rv, "setCharSequence", int.class, CharSequence.class,
                        new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                if (!Config.enabled() || Config.paused()) return;
                                try { inline(p.args, 1); } catch (Throwable ignore) { }
                            }
                        });
            } catch (Throwable ignore) { }
            Log("notification hooks ok");
        } catch (Throwable t) {
            Log("notification hooks skip: " + t);
        }
    }

    /**
     * 画布上的字：图表、游戏、自绘控件根本不经过 TextView，只能从 Canvas.drawText 下手。
     * 这里只认缓存命中（绝不在这里发网络请求），未命中交给后台翻，下一次绘制自然变中文。
     */
    private static void installCanvasHooks(ClassLoader cl) {
        try {
            final XC_MethodHook h = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (!Config.enabled() || Config.paused()) return;
                    try {
                        Object o = p.args[0];
                        if (o == null) return;
                        String src = o.toString();
                        int n = src.length();
                        if (n < 2 || n > 300) return;
                        String tr = Translator.get(src);
                        if (tr == null) {
                            if (shouldTranslate(src)) Translator.submit(src);
                            return;
                        }
                        if (tr.equals(src)) return;
                        String out = wrap(src, tr);
                        // 自绘控件按原文宽度排版，译文明显更宽会把布局挤破，这种情况放过
                        android.graphics.Paint paint = null;
                        for (int i = 1; i < p.args.length; i++) {
                            if (p.args[i] instanceof android.graphics.Paint) { paint = (android.graphics.Paint) p.args[i]; break; }
                        }
                        if (paint != null) {
                            try {
                                float wSrc = paint.measureText(src), wDst = paint.measureText(out);
                                if (wSrc > 0 && wDst > wSrc * 1.8f) return;
                            } catch (Throwable ignore) { }
                        }
                        p.args[0] = (o instanceof String) ? out : rebuild((CharSequence) o, out);
                    } catch (Throwable ignore) { }
                }
            };
            Class<?> cv = XposedHelpers.findClass("android.graphics.Canvas", cl);
            boolean ok = false;
            try {
                XposedHelpers.findAndHookMethod(cv, "drawText",
                        String.class, float.class, float.class, android.graphics.Paint.class, h);
                ok = true;
            } catch (Throwable ignore) { }
            try {
                XposedHelpers.findAndHookMethod(cv, "drawText",
                        CharSequence.class, int.class, int.class, float.class, float.class,
                        android.graphics.Paint.class, h);
                ok = true;
            } catch (Throwable ignore) { }
            if (ok) Log("canvas hooks ok");
        } catch (Throwable t) {
            Log("canvas hooks skip: " + t);
        }
    }

    private static boolean isUserTyping(Activity a) {
        try {
            android.view.View root = a.getWindow().peekDecorView();
            if (root == null) return false;
            android.view.View f = root.findFocus();
            if (f instanceof android.widget.EditText) return true;
            android.view.WindowInsets ins = root.getRootWindowInsets();
            if (ins != null && android.os.Build.VERSION.SDK_INT >= 30) {
                if (ins.isVisible(android.view.WindowInsets.Type.ime())) return true;
            }
        } catch (Throwable ignore) { }
        return false;
    }


    /** 清空按原文字符位置记录的 span/annotation，避免译文变短后区间越界。 */
    private static void dropSpans(Object ast) {
        try {
            Object ss = XposedHelpers.getObjectField(ast, "spanStylesOrNull");
            if (ss != null && !((java.util.List<?>) ss).isEmpty()) {
                XposedHelpers.setObjectField(ast, "spanStylesOrNull", null);
            }
        } catch (Throwable ignore) { }
        try {
            Object ps = XposedHelpers.getObjectField(ast, "paragraphStylesOrNull");
            if (ps != null && !((java.util.List<?>) ps).isEmpty()) {
                XposedHelpers.setObjectField(ast, "paragraphStylesOrNull", null);
            }
        } catch (Throwable ignore) { }
        try {
            Object an = XposedHelpers.getObjectField(ast, "annotations");
            if (an != null && !((java.util.List<?>) an).isEmpty()) {
                XposedHelpers.setObjectField(ast, "annotations", java.util.Collections.emptyList());
            }
        } catch (Throwable ignore) { }
    }

    /** 取出构造参里的第一个 String（AnnotatedString 的所有构造器首参都是原文）。 */
    private static String firstString(Object[] args) {
        if (args == null) return null;
        for (Object a : args) {
            if (a instanceof String) return (String) a;
        }
        return null;
    }

    /** 需要翻译的判据：含拉丁字母、不含已存在的中日韩字符、不是 URL/包名/版本号。 */
    /**
     * 单 token、短、无空格 → 多半是应用/项目专名（Buddy / Immich / Element），保留英文并括号给中文。
     * 全大写（ANDROID / WINDOWS / INSTALL）不算专名，是界面标签，直接翻，不加括号。
     */
    static boolean isNameLike(String s) {
        int n = s.length();
        if (n < 2 || n > 12) return false;
        boolean lower = false;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '-') return false;
            if (c >= 'a' && c <= 'z') lower = true;
        }
        return lower;
    }

    static boolean shouldTranslate(String s) {
        int n = s.length();
        if (n < 2 || n > 2000) return false;
        boolean latin = false;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3040 && c <= 0x30FF)
                    || (c >= 0xAC00 && c <= 0xD7AF)) {
                return false;
            }
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) latin = true;
        }
        if (!latin) return false;
        if (SIZE.matcher(s).matches()) return false;
        if (NUM_UNIT.matcher(s).matches()) return false;
        if (ASCII_ONLY.matcher(s).matches()) {
            if (HAS_SEP.matcher(s).matches()) return false;
            if (VERSION.matcher(s).matches()) return false;
        }
        return true;
    }

    private static String clip(String s) {
        return s.length() <= 60 ? s : s.substring(0, 57) + "...";
    }

    private static void Log(String m) {
        android.util.Log.i(TAG, m);
    }

    /** 开关持久化在 F-Droid 自己的 prefs 里（同 uid 可读写）。 */
    private static void loadPrefs(Application a) {
        try {
            android.content.SharedPreferences sp = a.getSharedPreferences(Config.PREFS, 0);
            Config.setEnabled(sp.getBoolean("enabled", true));
            Config.setPaused(sp.getBoolean("paused", false));
            Config.setClearCacheAt(sp.getLong("clearCacheAt", 0L));
            Config.setSkipNames(sp.getBoolean("skipNames", true));
            Config.setDebug(sp.getBoolean("debug", false));
            Config.setParallel(sp.getBoolean("parallel", true));
            Config.setBilingual(sp.getBoolean("bilingual", false));
            Config.setLlm(sp.getBoolean("useLlm", false));
            Config.setLlmBase(sp.getString("llmBase", "https://api.4600655.xyz/v1"));
            Config.setLlmKey(sp.getString("llmKey", ""));
            Config.setLlmModel(sp.getString("llmModel", "deepseek-flash"));
            String eng = sp.getString("engine", "bing");
            if ("mymemory".equals(eng) && !sp.getBoolean("engineMigrated", false)) {
                eng = "bing";   // 老版本默认是 mymemory，迁移到 bing
                sp.edit().putString("engine", eng).putBoolean("engineMigrated", true).commit();
            }
            Config.setEngine(eng);
            Log("prefs loaded enabled=" + Config.enabled() + " clearAt=" + Config.clearCacheAt());
        } catch (Throwable t) {
            Log("prefs err " + t);
        }
    }

    /** 撤回/恢复后让当前页面立刻重绘：清掉"已见过"状态并 recreate 一次。 */
    private static void forceRefresh() {
        try {
            lastSeen = -1;
            synchronized (Main.class) { firstPendingAt = 0L; }
            try { REFRESH.clear(); } catch (Throwable t) {}
            ui().postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        Activity a = cur == null ? null : cur.get();
                        if (a != null && !a.isFinishing()) {
                            Log("force refresh -> recreate " + a.getClass().getName());
                            a.recreate();
                        }
                    } catch (Throwable t) {
                        Log("force refresh err " + t);
                    }
                }
            }, 350L);
        } catch (Throwable t) {
            Log("forceRefresh err " + t);
        }
    }

    /** 设置页通过显式广播推送变更；收到后落盘，下次启动即可恢复。 */
    private static void registerCfgReceiver(final Application a) {
        try {
            android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context c, android.content.Intent i) {
                    try {
                        android.content.SharedPreferences.Editor e =
                                a.getSharedPreferences(Config.PREFS, 0).edit();
                        if (i.hasExtra("enabled")) {
                            boolean v = i.getBooleanExtra("enabled", true);
                            Config.setEnabled(v);
                            e.putBoolean("enabled", v);
                        }
                        if (i.hasExtra("engine")) {
                            String en = i.getStringExtra("engine");
                            Config.setEngine(en);
                            e.putString("engine", en);
                        }
                        if (i.hasExtra("debug")) {
                            boolean v = i.getBooleanExtra("debug", false);
                            Config.setDebug(v);
                            e.putBoolean("debug", v);
                        }
                        if (i.hasExtra("useLlm")) {
                            boolean v = i.getBooleanExtra("useLlm", false);
                            Config.setLlm(v);
                            e.putBoolean("useLlm", v);
                        }
                        if (i.hasExtra("llmKey")) {
                            String v = i.getStringExtra("llmKey");
                            if (v != null) { Config.setLlmKey(v); e.putString("llmKey", v); }
                        }
                        if (i.hasExtra("llmBase")) {
                            String v = i.getStringExtra("llmBase");
                            if (v != null) { Config.setLlmBase(v); e.putString("llmBase", v); }
                        }
                        if (i.hasExtra("llmModel")) {
                            String v = i.getStringExtra("llmModel");
                            if (v != null) { Config.setLlmModel(v); e.putString("llmModel", v); }
                        }
                        if (i.hasExtra("parallel")) {
                            boolean v = i.getBooleanExtra("parallel", true);
                            Config.setParallel(v);
                            e.putBoolean("parallel", v);
                        }
                        if (i.hasExtra("skipNames")) {
                            boolean v = i.getBooleanExtra("skipNames", true);
                            Config.setSkipNames(v);
                            e.putBoolean("skipNames", v);
                        }
                        if (i.hasExtra("bilingual")) {
                            boolean v = i.getBooleanExtra("bilingual", false);
                            Config.setBilingual(v);
                            e.putBoolean("bilingual", v);
                            forceRefresh();
                        }
                        if (i.hasExtra("paused")) {
                            boolean v = i.getBooleanExtra("paused", false);
                            Config.setPaused(v);
                            e.putBoolean("paused", v);
                            Log("paused=" + v + " -> force refresh");
                            forceRefresh();
                        }
                        if (i.hasExtra("bounce")) {
                            forceRefresh();
                        }
                        if (i.getBooleanExtra("queryStat", false)) {
                            Translator.report(true);
                        }
                        if (i.getBooleanExtra("queryProbe", false)) {
                            sendProbe(a);
                        }
                        if (i.hasExtra("queryStatus")) {
                            Prewarm.sendStatus(a);
                        }
                        if (i.hasExtra("prewarm")) {
                            int m = i.getIntExtra("prewarm", 1);
                            long req = i.getLongExtra("req", 0L);
                            Log("prewarm requested mode=" + m + " req=" + req);
                            Prewarm.start(a, m, req);
                        }
                        if (i.hasExtra("clearCacheAt")) {
                            long t = i.getLongExtra("clearCacheAt", 0L);
                            Config.setClearCacheAt(t);
                            e.putLong("clearCacheAt", t);
                            Translator.clearNow();
                        }
                        e.apply();
                        Log("cfg broadcast enabled=" + Config.enabled());
                    } catch (Throwable t) {
                        Log("cfg recv err " + t);
                    }
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter(Config.ACTION);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                a.registerReceiver(r, f, android.content.Context.RECEIVER_EXPORTED);
            } else {
                a.registerReceiver(r, f);
            }
            Log("cfg receiver registered");
        } catch (Throwable t) {
            Log("cfg receiver err " + t);
        }
    }

    /**
     * Compose 文本层 hook。类名不能写死：Compose Multiplatform 的类叫
     * androidx$compose$ui$text$AnnotatedString。先试常见名，再从目标 APK 的 dex 里扫。
     */
    private static void installComposeHooks(Application app, ClassLoader cl) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<String>();
        names.add(AST);
        names.add("androidx$compose$ui$text$AnnotatedString");
        // 诊断：这个 ClassLoader 到底能不能加载它
        try {
            Log("cl=" + cl.getClass().getName() + " parent=" + cl.getParent());
        } catch (Throwable ignore) { }
        try {
            Class<?> c = Class.forName("androidx.compose.ui.text.AnnotatedString", false, cl);
            Log("forName ok " + c);
        } catch (Throwable t) {
            Log("forName fail " + t);
        }
        int hooked = 0;
        for (String n : names) {
            try {
                Class<?> ast = XposedHelpers.findClass(n, cl);
                XposedBridge.hookAllConstructors(ast, composeCtorHook());
                Log("AnnotatedString found: " + ast);
                hooked++;
            } catch (Throwable t) {
                Log("hook skip " + n + ": " + t);
            }
        }
        if (hooked == 0) {
            // 常见名都不在（R8 全改名 / Compose Multiplatform）：扫 dex 找真名。
            // 扫 classes*.dex 要 500~700ms，绝不能放在 Application.onCreate 的主线程上，
            // 否则冷启动白等半秒 —— 挪后台，扫到再补 hook。
            final ClassLoader fcl = cl;
            final Application fapp = app;
            try {
                new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            long t0 = System.currentTimeMillis();
                            java.util.List<String> found = ComposeText.discover(fapp);
                            Log("compose discover bg: " + found.size() + " names in "
                                    + (System.currentTimeMillis() - t0) + "ms");
                            for (String n : found) {
                                try {
                                    Class<?> ast = XposedHelpers.findClass(n, fcl);
                                    XposedBridge.hookAllConstructors(ast, composeCtorHook());
                                    Log("AnnotatedString(bg) hooked: " + ast);
                                } catch (Throwable ignore) { }
                            }
                        } catch (Throwable t) {
                            Log("compose discover bg fail " + t);
                        }
                    }
                }, "fdtrans-dexscan").start();
            } catch (Throwable t) {
                Log("compose discover bg start fail " + t);
            }
        }
        Log("compose hooks installed: " + hooked + " / " + names.size());
        installParagraphHooks(cl);
        installPlainTextCacheHooks(cl);
        installResourceHooks();
        installLayoutHooks();
        installLauncherHooks(app, cl);
        if (Config.debug()) installDiagHooks(cl);
        int structOk = 0;
        if (hooked == 0) structOk = installStructuralHooks(app, cl);
        probeAndReport(app, hooked, structOk);
    }

    /**
     * 通用兜底通路：hook android.content.res.Resources#getString(int) / getText(int)。
     * 系统类名不会被 R8 改，所以混淆应用（yuki 这类 Compose 全改名）也能吃到这条通路：
     * 界面上任何来自 resources.arsc 的文案都会在这里经过一次翻译。
     * 带 % 的格式串一律放过，避免参数格式化崩溃。
     */
    /**
     * 资源通路的准入判断。这里的每一道闸都是被真实崩溃打出来的：
     * ShizuStore 把 getString(app_name) 拼进 HTTP User-Agent，译文里的全角括号
     * （U+FF08）让 OkHttp 抛 IllegalArgumentException: Unexpected char 0xff08，
     * 后台线程异常直接把应用带走（表现为"翻译完打不开"）。
     */
    private static boolean resSafe(Object res, XC_MethodHook.MethodHookParam param, String src) {
        try {
            if (src == null) return false;
            if (src.length() < 2 || src.length() > 400) return false;
            if (src.indexOf('%') >= 0 || src.indexOf("://") >= 0) return false;
            // 资源属于「别的包」时（商店列表里读别的应用图标/名字），是纯展示用途，
            // 短词与应用名都允许翻 —— 1.19.2 一刀切挡短词，把商店列表的应用名全退回英文了。
            boolean foreign = false;
            String resPkg = null;
            try {
                Object a0 = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                if (a0 instanceof Integer && res instanceof android.content.res.Resources) {
                    resPkg = ((android.content.res.Resources) res).getResourcePackageName((Integer) a0);
                    Object selfObj = Class.forName("android.app.ActivityThread")
                            .getMethod("currentPackageName").invoke(null);
                    String self = selfObj instanceof String ? (String) selfObj : null;
                    foreign = resPkg != null && self != null && !resPkg.equals(self);
                }
            } catch (Throwable ignore) { }
            // 单个 token（无空白且是标识符形状）= 品牌名/键名/Action：本包内不翻（会被拼进协议头），别的包的展示名可以翻
            if (!foreign && src.indexOf(' ') < 0 && src.indexOf('\n') < 0
                    && src.matches("^[A-Za-z][A-Za-z0-9._-]*$")) return false;
            // 按资源名再挡一遍协议相关的键
            try {
                Object a0 = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                if (a0 instanceof Integer && res instanceof android.content.res.Resources) {
                    String name = ((android.content.res.Resources) res).getResourceName((Integer) a0);
                    if (name != null) {
                        String n = name.toLowerCase();
                        boolean risk = !foreign;
                        if (risk && (n.contains("app_name") || n.contains("application_name") || n.contains("user_agent")
                                || n.contains("package_name") || n.contains("action") || n.contains("scheme")
                                || n.contains("authority") || n.endsWith("_url") || n.contains("_host")
                                || n.contains("_domain") || n.endsWith("_key") || n.contains("_token")
                                || n.contains("api") || n.contains("mime"))) {
                            return false;
                        }
                    }
                }
            } catch (Throwable ignore) { }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 布局通路：Compose 的段落最终都交给 android.text.StaticLayout 排版。
     * StaticLayout / StaticLayout$Builder 是框架类，永远不被 R8 改名，
     * 所以这条通路能覆盖「Compose 类被混淆到猜不出名字」的应用（canta 就是这样：
     * compose hooks installed: 0/2、struct=0，界面一条都翻不了）。
     * 在 obtain() 换掉 CharSequence 再排版，度量和换行按译文算，不会错位。
     */
    private static volatile int LAY_SEEN = 0;

    private static void installLayoutHooks() {
        try {
            Class<?> b = Class.forName("android.text.StaticLayout$Builder");
            XC_MethodHook h = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length < 3) return;
                        if (!(param.args[0] instanceof CharSequence)) return;
                        CharSequence cs = (CharSequence) param.args[0];
                        // 注意：Compose 传进来的就是 SpannableString（Spanned），不能因为带 span 就跳过；
                        // 我们把 args[0] 换成一个普通 String，span 自然丢弃，不会出现 range 越界的崩溃。
                        String src = cs.toString();
                        if (src.length() < 2 || src.length() > 2000) return;
                        if (LAY_SEEN < 40) {
                            LAY_SEEN++;
                            Log("LAY[" + LAY_SEEN + "] " + src.substring(0, Math.min(48, src.length())));
                        }
                        String tr = translate(src, "layout");
                        if (tr == null || tr.equals(src)) {
                            // 未命中：已经排队去翻了，但 Compose 不会因为缓存变了就重排，
                            // 所以这里也要触发一次（内部有 2.5s/每页 12 次/空闲回补 的节流）。
                            maybeRefresh();
                            return;
                        }
                        // 必须保住类型：Compose 后面会把它 cast 回 Spannable/Spanned，
                        // 直接塞普通 String 会让进程静默退出（canta 实测 am start 后 pidof 空）。
                        if (cs instanceof android.text.Spanned) {
                            param.args[0] = new android.text.SpannableString(tr);
                        } else {
                            param.args[0] = tr;
                        }
                        param.args[1] = 0;
                        param.args[2] = tr.length();
                        Log("LAYREPL: [" + clip(src) + "] -> [" + clip(tr) + "]");
                    } catch (Throwable t) { }
                }
            };
            XposedBridge.hookAllMethods(b, "obtain", h);
            XposedBridge.hookAllConstructors(Class.forName("android.text.StaticLayout"), h);
            Log("layout hooks ok: StaticLayout.Builder.obtain + StaticLayout ctor");
        } catch (Throwable t) {
            Log("layout hooks fail: " + t);
        }
    }

    // ---------------- 桌面长按菜单：注入「加入翻译」 ----------------

    private static volatile Object launcherMine;

    /** 桌面（Oplus/Trebuchet 系 launcher3 分支）长按图标菜单里加一项。 */
    private static void installLauncherHooks(Application app, ClassLoader cl) {
        String pkg = app.getPackageName();
        if (!pkg.equals("com.android.launcher") && !pkg.equals("com.android.launcher3")
                && !pkg.contains("launcher")) return;
        try {
            final Class<?> popup = XposedHelpers.findClass(
                    "com.android.launcher3.popup.PopupContainerWithArrow", cl);
            final Class<?> scCls = XposedHelpers.findClass(
                    "com.android.launcher3.popup.SystemShortcut", cl);
            final Class<?> appInfoCls = XposedHelpers.findClass(
                    "com.android.launcher3.popup.SystemShortcut$AppInfo", cl);

            XposedBridge.hookAllMethods(popup, "populateAndShow", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!Config.enabled()) return;
                    try {
                        java.util.List list = null;
                        for (Object a : p.args) {
                            if (a instanceof java.util.List) list = (java.util.List) a;
                        }
                        if (list == null || list.isEmpty()) {
                            Log("launcher inject: no shortcut list");
                            return;
                        }
                        Object proto = null;
                        for (Object o : list) {
                            if (scCls.isInstance(o) && o.getClass().getName().contains("AppInfo")) { proto = o; break; }
                        }
                        if (proto == null) {
                            for (Object o : list) {
                                if (scCls.isInstance(o)) { proto = o; break; }
                            }
                        }
                        if (proto == null) return;
                        Object target = XposedHelpers.getObjectField(proto, "mTarget");
                        Object itemInfo = XposedHelpers.getObjectField(proto, "mItemInfo");
                        Object view = XposedHelpers.getObjectField(proto, "mOriginalView");
                        Object mine = XposedHelpers.newInstance(appInfoCls, target, itemInfo, view);
                        launcherMine = mine;
                        list.add(mine);
                        Log("launcher shortcut injected, total=" + list.size()
                                + " pkg=" + pkgOf(itemInfo));
                    } catch (Throwable t) {
                        Log("launcher inject err " + t);
                    }
                }
            });

            // 菜单文字：把这一项的标题换成「加入翻译」
            XposedBridge.hookAllMethods(scCls, "getIconAndLabelForPopupListWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (launcherMine == null || p.thisObject != launcherMine) return;
                    Object item = p.getResult();
                    if (item == null) return;
                    if (!setPopupTitle(item, "加入翻译")) Log("launcher title patch failed");
                }
            });

            // 点击：改成加进作用域
            XposedBridge.hookAllMethods(appInfoCls, "onClick", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!Config.enabled()) return;
                    if (launcherMine == null || p.thisObject != launcherMine) return;
                    p.setResult(null);
                    Object self = p.thisObject;
                    String pkgName = pkgOf(XposedHelpers.getObjectField(self, "mItemInfo"));
                    try {
                        Object target = XposedHelpers.getObjectField(self, "mTarget");
                        XposedHelpers.callStaticMethod(scCls, "dismissTaskMenuView", target);
                    } catch (Throwable t) {
                        Log("dismiss menu err " + t);
                    }
                    Log("launcher tap on " + pkgName);
                    if (pkgName != null) addScopeFromLauncher(app, pkgName);
                }
            });
            Log("launcher hooks ok");
        } catch (Throwable t) {
            Log("launcher hooks err " + t);
        }
    }

    /** 从 ItemInfo 取目标包名（launcher3 各分支方法名不一致，逐个试）。 */
    private static String pkgOf(Object itemInfo) {
        if (itemInfo == null) return null;
        String[] m = {"getTargetPackage", "getTargetComponent"};
        for (String n : m) {
            try {
                Object r = XposedHelpers.callMethod(itemInfo, n);
                if (r instanceof String) return (String) r;
                if (r instanceof android.content.ComponentName) {
                    return ((android.content.ComponentName) r).getPackageName();
                }
            } catch (Throwable ignore) { }
        }
        return null;
    }

    /** 反射改 PopupListItem 的标题（COUI 的类在不同机型字段名不同）。 */
    private static boolean setPopupTitle(Object item, String title) {
        String[] setters = {"setTitle", "setText", "setLabel"};
        for (String n : setters) {
            try {
                XposedHelpers.callMethod(item, n, title);
                return true;
            } catch (Throwable ignore) { }
        }
        String[] fields = {"title", "mTitle", "text", "mText", "label", "mLabel", "name", "mName"};
        for (String f : fields) {
            try {
                java.lang.reflect.Field fd = item.getClass().getDeclaredField(f);
                fd.setAccessible(true);
                if (fd.getType() == String.class || CharSequence.class.isAssignableFrom(fd.getType())) {
                    fd.set(item, title);
                    return true;
                }
            } catch (Throwable ignore) { }
        }
        return false;
    }

    /** 长按菜单点「加入翻译」→ 写 LSPosed 作用域 → 重启 lspd → 杀掉该应用，下次打开即中文。 */
    private static void addScopeFromLauncher(final android.content.Context ctx, final String pkg) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    java.util.Set<String> all = Scope.read(ctx);
                    if (all.contains(pkg)) {
                        msg = "已在翻译列表：" + Scope.shortName(pkg);
                    } else {
                        all.add(pkg);
                        boolean ok = Scope.apply(ctx, all);
                        Scope.restartLspd();
                        try { Scope.su("am force-stop " + pkg + " 2>/dev/null"); } catch (Throwable ignore) { }
                        msg = ok ? ("已加入翻译：" + Scope.shortName(pkg)) : "加入失败（root 未授权？）";
                    }
                } catch (Throwable t) {
                    msg = "加入失败：" + t;
                }
                final String m = msg;
                ui().post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            android.widget.Toast.makeText(ctx, m, android.widget.Toast.LENGTH_LONG).show();
                        } catch (Throwable ignore) { }
                    }
                });
                Log(m);
            }
        }).start();
    }

    private static void installResourceHooks() {
        try {
            Class<?> rc = Class.forName("android.content.res.Resources");
            XC_MethodHook h = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!Config.enabled() || Config.paused()) return;
                    try {
                        Object r = param.getResult();
                        if (!(r instanceof String)) return;
                        String src = (String) r;
                        if (!resSafe(param.thisObject, param, src)) return;
                        String tr = translate(src, "res");
                        if (tr != null && !tr.equals(src)) param.setResult(tr);
                    } catch (Throwable ignore) { }
                }
            };
            XposedBridge.hookAllMethods(rc, "getString", h);
            XposedBridge.hookAllMethods(rc, "getText", h);
            Log("resource hooks ok: Resources.getString/getText");
        } catch (Throwable t) {
            Log("resource hook skip " + t);
        }
    }

    /** 能力探测：把「这个应用能不能翻」的结果广播给模块主界面。 */
    private static volatile String lastProbe;
    private static volatile int lastNamed, lastStruct;
    private static volatile boolean tvOk;

    private static void probeAndReport(Application app, int named, int struct) {
        lastNamed = named;
        lastStruct = struct;
        try {
            lastProbe = Dex.probe(app, tvOk);
        } catch (Throwable t) {
            lastProbe = "探测失败：" + t;
        }
        Log("probe: named=" + named + " struct=" + struct + " tv=" + tvOk + " para=" + paraHooks
                + " textcache=" + textCacheHooks + " · " + lastProbe);
        // 落盘：主界面/终端都能事后查，不依赖前台
        try {
            java.io.File f = new java.io.File(app.getFilesDir(), "fdtrans-probe.txt");
            java.io.FileWriter w = new java.io.FileWriter(f, false);
            w.write("pkg=" + app.getPackageName() + "\n");
            w.write("named=" + named + "\n");
            w.write("struct=" + struct + "\n");
            w.write("tv=" + tvOk + "\n");
            w.write("at=" + System.currentTimeMillis() + "\n");
            w.write("para=" + paraHooks + "\n");
            w.write("textcache=" + textCacheHooks + "\n");
            w.write("probe=" + lastProbe + "\n");
            w.close();
            // 目标应用私有目录，模块主界面用 root 读
            Runtime.getRuntime().exec(new String[]{"sh", "-c",
                    "chmod 644 '" + f.getAbsolutePath() + "'"}).waitFor();
        } catch (Throwable t) {
            Log("probe write fail " + t);
        }
        sendProbe(app);
    }

    static void sendProbe(Application app) {
        try {
            android.content.Intent i = new android.content.Intent(Config.PROBE);
            i.setPackage(Config.SELF);
            i.putExtra("pkg", app.getPackageName());
            i.putExtra("named", lastNamed);
            i.putExtra("struct", lastStruct);
            i.putExtra("tv", tvOk);
            i.putExtra("probe", lastProbe);
            app.sendBroadcast(i);
        } catch (Throwable t) {
            Log("sendProbe fail " + t);
        }
    }

    /**
     * 名字被 R8 混淆的应用（Compose Multiplatform 之类）：按构造函数签名找 AnnotatedString，
     * 再用反射找那个 String 字段（名字可能是 a/b/c），把 List 字段清空防止 span 越界。
     */
    private static int installStructuralHooks(Application app, ClassLoader cl) {
        java.util.List<String> cands;
        try {
            cands = Dex.annotatedStringCandidates(app);
        } catch (Throwable t) {
            Log("struct discover fail " + t);
            return 0;
        }
        Log("struct candidates: " + cands);
        int ok = 0;
        for (String n : cands) {
            try {
                Class<?> c = XposedHelpers.findClass(n, cl);
                if (textFieldOf(c) == null) {
                    Log("struct skip (no String field): " + n);
                    continue;
                }
                XposedBridge.hookAllConstructors(c, structuralCtorHook());
                Log("struct hooked: " + c);
                ok++;
            } catch (Throwable t) {
                Log("struct hook skip " + n + ": " + t);
            }
        }
        Log("structural hooks installed: " + ok);
        return ok;
    }

    /**
     * 新版 Compose（1.9 起）的纯 String 文本根本不构造 AnnotatedString：
     * BasicText(String) → ParagraphLayoutCache(String,...) → AndroidParagraphIntrinsics(String,...)。
     * 所以再挂一层最深的排版入口，谁都要经过这里。
     */
    private static void installParagraphHooks(ClassLoader cl) {
        String[] names = {
                "androidx.compose.ui.text.platform.AndroidParagraphIntrinsics",
                "androidx$compose$ui$text$platform$AndroidParagraphIntrinsics"
        };
        int ok = 0;
        for (String n : names) {
            try {
                Class<?> c = XposedHelpers.findClass(n, cl);
                XposedBridge.hookAllConstructors(c, paragraphCtorHook());
                Log("paragraph hook ok: " + n);
                ok++;
            } catch (Throwable t) {
                Log("paragraph hook skip " + n + ": " + t);
            }
        }
        paraHooks = ok;
    }

    private static volatile int paraHooks;

    /**
     * Compose 1.9 的纯 String 文本从 BasicText 直接进 ParagraphLayoutCache(String, TextStyle, ...)，
     * 既不造 AnnotatedString 也不马上造 ParagraphIntrinsics（Vanillify 实测）。
     * 这里把入参 String 换掉，路径上没有 span 列表，不存在越界风险。
     */
    private static void installPlainTextCacheHooks(ClassLoader cl) {
        String[] names = {
                "androidx.compose.foundation.text.modifiers.ParagraphLayoutCache",
                "androidx.compose.foundation.text.modifiers.MultiParagraphLayoutCache"
        };
        int ok = 0;
        for (String n : names) {
            try {
                Class<?> c = XposedHelpers.findClass(n, cl);
                XposedBridge.hookAllConstructors(c, stringArgCtorHook("cache"));
                Log("text cache hook ok: " + n);
                ok++;
            } catch (Throwable t) {
                Log("text cache hook skip " + n + ": " + t);
            }
        }
        textCacheHooks = ok;
    }

    private static volatile int textCacheHooks;

    /** 目标进程自己没网时，定期收回模块 app 代翻的结果。 */
    private static java.util.concurrent.ExecutorService pumpEx;

    private static java.util.concurrent.ExecutorService pumpEx() {
        java.util.concurrent.ExecutorService e = pumpEx;
        if (e == null) {
            synchronized (Main.class) {
                if (pumpEx == null) {
                    pumpEx = java.util.concurrent.Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "fdtrans-pump");
                            t.setPriority(Thread.MIN_PRIORITY);
                            t.setDaemon(true);
                            return t;
                        }
                    });
                }
                e = pumpEx;
            }
        }
        return e;
    }

    /** 目标进程自己没网时，定期收回模块 app 代翻的结果。IO 一律放后台线程，不占 UI 线程。 */
    private static void startRemotePump() {
        final Handler h = ui();
        if (h == null) return;
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    pumpEx().execute(new Runnable() {
                        @Override
                        public void run() {
                            int n = 0;
                            try {
                                n = Translator.pumpRemote();
                            } catch (Throwable ignore) { }
                            if (n > 0) maybeRefresh();
                        }
                    });
                } catch (Throwable ignore) { }
                h.postDelayed(this, 2000L);
            }
        }, 2000L);
    }

    /** 通用的「构造函数第 0 个参数是 String 就翻译」hook。 */
    private static XC_MethodHook stringArgCtorHook(final String tag) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!Config.enabled() || Config.paused()) return;
                try {
                    Object[] a = param.args;
                    if (a == null || a.length == 0 || !(a[0] instanceof String)) return;
                    String src = (String) a[0];
                    String tr = translate(src, tag);
                    if (tr == null) return;
                    a[0] = tr;
                    Log("REPLACED(" + tag + "): [" + clip(src) + "] -> [" + clip(tr) + "]");
                    maybeRefresh();
                } catch (Throwable ignore) { }
            }
        };
    }

    /** 统一翻译入口：字典 → 判据 → 缓存 → 未命中就排队。返回 null 表示不改写。 */
    static String translate(String src, String tag) {
        if (src == null || src.length() < 2 || src.length() > 2000) return null;
        String tr = DICT.get(src);
        boolean fromDict = tr != null;
        if (tr == null) {
            if (!shouldTranslate(src)) {
                skip("rule", src);
                audit("SKIP:" + ruleOf(src), src);
                return null;
            }
            tr = Translator.get(src);
            if (tr == null) {
                Translator.submit(src);
                audit("MISS", src);
                return null;
            }
            audit("HIT", src);
        }
        if (tr.equals(src)) return null;
        if (fromDict && Translator.get(src) == null) Translator.put(src, tr);  // 只记一次，避免反复 +DONE 引发刷新循环
        if (!fromDict && Config.skipNames() && isNameLike(src)
                && !tr.contains(src) && !src.contains(tr)) {
            tr = src + "（" + tr + "）";
        }
        return tr;
    }

    /** 审计模式：把「界面上出现过、但没翻」的每一条都打出来，用来定位到底卡在哪一步。 */
    private static void audit(String why, String s) {
        if (!Config.debug()) return;
        Log("AUD " + why + " len=" + s.length() + " [" + clip(s) + "]");
    }

    /** 归类被规则挡掉的原因，输出给审计日志。 */
    private static String ruleOf(String s) {
        int n = s.length();
        if (n < 2) return "too-short";
        if (n > 2000) return "too-long";
        boolean latin = false;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3040 && c <= 0x30FF)
                    || (c >= 0xAC00 && c <= 0xD7AF)) return "has-cjk";
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) latin = true;
        }
        if (!latin) return "no-latin";
        if (SIZE.matcher(s).matches()) return "size";
        if (NUM_UNIT.matcher(s).matches()) return "num-unit";
        if (ASCII_ONLY.matcher(s).matches()) {
            if (HAS_SEP.matcher(s).matches()) return "id-like";
            if (VERSION.matcher(s).matches()) return "version";
        }
        return "other";
    }

    /** 诊断：确认 hook 到底落在哪个类、UI 走的是哪条文本通路。只在前 N 次打日志。 */
    private static final java.util.concurrent.atomic.AtomicInteger DIAG_N =
            new java.util.concurrent.atomic.AtomicInteger();

    private static void installDiagHooks(ClassLoader cl) {
        String[][] targets = {
                {"androidx.compose.ui.platform.AbstractComposeView", "setContent"},
                {"androidx.compose.ui.platform.AndroidComposeView", "onDraw"},
                {"androidx.compose.ui.text.MultiParagraphIntrinsics", "<init>"},
                {"androidx.compose.foundation.text.modifiers.ParagraphLayoutCache", "<init>"}
        };
        for (String[] t : targets) {
            try {
                Class<?> c = XposedHelpers.findClass(t[0], cl);
                XC_MethodHook h = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        if (DIAG_N.incrementAndGet() > 12) return;
                        Object a0 = (p.args != null && p.args.length > 0) ? p.args[0] : null;
                        Log("DIAG " + p.method.getName() + " a0="
                                + (a0 == null ? "null" : a0.getClass().getName() + "[" + clip(String.valueOf(a0)) + "]"));
                    }
                };
                if ("<init>".equals(t[1])) {
                    XposedBridge.hookAllConstructors(c, h);
                } else {
                    XposedBridge.hookAllMethods(c, t[1], h);
                }
                Log("diag ok " + t[0] + "#" + t[1]);
            } catch (Throwable e) {
                Log("diag skip " + t[0] + "#" + t[1] + ": " + e);
            }
        }
    }


    private static XC_MethodHook paragraphCtorHook() {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!Config.enabled() || Config.paused()) return;
                try {
                    Object[] a = param.args;
                    if (a == null || a.length < 2) return;
                    if (!(a[0] instanceof String)) return;
                    String src = (String) a[0];
                    if (src.length() < 2 || src.length() > 2000) return;
                    String tr = translate(src, "hook");
                    if (tr == null) return;
                    a[0] = tr;
                    // span 区间按原文长度算，译文长度不同会越界 → 直接清空
                    for (int i = 2; i < a.length && i < 4; i++) {
                        if (a[i] instanceof java.util.List && !((java.util.List) a[i]).isEmpty()) {
                            a[i] = java.util.Collections.emptyList();
                        }
                    }
                    Log("REPLACED(para): [" + clip(src) + "] -> [" + clip(tr) + "]");
                } catch (Throwable ignore) { }
            }
        };
    }

    private static final java.util.Map<Class<?>, java.lang.reflect.Field> TEXT_FIELDS =
            new java.util.HashMap<Class<?>, java.lang.reflect.Field>();

    private static java.lang.reflect.Field textFieldOf(Class<?> c) {
        synchronized (TEXT_FIELDS) {
            if (TEXT_FIELDS.containsKey(c)) return TEXT_FIELDS.get(c);
            java.lang.reflect.Field best = null, any = null;
            try {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (f.getType() != String.class) continue;
                    if (any == null) any = f;
                    if ("text".equals(f.getName())) { best = f; break; }
                }
            } catch (Throwable ignore) { }
            java.lang.reflect.Field r = best != null ? best : any;
            if (r != null) r.setAccessible(true);
            TEXT_FIELDS.put(c, r);
            return r;
        }
    }

    /** 把这类对象里所有 List 字段清空（AnnotatedString 的 spanStyles / annotations）。 */
    private static void clearLists(Object o) {
        try {
            for (java.lang.reflect.Field f : o.getClass().getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (!java.util.List.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                if (f.get(o) != null) f.set(o, null);
            }
        } catch (Throwable ignore) { }
    }

    private static XC_MethodHook structuralCtorHook() {
        return new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!Config.enabled() || Config.paused()) return;
                try {
                    String src = firstString(param.args);
                    if (src == null || src.length() == 0) return;
                    String tr = translate(src, "struct");
                    if (tr == null) return;
                    java.lang.reflect.Field tf = textFieldOf(param.thisObject.getClass());
                    if (tf == null) return;
                    clearLists(param.thisObject);
                    tf.set(param.thisObject, tr);
                    Log("REPLACED(struct): [" + clip(src) + "] -> [" + clip(tr) + "]");
                } catch (Throwable ignore) { }
            }
        };
    }

    private static XC_MethodHook composeCtorHook() {
        return new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!Config.enabled() || Config.paused()) return;
                try {
                    String src = firstString(param.args);
                    if (src == null || src.length() == 0) return;

                    String tr = translate(src, "hook");
                    if (tr == null) return;
                    dropSpans(param.thisObject);
                    XposedHelpers.setObjectField(param.thisObject, "text", tr);
                    Log("REPLACED: [" + clip(src) + "] -> [" + clip(tr) + "]");
                } catch (Throwable ignore) { }
            }
        };
    }

    /** 被规则挡下的文本：只在 debug 打开时打日志，按原因计数，避免刷屏。 */
    private static void skip(String why, String s) {
        if (!Config.debug()) return;
        int n = SKIPPED.incrementAndGet();
        if (n % 50 == 0) {
            Log("skip#" + n + " (" + why + ") e.g. [" + clip(s) + "]");
        }
    }
}
