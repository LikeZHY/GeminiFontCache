package io.github.libxposed.api;

import java.lang.reflect.Executable;
import java.util.List;

public interface XposedInterface {
    interface Chain {
        Object getThisObject();
        List<Object> getArgs();
        Object proceed() throws Throwable;
        Object proceed(Object[] args) throws Throwable;
    }

    interface Hooker {
        Object intercept(Chain chain) throws Throwable;
    }

    interface HookHandle {
        void unhook();
    }

    interface HookBuilder {
        HookHandle intercept(Hooker hooker);
    }

    HookBuilder hook(Executable origin);
}
