package io.github.likezhy.geminifontcache;

import android.graphics.Typeface;
import android.graphics.fonts.FontVariationAxis;
import android.util.Log;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared bounded-LRU memoization cache for {@link Typeface#createFromTypefaceWithVariation},
 * normalizing derived typefaces back to their root base typeface and merged variation axes.
 */
final class FontVariationCache {
    static final String TAG = "GeminiFontCache";
    static final String TARGET_PKG = "com.google.android.googlequicksearchbox";
    private static final int MAX_CACHE_ENTRIES = 32;

    interface OriginalCall {
        Object invoke() throws Throwable;
    }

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

    static final class CacheKey {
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

    static final class LookupResult {
        final Typeface hit;
        final CacheKey key;
        final Typeface root;
        final TreeMap<String, Float> mergedAxes;

        private LookupResult(Typeface hit, CacheKey key, Typeface root, TreeMap<String, Float> mergedAxes) {
            this.hit = hit;
            this.key = key;
            this.root = root;
            this.mergedAxes = mergedAxes;
        }

        static LookupResult hit(Typeface tf) {
            return new LookupResult(tf, null, null, null);
        }

        static LookupResult miss(CacheKey key, Typeface root, TreeMap<String, Float> mergedAxes) {
            return new LookupResult(null, key, root, mergedAxes);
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

    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong MISSES = new AtomicLong();
    private static final AtomicBoolean LOGGED_FIRST = new AtomicBoolean();

    private FontVariationCache() {}

    static boolean isTargetProcess(String processName) {
        return processName != null && processName.endsWith(":search");
    }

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

    private static void recordHit() {
        long h = HITS.incrementAndGet();
        if (h % 500 == 0) {
            int size;
            synchronized (LOCK) {
                size = CACHE.size();
            }
            Log.d(TAG, "stats hits=" + h + " misses=" + MISSES.get() + " size=" + size);
        }
    }

    static LookupResult lookup(Object familyArg, Object axesArg) {
        if (!(familyArg instanceof Typeface)) return null;
        if (axesArg != null && !(axesArg instanceof List<?>) && !(axesArg instanceof FontVariationAxis[])) {
            return null;
        }
        if (LOGGED_FIRST.compareAndSet(false, true)) {
            Log.i(TAG, "First variation lookup intercepted");
        }

        Typeface family = (Typeface) familyArg;
        TreeMap<String, Float> delta = parseAxes(axesArg);

        synchronized (LOCK) {
            Origin origin = ORIGINS.get(family);
            Typeface root;
            long rootKey;
            TreeMap<String, Float> merged;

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
                recordHit();
                return LookupResult.hit(root);
            }
            if (origin != null && origin.axes.equals(merged)) {
                recordHit();
                return LookupResult.hit(family);
            }

            CacheKey key = new CacheKey(rootKey, canonicalKey(merged));
            Typeface cached = CACHE.get(key);
            if (cached != null) {
                recordHit();
                return LookupResult.hit(cached);
            }
            return LookupResult.miss(key, root, merged);
        }
    }

    static void store(LookupResult miss, Object result) {
        if (miss == null || !(result instanceof Typeface)) return;
        Typeface derived = (Typeface) result;
        long m = MISSES.incrementAndGet();
        int cacheSize;
        synchronized (LOCK) {
            CACHE.put(miss.key, derived);
            if (derived != miss.root) {
                ORIGINS.put(derived, new Origin(miss.root, miss.key.rootKey, miss.mergedAxes));
            }
            cacheSize = CACHE.size();
        }
        if (m <= 30 || m % 50 == 0) {
            Log.i(TAG, "MISS #" + m + " root=" + miss.key.rootKey
                    + " axes=" + miss.key.axesKey
                    + " size=" + cacheSize);
        }
    }

    static Object intercept(Object familyArg, Object axesArg, OriginalCall original) throws Throwable {
        LookupResult res = lookup(familyArg, axesArg);
        if (res == null) {
            return original.invoke();
        }
        if (res.hit != null) {
            return res.hit;
        }
        Object created = original.invoke();
        store(res, created);
        return created;
    }
}
