package com.kxxy.fdtrans;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Set;

/**
 * 快捷设置磁贴：下拉通知栏点一下，就把「当前前台应用」加入翻译作用域。
 *
 * 为什么用磁贴而不是桌面长按：桌面长按需要在 launcher 进程里 hook（见 Main.installLauncherHooks），
 * 而 LSPosed 的作用域变更在部分 ROM 上要经 manager 走 Binder 才生效，直接改 db 不一定注入。
 * 磁贴在本模块自己的进程里跑，只依赖 root 读一次前台包名，稳定得多。
 */
public class AddTile extends TileService {

    private static final String TAG = "FDTrans";

    @Override
    public void onStartListening() {
        update("加入当前应用", Tile.STATE_INACTIVE);
    }

    private void update(String label, int state) {
        Tile t = getQsTile();
        if (t == null) return;
        try {
            t.setLabel(label);
            t.setState(state);
            t.updateTile();
        } catch (Throwable e) {
            Log.w(TAG, "tile update failed " + e);
        }
    }

    @Override
    public void onClick() {
        update("处理中…", Tile.STATE_INACTIVE);
        new Thread(new Runnable() {
            @Override
            public void run() {
                String pkg = foregroundPackage();
                if (pkg == null) {
                    toast("没读到前台应用（root 不可用？）");
                    update("加入当前应用", Tile.STATE_INACTIVE);
                    return;
                }
                try {
                    Set<String> want = Scope.read(AddTile.this);
                    if (want.contains(pkg)) {
                        toast(pkg + " 已在翻译列表里");
                        update("已在列表", Tile.STATE_INACTIVE);
                        return;
                    }
                    want.add(pkg);
                    if (Scope.apply(AddTile.this, want)) {
                        toast("已加入 " + pkg + "，重启该应用后生效");
                        update("已加入", Tile.STATE_ACTIVE);
                    } else {
                        toast("写入作用域失败，去设置页手动加");
                        update("失败", Tile.STATE_UNAVAILABLE);
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "tile add failed " + e);
                    toast("出错 " + e);
                    update("加入当前应用", Tile.STATE_INACTIVE);
                }
            }
        }).start();
    }

    /**
     * 从「最近任务」里找刚才用过的那个应用（设置页场景：用户正在本模块界面，
     * 真正想加的是切出去之前那个 app）。跳过桌面、SystemUI、设置与本模块自己。
     */
    public static String lastUsedPackage() {
        String out = Scope.su("dumpsys activity recents | grep -m12 'realActivity='");
        if (out == null) return null;
        String[] lines = out.split("\n");
        for (String line : lines) {
            int i = line.indexOf("realActivity=");
            if (i < 0) continue;
            String v = line.substring(i + "realActivity=".length()).trim();
            int sp = v.indexOf(' ');
            if (sp > 0) v = v.substring(0, sp);
            int slash = v.indexOf('/');
            String p = slash > 0 ? v.substring(0, slash) : v;
            if (p.length() == 0 || p.indexOf('.') < 0) continue;
            if (p.startsWith("com.kxxy.")) continue;
            if (p.startsWith("com.android.launcher")) continue;
            if (p.equals("com.android.systemui") || p.equals("com.android.settings")) continue;
            if (p.startsWith("com.oplus.") && p.contains("launcher")) continue;
            return p;
        }
        return null;
    }

    /** 读当前前台包名。第三方应用拿不到别的 app 的任务栈，所以走 root dumpsys。 */
    public static String foregroundPackage() {
        String out = Scope.su("dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'");
        if (out == null) return null;
        int i = out.indexOf(' ');
        while (i >= 0 && i < out.length()) {
            int j = out.indexOf(' ', i + 1);
            String tok = out.substring(i + 1, j < 0 ? out.length() : j).trim();
            if (tok.indexOf('/') > 0) {
                String p = tok.substring(0, tok.indexOf('/')).trim();
                if (p.length() > 0 && p.indexOf('.') > 0) return p;
            }
            i = j;
        }
        return null;
    }

    private void toast(final String s) {
        Log.i(TAG, "tile: " + s);
        try {
            android.os.Handler h = new android.os.Handler(getMainLooper());
            h.post(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(AddTile.this, s, Toast.LENGTH_LONG).show();
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
