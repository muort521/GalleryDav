package com.muort.gallerydav.xposed;

import android.content.res.Resources;
import android.os.CountDownTimer;
import android.widget.Button;

import com.muort.gallerydav.sync.Lg;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 去掉「最近删除 → 全部删除」确认框里「彻底删除 (N)」的 3 秒倒计时。
 *
 * 相册 17.31.14（ColorOS 17 / Android 17）的实际实现：
 * <pre>
 *   BottomMenuHelper.A(...)
 *     boolean r4 = cxz.a(39) &amp;&amp; "action_delete_all".equals(actionId);  // 只有全部删除才开倒计时
 *     -&gt; BottomMenuHelper.q0(title, message, positiveText, countdown=r4, onClick, style, callback)
 *          countdown == true : 正按钮 setEnabled(false) + new hw8(btn, text, res).start()
 *                              hw8 extends CountDownTimer(3000, 1000)，onTick 改文案「彻底删除 (N)」，
 *                              onFinish 还原文案、改警告色、setEnabled(true)
 *          countdown == false: r0(...) 走同一个 s9e$a / ov8 确认框，按钮直接可点、无倒计时
 * </pre>
 *
 * 两条路都挂上：
 * 1. 主方案（精准）：hook {@code BottomMenuHelper.q0}，把第 4 个 boolean 参数改 false，
 *    相册自己走无倒计时分支，标题/正文/按钮文案/点击回调/结果回调完全一致。
 *    方法按签名匹配，不依赖混淆名 "q0"，小版本改名不受影响。
 * 2. 兜底（防相册大改后签名漂移）：进程内 hook {@code android.os.CountDownTimer.start()}，
 *    只拦截「非 android/java/kotlin 包 + 同时带 Button/String/Resources 字段」的计时器（即 hw8），
 *    不启动计时，直接调 onFinish() 完成「还原文案 + 警告色 + setEnabled(true)」。
 *    系统类签名不变，不依赖相册任何混淆名。
 */
final class DeleteCountdownHook {

    private static final String HELPER = "com.oplus.gallery.business_lib.helper.BottomMenuHelper";

    private DeleteCountdownHook() {
    }

    static int install(XposedModule module, ClassLoader cl) {
        int n = 0;
        n += hookConfirmDialog(module, cl);
        n += hookCountDownTimer(module);
        if (n == 0) {
            Lg.w(GalleryDavEntry.TAG, "删除倒计时 hook 一条都没挂上");
        }
        return n;
    }

    /** 主方案：BottomMenuHelper.q0(String, CharSequence, String, boolean, Function1, int, Function1) */
    private static int hookConfirmDialog(XposedModule module, ClassLoader cl) {
        Class<?> helper;
        try {
            helper = Class.forName(HELPER, false, cl);
        } catch (Throwable t) {
            Lg.w(GalleryDavEntry.TAG, "未找到 BottomMenuHelper，跳过删除倒计时主 hook");
            return 0;
        }
        int n = 0;
        for (Method m : helper.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 7) {
                continue;
            }
            if (!"java.lang.String".equals(p[0].getName())) {
                continue;
            }
            if (!"java.lang.CharSequence".equals(p[1].getName())) {
                continue;
            }
            if (!"java.lang.String".equals(p[2].getName())) {
                continue;
            }
            if (p[3] != boolean.class) {
                continue;
            }
            if (!"kotlin.jvm.functions.Function1".equals(p[4].getName())) {
                continue;
            }
            if (p[5] != int.class) {
                continue;
            }
            if (!"kotlin.jvm.functions.Function1".equals(p[6].getName())) {
                continue;
            }
            try {
                m.setAccessible(true);
                module.hook(m)
                        .setId("gd_delete_countdown_" + m.getName())
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                if (Boolean.TRUE.equals(chain.getArg(3))) {
                                    Object[] args = chain.getArgs().toArray();
                                    args[3] = Boolean.FALSE;
                                    Lg.i(GalleryDavEntry.TAG, "移除彻底删除倒计时: " + chain.getExecutable());
                                    return chain.proceed(args);
                                }
                            } catch (Throwable t) {
                                Lg.e(GalleryDavEntry.TAG, "删除倒计时 hook 异常", t);
                            }
                            return chain.proceed();
                        });
                n++;
                Lg.i(GalleryDavEntry.TAG, "删除倒计时 hook 已挂: " + m);
            } catch (Throwable t) {
                Lg.e(GalleryDavEntry.TAG, "删除倒计时 hook 挂载失败: " + m, t);
            }
        }
        if (n == 0) {
            Lg.w(GalleryDavEntry.TAG, "未匹配到 q0 等价方法，相册版本可能已变");
        }
        return n;
    }

    /** 兜底方案：CountDownTimer.start()，只拦相册的删除倒计时计时器 */
    private static int hookCountDownTimer(XposedModule module) {
        try {
            Method start = CountDownTimer.class.getDeclaredMethod("start");
            start.setAccessible(true);
            module.hook(start)
                    .setId("gd_delete_countdown_timer_start")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (looksLikeDeleteTimer(self)) {
                            try {
                                // 原逻辑在 onTick 里改 (N) 文案，onFinish 里还原文案 + 警告色 + enable
                                ((CountDownTimer) self).onFinish();
                                Lg.i(GalleryDavEntry.TAG, "拦截删除倒计时 start: " + self.getClass().getName());
                                return self; // 不调用原 start()，计时器不启动
                            } catch (Throwable t) {
                                Lg.e(GalleryDavEntry.TAG, "拦截删除倒计时 onFinish 失败", t);
                            }
                        }
                        return chain.proceed();
                    });
            Lg.i(GalleryDavEntry.TAG, "删除倒计时兜底 hook 已挂: CountDownTimer.start()");
            return 1;
        } catch (Throwable t) {
            Lg.e(GalleryDavEntry.TAG, "CountDownTimer.start hook 挂载失败", t);
            return 0;
        }
    }

    /**
     * 识别相册的删除倒计时计时器（17.31.14 里是 com.oplus.aiunit.vision.hw8）：
     * CountDownTimer 子类、非 android/java/kotlin 系统包、同时声明 Button + String + Resources 字段。
     * 不写死混淆类名，换版本改了类名/包名也能命中。
     */
    private static boolean looksLikeDeleteTimer(Object o) {
        if (!(o instanceof CountDownTimer)) {
            return false;
        }
        Class<?> c = o.getClass();
        String name = c.getName();
        if (name.startsWith("android.") || name.startsWith("java.") || name.startsWith("kotlin.")) {
            return false;
        }
        boolean hasButton = false;
        boolean hasText = false;
        boolean hasRes = false;
        for (Class<?> k = c; k != null && k != CountDownTimer.class && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                Class<?> t = f.getType();
                if (Button.class.isAssignableFrom(t)) {
                    hasButton = true;
                } else if (t == String.class || t == CharSequence.class) {
                    hasText = true;
                } else if (t == Resources.class) {
                    hasRes = true;
                }
            }
        }
        return hasButton && hasText && hasRes;
    }
}
