package com.wb.extrotator;

import android.content.ContentResolver;
import android.content.Context;
import android.provider.Settings;
import android.util.Log;

/**
 * 「熄屏时间」—— 内屏与外屏分开设，各设各的。
 *
 * <p><b>为什么两块屏各存一个值</b>：系统只有一份全局的熄屏时间
 * （{@link Settings.System#SCREEN_OFF_TIMEOUT}），没有分屏这一说。用户要的是
 * "合着用外屏时熄得慢一点、展开用内屏时另一样"，所以两块屏各存一个值，
 * <b>前台窗口落到哪块屏上，就把哪块屏的值写进系统</b>（钩子见 {@link #onWindow}）。
 * 同一时刻只有一块屏真在前台（双屏 / 投屏时以内屏为准），一份系统设置就够用。
 *
 * <p><b>没设过就不碰</b>：两块值都是 {@link #UNSET} 时，本类什么都不写，
 * 系统的熄屏时间用户爱多长多长。
 *
 * <p><b>写不进去怎么办</b>：两条路 —— ① 系统 API（要用户在系统设置里给过
 * 「修改系统设置」权限，免 Shizuku）；② Shizuku / root 的 {@code settings put}。
 * 两条都不通就只记日志，由调用方在界面上提示。
 *
 * <p>⚠ 写入是阻塞的（shell 那条要起进程），<b>别在 UI 线程上调</b> {@link #set}。
 */
public final class ScreenOff {

    private static final String TAG = "ScreenOff";

    /** 没设过 —— 见类注释 */
    public static final int UNSET = -1;

    /**
     * 可选的熄屏时间（毫秒），从短到长。最后一项是「永不」—— 系统认的那个极大值。
     *
     * <p>顺序就是界面上从短到长的次序，别重排。
     */
    public static final int[] VALUES = {
            15_000, 30_000, 60_000, 120_000, 300_000, 600_000, 1_800_000,
            Integer.MAX_VALUE,
    };

    private ScreenOff() {
    }

    /** 这一屏设的时间（ms）；{@link #UNSET} = 没设过 */
    public static int get(Context c, boolean cover) {
        return ExtPrefs.screenOffMs(c, cover);
    }

    /**
     * 用户选了一个值：存下来，并立刻写进系统。
     *
     * <p>⚠ 阻塞（shell 路要起进程），调用方放后台线程。
     *
     * @return null = 成功；否则是给用户看的一句话
     */
    public static String set(Context c, boolean cover, int ms) {
        ExtPrefs.setScreenOffMs(c, cover, ms);
        if (!write(c, ms)) {
            return "写不进系统设置：需要 Shizuku，或修改系统设置权限";
        }
        return null;
    }

    /**
     * 前台窗口换到了另一块屏 ⇒ 把那一屏的值写进系统。
     *
     * <p>由 {@link VolumeKeyService#onAccessibilityEvent} 在窗口变化时调；
     * 主界面 {@code onResume} 也调一次（熄屏时间被系统或别的工具改掉时恢复）。
     *
     * <p>两块都没设过就当没看见；只设了一块时，前台落到没设的那块上也不动 ——
     * 别把用户另一块屏上的安排冲掉。
     *
     * @param displayId 前台窗口所在的屏；拿不到（API 30 以下）时按内屏算
     */
    public static void onWindow(Context c, int displayId) {
        int inner = get(c, false);
        int coverV = get(c, true);
        if (inner < 0 && coverV < 0) {
            return;
        }
        int cover = CoverDisplay.id(c);
        boolean onCover = displayId > 0 && cover > 0 && displayId == cover;
        int v = onCover ? coverV : inner;
        if (v < 0) {
            return;
        }
        write(c, v);
    }

    /**
     * 把值写进系统。两块屏共用一份 {@code SCREEN_OFF_TIMEOUT}，见类注释。
     *
     * @return true = 写成功了
     */
    private static boolean write(Context c, int ms) {
        // ① 免 Shizuku：用户给过「修改系统设置」就走系统 API
        if (Settings.System.canWrite(c)) {
            try {
                ContentResolver cr = c.getContentResolver();
                if (Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, ms)) {
                    Log.i(TAG, "熄屏时间已写（系统 API）：" + label(ms));
                    return true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "putInt 写熄屏时间失败", t);
            }
        }
        // ② Shizuku / root 的 shell
        if (ShellRunner.isReady()) {
            ShellRunner.run("settings put system screen_off_timeout " + ms);
            Log.i(TAG, "熄屏时间已写（shell）：" + label(ms));
            return true;
        }
        Log.w(TAG, "两条路都不通，熄屏时间写不进去");
        return false;
    }

    /** 给人看的一句话（日志、对话框） */
    public static String label(int ms) {
        if (ms == Integer.MAX_VALUE) {
            return "永不熄屏";
        }
        if (ms % 60_000 == 0) {
            return (ms / 60_000) + " 分钟";
        }
        return (ms / 1000) + " 秒";
    }
}
