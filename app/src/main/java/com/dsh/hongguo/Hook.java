package com.dsh.hongguo;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 红果短剧（com.phoenix.read）跳广告模块 v3
 *
 * v2 已经能挂上 7 个方法，但部分广告位仍在播 —— 因为红果的广告开关散落在
 * NsAdImpl 的几十个 enableXxx / checkXxx 方法里，逐个写死挂不完。
 *
 * v3 改成「按名字模式批量扫」：遍历 NsAdImpl 全部返回 boolean 的 public 方法，
 * 命中广告语义规则的一律替换返回值。规则：
 *   enable*Ad / can*Ad / check*Ad / isAd*  → false（关闭）
 *   *AdDisable / getBannerNoAdConfig / *NoAdConfig → true（"已经禁用了"）
 *
 * 激励视频的奖励链路沿用 v2 的伪造回调。
 */
public class Hook implements IXposedHookLoadPackage {

    private static final String PKG = "com.phoenix.read";
    private static final String CLS_AD_IMPL =
            "com.dragon.read.component.biz.impl.NsAdImpl";
    private static final String CLS_REWARD =
            "com.dragon.read.ad.tomato.reward.impl.RewardDisplayImpl";

    private static final long FAKE_DELAY_MS = 900L;

    /** 当前前台 Activity，用来在广告弹出时干掉它 */
    private static volatile Activity sTopActivity;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!PKG.equals(lp.packageName)) {
            return;
        }
        log("载入 " + lp.packageName + " v5");
        hookActivityTracker();
        batchHookAdSwitches(lp);
        hookRewardFlow(lp);
    }

    /**
     * 批量 hook NsAdImpl 里所有布尔型广告开关
     */
    private void batchHookAdSwitches(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c = findClass(CLS_AD_IMPL, lp.classLoader);
        if (c == null) {
            log("找不到 NsAdImpl");
            return;
        }
        int hooked = 0;
        int skipped = 0;
        Method[] methods;
        try {
            methods = c.getDeclaredMethods();
        } catch (Throwable t) {
            log("取方法列表失败: " + t);
            return;
        }
        for (Method m : methods) {
            try {
                if (m.getReturnType() != boolean.class) continue;
                if (Modifier.isAbstract(m.getModifiers())) continue;
                String name = m.getName();
                String lname = name.toLowerCase();
                if (!lname.contains("ad")) continue;

                Boolean target = decideValue(lname);
                if (target == null) { skipped++; continue; }

                m.setAccessible(true);
                XposedBridge.hookMethod(m, XC_MethodReplacement.returnConstant(target));
                hooked++;
            } catch (Throwable t) {
                // 单个失败不影响其他
            }
        }
        log("批量 hook 完成: 挂上 " + hooked + " 个，跳过 " + skipped + " 个");
    }

    /**
     * 根据方法名决定该返回什么值。返回 null 表示不处理（语义不明确，别乱改）。
     */
    private Boolean decideValue(String lname) {
        // 这些名字里的 "ad" 不是广告语义，跳过
        if (lname.contains("loadad") || lname.contains("downloadad")) return null;
        if (lname.contains("adapt") || lname.contains("address") || lname.contains("head")
                || lname.contains("readad") && !lname.contains("readerad")) {
            // read + ad 可能是 "already read" 之类，保守跳过
            if (!lname.startsWith("enable") && !lname.startsWith("check")
                    && !lname.startsWith("can") && !lname.startsWith("is")) {
                return null;
            }
        }

        // 语义是「是否禁用广告」→ 返回 true 表示已禁用
        if (lname.contains("disable") || lname.contains("noadconfig")) return Boolean.TRUE;
        // 语义是「是否允许/展示广告」→ 返回 false
        if (lname.startsWith("enable") || lname.startsWith("can")
                || lname.startsWith("check") || lname.startsWith("is")) {
            // 例外：这些是"判断某个 Activity 是不是广告页"，改 false 会破坏功能
            if (lname.contains("activity") || lname.contains("browser")) return null;
            return Boolean.FALSE;
        }
        return null;
    }

    /** 激励视频：跳过播放但发奖励（沿用 v2） */
    private void hookRewardFlow(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c = findClass(CLS_REWARD, lp.classLoader);
        if (c == null) {
            log("找不到 RewardDisplayImpl");
            return;
        }
        Method mShow = findMethod(c, "onAdShow", boolean.class, int.class, Object.class, Object.class);
        if (mShow != null) {
            XposedBridge.hookMethod(mShow, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object impl = param.thisObject;
                    killAdActivity();
                    if (impl != null) scheduleFakeReward(impl);
                }
            });
            log("onAdShow 已挂");
        } else {
            log("onAdShow 未找到");
        }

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

    /** 跟踪当前前台 Activity */
    private void hookActivityTracker() {
        // 注意：红果的假 XposedBridge 没有 hookAllMethods，只能用 hookMethod(Member, cb)
        Method mOnResume = findMethod(Activity.class, "onResume");
        if (mOnResume == null) {
            log("Activity.onResume 未找到");
            return;
        }
        try {
            XposedBridge.hookMethod(mOnResume, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object o = param.thisObject;
                    if (o instanceof Activity) {
                        sTopActivity = (Activity) o;
                    }
                }
            });
            log("Activity 跟踪已挂(反射版)");
        } catch (Throwable t) {
            log("Activity 跟踪失败: " + t);
        }
    }

    /** 广告一弹出来就关掉它的界面 */
    private void killAdActivity() {
        final Activity a = sTopActivity;
        if (a == null || a.isFinishing()) return;
        String cls = a.getClass().getName();
        boolean isAd = false;
        // 广告 SDK 的 Activity 一般不在红果自己的包名下，或者类名带 ad/splash
        if (!cls.startsWith("com.dragon.read.")) {
            if (cls.contains("sdk") || cls.contains("bytedance") || cls.contains("ss.android")
                    || cls.contains("ad") || cls.contains("webview") || cls.contains("WebView")) {
                isAd = true;
            }
        }
        if (cls.toLowerCase().contains("splash") || cls.toLowerCase().contains("rewardad")) {
            isAd = true;
        }
        if (!isAd) return;

        log("关闭广告界面: " + cls);
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!a.isFinishing()) a.finish();
                } catch (Throwable t) {
                    log("finish 失败: " + t);
                }
            }
        }, 150);
    }

    // ---------- 反射工具 ----------

    private Class<?> findClass(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    private Method findMethod(Class<?> c, String name, Class<?>... types) {
        try {
            Method m = c.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignore) {
        }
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
