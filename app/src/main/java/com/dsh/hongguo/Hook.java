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
 * 红果短剧（com.phoenix.read）去广告模块 v6
 *
 * v5 = NsAdImpl 批量开关 + RewardDisplayImpl 伪造奖励 + Activity 跟踪。
 * v6 增加两条「权限根」：
 *   1) PrivilegeManager 的免广告 native 方法一律强制 true
 *      （isForeverNoAd / hasNoAdPrivilege / hasNoAdFollAllScene /
 *        hasNoAdForShortSeries / hasNoAdReadConsumptionPrivilege / isNoAd(String)）
 *   2) AcctManager.getFreeAdExpire / getFreeAdLeft 直接给远期时间戳
 *      —— 这两个是 public final，读的是 userModel 字段，改返回值最省事
 *
 * 注意：红果内置了混淆过的假 XposedHelpers / XposedBridge（缺 hookAllMethods），
 * 所以全程只用 Class.forName + getDeclaredMethod + XposedBridge.hookMethod。
 */
public class Hook implements IXposedHookLoadPackage {

    private static final String PKG = "com.phoenix.read";
    private static final String CLS_AD_IMPL =
            "com.dragon.read.component.biz.impl.NsAdImpl";
    private static final String CLS_REWARD =
            "com.dragon.read.ad.tomato.reward.impl.RewardDisplayImpl";
    private static final String CLS_PRIV =
            "com.dragon.read.component.biz.impl.privilege.PrivilegeManager";
    private static final String CLS_ACCT =
            "com.dragon.read.user.AcctManager";

    /** 2100-01-01，用来伪造"免广告有效期" */
    private static final long FAR_FUTURE = 4102444800000L;
    private static final long FAKE_DELAY_MS = 900L;

    /** 当前前台 Activity，用来在广告弹出时干掉它 */
    private static volatile Activity sTopActivity;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!PKG.equals(lp.packageName)) {
            return;
        }
        log("===== 载入 " + lp.packageName + " v6 =====");
        hookActivityTracker();
        hookPrivilege(lp);
        hookAcctFreeAd(lp);
        batchHookAdSwitches(lp);
        hookRewardFlow(lp);
        log("===== v6 挂载流程结束 =====");
    }

    // ---------------- v6 新增：免广告权限根 ----------------

    /**
     * PrivilegeManager 里这几个方法在 smali 里是 public native，
     * 但由 JNI 实现，ART 层仍可 hook （LSPosed 支持替换 native 的 Java 声明）。
     * 单个失败只记日志，不影响其他。
     */
    private void hookPrivilege(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c = findClass(CLS_PRIV, lp.classLoader);
        if (c == null) {
            log("找不到 PrivilegeManager");
            return;
        }
        int ok = 0;
        String[] noArg = {
                "isForeverNoAd",
                "hasNoAdPrivilege",
                "hasNoAdFollAllScene",
                "hasNoAdForShortSeries",
                "hasNoAdReadConsumptionPrivilege",
                "isVip",
        };
        for (String name : noArg) {
            if (forceBool(c, name, new Class<?>[0])) ok++;
        }
        if (forceBool(c, "isNoAd", new Class<?>[]{String.class})) ok++;
        log("PrivilegeManager 免广告挂载 " + ok + "/" + (noArg.length + 1));
    }

    /** AcctManager 的免广告时长字段 */
    private void hookAcctFreeAd(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> c = findClass(CLS_ACCT, lp.classLoader);
        if (c == null) {
            log("找不到 AcctManager");
            return;
        }
        int ok = 0;
        if (forceConst(c, "getFreeAdExpire", FAR_FUTURE, new Class<?>[0])) ok++;
        if (forceConst(c, "getFreeAdLeft", FAR_FUTURE, new Class<?>[0])) ok++;
        if (forceConst(c, "getFreeAdDay", 365f, new Class<?>[0])) ok++;
        log("AcctManager 免广告时长挂载 " + ok + "/3");
    }

    // ---------------- v5 保留：NsAdImpl 批量开关 ----------------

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
                String lname = m.getName().toLowerCase();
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
        log("NsAdImpl 批量 hook: 挂上 " + hooked + " 个，跳过 " + skipped + " 个");
    }

    private Boolean decideValue(String lname) {
        if (lname.contains("loadad") || lname.contains("downloadad")) return null;
        if (lname.contains("adapt") || lname.contains("address") || lname.contains("head")) return null;
        // read + ad 多半不是广告语义，保守放过
        if (lname.contains("readad") && !lname.contains("readerad")) {
            if (!lname.startsWith("enable") && !lname.startsWith("check")
                    && !lname.startsWith("can") && !lname.startsWith("is")) {
                return null;
            }
        }
        if (lname.contains("disable") || lname.contains("noadconfig")) return Boolean.TRUE;
        if (lname.startsWith("enable") || lname.startsWith("can")
                || lname.startsWith("check") || lname.startsWith("is")) {
            if (lname.contains("activity") || lname.contains("browser")) return null;
            return Boolean.FALSE;
        }
        return null;
    }

    // ---------------- v5 保留：激励视频伪造奖励 ----------------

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

    /** 把某个 boolean 方法钉死成 value */
    private boolean forceBool(Class<?> c, String name, Class<?>... types) {
        return forceConst(c, name, Boolean.TRUE, types);
    }

    /** 把方法返回值钉死成常量 */
    private boolean forceConst(Class<?> c, String name, Object value, Class<?>... types) {
        Method m = findMethod(c, name, types);
        if (m == null) {
            log("未找到 " + name + sig(types));
            return false;
        }
        try {
            XposedBridge.hookMethod(m, XC_MethodReplacement.returnConstant(value));
            log("hook " + name + sig(types) + " -> " + value);
            return true;
        } catch (Throwable t) {
            log("hook " + name + " 失败: " + t);
            return false;
        }
    }

    private String sig(Class<?>[] types) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> t : types) sb.append(t.getSimpleName());
        return sb.append(")").toString();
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