package com.dsh.hongguo;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 红果短剧（com.phoenix.read）跳广告模块
 *
 * 核心思路：
 * 1. 关掉常规广告位（checkAdAvailable 返回 false）
 * 2. 激励视频广告：不真正播放，但在 onAdShow 触发后延时伪造
 *    onVideoComplete + onRewardVerify 回调，让奖励照常发放
 * 3. 兜底：强行把 onRewardVerifyCommon 的 canReward 改成 true
 */
public class Hook implements IXposedHookLoadPackage {

    private static final String PKG = "com.phoenix.read";
    private static final String CLS_AD_IMPL =
            "com.dragon.read.component.biz.impl.NsAdImpl";
    private static final String CLS_REWARD =
            "com.dragon.read.ad.tomato.reward.impl.RewardDisplayImpl";

    /** 伪造回调延时，太快可能被 SDK 判定异常 */
    private static final long FAKE_DELAY_MS = 900L;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!PKG.equals(lp.packageName)) {
            return;
        }
        XposedBridge.log("[HongguoHook] 载入 " + lp.packageName);

        hookAdSwitch(lp);
        hookRewardFlow(lp);
    }

    /** 1. 常规广告位全部关闭 */
    private void hookAdSwitch(XC_LoadPackage.LoadPackageParam lp) {
        String[] methods = new String[]{
                "checkAdAvailable", "canReaderVideoAdShow", "canOpenSplashShake",
                "checkCanShowTopViewInMainPage", "checkCanShowTopViewInReader"
        };
        for (String m : methods) {
            try {
                XposedHelpers.findAndHookMethod(CLS_AD_IMPL, lp.classLoader, m,
                        new Object[]{XC_MethodReplacement.returnConstant(false)});
                XposedBridge.log("[HongguoHook] 已关闭广告位: " + m);
            } catch (Throwable t) {
                // 部分方法签名带参数，单独处理 checkAdAvailable
                if ("checkAdAvailable".equals(m)) {
                    try {
                        XposedHelpers.findAndHookMethod(CLS_AD_IMPL, lp.classLoader, m,
                                String.class, String.class,
                                XC_MethodReplacement.returnConstant(false));
                        XposedBridge.log("[HongguoHook] 已关闭 checkAdAvailable(String,String)");
                    } catch (Throwable t2) {
                        XposedBridge.log("[HongguoHook] 跳过 " + m + ": " + t2);
                    }
                } else {
                    XposedBridge.log("[HongguoHook] 跳过 " + m + ": " + t);
                }
            }
        }
    }

    /** 2. 激励视频：跳过播放但发奖励 */
    private void hookRewardFlow(XC_LoadPackage.LoadPackageParam lp) {
        // 2.1 广告一开始展示，就安排一次伪造的"播放完成 + 奖励验证"
        try {
            XposedHelpers.findAndHookMethod(CLS_REWARD, lp.classLoader, "onAdShow",
                    boolean.class, int.class, Object.class, Object.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(final MethodHookParam param) {
                            final Object impl = param.thisObject;
                            if (impl == null) return;
                            scheduleFakeReward(impl);
                        }
                    });
            XposedBridge.log("[HongguoHook] 已挂 onAdShow");
        } catch (Throwable t) {
            XposedBridge.log("[HongguoHook] onAdShow hook 失败: " + t);
        }

        // 2.2 兜底：无论 SDK 传什么，都让 canReward = true
        try {
            XposedHelpers.findAndHookMethod(CLS_REWARD, lp.classLoader,
                    "onRewardVerifyCommon", boolean.class, boolean.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.args[0] = Boolean.TRUE;
                        }
                    });
            XposedBridge.log("[HongguoHook] 已强制 canReward=true");
        } catch (Throwable t) {
            XposedBridge.log("[HongguoHook] onRewardVerifyCommon hook 失败: " + t);
        }
    }

    /** 构造 xh.k / xh.h 并调用完成与验证回调 */
    private void scheduleFakeReward(final Object impl) {
        Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    ClassLoader cl = impl.getClass().getClassLoader();

                    Class<?> kCls = XposedHelpers.findClass("xh.k", cl);
                    Object kObj = XposedHelpers.newInstance(kCls);
                    // xh.k: a=I b:I c=I d=Z e=AdSource f=I g=JSONObject
                    safeSetInt(kObj, "a", 1);
                    safeSetInt(kObj, "b", 1);
                    safeSetInt(kObj, "d", 1);   // 有些版本 d 是 int
                    safeSetBoolean(kObj, "d", true);

                    Class<?> hCls = XposedHelpers.findClass("xh.h", cl);
                    Object hObj = XposedHelpers.newInstance(hCls);
                    // xh.h: a=List b=String c=xh.i
                    safeSetObject(hObj, "b", "ok");

                    // 先宣告视频看完（部分版本要求顺序）
                    try {
                        XposedHelpers.callMethod(impl, "onVideoComplete", Boolean.TRUE, hObj);
                        XposedBridge.log("[HongguoHook] 已伪造 onVideoComplete");
                    } catch (Throwable t) {
                        XposedBridge.log("[HongguoHook] onVideoComplete 调用失败: " + t);
                    }

                    try {
                        XposedHelpers.callMethod(impl, "onRewardVerify", kObj, hObj);
                        XposedBridge.log("[HongguoHook] 已伪造 onRewardVerify");
                    } catch (Throwable t) {
                        XposedBridge.log("[HongguoHook] onRewardVerify 调用失败: " + t);
                    }
                } catch (Throwable t) {
                    XposedBridge.log("[HongguoHook] 伪造奖励流程异常: " + t);
                }
            }
        }, FAKE_DELAY_MS);
    }

    private void safeSetInt(Object obj, String field, int val) {
        try {
            XposedHelpers.setIntField(obj, field, val);
        } catch (Throwable ignored) {
        }
    }

    private void safeSetBoolean(Object obj, String field, boolean val) {
        try {
            XposedHelpers.setBooleanField(obj, field, val);
        } catch (Throwable ignored) {
        }
    }

    private void safeSetObject(Object obj, String field, Object val) {
        try {
            XposedHelpers.setObjectField(obj, field, val);
        } catch (Throwable ignored) {
        }
    }
}
