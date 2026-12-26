package io.github.likezhy.geminifontcache;

import android.graphics.Typeface;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedModule;

/**
 * Modern libxposed API (101+) entry point supporting staticScope=true.
 */
public final class ModernFontCacheModule extends XposedModule {
    private boolean mHooked;
    private String mProcessName;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        mProcessName = param.getProcessName();
        if (FontVariationCache.isTargetProcess(mProcessName)
                && mProcessName.startsWith(FontVariationCache.TARGET_PKG)) {
            installHooks(mProcessName);
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (mHooked) return;
        if (!FontVariationCache.TARGET_PKG.equals(param.getPackageName())) return;
        if (!FontVariationCache.isTargetProcess(mProcessName)) return;
        installHooks(mProcessName);
    }

    private void installHooks(String processName) {
        if (mHooked) return;
        mHooked = true;
        int count = 0;
        for (Method m : Typeface.class.getDeclaredMethods()) {
            if (!"createFromTypefaceWithVariation".equals(m.getName())) continue;
            if (m.getParameterCount() != 2) continue;
            try {
                hook(m).intercept(chain -> {
                    List<Object> args = chain.getArgs();
                    if (args == null || args.size() != 2) {
                        return chain.proceed();
                    }
                    return FontVariationCache.intercept(args.get(0), args.get(1), chain::proceed);
                });
                count++;
            } catch (Throwable t) {
                Log.e(FontVariationCache.TAG, "Failed to hook " + m, t);
            }
        }
        Log.i(FontVariationCache.TAG, "Installed modern libxposed cache hook (" + count + " method(s)) in " + processName);
    }
}
