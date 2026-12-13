package com.kxxy.fdtrans;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.Set;

/** 把配置推送到所有已加入作用域的进程（每个进程各自落盘一份 prefs）。 */
public final class Push {

    private static final String TAG = "FDTrans";

    private Push() {}

    public static void bool(Context ctx, Set<String> pkgs, String key, boolean v) {
        for (String p : pkgs) send(ctx, p, key, v, null);
    }

    public static void num(Context ctx, Set<String> pkgs, String key, long v) {
        for (String p : pkgs) send(ctx, p, key, null, Long.valueOf(v));
    }

    public static void str(Context ctx, Set<String> pkgs, String key, String v) {
        for (String p : pkgs) {
            try {
                Intent i = new Intent(Config.ACTION);
                i.setPackage(p);
                i.putExtra(key, v);
                ctx.sendBroadcast(i);
                Log.i(TAG, "push " + key + " -> " + p);
            } catch (Throwable t) {
                Log.w(TAG, "push failed " + p + ": " + t);
            }
        }
    }


    /**
     * 直接落盘到目标应用自己的 fdtrans-hook.xml（需要 root）。
     * 广播只在目标进程活着时才写盘，所以「应用没在跑的时候暂停」必须走这条路。
     */
    public static boolean persistPaused(Context ctx, String pkg, boolean v) {
        try {
            String path = "/data/data/" + pkg + "/shared_prefs/fdtrans-hook.xml";
            String xml = Scope.su("cat " + path + " 2>/dev/null");
            if (xml == null || xml.indexOf("</map>") < 0) {
                xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n</map>\n";
            }
            xml = xml.replaceAll("<boolean name=\"paused\" value=\"(true|false)\" />\\s*", "");
            String entry = "<boolean name=\"paused\" value=\"" + v + "\" />\n";
            int i = xml.lastIndexOf("</map>");
            xml = xml.substring(0, i) + entry + xml.substring(i);

            java.io.File tmp = new java.io.File(ctx.getCacheDir(), "fdtrans-paused.xml");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(tmp);
            fo.write(xml.getBytes("UTF-8"));
            fo.close();

            String uid = Scope.su("stat -c %u " + path + " 2>/dev/null").trim();
            if (uid.length() == 0 || !uid.matches("[0-9]+")) {
                String d = Scope.su("stat -c %u /data/data/" + pkg + " 2>/dev/null").trim();
                uid = (d.matches("[0-9]+")) ? d : "1000";
            }
            String cmd = "mkdir -p /data/data/" + pkg + "/shared_prefs; "
                    + "cp " + tmp.getAbsolutePath() + " " + path + "; "
                    + "chown " + uid + ":" + uid + " " + path + "; "
                    + "chmod 660 " + path + "; "
                    + "restorecon " + path + " 2>/dev/null; echo OK";
            String out = Scope.su(cmd);
            Log.i(TAG, "persistPaused " + pkg + "=" + v + " -> " + out);
            return out != null && out.contains("OK");
        } catch (Throwable t) {
            Log.w(TAG, "persistPaused failed " + pkg + ": " + t);
            return false;
        }
    }

    private static void send(Context ctx, String pkg, String key, Boolean b, Long l) {
        try {
            Intent i = new Intent(Config.ACTION);
            i.setPackage(pkg);
            if (b != null) i.putExtra(key, b.booleanValue());
            if (l != null) i.putExtra(key, l.longValue());
            ctx.sendBroadcast(i);
            Log.i(TAG, "push " + key + " -> " + pkg);
        } catch (Throwable t) {
            Log.w(TAG, "push failed " + pkg + ": " + t);
        }
    }
}
