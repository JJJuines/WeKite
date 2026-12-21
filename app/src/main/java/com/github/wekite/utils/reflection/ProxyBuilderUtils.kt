package com.github.wekite.utils.reflection

import com.android.dx.stock.ProxyBuilder
import dev.ujhhgtg.reflekt.reflekt
import com.github.wekite.utils.fs.KnownPaths
import com.github.wekite.utils.fs.createDirsSafe
import com.github.wekite.utils.hookBeforeDirectly
import java.lang.reflect.InvocationHandler
import kotlin.io.path.div

fun <T : Any> createProxyBuilder(
    classLoader: ClassLoader,
    baseClass: Class<T>,
    constructorArgs: Array<Class<*>>,
    handler: InvocationHandler,
    interfaces: Array<Class<*>>,
): ProxyBuilder<T> {
    return ProxyBuilder.forClass(baseClass)
        .dexCache((KnownPaths.codeCacheDir / "generated_proxy_classes").createDirsSafe().toFile())
        .parentClassLoader(classLoader)
        .constructorArgTypes(*constructorArgs)
        .implementing(*interfaces)
        .handler(handler)
}

fun ProxyBuilder<*>.buildClass(handler: InvocationHandler): Class<*> {
    return this.buildProxyClass()
        .also {
            // if generating a proxy class with buildProxyClass(), instances do not automatically have a handler set
            //
            // ⚠️ 8.0.81 关键整改（run#13 真机 crash 实证）：
            // 旧实现 hookAfterDirectly —— handler 在 [整个构造完成后] 才挂到实例上。
            // 若宿主基类构造期调用 abstract 方法（8.0.81 的 lf4/a <init> 调 N8/M8），
            // 那一刻实例 handler 仍是 null：dexmaker 生成体的 N8() 落入
            // “handler==null → 反射 super 调用” 分支 → abstract 无实现 →
            // AbstractMethodError → MainSettingsUI 构造炸、设置页闪退。
            //
            // 修法：改 hookBeforeDirectly —— 在 super 构造链执行的[最前面]把 handler
            // 塞进实例。此后 lf4/a.<init> 里任何 abstract 调用都会分发到我们的
            // InvocationHandler（type-safe 默认值/白名单），构造期路径整体接管。
            it.reflekt().firstConstructor().hookBeforeDirectly {
                ProxyBuilder.setInvocationHandler(thisObject, handler)
            }
        }
}
        }
}
