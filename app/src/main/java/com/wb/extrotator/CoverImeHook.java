package com.wb.extrotator;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.inputmethod.InputMethodInfo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.function.IntFunction;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam;
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam;

/**
 * 「外屏输入法」的 Xposed 模块入口（Vector 框架，libxposed API 102）。
 *
 * <p><b>系统闸门</b>：InputMethodManagerService.startInputUncheckedLocked 里有一段三星加的判断，
 * 输入法要往封面屏（display 1）上绑时，若当前输入法既不是三星键盘也不是 Google TTS，
 * 就把默认输入法切回三星键盘并中止本次绑定。判断用的是两次 TextUtils.equals 比包名。
 *
 * <p><b>放行办法</b>：比对命中三星键盘字面量、且另一侧是用户勾选放行的输入法包名时，
 * 让 TextUtils.equals 返回 true，闸门被短路，绑定继续正常走。另挂一个
 * InputMethodInfo.getPackageName 作副钩子（只在调用栈是 startInputUncheckedLocked 时冒充分梨键盘），
 * 两个钩子互为保险；装钩后对 startInputUncheckedLocked 做一次 deoptimize，
 * 防止它开机时被 AOT 编译成把 equals 内联进去、钩子白挂。
 *
 * <p><b>配置</b>：写在 Settings.Secure（应用侧持 WRITE_SECURE_SETTINGS，系统进程可直接读）：
 * cover_ime_enabled 总开关、cover_ime_pkgs 放行的包名（逗号分隔）、
 * cover_ime_framework_at 模块加载时间戳（应用界面据此显示框架是否生效）。
 * 读配置带 1 秒 TTL 缓存，只在命中字面量的罕见路径上真读，平时每次调用只做两次长度比对。
 *
 * <p>本类只被系统框架进程加载（作用域 android），不依赖应用自身的任何类，
 * 也不碰应用的 SharedPreferences。
 */
public class CoverImeHook extends XposedModule {
    private static final String TAG = "CoverImeHook";

    static final String KEY_ENABLED = "cover_ime_enabled";
    static final String KEY_PKGS = "cover_ime_pkgs";
    static final String KEY_FRAMEWORK_AT = "cover_ime_framework_at";

    private static final String HONEYBOARD = "com.samsung.android.honeyboard";
    private static final String TTS = "com.google.android.tts";

    /** 配置缓存寿命：罕见路径上最多每秒真读一次 Settings */
    private static final long CFG_TTL_MS = 1000L;
    /** 命中放行的日志节流：同一情形最多每 10 秒打一行 */
    private static final long LOG_TTL_MS = 10000L;

    private static final Set<String> EMPTY = new HashSet<>();

    /** IMMS 构造函数里捞出来的系统 Context，读配置用 */
    private static volatile Context sCtx;
    /** 本次开机里有没有写过框架生效标记 */
    private static volatile boolean sMarked;

    private static volatile long sCfgAt;
    private static volatile boolean sEnabled;
    private static volatile Set<String> sPkgs = EMPTY;
    private static volatile long sLastLogAt;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "module loaded in " + param.getProcessName()
                + ", framework " + getFrameworkName() + " API " + getApiVersion());
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        try {
            install(param.getClassLoader());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install failed", t);
            Log.e(TAG, "install failed", t);
        }
    }

    // 热更新用不上：模块更新后下次重启生效，不给运行中的系统进程换代码
    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        return false;
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        for (HookHandle h : param.getOldHookHandles()) {
            try {
                h.unhook();
            } catch (Throwable ignored) {
            }
        }
    }

    // ================================================================ 装钩

    private void install(ClassLoader cl) throws Throwable {
        // 1) TextUtils.equals：闸门的比对点（主钩子）
        Method equals = TextUtils.class.getMethod("equals", CharSequence.class, CharSequence.class);
        hook(equals).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(this::onEquals);

        // 2) InputMethodInfo.getPackageName：闸门读包名的点（副钩子）
        Method getPkg = InputMethodInfo.class.getMethod("getPackageName");
        hook(getPkg).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(this::onGetPackageName);

        // 3) IMMS 构造函数：捞系统 Context（配置读写都要它）
        Class<?> imms = cl.loadClass("com.android.server.inputmethod.InputMethodManagerService");
        try {
            Constructor<?> ctor = imms.getDeclaredConstructor(Context.class, boolean.class,
                    Looper.class, Handler.class, IntFunction.class);
            hook(ctor).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                sCtx = (Context) chain.getArg(0);
                markFrameworkActive();
                return chain.proceed();
            });
        } catch (Throwable t) {
            Log.e(TAG, "IMMS ctor hook skipped: " + t);
        }

        // 4) 反优化调用方：闸门所在的 startInputUncheckedLocked 可能开机时把 equals 编译成了
        //    内联形式，不反优化钩子不生效。按方法名找，不绑签名（换版本不至于失效）。
        Method startInput = null;
        for (Method m : imms.getDeclaredMethods()) {
            if ("startInputUncheckedLocked".equals(m.getName())) {
                startInput = m;
                break;
            }
        }
        if (startInput != null) {
            boolean ok = deoptimize(startInput);
            Log.i(TAG, "deoptimize startInputUncheckedLocked => " + ok);
        } else {
            Log.w(TAG, "startInputUncheckedLocked not found, skip deoptimize");
        }
        Log.i(TAG, "hooks installed");
    }

    // ================================================================ 钩子本体

    /**
     * TextUtils.equals 拦截：命中三星键盘（或 TTS）字面量、对面是放行名单里的包名时返回 true。
     *
     * <p>绝大多数调用两个参数都不是字面量，两次长度比对就放行；真读配置只在罕见路径上发生。
     */
    private Object onEquals(Chain chain) throws Throwable {
        CharSequence a = (CharSequence) chain.getArg(0);
        CharSequence b = (CharSequence) chain.getArg(1);
        if (a == null || b == null) {
            return chain.proceed();
        }
        if (!isLiteral(a) && !isLiteral(b)) {
            return chain.proceed();
        }
        String other = isLiteral(a) ? asString(b) : asString(a);
        if (other != null && enabled() && sPkgs.contains(other)) {
            hit("equals");
            return Boolean.TRUE;
        }
        return chain.proceed();
    }

    /**
     * InputMethodInfo.getPackageName 拦截：只在调用栈里带着 startInputUncheckedLocked
     * （也就是闸门正在读包名）且包名在放行名单里时，返回三星键盘包名。
     */
    private Object onGetPackageName(Chain chain) throws Throwable {
        String real = (String) chain.proceed();
        if (real == null || !enabled() || !sPkgs.contains(real)) {
            return real;
        }
        if (!calledFromGate()) {
            return real;
        }
        hit("getPackageName");
        return HONEYBOARD;
    }

    // ================================================================ 配置

    /** 读配置（1 秒 TTL）。返回值只代表"开没开"，放行名单在 {@link #sPkgs} */
    private static boolean enabled() {
        long now = SystemClock.uptimeMillis();
        if (now - sCfgAt < CFG_TTL_MS) {
            return sEnabled;
        }
        sCfgAt = now;
        Context c = sCtx;
        if (c == null) {
            sPkgs = EMPTY;
            sEnabled = false;
            return false;
        }
        try {
            ContentResolver cr = c.getContentResolver();
            boolean on = Settings.Secure.getInt(cr, KEY_ENABLED, 0) != 0;
            Set<String> pkgs = parsePkgs(Settings.Secure.getString(cr, KEY_PKGS));
            sPkgs = pkgs;
            sEnabled = on;
        } catch (Throwable t) {
            sPkgs = EMPTY;
            sEnabled = false;
        }
        return sEnabled;
    }

    private static Set<String> parsePkgs(String flat) {
        if (flat == null || flat.isEmpty()) {
            return EMPTY;
        }
        Set<String> out = new HashSet<>();
        for (String p : flat.split(",")) {
            String s = p.trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /** 写框架生效标记，供应用界面判断模块有没有被加载 */
    private static void markFrameworkActive() {
        if (sMarked) {
            return;
        }
        sMarked = true;
        Context c = sCtx;
        if (c == null) {
            return;
        }
        try {
            Settings.Secure.putLong(c.getContentResolver(), KEY_FRAMEWORK_AT,
                    System.currentTimeMillis());
        } catch (Throwable t) {
            Log.e(TAG, "mark framework active failed: " + t);
        }
    }

    // ================================================================ 小工具

    private static boolean isLiteral(CharSequence cs) {
        if (!(cs instanceof String)) {
            return false;
        }
        String s = (String) cs;
        return HONEYBOARD.equals(s) || TTS.equals(s);
    }

    private static String asString(CharSequence cs) {
        return cs instanceof String ? (String) cs : null;
    }

    private static boolean calledFromGate() {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            if ("startInputUncheckedLocked".equals(e.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    /** 命中放行时打一行日志（节流），真机排查用 */
    private static void hit(String where) {
        long now = SystemClock.uptimeMillis();
        if (now - sLastLogAt < LOG_TTL_MS) {
            return;
        }
        sLastLogAt = now;
        Log.i(TAG, "cover ime bypassed via " + where);
    }
}
