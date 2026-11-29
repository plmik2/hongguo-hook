package com.dsh.hongguo;

import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 红果短剧（com.phoenix.read）跳广告模块 v2
 *
 * v1 教训：红果把 XposedHelpers 弄成了混淆假类，直接用 XposedHelpers.findAndHookMethod
 * 会 NoSuchMethodError。这里全部改成「自己反射拿 Method + XposedBridge.hookMethod」，
 * 只依赖 XposedBridge.hookMethod(Member, XC_MethodHook) 这一个最底层入口。
 */
public class Hook implements IXposedHookLoadPackage {

    private static final String PKG = "com.phoenix.read";
    private static final String CLS_AD_IMPL =
            "com.dragon.read.component.biz.impl.NsAdImpl";
    private static final String CLS_REWARD =
            "com.dragon.read.ad.tomato.reward.impl.RewardDisplayImpl";

    private static final long FAKE_DELAY_MS = 900L;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!PKG.equals(lp.packageName)) {
            return;
        }
        log("载入 " + lp.packageName + " v2");
        hookAdSwitch(lp);
        hookRewardFlow(lp);
    }

    /** 1. 广告判定全部改成 false */
    private void hookAdSwitch(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c = findClass(CLS_AD_IMPL, lp.classLoader);
        if (c == null) {
            log("找不到 NsAdImpl");
            return;
        }
        // checkAdAvailable(String, String)
        hookMethodByName(c, "checkAdAvailable", XC_MethodReplacement.returnConstant(false),
                String.class, String.class);
        // 无参 boolean 方法
        String[] noArg = {"canReaderVideoAdShow", "canOpenSplashShake"};
        for (String m : noArg) {
            hookMethodByName(c, m, XC_MethodReplacement.returnConstant(false));
        }
        // 带一个 Activity 参数
        hookMethodByName(c, "checkCanShowTopViewInMainPage",
                XC_MethodReplacement.returnConstant(false), android.app.Activity.class);
        // 带两个参数：Activity, String
        hookMethodByName(c, "checkCanShowTopViewInReader",
                XC_MethodReplacement.returnConstant(false),
                android.app.Activity.class, String.class);
    }

    /** 2. 激励广告：跳过播放但发奖励 */
    private void hookRewardFlow(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c = findClass(CLS_REWARD, lp.classLoader);
        if (c == null) {
            log("找不到 RewardDisplayImpl");
            return;
        }

        // 2.1 onAdShow(boolean, int, Object, Object) → 安排伪造回调
        Method mShow = findMethod(c, "onAdShow", boolean.class, int.class, Object.class, Object.class);
        if (mShow != null) {
            XposedBridge.hookMethod(mShow, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object impl = param.thisObject;
                    if (impl != null) {
                        scheduleFakeReward(impl);
                    }
                }
            });
            log("onAdShow 已挂");
        } else {
            log("onAdShow 未找到");
        }

        // 2.2 onRewardVerifyCommon(boolean, boolean, int) → canReward 强制 true
        Method mCommon = findMethod(c, "onRewardVerifyCommon", boolean.class, boolean.class, int.class);
        if (mCommon != null) {
            XposedBridge.hookMethod(mCommon, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length > 0) {
                        param.args[0] = Boolean.TRUE;
                    }
                }
            });
            log("onRewardVerifyCommon 已挂");
        } else {
            log("onRewardVerifyCommon 未找到");
        }
    }

    /** 伪造「视频看完 + 奖励验证」 */
    private void scheduleFakeReward(final Object impl) {
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    ClassLoader cl = impl.getClass().getClassLoader();
                    Class<?> kCls = findClass("xh.k", cl);
                    Class<?> hCls = findClass("xh.h", cl);
                    if (kCls == null || hCls == null) {
                        log("xh.k / xh.h 未找到");
                        return;
                    }
                    Object kObj = kCls.newInstance();
                    Object hObj = hCls.newInstance();
                    setInt(kObj, "a", 1);
                    setBool(kObj, "d", true);
                    setStr(hObj, "b", "ok");

                    Method mComplete = findMethod(impl.getClass(), "onVideoComplete", boolean.class, Object.class);
                    if (mComplete != null) {
                        mComplete.invoke(impl, Boolean.TRUE, hObj);
                        log("已伪造 onVideoComplete");
                    }
                    Method mVerify = findMethod(impl.getClass(), "onRewardVerify", Object.class, Object.class);
                    if (mVerify != null) {
                        mVerify.invoke(impl, kObj, hObj);
                        log("已伪造 onRewardVerify");
                    }
                } catch (Throwable t) {
                    log("伪造奖励异常: " + t);
                }
            }
        }, FAKE_DELAY_MS);
    }

    // ---------- 反射工具（全部自己实现，不碰 XposedHelpers） ----------

    private Class<?> findClass(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 按名字+参数类型找方法；参数类型找不到就按名字+参数个数兜底 */
    private Method findMethod(Class<?> c, String name, Class<?>... types) {
        try {
            Method m = c.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignore) {
        }
        // 兜底：按名字和参数个数匹配
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == types.length) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private void hookMethodByName(Class<?> c, String name, XC_MethodHook cb, Class<?>... types) {
        Method m = findMethod(c, name, types);
        if (m == null) {
            // 再按名字扫一遍任意签名
            try {
                for (Method mm : c.getDeclaredMethods()) {
                    if (mm.getName().equals(name) && mm.getReturnType() == boolean.class) {
                        mm.setAccessible(true);
                        XposedBridge.hookMethod(mm, cb);
                        log(name + " 已挂(按返回类型匹配)");
                        return;
                    }
                }
            } catch (Throwable ignore) {
            }
            log(name + " 未找到");
            return;
        }
        XposedBridge.hookMethod(m, cb);
        log(name + " 已挂");
    }

    private void setInt(Object obj, String field, int v) {
        try {
            Field f = obj.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.setInt(obj, v);
        } catch (Throwable ignore) {
        }
    }

    private void setBool(Object obj, String field, boolean v) {
        try {
            Field f = obj.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.setBoolean(obj, v);
        } catch (Throwable ignore) {
        }
    }

    private void setStr(Object obj, String field, String v) {
        try {
            Field f = obj.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(obj, v);
        } catch (Throwable ignore) {
        }
    }

    private void log(String msg) {
        XposedBridge.log("[HongguoHook] " + msg);
    }
}
