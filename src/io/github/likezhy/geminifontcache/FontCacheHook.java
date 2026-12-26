package io.github.likezhy.geminifontcache;

import android.graphics.Typeface;
import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Legacy Xposed API (82+) entry point for compatibility with older LSPosed builds.
 */
public final class FontCacheHook implements IXposedHookLoadPackage {
    private static final ThreadLocal<FontVariationCache.LookupResult> PENDING = new ThreadLocal<>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!FontVariationCache.TARGET_PKG.equals(lpparam.packageName)) return;
        if (!FontVariationCache.isTargetProcess(lpparam.processName)) return;

        Log.i(FontVariationCache.TAG, "Installed legacy Xposed cache hook in " + lpparam.processName);
        XposedBridge.log(FontVariationCache.TAG + ": hooking createFromTypefaceWithVariation in " + lpparam.processName);

        XposedBridge.hookAllMethods(
                Typeface.class,
                "createFromTypefaceWithVariation",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args == null || param.args.length != 2) return;
                        FontVariationCache.LookupResult res =
                                FontVariationCache.lookup(param.args[0], param.args[1]);
                        if (res == null) return;
                        if (res.hit != null) {
                            param.setResult(res.hit);
                            return;
                        }
                        PENDING.set(res);
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        FontVariationCache.LookupResult miss = PENDING.get();
                        if (miss == null) return;
                        PENDING.remove();
                        if (param.hasThrowable()) return;
                        FontVariationCache.store(miss, param.getResult());
                    }
                }
        );
    }
}
