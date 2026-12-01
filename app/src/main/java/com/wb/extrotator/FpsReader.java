package com.wb.extrotator;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 实时帧率：走 {@code dumpsys gfxinfo <包名> framestats}（Shizuku 执行，只读）。
 *
 * <p><b>为什么不用 {@code --timestats}</b>：那条会启用 SurfaceFlinger 的统计，在本机
 * （三星 Android 16）上实测把系统搞崩过两次（设备断连 + 重启），已拉黑。
 *
 * <p><b>为什么不用 {@code SurfaceFlinger --latency}</b>：本机实测该命令对 Android 16 的
 * {@code RequestedLayerState} 层名（ActivityRecord / 窗口层）一律返回 {@code 0 0 0}，
 * 连滑动制造帧之后也一样 —— 在这版系统上读不到东西，弃用。
 *
 * <p><b>gfxinfo 的输出</b>：{@code ---PROFILEDATA---} 之后是 CSV，表头第一行，
 * 之后每行一帧；第 18 列（下标 17）是 {@code FrameCompleted}（纳秒）。
 * 相邻两帧之差就是帧间隔。统计是累积的（最近约 120 帧），静止不渲染时帧数会很少。
 *
 * <p>局限：只覆盖应用自己的 View 渲染。SurfaceView / 游戏这类走独立 surface 的画面，
 * gfxinfo 里可能只有很少几帧，这时显示「—」而不硬编一个数。
 */
final class FpsReader {

    private static final String TAG = "ExtFps";

    /** 采样间隔。两次 dumpsys 之间留够余量，1 秒一次会把 Shizuku 命令排满 */
    private static final long PERIOD_MS = 1200L;

    private static volatile float fps = -1f;
    private static ScheduledExecutorService exec;

    /** 前台包名缓存：只在切应用时才变，不必每轮重查 */
    private static String cachedPkg;
    private static long cachedAt;

    private FpsReader() {
    }

    /** 当前帧率；-1 = 还没测出来或读不到 */
    static float fps() {
        return fps;
    }

    static void start(Context app) {
        stop();
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "extrot-fps");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(FpsReader::tick, 0L, PERIOD_MS, TimeUnit.MILLISECONDS);
    }

    static void stop() {
        ScheduledExecutorService e = exec;
        exec = null;
        fps = -1f;
        if (e != null) {
            e.shutdownNow();
        }
    }

    private static void tick() {
        if (!ShellRunner.isReady()) {
            fps = -1f;
            cachedPkg = null;
            return;
        }
        try {
            long now = SystemClock.uptimeMillis();
            // 前台包名 5 秒重查一次，中间复用 —— 它只在切应用时才变
            if (cachedPkg == null || now - cachedAt > 5000L) {
                cachedAt = now;
                cachedPkg = foregroundPackage();
            }
            if (cachedPkg == null) {
                fps = -1f;
                return;
            }
            fps = measure(cachedPkg);
        } catch (Throwable t) {
            Log.w(TAG, "取帧率失败", t);
            fps = -1f;
            cachedPkg = null;
        }
    }

    /** 前台应用的包名；解析不出来返回 null */
    private static String foregroundPackage() {
        String out = ShellRunner.run(
                "dumpsys activity activities | grep topResumedActivity | head -1");
        if (out == null) {
            return null;
        }
        // topResumedActivity=ActivityRecord{182778082 u0 com.xxx/.Act t61}
        int u = out.indexOf(" u0 ");
        if (u < 0) {
            return null;
        }
        String rest = out.substring(u + 4).trim();
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        String pkg = rest.substring(0, slash).trim();
        return pkg.isEmpty() ? null : pkg;
    }

    /** 跑一次 gfxinfo，按 FrameCompleted 的相邻间隔算帧率；样本来不够返回 -1 */
    private static float measure(String pkg) {
        String raw = ShellRunner.run("dumpsys gfxinfo " + pkg + " framestats");
        if (raw == null) {
            return -1f;
        }
        // 只取第一个 PROFILEDATA 段（表头 + 数据行），后面还有别的段落
        int a = raw.indexOf("---PROFILEDATA---");
        if (a < 0) {
            return -1f;
        }
        int b = raw.indexOf("---PROFILEDATA---", a + 1);
        String block = b > a ? raw.substring(a, b) : raw.substring(a);

        int idx = 17;            // FrameCompleted 的默认下标（Android 12+ 的输出顺序）
        boolean header = false;
        long prev = -1;
        double sum = 0;
        int counted = 0;
        for (String line : block.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("---")) {
                continue;
            }
            String[] cols = line.split(",");
            if (!header) {
                // 表头行：按名字定位 FrameCompleted，列序变了也不会算错列
                for (int i = 0; i < cols.length; i++) {
                    if ("FrameCompleted".equals(cols[i].trim())) {
                        idx = i;
                        break;
                    }
                }
                header = true;
                continue;
            }
            if (cols.length <= idx) {
                continue;
            }
            long done;
            try {
                done = Long.parseLong(cols[idx].trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if (done <= 0) {
                continue;
            }
            if (prev > 0 && done > prev) {
                long gap = done - prev;
                // 只收 1ms~500ms 的间隔：太短是重复上报，太长是中间断流
                if (gap > 1000000L && gap < 500000000L) {
                    sum += gap;
                    counted++;
                }
            }
            prev = done;
        }
        if (counted < 3 || sum <= 0) {
            return -1f;
        }
        return (float) (1e9 * counted / sum);
    }
}
