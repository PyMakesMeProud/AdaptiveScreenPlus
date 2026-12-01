package com.wb.extrotator;

import android.content.ContentResolver;
import android.content.Context;
import android.provider.Settings;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 「外屏输入法」的配置存取。
 *
 * <p>配置放 {@link Settings.Secure} 而不是应用自己的 SharedPreferences：钩子跑在系统进程里，
 * 读不到应用私有目录；Secure 应用侧持 WRITE_SECURE_SETTINGS 可写、系统进程可直读，
 * 改动不用重启、不用Root。
 *
 * <p>键名与 {@link CoverImeHook}（Xposed 模块侧）保持一致，改键名时两边一起改。
 */
public final class CoverImeCfg {
    /** 总开关：1 开 0 关 */
    public static final String KEY_ENABLED = "cover_ime_enabled";
    /** 放行的输入法包名，逗号分隔 */
    public static final String KEY_PKGS = "cover_ime_pkgs";
    /** 模块加载时间戳（墙钟），应用据此判断框架在本次开机里生没生效 */
    public static final String KEY_FRAMEWORK_AT = "cover_ime_framework_at";

    private CoverImeCfg() {
    }

    public static boolean enabled(Context c) {
        try {
            return Settings.Secure.getInt(c.getContentResolver(), KEY_ENABLED, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    public static Set<String> pkgs(Context c) {
        try {
            String flat = Settings.Secure.getString(c.getContentResolver(), KEY_PKGS);
            if (flat == null || flat.isEmpty()) {
                return Collections.emptySet();
            }
            Set<String> out = new HashSet<>();
            for (String p : flat.split(",")) {
                String s = p.trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            return out;
        } catch (Throwable t) {
            return Collections.emptySet();
        }
    }

    /** 写总开关。需要 WRITE_SECURE_SETTINGS，否则抛 SecurityException 由调用方兜底 */
    public static void setEnabled(Context c, boolean on) {
        Settings.Secure.putInt(c.getContentResolver(), KEY_ENABLED, on ? 1 : 0);
    }

    /** 写放行名单。需要 WRITE_SECURE_SETTINGS */
    public static void setPkgs(Context c, Set<String> pkgs) {
        StringBuilder sb = new StringBuilder();
        for (String p : pkgs) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(p);
        }
        Settings.Secure.putString(c.getContentResolver(), KEY_PKGS, sb.toString());
    }

    /**
     * 模块在本次开机里有没有被加载（装好了 Vector、管理器里启用着本模块）。
     *
     * <p>模块加载时会往 Secure 里写一个墙钟时间戳；拿它跟本次开机的墙钟时刻比，
     * 大于等于说明是这次开机写的。重启后旧时间戳自然失效。
     */
    public static boolean frameworkActive(Context c) {
        try {
            long at = Settings.Secure.getLong(c.getContentResolver(), KEY_FRAMEWORK_AT, 0);
            if (at <= 0) {
                return false;
            }
            long bootWall = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime();
            return at >= bootWall;
        } catch (Throwable t) {
            return false;
        }
    }
}
