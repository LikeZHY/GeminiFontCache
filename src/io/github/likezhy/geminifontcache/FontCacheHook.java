package io.github.likezhy.geminifontcache;

import android.graphics.Typeface;
import android.graphics.fonts.FontVariationAxis;
import android.util.Log;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Memoizes {@link Typeface#createFromTypefaceWithVariation} inside Google App's
 * {@code :search} process (where Gemini / Robin UI runs) to prevent per-frame
 * variable font cloning ({@code tt_set_mm_blend}), native heap bloat, and GC/finalizer
 * storms during long-conversation scrolling and streaming replies.
 */
public final class FontCacheHook implements IXposedHookLoadPackage {
    private static final String TAG = "GeminiFontCache";
    private static final String TARGET_PKG = "com.google.android.googlequicksearchbox";
    private static final int MAX_CACHE_ENTRIES = 32;

    private static final Field NATIVE_INSTANCE_FIELD;
    static {
        Field f = null;
        try {
            f = Typeface.class.getDeclaredField("native_instance");
            f.setAccessible(true);
        } catch (Throwable ignored) {
        }
        NATIVE_INSTANCE_FIELD = f;
    }

    private static final class Origin {
        final Typeface root;
        final long rootKey;
        final TreeMap<String, Float> axes;

        Origin(Typeface root, long rootKey, TreeMap<String, Float> axes) {
            this.root = root;
            this.rootKey = rootKey;
            this.axes = axes;
        }
    }

    private static final class CacheKey {
        final long rootKey;
        final String axesKey;
        final int hash;

        CacheKey(long rootKey, String axesKey) {
            this.rootKey = rootKey;
            this.axesKey = axesKey;
            this.hash = 31 * Long.hashCode(rootKey) + axesKey.hashCode();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CacheKey)) return false;
            CacheKey other = (CacheKey) o;
            return rootKey == other.rootKey && axesKey.equals(other.axesKey);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private static final class Pending {
        final CacheKey key;
        final Typeface root;
        final TreeMap<String, Float> mergedAxes;

        Pending(CacheKey key, Typeface root, TreeMap<String, Float> mergedAxes) {
            this.key = key;
            this.root = root;
            this.mergedAxes = mergedAxes;
        }
    }

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<CacheKey, Typeface> CACHE =
            new LinkedHashMap<CacheKey, Typeface>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<CacheKey, Typeface> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            };
    private static final WeakHashMap<Typeface, Origin> ORIGINS = new WeakHashMap<>();
    private static final ThreadLocal<Pending> PENDING = new ThreadLocal<>();

    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong MISSES = new AtomicLong();
    private static final AtomicBoolean LOGGED_SIG = new AtomicBoolean();

    private static long typefaceId(Typeface tf) {
        if (tf == null) return 0L;
        if (NATIVE_INSTANCE_FIELD != null) {
            try {
                return NATIVE_INSTANCE_FIELD.getLong(tf);
            } catch (Throwable ignored) {
            }
        }
        return (long) System.identityHashCode(tf);
    }

    private static TreeMap<String, Float> parseAxes(Object axesArg) {
        TreeMap<String, Float> map = new TreeMap<>();
        if (axesArg == null) return map;
        if (axesArg instanceof List<?>) {
            List<?> list = (List<?>) axesArg;
            for (int i = 0, n = list.size(); i < n; i++) {
                Object item = list.get(i);
                if (item instanceof FontVariationAxis) {
                    FontVariationAxis axis = (FontVariationAxis) item;
                    map.put(axis.getTag(), axis.getStyleValue());
                }
            }
        } else if (axesArg instanceof FontVariationAxis[]) {
            FontVariationAxis[] arr = (FontVariationAxis[]) axesArg;
            for (FontVariationAxis axis : arr) {
                if (axis != null) {
                    map.put(axis.getTag(), axis.getStyleValue());
                }
            }
        }
        return map;
    }

    private static String canonicalKey(TreeMap<String, Float> axes) {
        if (axes.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(axes.size() * 12);
        boolean first = true;
        for (Map.Entry<String, Float> e : axes.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) return;
        // Restrict strictly to :search where Gemini (Robin) UI runs.
        if (lpparam.processName == null || !lpparam.processName.endsWith(":search")) {
            return;
        }

        Log.i(TAG, "Installed Typeface variation cache hook in " + lpparam.processName);
        XposedBridge.log(TAG + ": hooking createFromTypefaceWithVariation in " + lpparam.processName);

        XposedBridge.hookAllMethods(
                Typeface.class,
                "createFromTypefaceWithVariation",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (LOGGED_SIG.compareAndSet(false, true)) {
                            Log.i(TAG, "First hook hit: method=" + param.method
                                    + " args=" + Arrays.toString(param.args));
                        }
                        if (param.args == null || param.args.length != 2) return;
                        if (!(param.args[0] instanceof Typeface)) return;
                        Object axesArg = param.args[1];
                        if (axesArg != null && !(axesArg instanceof List<?>) && !(axesArg instanceof FontVariationAxis[])) {
                            return;
                        }

                        Typeface family = (Typeface) param.args[0];
                        TreeMap<String, Float> delta = parseAxes(axesArg);

                        Origin origin;
                        Typeface cached;
                        CacheKey key;
                        TreeMap<String, Float> merged;
                        Typeface root;
                        long rootKey;

                        synchronized (LOCK) {
                            origin = ORIGINS.get(family);
                            if (origin != null) {
                                root = origin.root;
                                rootKey = origin.rootKey;
                                if (delta.isEmpty()) {
                                    merged = new TreeMap<>();
                                } else {
                                    merged = new TreeMap<>(origin.axes);
                                    merged.putAll(delta);
                                }
                            } else {
                                root = family;
                                rootKey = typefaceId(family);
                                merged = delta;
                            }
                            if (merged.isEmpty()) {
                                long h = HITS.incrementAndGet();
                                if (h % 500 == 0) {
                                    Log.d(TAG, "stats hits=" + h + " misses=" + MISSES.get() + " size=" + CACHE.size());
                                }
                                param.setResult(root);
                                return;
                            }
                            if (origin != null && origin.axes.equals(merged)) {
                                long h = HITS.incrementAndGet();
                                if (h % 500 == 0) {
                                    Log.d(TAG, "stats hits=" + h + " misses=" + MISSES.get() + " size=" + CACHE.size());
                                }
                                param.setResult(family);
                                return;
                            }
                            String axesKey = canonicalKey(merged);
                            key = new CacheKey(rootKey, axesKey);
                            cached = CACHE.get(key);
                        }

                        if (cached != null) {
                            long h = HITS.incrementAndGet();
                            if (h % 500 == 0) {
                                Log.d(TAG, "stats hits=" + h + " misses=" + MISSES.get() + " size=" + CACHE.size());
                            }
                            param.setResult(cached);
                            return;
                        }

                        PENDING.set(new Pending(key, root, merged));
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Pending pending = PENDING.get();
                        if (pending == null) return;
                        PENDING.remove();
                        if (param.hasThrowable()) return;
                        Object res = param.getResult();
                        if (!(res instanceof Typeface)) return;
                        Typeface derived = (Typeface) res;
                        long m = MISSES.incrementAndGet();
                        int cacheSize;
                        synchronized (LOCK) {
                            CACHE.put(pending.key, derived);
                            if (derived != pending.root) {
                                ORIGINS.put(derived, new Origin(pending.root, pending.key.rootKey, pending.mergedAxes));
                            }
                            cacheSize = CACHE.size();
                        }
                        if (m <= 30 || m % 50 == 0) {
                            Log.i(TAG, "MISS #" + m + " root=" + pending.key.rootKey
                                    + " axes=" + pending.key.axesKey
                                    + " size=" + cacheSize);
                        }
                    }
                }
        );
    }
}
