package com.github.wekite.features.api.ui

import android.app.Activity
import android.content.Context
import androidx.annotation.Keep
import com.android.dx.stock.ProxyBuilder
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.createInstance
import dev.ujhhgtg.reflekt.utils.toClass
import com.github.wekite.constants.WeChatVersions
import com.github.wekite.loader.utils.ParcelableFixer
import com.github.wekite.utils.HostInfo
import com.github.wekite.utils.HookHandle
import com.github.wekite.utils.WeLogger
import com.github.wekite.utils.hookAfterDirectly
import com.github.wekite.utils.hookBeforeDirectly
import com.github.wekite.utils.reflection.buildClass
import com.github.wekite.utils.reflection.createProxyBuilder
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@Keep // keep the names of the marker classes to prevent class name clashing with WeChat's own classes
class WeChatSettingsManager(
    private val classBaseSettingItem: Class<*>,
    private val classBaseSettingSwitchItem: Class<*>,
    private val classSettingLocation: Class<*>,
    private val classSettingItemClassesProvider: Class<*>,
    private val classBaseSettingPrefUI: Class<*>,
    private val classBaseSettingUI: Class<*>,
    private val methodResourceHelperGetStringById: Method,
    private val mGetPageGroupItemClass: String,
    private val mGetLevel: String,
    private val mOnClick: String,
    private val mGetKey: String,
    private val mGetSettingLocation: String,
    private val mGetNameResId: String,
    private val mGetGroupNameResId: String,
    private val mGetSwitchState: String,
    private val mGetSwitchProperty: String
) {
    private val registeredItems = CopyOnWriteArrayList<ItemRegistration>()
    private val stringPool = ConcurrentHashMap<Int, String>()
    private var dynamicResIdCounter = -2000
    private var itemIndexCounter = 0

    private var contextGetStringUnhook: HookHandle? = null
    private var resourcesGetStringUnhook: HookHandle? = null

    // 设置页可以嵌套(设置 → 通用)，superImportUIComponents 会被触发多次。
    // 这里用弱引用集合记录当前存活的设置页，只在第一个进入时挂钩、最后一个销毁时解钩，
    // 避免后进入的页面把前一个的 HookHandle 覆盖掉、把全局 getString Hook 永久留在微信进程里。
    // 用弱引用而不是计数器，是为了让重复进入/未配对的销毁都不会把状态弄坏：
    // 重复添加同一实例是空操作，移除未记录的实例也是空操作，被泄漏的页面会随 GC 自动出集合。
    private val activeSettingsUis: MutableSet<Any> =
        Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val settingsUiLock = Any()

    /** run#31：最近进入的设置页 activity（nf4.g.d 注入 proxy 构造用，弱引用防泄漏）。 */
    private val lastSettingsActivity = java.util.concurrent.atomic.AtomicReference<android.app.Activity?>(null)

    // 依靠 Marker 接口隔离 Proxy 类缓存
    interface M0; interface M1; interface M2; interface M3; interface M4; interface M5; interface M6; interface M7; interface M8; interface M9; interface M10
    interface M11; interface M12; interface M13; interface M14; interface M15; interface M16; interface M17; interface M18; interface M19; interface M20
    interface M21; interface M22; interface M23; interface M24; interface M25; interface M26; interface M27; interface M28; interface M29; interface M30
    private val markers = arrayOf(
        M0::class.java, M1::class.java, M2::class.java, M3::class.java, M4::class.java, M5::class.java, M6::class.java, M7::class.java, M8::class.java, M9::class.java, M10::class.java,
        M11::class.java, M12::class.java, M13::class.java, M14::class.java, M15::class.java, M16::class.java, M17::class.java, M18::class.java, M19::class.java, M20::class.java,
        M21::class.java, M22::class.java, M23::class.java, M24::class.java, M25::class.java, M26::class.java, M27::class.java, M28::class.java, M29::class.java, M30::class.java,
    )

    class SettingItemSpec {
        var key: String = ""
        var title: String = ""
        var groupTitle: String? = null
        var pageClass: Class<*>? = null
        var parentClass: Class<*>? = null
        var childClass: Class<*>? = null
        var level: Int = 1
        var onClick: ((Activity) -> Unit)? = null

        // 开关项专用配置
        var isSwitch: Boolean = false
        var switchState: (() -> Boolean)? = null
        var onSwitchChanged: ((Boolean) -> Unit)? = null
    }

    private class ItemRegistration(val spec: SettingItemSpec, val proxyClass: Class<*>)

    // 【run#39】渲染链关键方法的 callSuper 运行时探针名单（每种只打首行日志）
    private val probedSuperMethods = setOf(
        "o8", "Y7", "z8", "W7", "b8", "k8", "e8", "G", "Q4", "l8", "m8", "d8", "a8", "Z7", "X7", "c8"
    )
    private val superCallLogProbe: MutableSet<String> =
        java.util.Collections.synchronizedSet(HashSet())

    // 【run#41】标题翻译链打点计数器（各限前 3 次防刷屏）
    private val titleGetLogProbe = java.util.concurrent.atomic.AtomicInteger(0)
    private val groupGetLogProbe = java.util.concurrent.atomic.AtomicInteger(0)
    private val strHitLogProbe = java.util.concurrent.atomic.AtomicInteger(0)

    // 【run#43】getString miss 诊断：负数动态 id 未命中时打日志（限 8 次）
    private val strMissLogProbe = java.util.concurrent.atomic.AtomicInteger(0)

    // 【run#45】b8 字面量返回打点（限 3 次）
    private val titleB8LogProbe = java.util.concurrent.atomic.AtomicInteger(0)

    // 【run#46】原生分组名真实 resId（懒解析自原生 SettingGroupPlugin 实例，X7 优先返回）
    @Volatile private var nativeGroupResId: Int? = null

    /** 【run#39】callSuper 不可用（abstract / 异常降级）时的安全值兜底。 */
    private fun defaultSuperValue(method: java.lang.reflect.Method): Any? =
        when (method.returnType) {
            java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> false
            java.lang.Integer.TYPE, java.lang.Integer::class.java, java.lang.Long.TYPE -> 0
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Character.TYPE -> ' '
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.String::class.java -> ""
            else -> null
        }

    private fun allocateString(value: String): Int {
        val id = dynamicResIdCounter--
        stringPool[id] = value
        return id
    }

    fun createItem(init: SettingItemSpec.() -> Unit): Class<*> {
        val spec = SettingItemSpec().apply(init)
        requireNotNull(spec.pageClass) { "${spec.title} does not have a page class" }
        val titleResId = allocateString(spec.title)
        val groupResId = spec.groupTitle?.let { allocateString(it) } ?: titleResId

        val targetBaseClass = if (spec.isSwitch) classBaseSettingSwitchItem else classBaseSettingItem

        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                mGetPageGroupItemClass -> spec.pageClass
                mGetLevel -> spec.level
                mOnClick -> {
                    if (spec.isSwitch) {
                        ProxyBuilder.callSuper(proxy, method, *args)
                    } else {
                        val activity = args[0] as Activity
                        spec.onClick?.invoke(activity) ?: ProxyBuilder.callSuper(proxy, method, *args)
                    }
                }

                mGetKey -> spec.key
                mGetSettingLocation -> {
                    classSettingLocation.createInstance(spec.pageClass, spec.parentClass)
                }

                // 【run#38 语义修正（全链反汇编定案，run#35 的"c8=行类型"是误读）：
                // 8.0.81 真实语义（地面真值 = SettingGroupPersonalInfo）：
                //   c8() = 标题 resId —— mf4/r.h 4c213e: title.setText(item.b8())，
                //           b8() = getContext().getString(c8())（te4/i.b8 575af4）。
                //           此前 8.0.81 特判返回 1 → getString(1) 拿不到 "WeKite 设置"。
                //   X7() = 分组名/红点 resId（Integer，PersonalInfo.X7 2f3194 读字段 p）。
                //   Y7() = 行类型（lf4/f.Y7 4ace8c 默认 return 1 → getItemConvert(1)=mf4/r）。
                //           run#35 以为行类型在 c8 是错的；Y7 由 else 分支的 callSuper 修复。
                //   Z7() = 分组 key 字符串（"SettingGroup_Main_XXX"），由 mGetKey 负责。
                // 恢复与上游一致：c8→titleResId、X7→groupResId，均走负数动态 resId +
                // getString hook 翻译，8.0.80 行为（"插件"分组 + 标题）原样还原。】

                // 版本化：8.0.81+ 走新槽位；旧版保持上游语义。
                // 【run#41：标题翻译链全程打点（v40 真机实证行渲染/点击全通、唯独标题空白；
                // v38 同 handler 有字 → 需要运行时数据看 c8/X7/getString 各环节实际值）】
                mGetNameResId -> {
                    titleGetLogProbe.incrementAndGet().let { n ->
                        if (n <= 3) WeLogger.d("WeChatSettingsManager", "probe c8() -> $titleResId (\"${spec.title}\")")
                    }
                    titleResId
                }
                mGetGroupNameResId -> {
                    // 【run#46：优先返回原生真实 resId，回退合成负数 id】
                    // 12-24 定案：微信后台 AOT/云配置编译把消费 X7 的 getString 调用内联，
                    // 方法级 getString hook 被整个绕过 —— 合成负数 id 落到真实 Resources
                    // 查询得空串，分组头「插件」空白。真实 resId（解析自原生
                    // SettingGroupPlugin 实例，见 nf4.g.d 钩子内 run#46 解析逻辑）
                    // 无论调用点是否被内联都能原生渲染；解析失败则回退合成 id（现状，无回归）。
                    val r = if (spec.groupTitle != null) (nativeGroupResId ?: groupResId) else null
                    groupGetLogProbe.incrementAndGet().let { n ->
                        if (n <= 3) WeLogger.d(
                            "WeChatSettingsManager",
                            "probe X7() -> $r (" + when {
                                nativeGroupResId != null -> "native"
                                r != null -> "synthetic"
                                else -> "null"
                            } + ")"
                        )
                    }
                    r
                }

                // 处理开关独有方法
                mGetSwitchState if spec.isSwitch -> {
                    spec.switchState?.invoke() ?: false
                }

                // 【run#45 终局修复：标题直接返回字面量（不再依赖 resId 翻译链）】
                // 12-24 设备复现"标题+分组头全空白"定案：c8()->-2000 正常、
                // b8() 被调用但 Context.getString 与 ResourceHelper.getString
                // 两个 hook 均零命中（miss 探针亦零输出）——微信两天内在设备上
                // 完成后台 AOT/云配置编译，b8() 内部的 getString 调用被内联进
                // 编译代码，方法级 hook 被整个绕过；未知负数 resId 落到真实
                // Resources 查询 → 空串/异常被上游吞 → 条目在、文字丢。
                // 修法：b8（te4/i.b8 = getContext().getString(c8())，标题 getter）
                // 在 handler 直接返回 spec.title 字面量。动态代理类是运行期新鲜
                // dex，永不被 AOT 内联，翻译链依赖归零。
                "b8" -> {
                    if (titleB8LogProbe.incrementAndGet() <= 3) {
                        WeLogger.d(TAG, "b8 literal -> \"${spec.title}\"")
                    }
                    spec.title
                }

                mGetSwitchProperty if spec.isSwitch -> {
                    val switchHandlerClass = method.returnType
                    createSwitchHandlerProxy(switchHandlerClass, spec)
                }

                else -> {
                    // 【run#38 终局修复："行不渲染"双重真因（全链反汇编 + v37 chain dump 实证）】
                    //
                    // ProxyBuilder 会把基类全部（含已有实现的）非 final 方法覆写成转发
                    // handler —— 此前 else 统一给"安全值"，等于把一批原生默认实现篡改：
                    //   o8()Z   te4/i 5759f8 默认 !(this instanceof FreezeFriend)=true
                    //           → 被 else 打成 false → ve4/e.onCreate 5b51f0 的
                    //             `if (item.o8()) list.add(...)` 把行直接过滤（第一死因）
                    //   Y7()I   lf4/f 4ace8c 默认 return 1（行类型 → mf4/r 转换器）
                    //           → 被 else 打成 0 → getItemConvert(0) "other type" 空
                    //             转换器（第二死因）
                    //   z8()Z   lf4/f —— false 会把行内容子 View 全部 setVisibility(GONE)
                    //   W7()Z   te4/i 默认 true（展示开关）
                    //
                    // 修法：未列入业务白名单的方法按"是否 abstract"分流：
                    //   - 非 abstract：callSuper 保留原生默认行为（o8/Y7/z8/W7 全部归位）
                    //   - abstract：维持 run#12 安全值兜底（不碰 super —— 构造期 abstract
                    //     String 方法 M8/N8 的 callSuper 会 AbstractMethodError）。
                    // 【run#42：删除 o8/Y7/z8 硬编码（v40 真机"标题空白"定案）】
                    // mf4/r.h 4c203e 反汇编：z8()==false 会走进子 View 循环，把
                    // 标题容器(0x7f0a5af2)的每个 child setVisibility(8=GONE) →
                    // 行渲染/点击全通但标题不可见（run#39 硬编码 z8->false 正是
                    // 撞上这条路径；v38 走 callSuper 拿原生 true，标题可见）。
                    // 分组头"插件"是另一行类型、不经该循环，故仍显示——与症状吻合。
                    // 修复：非 abstract 一律 callSuper（v38 已验证），硬编码全部移除。
                    run {
                        val probed = method.name in probedSuperMethods
                        val logged = probed && superCallLogProbe.add(method.name)
                        if (!java.lang.reflect.Modifier.isAbstract(method.modifiers)) {
                            try {
                                val r = ProxyBuilder.callSuper(proxy, method, *args)
                                if (logged) WeLogger.d(
                                    "WeChatSettingsManager",
                                    "probe super ${method.name}() -> $r"
                                )
                                r
                            } catch (t: Throwable) {
                                if (logged || probed) WeLogger.w(
                                    "WeChatSettingsManager",
                                    "probe super ${method.name}() threw ${t.javaClass.name}: ${t.message?.take(120)}"
                                )
                                defaultSuperValue(method)
                            }
                        } else {
                            defaultSuperValue(method)
                        }
                    }
                }
            }
        }

        val markerInterface = if (itemIndexCounter < markers.size) markers[itemIndexCounter++] else java.io.Serializable::class.java
        val proxyClass = createProxyBuilder(
            ParcelableFixer.hybridClassLoader,
            targetBaseClass,
            arrayOf("androidx.appcompat.app.AppCompatActivity".toClass()),
            handler,
            arrayOf(markerInterface)
        ).buildClass(handler)

        spec.childClass?.let { childClass ->
            val resolvedPage = spec.pageClass ?: proxyClass
            childClass.reflekt()
                .firstMethod { returnType = classSettingLocation }
                .hookBeforeDirectly {
                    result = classSettingLocation.createInstance(resolvedPage, proxyClass)
                }
        }

        registeredItems.add(ItemRegistration(spec, proxyClass))
        return proxyClass
    }

    private fun createSwitchHandlerProxy(switchHandlerClass: Class<*>, spec: SettingItemSpec): Any {
        val switchClassHandler = InvocationHandler { _, _, args ->
            spec.onSwitchChanged?.invoke(args[0] as Boolean)
        }

        return Proxy.newProxyInstance(switchHandlerClass.classLoader, arrayOf(switchHandlerClass), switchClassHandler)
    }

    @Suppress("UNCHECKED_CAST")
    fun install() {
        // 8.0.81 无条目问题定位（run#17 现场取证）：
        // provider 类 x84.h 含两个静态工厂 a()Map / c()Map（另超类 w84/a 也有方法面）。
        // 旧实现 firstMethod() 无判据，hook 到哪个全凭声明序（a 在前）。
        // logcat 实测：整轮设置页打开期间 provider 钩子一次都未触发 —— 要么页面
        // 调的是 c() 而非 a()，要么两个都不是。修法：把 provider 声明的全部
        // 静态 Map 工厂都挂上，并在钩子首行打 D 级 log（区分“未调”与“调了但
        // early-return”）。任何一个被调用都会追加我们的条目。
        val providerReflect = classSettingItemClassesProvider.reflekt()
        val providerHookCandidates = providerReflect.methods {
            parameters()          // 无参静态工厂
            returnType = java.util.Map::class.java
            superclass()           // 连父类声明也纳入候选
        }
        for (method in providerHookCandidates) {
            method.hookAfterDirectly {
                WeLogger.d("WeChatSettingsManager", "provider hook fired: ${method.name}() -> ${result?.javaClass?.simpleName}")
                val originalMap = result as? Map<Any, Any> ?: return@hookAfterDirectly
                // ── 8.0.81 探针 v2 实测（run#19 现场定格，四层雷最后一格）：
                // x84.h.c() = SingletonMap { "Repairer_Setting" -> Collection(158) }
                //   · key 是 String（修理器名），不是页类 —— 我们以 SettingGroupMain class 作 key
                //     塞进去的条目对页面永远不可见（页面只取 String key 的集合渲染）。
                //   · 修法（零猜测、按结构对号）：把 our proxyClass 直接并入"Repairer_Setting"
                //     对应的现有集合 —— 与 158 个原生条目同容器，渲染必然带上我们。
                //   · parent/child 锚（HeaderSearch/PersonalInfo）继续由 childClass hook 承担排序。
                val mutMap = originalMap.toMutableMap()

                val firstCollectionEntry = originalMap.entries.firstOrNull { entry ->
                    (entry.value as? Collection<*>)?.isNotEmpty() == true
                }
                val targetKey = firstCollectionEntry?.key
                if (targetKey == null) {
                    WeLogger.w("WeChatSettingsManager", "no collection-valued entry in provider map; skip merge")
                    return@hookAfterDirectly
                }

                val existing = (originalMap[targetKey] as? Collection<Any>) ?: emptyList()
                val merged = LinkedHashSet(existing)
                for (item in registeredItems) merged.add(item.proxyClass)
                mutMap[targetKey] = merged

                WeLogger.d(
                    "WeChatSettingsManager",
                    "merged into key \"$targetKey\": collection grew ${existing.size} -> ${merged.size}"
                )
                result = mutMap
            }
        }

        // 【run#23 终局修复：设置页装载不走 c()/a()】
        // nf4.g.b(AppCompatActivity)HashMap 反汇编（classes.dex, 0x4dec90）逐指令实证：
        //   new x84.h() → w84/a.d("Repairer_Setting") → Set<Class> → 对每个类
        //   constructors[0].newInstance(activity) → if instanceOf te4/i →
        //   map.put(inst.Z7(), inst) —— 组件以自身 Z7() 作 map key 装载。
        // 上两轮 hook 的 c() 是另一个消费方（探针 fire 但条目不显示的真因）。
        // 真靶心：w84/a.d(String)。在 d("Repairer_Setting") 返回的 Set 上并入
        // 我们的 proxyClass —— b() 会照常 newInstance（我们的构造器是
        // (AppCompatActivity)，与 constructors[0] 匹配），Z7() 由 handler
        // 白名单返回 "WeKite 设置"（run#22 已接），条目即进入渲染 map。
        val dCandidate = classSettingItemClassesProvider.reflekt().firstMethodOrNull {
            name = "d"
            parameters(java.lang.String::class.java)
            returnType = java.util.Set::class.java
            superclass()
        }
        if (dCandidate != null) {
            dCandidate.self.hookAfterDirectly {
                val key = args.getOrNull(0) as? String
                if (key != "Repairer_Setting") return@hookAfterDirectly
                val origSet = result as? Set<*> ?: return@hookAfterDirectly
                val merged = LinkedHashSet<Any>(origSet.size + registeredItems.size)
                for (e in origSet) merged.add(e ?: continue)
                for (item in registeredItems) merged.add(item.proxyClass)
                result = merged
                WeLogger.d("WeChatSettingsManager", "d(RRepairer_Setting) merged ${origSet.size} -> ${merged.size}")
            }
        } else {
            WeLogger.w("WeChatSettingsManager", "w84/a.d(String) not found via reflekt; settings entry will miss")
        }

        // 【run#31 主列表数据源直注（nf4/g.d 反汇编 4de998 全文实证，终版方案）】
        // BaseSettingPrefUI.onCreate 003d：stateCenter.W3(kf4/e(nf4.g.d(this.e, allComponents)))
        //   —— 主列表数据源 = nf4.g.d(root, list) 的遍历结果：
        //   for inst in list: if (inst.a8().a == root.getClass()) map.put(loc.b, inst)
        // 判据=条目 a8().a（SettingLocation.pageClass）== root 类。
        // 我们的 proxy a8() 返回 createInstance(SettingGroupMain, HeaderSearch) → 判据本应通过，
        // 但 onCreate 里收集 allComponents 的循环（0012-0032）跑在 MVVM initializeUIC 之前
        // —— uiComponents 集合当时还没有我们 proxyClass → 我们实例根本不在 list 里。
        // 修法：hook nf4.g.d 本体（同类的 c() hook 已被 15:52 探针证实 fire），
        // BEFORE 阶段把我们的 proxy 实例塞进 args[1]（list）—— 遍历与 map.put 全部
        // 由微信原生代码完成（a8 判据按我们的 te4/u 自动通过）。
        runCatching {
            val dMethod = "nf4.g".toClass().reflekt()
                .firstMethod {
                    name = "d"
                    parameterCount = 2
                }.self
            dMethod.hookBeforeDirectly {
                val root = args.getOrNull(0) ?: return@hookBeforeDirectly
                val list = args.getOrNull(1) as? MutableList<Any?> ?: return@hookBeforeDirectly
                // 只在 root 是 SettingGroupMain（主设置页）时注入
                if (root.javaClass.name != "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupMain") return@hookBeforeDirectly
                val activity = lastSettingsActivity.get()
                for (item in registeredItems) {
                    val alreadyThere = list.any { it != null && it.javaClass == item.proxyClass }
                    if (alreadyThere) continue
                    if (activity == null) {
                        WeLogger.w("WeChatSettingsManager", "nf4.g.d: no cached activity for proxy ctor")
                        return@hookBeforeDirectly
                    }
                    val ctor = item.proxyClass.constructors.first()
                    val inst = runCatching { ctor.newInstance(activity) }.getOrNull() ?: continue
                    list.add(inst)
                    WeLogger.d("WeChatSettingsManager", "nf4.g.d list armed: +\"${item.spec.title}\" size=${list.size}")
                }

                // 【run#46：懒解析原生「插件」分组名真实 resId（AOT 内联终局修复之一）】
                // 组件全列表此刻就绪（chain dump 实证含原生 SettingGroupPlugin 实例）：
                // 找到该实例 → 反射调其 X7() 拿真实 resId → 用 lastSettingsActivity 的
                // getString 验证文本与 spec.groupTitle 一致才缓存。X7 分支优先返回它，
                // 真实 id 无论调用点是否被 AOT 内联都能原生渲染；解析失败/文本不符
                // → 回退合成负数 id（维持现状，无回归）。
                if (nativeGroupResId == null) {
                    runCatching {
                        val groupTitle = registeredItems.firstNotNullOfOrNull { it.spec.groupTitle }
                        if (groupTitle == null) return@runCatching
                        val pluginInst = list.firstOrNull { e ->
                            e != null && e !is Class<*> &&
                                    e.javaClass.simpleName.let { it == "SettingGroupPlugin" || it.endsWith("Plugin") }
                        } ?: run {
                            WeLogger.w("WeChatSettingsManager", "run#46: no native Plugin item in component list")
                            return@runCatching
                        }
                        val x7Method = pluginInst.javaClass.methods.firstOrNull {
                            it.name == mGetGroupNameResId && it.parameterCount == 0
                        } ?: run {
                            WeLogger.w("WeChatSettingsManager", "run#46: native X7 method not found")
                            return@runCatching
                        }
                        val rawResId = (runCatching { x7Method.invoke(pluginInst) }.getOrNull() as? Number)?.toInt()
                        if (rawResId == null) {
                            WeLogger.w("WeChatSettingsManager", "run#46: native X7 returned null")
                            return@runCatching
                        }
                        val verifyText = runCatching { lastSettingsActivity.get()?.getString(rawResId) }.getOrNull()
                        if (verifyText == groupTitle) {
                            nativeGroupResId = rawResId
                            WeLogger.d("WeChatSettingsManager", "run#46: native group resId resolved=0x${Integer.toHexString(rawResId)} text=\"$verifyText\"")
                        } else {
                            WeLogger.w("WeChatSettingsManager", "run#46: native X7 text mismatch \"$verifyText\" != \"$groupTitle\"; keep synthetic")
                        }
                    }.onFailure {
                        WeLogger.w("WeChatSettingsManager", "run#46 resolve failed: ${it.message?.take(120)}")
                    }
                }
                // 【run#37 运行时 map 终态探针（链式组装前快照）】
                // dump 入参 list 里每个 te4/i 的 (a8().a 简名, a8().b 简名)——
                // 对照 nf4.g.d 组装规则，判 map[Bottom] 槽真实占用者、以及链上断点位置。
                runCatching {
                    val sb = StringBuilder()
                    for (e in list) {
                        val ei = e ?: continue
                        val a8 = runCatching { ei.javaClass.methods.first { it.name == "a8" }.invoke(ei) }.getOrNull()
                        if (a8 == null) { sb.append("[no-a8:${ei.javaClass.simpleName}] "); continue }
                        val fa = runCatching { a8.javaClass.getDeclaredField("a").apply { isAccessible = true }.get(a8) }.getOrNull()
                        val fb = runCatching { a8.javaClass.getDeclaredField("b").apply { isAccessible = true }.get(a8) }.getOrNull()
                        sb.append("[${ei.javaClass.simpleName} a=${(fa as? Class<*>)?.simpleName} b=${(fb as? Class<*>)?.simpleName}] ")
                    }
                    WeLogger.d("WeChatSettingsManager", "chain dump: $sb")
                }.onFailure { WeLogger.w("WeChatSettingsManager", "chain dump failed: ${it.message}") }
            }
        }.onFailure { WeLogger.e("WeChatSettingsManager", "nf4.g.d hook failed", it) }
        runCatching {
            val loaderMethod = "nf4.g".toClass().reflekt()
                .firstMethod {
                    name = "c"
                    parameterCount = 2
                }.self
            loaderMethod.hookAfterDirectly {
                // run#26 全 trace 探针：先无条件打 fire 日志（不筛 key），
                // 把 key/children 尺寸/是否命中注入每一步都暴露出来。
                val key = args.getOrNull(0) as? String
                WeLogger.d("WeChatSettingsManager", "nf4.g.c fired: key=$key")
                if (key != "SettingGroup_Main") return@hookAfterDirectly
                val node = result ?: run {
                    WeLogger.w("WeChatSettingsManager", "nf4.g.c(SettingGroup_Main) returned null node")
                    return@hookAfterDirectly
                }
                val childrenField = runCatching {
                    node.javaClass.getDeclaredField("e").apply { isAccessible = true }
                }.getOrNull() ?: run {
                    WeLogger.w("WeChatSettingsManager", "eg6/l has no field 'e': ${node.javaClass.declaredFields.joinToString { it.name }}")
                    return@hookAfterDirectly
                }
                val children = childrenField.get(node) as? MutableList<Any?> ?: run {
                    WeLogger.w("WeChatSettingsManager", "children field 'e' is not MutableList: ${childrenField.get(node)?.javaClass}")
                    return@hookAfterDirectly
                }
                val activity = args.getOrNull(1) ?: run {
                    WeLogger.w("WeChatSettingsManager", "nf4.g.c args[1] is null")
                    return@hookAfterDirectly
                }
                for (item in registeredItems) {
                    val ctor = item.proxyClass.constructors.first()
                    WeLogger.d("WeChatSettingsManager", "instantiating proxy for \"${item.spec.title}\"")
                    val inst = runCatching { ctor.newInstance(activity) }
                        .onFailure { WeLogger.w("WeChatSettingsManager", "proxy ctor failed", it as? Exception ?: RuntimeException(it)) }
                        .getOrNull() ?: continue
                    children.add(0, inst)
                    WeLogger.d(
                        "WeChatSettingsManager",
                        "settings tree injected: \"${item.spec.title}\" children=${children.size} key=$key"
                    )
                }
            }
        }.onFailure {
            WeLogger.e("WeChatSettingsManager", "nf4.g.c hook failed", it)
        }

        classBaseSettingPrefUI.reflekt()
            .firstMethod { name = "superImportUIComponents" }
            .hookAfterDirectly {
                val currentUi = thisObject!!
                if (!isSupportedSettingsUi(currentUi)) return@hookAfterDirectly

                // 【run#34 回滚 run#33 实例注入（真机 CCE 实证：initializeUIC:219 对集合元素
                // check-cast Class 后 newInstance —— 集合在此阶段装的是 Class，上游 add
                // proxyClass 本就是正确姿势；实例由 initializeUIC 自己创建。加实例反而炸强转）】
                @Suppress("UNCHECKED_CAST")
                val layoutComponentSet = args[0] as? HashSet<Any?> ?: return@hookAfterDirectly

                for (item in registeredItems) {
                    layoutComponentSet.add(item.proxyClass)
                }

                // 【run#27 Java 层直取组件树（nf4.g.c / w84.a.d native hook 不 fire 的绕行终案）】
                // superImportUIComponents 反汇编（2f167c）实证：函数最后
                //   iput-object v4, v3, LBaseSettingPrefUI;.e:Lte4/i
                // —— 组件树 root 直接存在 Activity 实例的字段 e 上。
                // 这个 after-hook 已被探针三连（12:10:59 c() 三行）证实是活链路。
                // 在此直接读取 this.e 组件树，往 children（eg6/l.e 字段）头插我们的 proxy 实例：
                // children 是渲染/UI集合共同数据源（2f1706 遍历处），条目必然显示。
                // Z7()="WeKite 设置" 分组名、p8 点击开面板 均由 handler 白名单提供。
                runCatching {
                    // run#27b：'e' 声明在 BaseSettingPrefUI（父类），MainSettingsUI 子类
                    // getDeclaredField 拿不到 —— 沿继承链向上搜；'e' 在不同层级里还有
                    // 同名歧义（组件树 root vs 其它），按类型 te4/i 判别（反汇编 2f172a：
                    // .e 字段类型 Lte4/i）。用 reflekt firstField{type} 免手工遍历。
                    val ctxActivity = currentUi as? android.app.Activity ?: return@runCatching
                    val treeRoot = runCatching {
                        currentUi.reflekt().firstField { type = Class.forName("te4.i"); superclass() }.get()
                    }.getOrNull() ?: run {
                        WeLogger.w("WeChatSettingsManager", "no te4/i field on ui chain: ${currentUi.javaClass.declaredFields.joinToString(limit = 8) { "${it.name}:${it.type.simpleName}" }}")
                        return@runCatching
                    }
                    val childrenField = runCatching {
                        treeRoot.javaClass.getDeclaredField("e").apply { isAccessible = true }
                    }.getOrNull() ?: run {
                        WeLogger.w("WeChatSettingsManager", "tree node has no 'e': ${treeRoot.javaClass.declaredFields.joinToString(limit = 8) { "${it.name}:${it.type.simpleName}" }}")
                        return@runCatching
                    }
                    val children = childrenField.get(treeRoot) as? MutableList<Any?> ?: run {
                        WeLogger.w("WeChatSettingsManager", "children not MutableList: ${childrenField.get(treeRoot)?.javaClass}")
                        return@runCatching
                    }
                    for (item in registeredItems) {
                        val ctor = item.proxyClass.constructors.first()
                        val inst = runCatching { ctor.newInstance(ctxActivity) }.getOrNull() ?: continue
                        children.add(0, inst)
                        WeLogger.d("WeChatSettingsManager", "tree head-injected \"${item.spec.title}\" via ui te4/i; children=${children.size}")
                    }
                }.onFailure { WeLogger.e("WeChatSettingsManager", "ui tree field inject failed", it) }

                // 【run#30 行可见性白名单手术（te4/g.p 反汇编 575424-57546c 终局实证）】
                // 行构建漏斗最后一级：te4.g.p 中
                //   if (activity.g != null && !g.contains(item.Z7()) && g.isNotEmpty())
                //     → g.remove(item.Z7()) + itemView.post(重排)   ← 条目从列表被删除
                // BaseSettingPrefUI.g 是"行可见名单"。我们的 Z7="WeKite 设置" 不在 g →
                // 条目虽然进了 children(22) 但在行绑定时被 remove 丢弃——这就是
                // children=22 屏 11 行的最终真相。修法：把每个注册条目的 Z7 名
                //（= spec.title）add 进 g 白名单；若 g 为空则先填我们的（空表语义=
                // 不过滤，只加不减，不破坏原生行为）。
                // 【run#30b 修正：g 字段必须从 BaseSettingPrefUI 声明处精确取】
                // 真机探针（15:26）实证：沿继承链 first-match 拿到的 g 是 MainSettingsUI
                // 侧的同名混淆字段（值 null）；真正被 onCreate(2f146e) 写入的
                // BaseSettingPrefUI.g 是可见名单。superImportUIComponents 跑在
                // onCreate 之后，g 必已非空 —— 修为按声明类直接取字段。
                runCatching {
                    val prefUIClass = classBaseSettingPrefUI
                    val gListField = runCatching {
                        prefUIClass.getDeclaredField("g").apply { isAccessible = true }
                    }.getOrNull() ?: run {
                        WeLogger.w("WeChatSettingsManager", "BaseSettingPrefUI.g missing")
                        return@runCatching
                    }
                    val gList = gListField.get(currentUi) as? MutableList<Any?> ?: run {
                        WeLogger.w("WeChatSettingsManager", "prefUI.g not MutableList: ${gListField.get(currentUi)}")
                        return@runCatching
                    }
                    for (item in registeredItems) {
                        val z7Name = item.spec.title
                        if (!gList.contains(z7Name)) gList.add(z7Name)
                    }
                    WeLogger.d("WeChatSettingsManager", "visible-list armed: size=${gList.size} head=${gList.take(3)}")
                }.onFailure { WeLogger.e("WeChatSettingsManager", "visible-list surg failed", it) }

                onSettingsUiEntered(currentUi)
            }

        classBaseSettingUI.reflekt()
            .firstMethod { name = "onDestroy" }
            .hookAfterDirectly {
                val currentUi = thisObject!!
                if (!isSupportedSettingsUi(currentUi)) return@hookAfterDirectly

                onSettingsUiDestroyed(currentUi)
            }

        // 【run#34 决定性诊断：BaseSettingPrefUI.onCreate 完成后 dump uiComponents 集合终态】
        // initializeUIC(219) 对集合元素 check-cast Class → newInstance → 实例回填集合。
        // 我们的 proxyClass 由 superImportUIComponents 钩子 add 进集合（上游原版行为）。
        // onCreate 收集循环（0012-0032）从集合抽 te4/i 实例 → nf4.g.d(root,list) → 前台表。
        // 此 dump 回答唯一未验证假设：框架是否把我们的 Class 实例化成功：
        //   ourInst=true  → 实例已进集合，后续链路（a8 判据/转换器）应全部通过
        //   ourClass=true, ourInst=false → 实例化被静默跳过（catch 吞了异常）→ 修实例化路径
        //   两者皆 false → 集合被清/被换 → 追 initializeUIC 的集合管理
        runCatching {
            classBaseSettingPrefUI.reflekt()
                .firstMethod { name = "onCreate"; parameterCount = 1 }
                .self.hookAfterDirectly {
                    val ui = thisObject ?: return@hookAfterDirectly
                    if (!isSupportedSettingsUi(ui)) return@hookAfterDirectly
                    runCatching {
                        val getUic = ui.javaClass.methods.first { it.name == "getUiComponents" }
                        val set = getUic.invoke(ui) as? HashSet<*> ?: return@runCatching
                        val ourProxyClass = registeredItems.firstOrNull()?.proxyClass
                        var ourClass = false
                        var ourInst = false
                        var classCount = 0
                        var instCount = 0
                        for (e in set) {
                            when {
                                e is Class<*> -> { classCount++; if (e == ourProxyClass) ourClass = true }
                                e != null -> { instCount++; if (e.javaClass == ourProxyClass) ourInst = true }
                            }
                        }
                        WeLogger.d(
                            "WeChatSettingsManager",
                            "set dump: size=${set.size} classes=$classCount insts=$instCount ourClass=$ourClass ourInst=$ourInst"
                        )
                    }.onFailure { WeLogger.e("WeChatSettingsManager", "set dump failed", it) }
                }
        }.onFailure { WeLogger.e("WeChatSettingsManager", "onCreate dump hook failed", it) }
    }

    private fun isSupportedSettingsUi(ui: Any): Boolean {
        val name = ui.javaClass.name
        return name.endsWith("MainSettingsUI") || name.endsWith("CommonSettingsUI")
    }

    /** run#30：沿继承链向上查找声明字段（g/f 等‘e’都声明在父类 BaseSettingPrefUI 上）。 */
    private fun currentUijavaClassField(ui: Any, fieldName: String): java.lang.reflect.Field? {
        var c: Class<*>? = ui.javaClass
        while (c != null) {
            runCatching { c.getDeclaredField(fieldName) }.getOrNull()?.let {
                it.isAccessible = true
                return it
            }
            c = c.superclass
        }
        return null
    }

    // 进入设置页时**幂等**确保 getString Hook 在位，而不依赖 activeSettingsUis 的数量。
    // 该集合是弱引用集(GC 决定清理时机)，且进入/销毁分别挂在 BaseSettingPrefUI / BaseSettingUI 上，
    // 只触发一边就会漂移成「集合非空但 Hook 已拆」——此时假 resId 取不到字符串，
    // 表现为设置项还在、点击正常、唯独标题空白(须重装微信才恢复)。集合只用于决定何时拆钩。
    private fun onSettingsUiEntered(ui: Any) {
        synchronized(settingsUiLock) {
            activeSettingsUis.add(ui)
            // run#31：缓存 activity 供 nf4.g.d 的 before-hook 构造 proxy 实例
            if (ui is android.app.Activity) lastSettingsActivity.set(ui)

            if (contextGetStringUnhook != null && resourcesGetStringUnhook != null) return

            WeLogger.d(
                TAG, "installing getString hooks (activeUis=${activeSettingsUis.size}, " +
                        "ctx=${contextGetStringUnhook != null}, res=${resourcesGetStringUnhook != null})"
            )

            if (contextGetStringUnhook == null) {
                contextGetStringUnhook = Context::class.reflekt()
                    .firstMethod { name = "getString"; parameters(Int::class) }
                    .hookBeforeDirectly {
                        val id = args[0] as Int
                        val hit = stringPool[id]
                        // 【run#43 诊断：12-24 设备环境复现“标题/分组全空白”（c8/X7 探针正常、
                        // b8 返回空、hit 零命中）——区分“hook 未被调”还是“pool 未命中”：
                        // 对负数动态 id（-3000..-2000）打 miss 日志，含池快照与实例指纹】
                        if (id in -3000..-2000) {
                            val n = strMissLogProbe.incrementAndGet()
                            if (n <= 8) WeLogger.d(
                                "WeChatSettingsManager",
                                "probe ctx.getString id=$id hit=${hit != null} pool=${stringPool.keys} mgr@${Integer.toHexString(System.identityHashCode(this@WeChatSettingsManager))}"
                            )
                        }
                        if (hit != null) {
                            strHitLogProbe.incrementAndGet().let { n ->
                                if (n <= 5) WeLogger.d(
                                    "WeChatSettingsManager",
                                    "probe ctx.getString hit id=${args[0]} -> \"$hit\""
                                )
                            }
                            result = hit
                        }
                    }
            }

            if (resourcesGetStringUnhook == null) {
                resourcesGetStringUnhook = methodResourceHelperGetStringById.hookBeforeDirectly {
                    val hit = stringPool[args[1] as Int]
                    if (hit != null) {
                        strHitLogProbe.incrementAndGet().let { n ->
                            if (n <= 5) WeLogger.d(
                                "WeChatSettingsManager",
                                "probe resHelper.getString hit id=${args[1]} -> \"$hit\""
                            )
                        }
                        result = hit
                    }
                }
            }
        }
    }

    // 最后一个设置页销毁时才解钩
    private fun onSettingsUiDestroyed(ui: Any) {
        synchronized(settingsUiLock) {
            activeSettingsUis.remove(ui)
            if (activeSettingsUis.isNotEmpty()) return

            WeLogger.d(TAG, "last settings ui destroyed, uninstalling getString hooks")
            contextGetStringUnhook?.unhook(); contextGetStringUnhook = null
            resourcesGetStringUnhook?.unhook(); resourcesGetStringUnhook = null
        }
    }

    private companion object {
        const val TAG = "WeChatSettingsManager"
    }
}
