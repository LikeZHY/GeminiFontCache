package io.github.libxposed.api;

import java.lang.reflect.Executable;

public class XposedInterfaceWrapper implements XposedInterface {
    @Override
    public HookBuilder hook(Executable origin) {
        return null;
    }
}
