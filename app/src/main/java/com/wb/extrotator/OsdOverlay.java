package com.wb.extrotator;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

import java.util.Locale;

/**
 * 内屏顶部的性能悬浮条（OSD）。
 *
 * <p>数据全部来自 {@link StatusMonitor} —— 它已经在「状态展示柜」里跑了一年，
 * 温度 / 频率 / 内存那套读法（含占位值过滤、路径缓存）都是实测过的，这里不另起炉灶。
 *
 * <p>为什么能画在内屏上：跟 {@link CursorOverlay} 同一套做法 —— 拿目标屏的 display context
 * 挂一个 {@code TYPE_APPLICATION_OVERLAY} 窗口，需要「显示在其他应用上层」权限。
 * 窗口不可触摸、不可聚焦，不挡操作。
 *
 * <p><b>关于 FPS</b>：由 {@link FpsReader} 通过 Shizuku 读
 * {@code dumpsys SurfaceFlinger --latency}（合成器真实上屏时间戳），需要 Shizuku 授权；
 * 没授权或前台窗口不渲染时显示「—」。另附内屏刷新率（StatusMonitor 读到的 panel Hz），
 * 用来判断帧率是不是被刷新率封顶了。
 */
public final class OsdOverlay {

    private static final String TAG = "ExtOsd";

    /** 横条离屏幕顶端/底端多少 dp */
    private static final float MARGIN_DP = 6f;

    private static TextView view;
    private static WindowManager wm;
    private static StatusMonitor monitor;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private OsdOverlay() {
    }

    public static boolean isOn() {
        return view != null;
    }

    /**
     * 挂到指定屏上。
     *
     * @param displayId 目标屏；内屏传 {@code Display.DEFAULT_DISPLAY}
     * @return 挂上了没有（没权限 / 屏不存在都返回 false）
     */
    public static boolean show(Context app, int displayId) {
        if (view != null) {
            return true;
        }
        try {
            DisplayManager dmg = (DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dmg.getDisplay(displayId);
            if (d == null) {
                Log.w(TAG, "屏 " + displayId + " 不存在，挂不了悬浮条");
                return false;
            }
            Context dc = app.createDisplayContext(d);
            WindowManager w = (WindowManager) dc.getSystemService(Context.WINDOW_SERVICE);
            if (w == null) {
                return false;
            }
            float density = dc.getResources().getDisplayMetrics().density;
            if (density < 1f || density > 6f) {
                density = 3f;
            }

            TextView tv = new TextView(dc);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            tv.setTextColor(0xFFE6EDF3);
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setBackgroundColor(0xB3000000);
            int padH = Math.round(10 * density / 3f);
            int padV = Math.round(3 * density / 3f);
            tv.setPadding(padH, padV, padH, padV);
            tv.setSingleLine(true);
            tv.setGravity(Gravity.CENTER);
            tv.setText("性能悬浮窗启动中…");

            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.FILL_HORIZONTAL;
            p.y = Math.round(MARGIN_DP * density);
            p.setTitle("ext-osd");

            w.addView(tv, p);

            view = tv;
            wm = w;
            Context appCtx = app.getApplicationContext();

            StatusMonitor m = new StatusMonitor(appCtx, s -> {
                TextView v = view;
                if (v != null) {
                    v.setText(format(s));
                }
            });
            m.start();
            monitor = m;
            FpsReader.start(appCtx);
            Log.i(TAG, "性能悬浮条已挂到屏 " + displayId);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "挂性能悬浮条失败", t);
            hide();
            return false;
        }
    }

    /** 摘掉悬浮条并停采样 */
    public static void hide() {
        FpsReader.stop();
        StatusMonitor m = monitor;
        monitor = null;
        if (m != null) {
            try {
                m.stop();
            } catch (Throwable ignored) {
            }
        }
        TextView v = view;
        WindowManager w = wm;
        view = null;
        wm = null;
        if (v != null && w != null) {
            try {
                w.removeViewImmediate(v);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 一行字的拼装：FPS · CPU/SOC 温度 · 最高簇频率 · 内存 · 屏刷新率 · CPU 占用 */
    private static String format(StatusMonitor.Snap s) {
        StringBuilder sb = new StringBuilder();
        float fps = FpsReader.fps();
        sb.append("FPS ").append(fps > 0 ? String.valueOf(Math.round(fps)) : "—");
        sb.append("  CPU ").append(tempText(s.tempC));
        sb.append("  SOC ").append(tempText(s.socTempC));
        sb.append("  ").append(freqText(s.curKhz));
        if (s.memPct >= 0) {
            sb.append("  内存 ").append(s.memPct).append('%');
        }
        if (!Float.isNaN(s.refreshHz)) {
            sb.append("  ").append(Math.round(s.refreshHz)).append("Hz");
        }
        if (s.cpuPct >= 0) {
            sb.append("  CPU ").append(s.cpuPct).append('%');
        }
        return sb.toString();
    }

    private static String tempText(float c) {
        return Float.isNaN(c) ? "—" : String.format(Locale.US, "%.0f°", c);
    }

    /** 各簇里最高的那档当前频率，单位 GHz；读不到显示 — */
    private static String freqText(int[] curKhz) {
        int best = 0;
        for (int k : curKhz) {
            if (k > best) {
                best = k;
            }
        }
        if (best <= 0) {
            return "—";
        }
        return String.format(Locale.US, "%.1fG", best / 1000000f);
    }
}
