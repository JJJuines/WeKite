package com.github.wekite.features.api.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.tencent.mm.plugin.setting.ui.setting.SettingsUI
import com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingPrefUI
import com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingUI
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingAdditionHeaderSearch
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupAccountInfo
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupMain
import com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupPersonalInfo
import com.tencent.mm.pluginsdk.ui.chat.ChatFooter
import com.tencent.mm.ui.LauncherUI
import com.tencent.mm.ui.base.preference.IconPreference
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.isBuiltin
import dev.ujhhgtg.reflekt.utils.toClassOrNull
import com.github.wekite.BuildConfig
import com.github.wekite.activity.settings.SettingsActivity
import com.github.wekite.constants.PackageNames
import com.github.wekite.constants.WeChatVersions
import com.github.wekite.dexkit.abc.IResolveDex
import com.github.wekite.dexkit.dsl.dexClass
import com.github.wekite.dexkit.dsl.dexMethod
import com.github.wekite.features.core.ApiFeature
import com.github.wekite.features.core.Feature
import com.github.wekite.utils.HostInfo
import com.github.wekite.utils.WeLogger
import com.github.wekite.utils.reflection.bool
import com.github.wekite.utils.reflection.int
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import java.lang.reflect.Modifier

@Feature(name = "设置模块入口", categories = ["API"])
object WeSettingsInjector : ApiFeature(), IResolveDex, WeChatInputBarApi.IInputBarListener {

    private val methodSetKey by dexMethod()
    private val methodSetTitle by dexMethod()
    private val methodGetKey by dexMethod()
    private val methodAddPref by dexMethod()

    // modern method
    private val classSettingItemClassesProvider by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings("Repairer_Setting")

            superClass {
                usingEqStrings("type")
            }
        }
    }
    private val classBaseSettingItem by dexClass(allowFailure = true) {
        // 8.0.81 五轮迭代终版（每轮真机数据均留档，换版照抄方法论）：
        //  R1 零命中：newtips.model 接口包在 8.0.81 全池不存在；
        //  R2 6 类多中（裹挟 finder 视频号组件）：结构锚太宽；
        //  R3 11 类多中（全 setting_new.settings 包内）：多中本身不是错——见 R4/R5；
        //  R4（run#9 instrumentation 日志实锤）：任何具体 SettingGroupXxx 都是
        //     PUBLIC FINAL（0x0011）——ProxyBuilder 继承 final 类生成 _Proxy 时
        //     VerifyError "Superclass ... is declared final"，createItem 段炸。
        //     结论：具体条目类全部不可继承，唯一可用父类在这族的抽象基座里。
        //  R5（本报告）：superClass==lf4/f 圈中 lf4.a 与 lf4.e 两个抽象基座（dexdump 验证
        //     lf4/e 同为 0x0401 PUBLIC ABSTRACT、超类 lf4/f、同构造签名）——仍差最后一刀。
        //  区分钥匙（dexdump 措辞）：lf4/a 有两个 abstract-String 方法（M8/N8），
        //     lf4/e 一个都没有（方法表只有 onDestroy/onResume/p8/clone）。
        //     用 addMethod{ returnType=String, modifiers=ABSTRACT } 即唯一锁定 lf4/a。
        //  注：R4 证明具体子类全 final，R5 证明锚已到基座层，本刀切完即唯一：
        //     superClass lf4/f + <init>(AppCompatActivity) + abstract-String 方法。
        //  兜底：allowFailure，0 命中置 placeholder，injectModern 被 runCatching 吞掉打堆栈。
        matcher {
            superClass {
                className("lf4.f")
            }

            addMethod {
                name = "<init>"
                paramTypes("androidx.appcompat.app.AppCompatActivity")
            }

            // lf4/a 区别于 lf4/e 的唯一方法面差别：两个 abstract String 查询方法（M8/N8）
            addMethod {
                returnType = "java.lang.String"
                modifiers = Modifier.ABSTRACT
            }
        }
    }
    private val classBaseSettingSwitchItem by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings("activity", "context", "itemView", "1", "0")

            addMethod {
                returnType = "int"
                usingNumbers(2)
            }

            addMethod {
                name = "<init>"
                paramTypes("androidx.appcompat.app.AppCompatActivity")
                usingNumbers(1)
            }

            superClass {
                usingEqStrings("activity")
            }
        }
    }
    private val classSettingLocation by dexClass(allowFailure = true) {
        matcher {
            usingEqStrings("SettingLocation(parentGroup=", ", frontItem=")
        }
    }
    private val methodSettingGroupAccountInfoGetStringId by dexMethod(allowFailure = true) {
        matcher {
            declaredClass = "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupAccountInfo"
            usingEqStrings("SettingGroup_Main_AccountInfo")
            returnType = "java.lang.String"
        }
    }
    private val methodSettingGroupAccountInfoReturns1 by dexMethod(allowFailure = true) {
        matcher {
            declaredClass = "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupAccountInfo"
            usingNumbers(1)
            returnType = "int"
        }
    }
    private val methodSettingGroupPersonalInfoGetGroupNameResId by dexMethod(allowFailure = true) {
        matcher {
            declaredClass = "com.tencent.mm.plugin.setting.ui.setting_new.settings.SettingGroupPersonalInfo"
            returnType = "java.lang.Integer"
        }
    }
    private val methodResourceHelperGetStringById by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("MicroMsg.ResourceHelper", "get string, resId %d, but context is null")
        }
    }
//    private val methodPluginHelperLaunchIntent by dexMethod(allowFailure = true) {
//        matcher {
//            usingEqStrings("MicroMsg.PluginHelper", "start activity, need try load plugin[%B], entry:%s", "start activity error, context is null")
//        }
//    }
//    // FIXME: using multipleIndex here, might find the wrong class
//    private val classIntentAction by dexClass(allowFailure = true, allowMultiple = true, multipleIndex = 1) {
//        searchPackages("com.tencent.mm.plugin.setting.ui.setting_new.uic")
//        matcher {
//            addMethod {
//                name = "<init>"
//                usingEqStrings("activity")
//            }
//
//            addMethod {
//                name = "onCreate"
//            }
//
//            addMethod {
//                name = "onDestroy"
//            }
//
//            addMethod {
//                name = "onResume"
//            }
//
//            superClass {
//                superClass {
//                    className = "com.tencent.mm.ui.component.UIComponent"
//                }
//            }
//        }
//    }

    private const val TAG = "WeSettingsInjector"

    private const val PREFS_KEY = "wekite_settings_entry"
    private const val PREFS_TITLE = "${BuildConfig.TAG} 设置"
    private const val PREFERENCE_CLASS_NAME = "com.tencent.mm.ui.base.preference.Preference"

    @SuppressLint("NonUniqueDexKitData")
    override fun resolveDex(dexKit: DexKitBridge) {
        val prefClass = dexKit.findClass {
            matcher { className = PREFERENCE_CLASS_NAME }
        }.single()

        methodSetKey.find(dexKit, allowMultiple = true) {
            searchPackages("com.tencent.mm.ui.base.preference")
            matcher {
                declaredClass = PREFERENCE_CLASS_NAME
                returnType = "void"
                paramTypes("java.lang.String")
                usingStrings("Preference")
            }
        }

        val setTitleCandidates = prefClass.findMethod {
            matcher {
                returnType = "void"
                paramTypes("java.lang.CharSequence")
            }
        }
        if (setTitleCandidates.isNotEmpty()) {
            methodSetTitle.setDescriptor(setTitleCandidates.last())
        }

        val getKeyCandidates = prefClass.findMethod {
            matcher {
                paramCount = 0
                returnType = "java.lang.String"
            }
        }

        val targetGetKey = getKeyCandidates.firstOrNull { it.name != "toString" }

        if (targetGetKey != null) {
            methodGetKey.setDescriptor(targetGetKey)
        }

        val adapterClass = dexKit.findClass {
            searchPackages("com.tencent.mm.ui.base.preference")
            matcher {
                superClass = "android.widget.BaseAdapter"
                methods {
                    add {
                        modifiers = Modifier.PUBLIC
                        name = "getView"
                        paramCount = 3
                    }
                    add {
                        name = "<init>"
                        paramCount = 3
                    }
                }
            }
        }.singleOrNull()

        if (adapterClass != null) {
            methodAddPref.find(dexKit, allowMultiple = true) {
                searchPackages("com.tencent.mm.ui.base.preference")
                matcher {
                    declaredClass = adapterClass.name
                    paramTypes(PREFERENCE_CLASS_NAME, "int")
                    returnType = "void"
                }
            }
        }
    }

    override fun onEnable() {
        runCatching {
            hookLauncherUi()
        }.onFailure { WeLogger.w(TAG, "failed to hook LauncherUI", it) }

        WeChatInputBarApi.addListener(this)

        runCatching {
            injectLegacy()
        }.onFailure { WeLogger.w(TAG, "failed to inject into legacy settings", it) }

        runCatching {
            injectModern()
        }.onFailure {
            // 8.0.81 排故链：仅 warn 无法区分断在 onEnable 后段哪一步
            //（resolveMethodNames / WeChatSettingsManager / createItem(ProxyBuilder)
            // / install）。带堆栈落盘，下一轮真机日志直接定位。
            WeLogger.e(TAG, "failed to inject into modern settings", it)
        }
    }

    override fun onDisable() {
        WeChatInputBarApi.removeListener(this)
    }

    override fun onTextChanged(chatFooter: ChatFooter, text: String) {
        if (!text.equals("#wekite", ignoreCase = true)) return
        chatFooter.lastText = ""
        openSettingsDialog(chatFooter.context)
    }

    private fun injectLegacy() {
        val clsSettingsUi = "${PackageNames.WECHAT}.plugin.setting.ui.setting.SettingsUI"
            .toClassOrNull() ?: run {
            WeLogger.w(TAG, "legacy settings class not found, skipping")
            return
        }

        clsSettingsUi.reflekt().firstMethod {
            name = "initView"
            parameterCount = 0
        }.hookAfter {
            val context = thisObject as SettingsUI

            try {
                val prefInstance = IconPreference(context)

                methodSetKey.method.invoke(prefInstance, PREFS_KEY)
                methodSetTitle.method.invoke(prefInstance, PREFS_TITLE)

                val prefScreen = context.reflekt().invokeMethod("getPreferenceScreen", superclass = true)

                methodAddPref.method.invoke(prefScreen, prefInstance, 0)

            } catch (e: Throwable) {
                WeLogger.e(TAG, "failed to insert pref item", e)
            }
        }

        clsSettingsUi.reflekt().firstMethod { name = "onPreferenceTreeClick" }
            .hookBefore {
                if (args.size < 2) return@hookBefore
                val preference = args[1] ?: return@hookBefore

                val key = methodGetKey.method.invoke(preference) as? String

                if (PREFS_KEY == key) {
                    val activity = thisObject as Activity

                    openSettingsDialog(activity)

                    result = true
                }
            }
    }

    private lateinit var mGetPageGroupItemClass: String
    private lateinit var mGetLevel: String
    private lateinit var mOnClick: String
    private lateinit var mGetKey: String
    private lateinit var mGetSettingLocation: String
    private lateinit var mGetNameResId: String
    private lateinit var mGetGroupNameResId: String
    private lateinit var mGetSwitchState: String
    private lateinit var mGetSwitchProperty: String

    private fun resolveMethodNames() {
        if (::mGetPageGroupItemClass.isInitialized) return

        // this is only used for resolving method names, so we'll hard-code SettingGroupAccountInfo
        SettingGroupAccountInfo::class.java.declaredMethods.run {
            mGetPageGroupItemClass = first { m -> m.returnType == Class::class.java }.name
            mGetLevel = methodSettingGroupAccountInfoReturns1.method.name
            mOnClick = first { m -> m.parameterCount == 3 }.name
            mGetKey = methodSettingGroupAccountInfoGetStringId.method.name
            mGetSettingLocation =
                last { m -> m.returnType == classSettingLocation.clazz }.name
            mGetNameResId =
                last { m ->
                    m.returnType == int &&
                            m.name != methodSettingGroupAccountInfoReturns1.method.name
                }.name
            mGetGroupNameResId = methodSettingGroupPersonalInfoGetGroupNameResId.method.name
            mGetSwitchState = classBaseSettingSwitchItem.reflekt().firstMethod {
                modifiers(Modifier.ABSTRACT)
                returnType = bool
            }.name
            mGetSwitchProperty = classBaseSettingSwitchItem.reflekt().firstMethod {
                modifiers(Modifier.ABSTRACT)
                returnType { !it.isBuiltin }
            }.name

            // non-play 8.0.69: C6, K6, Q6, w6, x6, z6, u6, W6, V6
            // non-play 8.0.70: k7, r7, w7, g7, h7, j7, ...
            // non-play 8.0.71: p7, w7, B7, l7, m7, o7, ...
            // play 8.0.69 (3022): E6, N6, U6, A6, B6, D6, ...
            WeLogger.d(
                TAG,
                "resolved all method names: $mGetPageGroupItemClass, $mGetLevel, $mOnClick, $mGetKey, $mGetSettingLocation, $mGetNameResId, $mGetGroupNameResId, " +
                        "$mGetSwitchState, $mGetSwitchProperty"
            )
        }
    }

    private fun injectModern() {
        "${PackageNames.WECHAT}.plugin.setting.ui.setting_new.settings.SettingGroupMain".toClassOrNull()
            ?: run {
                WeLogger.w(TAG, "modern settings class not found, skipping")
                return
            }

        resolveMethodNames()
        // 8.0.81 排故分段打点：区分 resolveMethodNames / manager 构建 / createItem(ProxyBuilder) / install 四段
        WeLogger.i(TAG, "injectModern: method names resolved")

        val settingsManager = WeChatSettingsManager(
            classBaseSettingItem.clazz, classBaseSettingSwitchItem.clazz, classSettingLocation.clazz, classSettingItemClassesProvider.clazz,
            BaseSettingPrefUI::class.java, BaseSettingUI::class.java, methodResourceHelperGetStringById.method,
            mGetPageGroupItemClass, mGetLevel, mOnClick, mGetKey, mGetSettingLocation, mGetNameResId, mGetGroupNameResId, mGetSwitchState, mGetSwitchProperty
        )
        WeLogger.i(TAG, "injectModern: manager constructed")

        settingsManager.createItem {
            key = "SettingGroup_Main_WeKiteSettings"
            title = "WeKite 设置"
            level = 1
            groupTitle = "插件"
            pageClass = SettingGroupMain::class.java
            // 【run#40：位置迁移（真机 v38 实证条目已显示在链尾"退出登录"之后，
            // 唯余位置问题）——恢复上游 8.0.80 双槽插队机制，目标=搜索栏正下方】
            //
            // 链结构（nf4.g.d 的 map[frontItem]=item，v38 chain dump 实证）：
            //   map[null]=搜索栏(1) map[搜索栏]=个人资料(2) map[个人资料]=账号安全(3)
            //   … map[切换账号]=退出登录(20) map[退出登录]=AdditionBottom(21)
            //
            //   - parentClass(我们的 frontItem)=SettingAdditionHeaderSearch：
            //     我们 put map[搜索栏]=Proxy。原生个人资料的 a8 被 childClass 钩改
            //     为 u(Main,Proxy)，它 put map[Proxy]=个人资料 —— 不再与我们抢
            //     map[搜索栏] 槽（run#36 的"原生后写者胜丢孤儿"撞车就此消除）。
            //   - 遍历时我们排 children[0]（nf4.g.c 首插），整链 22 项完整：
            //     搜索栏 → WeKite 设置 → 个人资料 → … → 链尾，无孤儿无断链。
            //   - 渲染位置 = 第 2 行（搜索栏正下方），与 8.0.80 目标截图一致。
            //
            // run#36 曾链尾挂靠的原因（当时行不显示没法验证插队）已由
            // run#38（o8/Y7/c8 恢复）与 run#39（callSuper 探针）解决，特判回滚。
            parentClass = SettingAdditionHeaderSearch::class.java
            childClass = SettingGroupPersonalInfo::class.java
            onClick = { openSettingsDialog(it) }
        }

        settingsManager.install()
        WeLogger.i(TAG, "injectModern: installed (modern settings entry armed)")
    }

    private fun hookLauncherUi() {
        LauncherUI::class.reflekt().apply {
            firstMethod { name = "onCreate" }
                .hookBefore {
                    val activity = thisObject as Activity
                    val intent = activity.intent ?: return@hookBefore
                    intent.getStringExtra(BuildConfig.TAG) ?: return@hookBefore
                    // 消费掉标记，否则 getIntent() 会一直带着它，
                    // 之后每次 onNewIntent 都会重新弹出设置界面
                    intent.removeExtra(BuildConfig.TAG)
                    // wait for resources & theme to init
                    Handler(Looper.getMainLooper()).postDelayed({
                        openSettingsDialog(activity)
                    }, 500)
                }

            firstMethod { name = "onNewIntent" }
                .hookBefore {
                    val activity = thisObject as Activity
                    // LauncherUI 是 singleTop，新的 Intent 在 args[0] 里；
                    // 此时 getIntent() 还是旧的那一个
                    val intent = args.getOrNull(0) as? Intent ?: return@hookBefore
                    intent.getStringExtra(BuildConfig.TAG) ?: return@hookBefore
                    intent.removeExtra(BuildConfig.TAG)
                    openSettingsDialog(activity)
                }
        }
    }

    @Suppress("NOTHING_TO_INLINE")
    fun openSettingsDialog(context: Context) {
        context.startActivity(Intent(context, SettingsActivity::class.java))
    }

//    private class SettingsMenuItemClickListener(val context: Context) :
//        MenuItem.OnMenuItemClickListener {
//        override fun onMenuItemClick(p0: MenuItem): Boolean {
//            openSettingsDialog(context)
//            return true
//        }
//    }
}
