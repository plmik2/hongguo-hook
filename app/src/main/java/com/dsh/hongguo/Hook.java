package com.dsh.hongguo;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 红果短剧（com.phoenix.read）去广告模块 v7
 *
 * v5 = NsAdImpl 批量开关 + RewardDisplayImpl 伪造奖励 + Activity 跟踪。
 * v6 = PrivilegeManager 免广告 native + AcctManager 免广告时长。
 *     实测：判定开关全挂上了，广告还是会弹——因为真正的广告是独立 Activity：
 *       - com.dragon.read.ad.openingscreenad.OpeningScreenADActivity（开屏）
 *       - com.ss.android.excitingvideo.ExcitingVideoActivity（激励视频）
 *
 * v7 直接掐两头：
 *   1) hook ExcitingVideoAd.startExcitingVideo(Config, model.a, IRewardCompleteListener)
 *      不启动任何界面，直接回调 onShow / onRewardComplete / onClose，
 *      上层流程照常往下走，但用户一帧广告都看不到。
 *   2) 全局 hook Activity.onCreate 兜底：命中广告 Activity 类名就当场 finish，
 *      顺手从它的字段里翻出 IRewardCompleteListener 补一次奖励回调。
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

    /** v7 新增：激励视频 SDK 侧 */
    private static final String CLS_EV_AD = "com.ss.android.excitingvideo.ExcitingVideoAd";
    private static final String CLS_EV_LISTENER = "com.ss.android.excitingvideo.IRewardCompleteListener";
    private static final String CLS_EV_PARAMS =
            "com.ss.android.excitingvideo.IRewardCompleteListener$RewardCompleteParams";

    /** 2100-01-01，用来伪造"免广告有效期" */
    private static final long FAR_FUTURE = 4102444800000L;
    private static final long FAKE_DELAY_MS = 900L;

    /** 当前前台 Activity，用来在广告弹出时干掉它 */
    private static volatile Activity sTopActivity;

    /** 广告 Activity 类名特征（全小写匹配） */
    private static final String[] AD_ACTIVITY_HINTS = {
            "openingscreenad",
            "excitingvideo",
            "splashad",
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!PKG.equals(lp.packageName)) {
            return;
        }
        log("===== 载入 " + lp.packageName + " v7 =====");
        hookActivityTracker();
        hookAdActivityKiller(lp);
        hookExcitingVideo(lp);
        hookPrivilege(lp);
        hookAcctFreeAd(lp);
        batchHookAdSwitches(lp);
        hookRewardFlow(lp);
        log("===== v7 挂载流程结束 =====");
    }

    // ================= v7 核心：激励视频直接跳过 =================

    /**
     * ExcitingVideoAd.startExcitingVideo(Config, model.a, IRewardCompleteListener)
     * 是所有播放路径的汇合点。不让它往下走，界面就不会出现；
     * 手动把 onShow / onRewardComplete / onClose 回调补齐，上层逻辑不会卡住。
     */
    private void hookExcitingVideo(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> ad = findClass(CLS_EV_AD, lp.classLoader);
        if (ad == null) {
            log("找不到 ExcitingVideoAd");
            return;
        }
        Method target = null;
        try {
            for (Method m : ad.getDeclaredMethods()) {
                if (!"startExcitingVideo".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && CLS_EV_LISTENER.equals(ps[2].getName())) {
                    target = m;
                    break;
                }
            }
        } catch (Throwable t) {
            log("遍历 startExcitingVideo 失败: " + t);
        }
        if (target == null) {
            log("startExcitingVideo(3参) 未找到");
            return;
        }
        try {
            target.setAccessible(true);
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object listener = (param.args != null && param.args.length > 2) ? param.args[2] : null;
                    log("拦截 startExcitingVideo，listener=" + (listener == null ? "null" : listener.getClass().getName()));
                    param.setResult(null);
                    if (listener != null) {
                        fireReward(listener);
                    }
                }
            });
            log("激励视频跳过已挂: startExcitingVideo(Config, a, Listener)");
        } catch (Throwable t) {
            log("hook startExcitingVideo 失败: " + t);
        }
    }

    /** 依次补齐 展示 / 奖励 / 关闭 三个回调 */
    private void fireReward(final Object listener) {
        if (listener == null) return;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    ClassLoader cl = listener.getClass().getClassLoader();
                    invokeOn(listener, "onShow", new Class<?>[]{int.class, int.class}, new Object[]{1, 0});

                    Object params = buildRewardParams(cl);
                    if (params != null) {
                        invokeOn(listener, "onRewardComplete",
                                new Class<?>[]{int.class, params.getClass()}, new Object[]{0, params});
                    }
                    log("已伪造激励视频奖励回调");
                } catch (Throwable t) {
                    log("伪造奖励回调异常: " + t);
                }
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        invokeOn(listener, "onClose", new Class<?>[0], new Object[0]);
                    }
                }, 200);
            }
        }, 80);
    }

    private Object buildRewardParams(ClassLoader cl) {
        try {
            Class<?> pc = Class.forName(CLS_EV_PARAMS, false, cl);
            Constructor<?> ct = pc.getDeclaredConstructor(int.class, int.class);
            ct.setAccessible(true);
            return ct.newInstance(30, 0);
        } catch (Throwable t) {
            log("构造 RewardCompleteParams 失败: " + t);
            return null;
        }
    }

    // ================= v7 兜底：广告 Activity 一创建就关 =================

    private void hookAdActivityKiller(XC_LoadPackage.LoadPackageParam lp) {
        Method onCreate = findMethod(Activity.class, "onCreate", Bundle.class);
        if (onCreate == null) {
            log("Activity.onCreate 未找到");
            return;
        }
        try {
            XposedBridge.hookMethod(onCreate, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    final Object o = param.thisObject;
                    if (!(o instanceof Activity)) return;
                    final Activity a = (Activity) o;
                    String cn = a.getClass().getName();
                    String low = cn.toLowerCase();
                    boolean hit = false;
                    for (String h : AD_ACTIVITY_HINTS) {
                        if (low.contains(h)) { hit = true; break; }
                    }
                    if (!hit && low.endsWith("adactivity")) hit = true;
                    if (!hit) return;

                    log("拦截广告界面: " + cn);
                    // 激励视频先试着从 Activity 字段里翻出奖励回调补一刀
                    try {
                        Class<?> L = Class.forName(CLS_EV_LISTENER, false, a.getClassLoader());
                        Object listener = findListener(a, L);
                        if (listener != null) {
                            log("在 " + cn + " 里找到奖励回调，补发");
                            fireReward(listener);
                        }
                    } catch (Throwable ignore) {
                    }
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (!a.isFinishing()) a.finish();
                            } catch (Throwable t) {
                                log("finish 失败: " + t);
                            }
                        }
                    }, 60);
                }
            });
            log("广告 Activity 拦截已挂");
        } catch (Throwable t) {
            log("hook Activity.onCreate 失败: " + t);
        }
    }

    /** 在对象自身及其父类的字段里找实现了 listenerCls 的值 */
    private Object findListener(Object host, Class<?> listenerCls) {
        if (host == null || listenerCls == null) return null;
        Class<?> c = host.getClass();
        while (c != null && c != Object.class) {
            Field[] fs;
            try {
                fs = c.getDeclaredFields();
            } catch (Throwable t) {
                c = c.getSuperclass();
                continue;
            }
            for (Field f : fs) {
                try {
                    if (!listenerCls.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    Object v = f.get(host);
                    if (v != null) return v;
                } catch (Throwable ignore) {
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    // ---------------- v6：免广告权限根 ----------------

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

    // ---------------- v5：NsAdImpl 批量开关 ----------------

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

    // ---------------- v5：RewardDisplayImpl 伪造奖励（兜底） ----------------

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

    // ---------------- Activity 跟踪 ----------------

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

    /** 老版粗暴关界面，留着当第三道保险 */
    private void killAdActivity() {
        final Activity a = sTopActivity;
        if (a == null || a.isFinishing()) return;
        String cls = a.getClass().getName();
        String low = cls.toLowerCase();
        boolean isAd = false;
        for (String h : AD_ACTIVITY_HINTS) {
            if (low.contains(h)) { isAd = true; break; }
        }
        if (low.endsWith("adactivity")) isAd = true;
        if (!isAd) return;

        log("关闭广告界面(兜底): " + cls);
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

    /** 从 target 的实际类往上找同名同参方法并调用 */
    private void invokeOn(Object target, String name, Class<?>[] types, Object[] args) {
        if (target == null) return;
        Class<?> c = target.getClass();
        while (c != null && c != Object.class) {
            try {
                Method m = c.getDeclaredMethod(name, types);
                m.setAccessible(true);
                m.invoke(target, args);
                log("回调 " + name + " 成功");
                return;
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                log("回调 " + name + " 失败: " + t);
                return;
            }
        }
        log("回调 " + name + " 未找到");
    }

    private boolean forceBool(Class<?> c, String name, Class<?>... types) {
        return forceConst(c, name, Boolean.TRUE, types);
    }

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