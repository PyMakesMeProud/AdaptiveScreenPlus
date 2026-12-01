package com.wb.extrotator;

import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

/**
 * 把触摸事件<b>直接</b>注进指定屏 —— 一次 Binder 调用，不起进程。
 *
 * <p>老路 {@code input} 命令每注一个事件都要起进程装 JVM，实测一条 47ms（串行 21 次/秒；
 * 4 路并发也才 44 次/秒），从根上追不上内屏 120Hz / 副屏 60Hz，拖动才会一跳一跳；
 * 换成 {@code IInputManager.injectInputEvent} 后事件率到几百/秒、单次延迟降到 1ms 级。
 *
 * <p>注入要 {@code INJECT_EVENTS} 权限（shell / 系统进程才有），所以经
 * {@link ShizukuBinderWrapper} 改由 Shizuku 的 shell 进程发出 —— 与 {@code adb shell input}
 * 同一个身份。
 *
 * <p>⚠ {@code IInputManager} 与 {@code MotionEvent.setDisplayId} 都是 @hide、全靠反射，
 * 任一环节炸掉 {@link #ready()} 就返回 false，调用方<b>必须</b>退回
 * {@link ExtScreen#motionMove} 那条老路 —— 宁可慢也不能不动。
 */
public final class TouchInject {

    private static final String TAG = "ExtTouch";

    /** IInputManager.INJECT_INPUT_EVENT_MODE_ASYNC：注完就走，不等目标应用处理完 */
    private static final int MODE_ASYNC = 0;

    /** 连续被拒这么多次就当这条路废了（瞬时抖动不算） */
    private static final int FAIL_LIMIT = 4;

    /** 探测失败之后隔多久再试一次（Shizuku 可能是后来才连上的） */
    private static final long REPROBE_MS = 5000L;

    private static boolean probed;
    private static boolean ok;
    private static String why = "还没探过";
    /** 探测卡死过一次就再也不试了 —— 重试只会又挂住一条线程 */
    private static boolean blockedOnce;

    private static Object im;
    private static Method mInject;
    private static Method mSetDisplay;
    /** 读回事件身上的 displayId（诊断用，v493） */
    private static Method mGetDisplay;
    /**
     * 真实触摸屏的 deviceId，0 = 没找到（保持虚拟设备）。
     *
     * <p>⭐ 为什么不用 0：v498 实测上滑 dismiss 永远不启动（横滑 RV 照滚）——
     * 时间形态对齐真人（46ms 启动、167ms 全程）也没用。剩下的结构差异只剩事件身份：
     * 真人事件带真实触摸屏 deviceId，我们写死 0（虚拟设备）。quickstep 的
     * {@code TouchControllerImpl} 过滤非真实设备的触摸， dismiss 链
     * （{@code TaskVerticalSwipeHandler}）整个不启动。换成真实 id 让它认。
     */
    private static int mTouchDev = 0;
    private static int fails;

    /** 上次探测的时刻 —— 探测失败之后隔一会儿再探一次（用户可能刚把 Shizuku 连上） */
    private static long probedAt;

    private TouchInject() {
    }

    /** 这条路现在能不能用 */
    public static synchronized boolean ready() {
        if (!ok && !blockedOnce
                && (!probed || SystemClock.uptimeMillis() - probedAt > REPROBE_MS)) {
            probe();
        }
        return ok;
    }

    /** 不能用的话，卡在哪一步 —— 界面上要把这句说实话，别让用户对着"没反应"猜 */
    public static synchronized String why() {
        ready();
        return why;
    }

    /**
     * 探一次。⚠ <b>必须套看门狗</b> —— 这条路要碰 Shizuku 的 binder 和几个 @hide 反射，
     * 实测踩过一次：探测自己卡死，把注入线程一起带走，表现是"线程活着、一个事件都发不出去、
     * 日志里连一行都没有"，非常难查（线程栈也抓不到）。
     * 所以探测丢给一条独立线程，1.5 秒不回来就判这条路不通 —— 大不了退回 input 慢路，
     * <b>绝不允许"什么都不动"</b>。
     */
    private static void probe() {
        probed = true;
        probedAt = SystemClock.uptimeMillis();

        if (blockedOnce) {
            ok = false;
            why = "上次探测卡死过，不再重试";
            Log.w(TAG, why);
            return;
        }

        // 先把最便宜的一步单独做了：没连 Shizuku 时这一句立刻返回，
        // 不必为了它去起看门狗线程（注入线程每秒重试一次，不能每次都等 1.5 秒）。
        if (!Shizuku.pingBinder()) {
            ok = false;
            why = "Shizuku 没在跑";
            Log.i(TAG, "探测结果: " + why);
            return;
        }

        final String[] box = new String[1];
        Thread t = new Thread(() -> box[0] = tryProbe(), "extrot-touchinject-probe");
        t.setDaemon(true);
        t.start();
        try {
            t.join(1500L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            blockedOnce = true;
            ok = false;
            why = "探测卡住了（1.5 秒没回来）—— 已退回 input 路";
        } else if (box[0] == null) {
            ok = true;
            why = "Shizuku 直注可用";
        } else {
            ok = false;
            why = box[0];
        }
        Log.i(TAG, "探测结果: " + why);
    }

    /** 真正去探。成功返回 null，失败返回原因。这段可能会卡住，所以由 {@link #probe()} 看着 */
    private static String tryProbe() {
        try {
            Log.i(TAG, "探测·1/3 取 input 服务");
            IBinder raw = SystemServiceHelper.getSystemService("input");
            if (raw == null) {
                return "拿不到 input 服务";
            }
            Log.i(TAG, "探测·2/3 IInputManager$Stub.asInterface");
            IBinder wrapped = new ShizukuBinderWrapper(raw);
            Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
            im = stub.getMethod("asInterface", IBinder.class).invoke(null, wrapped);

            Log.i(TAG, "探测·3/3 取 injectInputEvent 方法");
            mInject = Class.forName("android.hardware.input.IInputManager")
                    .getMethod("injectInputEvent", InputEvent.class, int.class);

            try {
                mSetDisplay = MotionEvent.class.getMethod("setDisplayId", int.class);
                Log.i(TAG, "探测·setDisplayId 反射在");
            } catch (Throwable t) {
                // 拿不到就先不发这个 —— displayId 还能靠 obtain 的 16 参重载直接给
                mSetDisplay = null;
                Log.w(TAG, "探测·setDisplayId 反射不在：" + t);
            }
            try {
                mGetDisplay = MotionEvent.class.getMethod("getDisplayId");
            } catch (Throwable ignored) {
                mGetDisplay = null;
            }
            mTouchDev = findTouchDevice();
            Log.i(TAG, "触摸屏 deviceId=" + mTouchDev);
            return null;
        } catch (Throwable t) {
            return "探测报错: " + t;
        }
    }

    /**
     * 注一个触摸动作。
     *
     * @param downTime MOVE / UP 必须与 DOWN 一致；≤0 表示用当前时刻
     * @return false = 这条路此刻不通，调用方请退到 {@code input}
     */
    public static synchronized boolean send(int displayId, int action, float x, float y,
                                            long downTime) {
        if (!ready()) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        MotionEvent ev = null;
        try {
            ev = build(downTime <= 0L ? now : downTime, now, action, x, y, displayId);
            if (action == MotionEvent.ACTION_DOWN && mGetDisplay != null) {
                // 诊断：displayId 到没到事件身上（v493 排查"注了却没反应"用）
                try {
                    Log.i(TAG, "注入 DOWN，事件 displayId=" + mGetDisplay.invoke(ev));
                } catch (Throwable ignored) {
                }
            }
            Object r = mInject.invoke(im, ev, MODE_ASYNC);
            if (r instanceof Boolean && ((Boolean) r)) {
                fails = 0;
                return true;
            }
            if (++fails >= FAIL_LIMIT) {
                ok = false;
                why = "injectInputEvent 一直被拒（权限？）—— 已退回 input 路";
                Log.w(TAG, why);
            }
        } catch (Throwable t) {
            ok = false;
            why = "注入报错: " + t;
            Log.w(TAG, why, t);
        } finally {
            if (ev != null) {
                ev.recycle();
            }
        }
        return false;
    }

    /**
     * 找一个真实触摸屏的 deviceId；找不到返回 0（退回虚拟设备）。
     *
     * <p>优先挑 {@code SOURCE_TOUCHSCREEN} 的物理设备（跳过 touchpad / 虚拟键），
     * 多个触摸屏（折叠机内屏 + 封面屏各一个）取第一个 —— 事件路由靠 displayId，
     * deviceId 只是让收方认出"这是真实手指"。
     */
    private static int findTouchDevice() {
        try {
            final int[] ids = InputDevice.getDeviceIds();
            for (int id : ids) {
                InputDevice d = InputDevice.getDevice(id);
                if (d != null && !d.isVirtual()
                        && (d.getSources() & InputDevice.SOURCE_TOUCHSCREEN) != 0) {
                    return id;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "列输入设备失败：" + t);
        }
        return 0;
    }

    /**
     * 造一个要注进去的事件。
     *
     * <p>⭐ <b>displayId 必须在 {@code obtain} 的时候就给</b>（16 参那个重载，公开 API）：
     * 这条路的事件要经 Shizuku 的 binder 送到 shell 进程才注入，中途过一趟 Parcel ——
     * v493 实测只靠 {@code setDisplayId} 反射，事件到 dispatcher 时 displayId 归 0，
     * 整串全落内屏（灭屏）被丢弃，表现是"send 全成功、系统一点反应没有"。
     * obtain 时带上 + 反射兜底，双保险。
     *
     * <p>deviceId 用真实触摸屏的（见 {@link #mTouchDev}）—— 写 0 的话 quickstep 的
     * 触摸总控不认，上滑 dismiss 链整个不启动（v498 实证：横滑 RV 照滚、上滑零反应）。
     *
     * <p>压力给 1（不是 0）：0 压力的触摸有些控件会当没按，跟手拖动那条老路一直用 0 是
     * 历史遗留，新造的 event 不再将就。
     */
    private static MotionEvent build(long downTime, long eventTime, int action,
                                     float x, float y, int displayId) {
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        pc.pressure = 1f;
        pc.size = 1f;
        MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, 1,
                new MotionEvent.PointerProperties[]{pp},
                new MotionEvent.PointerCoords[]{pc},
                0 /*metaState*/, 0 /*buttonState*/,
                1f /*xPrecision*/, 1f /*yPrecision*/,
                mTouchDev /*deviceId*/, 0 /*edgeFlags*/,
                InputDevice.SOURCE_TOUCHSCREEN, displayId,
                0 /*flags*/, 0 /*classification*/);
        if (mSetDisplay != null) {
            try {
                mSetDisplay.invoke(ev, displayId);
            } catch (Throwable ignored) {
            }
        }
        return ev;
    }
}
