package moe.chenxy.huaweipods.hook

import moe.chenxy.huaweipods.config.PodImagePrefs

/**
 * 「我的设备」的 seedling 卡片数据注入。
 *
 * 设备空间的卡片条（控制中心里的设备卡）不是 SystemUI 自己拼的，也没有一个 `BlueToothCardView`：
 * `com.heytap.mydevices` 构建 `SeedlingCardData` 交给 seedling SDK，SystemUI 只按模板渲染
 * （见 docs §9.19/§9.21）。
 *
 * 实测 `SeedlingCardData` 一共 20 个字段：
 * ```
 * deviceId icon capsuleType capsuleInfoPrimaryText primaryInfo secondaryInfo
 * batteryProgress isCardShowBattery isShowBattery isLowPower isReConnectable
 * isShowButton buttonText buttonTextColor backgroundColor lightColor lightPosition
 * themeColor progressColor progressBgColor
 * ```
 * 电量只有一个 `batteryProgress: Int` 槽位——宿主天然只能显示一个数字。所以这里在构造函数
 * 执行前改**文本**参数：凡是电量形状的字符串，用模块的三段数据重写（规则见 [rewriteSeedlingCardText]）。
 */
internal object ColorOsSeedlingCardBatteryHook : HookContext() {
    private const val TAG = "HuaweiPods-SeedlingCard"
    private const val DATA_CLASS = "com.oplus.mydevices.domain.entities.cards.SeedlingCardData"
    private const val CAPSULE_CLASS = "com.oplus.mydevices.domain.entities.linkage.CapsuleInfo"
    private const val MAX_PROBES = 80

    private val DIGITS = Regex("\\d+")
    private val probed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val skipped = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun onHook() {
        runCatching { hookCardData() }
            .onSuccess { Log.i(TAG, "seedling card data hook installed") }
            .onFailure { Log.w(TAG, "seedling card data hook unavailable", it) }
        runCatching { hookCapsuleInfo() }
            .onSuccess { Log.i(TAG, "capsule info hook installed") }
            .onFailure { Log.w(TAG, "capsule info hook unavailable", it) }
    }

    /** 首次展示和 JSON 更新都读取副标题 getter；不改构造参数或模型内的图标、标题。 */
    private fun hookCapsuleInfo() {
        val subtitle = ColorOsCapsuleSubtitle(findClass(CAPSULE_CLASS))
        hookAfter(subtitle.getter) {
            runCatching {
                val capsule = instance ?: return@runCatching
                val raw = result as? String ?: return@runCatching
                val text = subtitle.rewrite(
                    capsule, raw, chinese = java.util.Locale.getDefault().language == "zh",
                ) ?: return@runCatching
                if (raw != text) {
                    result = text
                    Log.d(TAG, "capsule subtitle=\"$raw\" -> \"$text\"")
                }
            }
        }
    }

    private fun hookCardData() {
        val constructors = findClass(DATA_CLASS).declaredConstructors
        Log.i(TAG, "seedling card constructors=${constructors.size}")
        for (constructor in constructors) {
            constructor.isAccessible = true
            hookConstructorBefore(constructor) {
                runCatching {
                    val values = args.filterIsInstance<String>()
                    val pod = colorOsPodForIdentity(
                        pods = ColorOsPodBatteryStore.snapshot(), identities = values, names = values,
                    )
                    if (pod == null) {
                        logSkipped(args)
                        return@runCatching
                    }
                    val triple = colorOsBatteryTriple(pod) ?: return@runCatching
                    val newArgs = args.toMutableList()
                    var changed = false
                    for (index in newArgs.indices) {
                        val raw = newArgs[index] as? String ?: continue
                        if (raw.isEmpty() || raw.length > 64) continue
                        if (!raw.contains('%') && !raw.contains("电量")) continue
                        val rewritten = rewriteSeedlingCardText(raw, triple)
                        if (probed.size < MAX_PROBES && probed.add(DIGITS.replace(raw, "#"))) {
                            Log.i(TAG, "card text=\"$raw\" -> \"${rewritten ?: raw}\"")
                        }
                        if (rewritten != null && rewritten != raw) {
                            newArgs[index] = rewritten
                            changed = true
                        }
                    }
                    if (changed) proceedWithArgs(*newArgs.toTypedArray())
                }
            }
            hookConstructorAfter(constructor) {
                runCatching {
                    val card = instance ?: return@runCatching
                    val currentIcon = runCatching { getObjectField(card, "icon") as? String }.getOrNull()
                    if (ColorOsWidgetIconSpec.isModuleIconUri(currentIcon, PodImagePrefs.AUTHORITY)) {
                        return@runCatching
                    }
                    val values = buildList {
                        args.filterIsInstance<String>().forEach(::add)
                        runCatching { getObjectField(card, "deviceId") as? String }.getOrNull()?.let(::add)
                        runCatching { getObjectField(card, "primaryInfo") as? String }.getOrNull()?.let(::add)
                    }
                    val pod = colorOsPodForIdentity(
                        pods = ColorOsPodBatteryStore.snapshot(), identities = values, names = values,
                    ) ?: return@runCatching
                    val app = currentApplicationOrNull() ?: return@runCatching
                    val iconUri = ColorOsDeviceSpaceHook.widgetIconUriForAddress(
                        context = app,
                        address = pod.address,
                        fallbackName = pod.name,
                        observedHostUri = currentIcon,
                    ) ?: return@runCatching
                    if (iconUri != currentIcon) {
                        setObjectField(card, "icon", iconUri)
                        Log.d(TAG, "seedling card icon -> $iconUri address=${pod.address}")
                    }
                }
            }
        }
    }

    /**
     * 不是我们的卡片时留一条（按形状去重）。
     *
     * 这条日志的价值在于区分「钩子没跑」和「跑了但判掉别人的卡」——后者才是期望行为。
     */
    private fun logSkipped(args: List<Any?>) {
        val sample = args.filterIsInstance<String>().firstOrNull { it.isNotEmpty() } ?: return
        if (skipped.size >= MAX_PROBES) return
        if (skipped.add(DIGITS.replace(sample, "#"))) {
            Log.i(TAG, "skip card text=\"$sample\" (not our pod)")
        }
    }
}