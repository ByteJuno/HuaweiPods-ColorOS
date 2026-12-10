package moe.chenxy.huaweipods.config

internal object PodImageProviderAccessPolicy {
    private const val MODULE_PACKAGE = "io.github.artifical0.huaweipods.coloros"

    private val imageConsumerPackages = setOf(
        "com.android.bluetooth",
        "com.heytap.accessory",
        "com.heytap.mydevices",
    )

    private val presentationConsumerPackages = setOf(
        "com.android.launcher",
        "com.android.systemui",
        "com.coloros.assistantscreen",
        "com.oplus.pantanal.ums",
        "com.oplus.cardservice",
        "com.heytap.quickapp",
        "com.nearme.instant.platform",
    )

    fun mayOpenImage(callingPackage: String?): Boolean =
        callingPackage == MODULE_PACKAGE || callingPackage in imageConsumerPackages

    /** 共享 UID 时 Binder 只能可靠给出同 UID 的包集合，任一包被允许即可读取。 */
    fun mayOpenImage(callingPackages: Iterable<String?>): Boolean =
        callingPackages.any(::mayOpenImage)

    fun mayOpenPresentationImage(
        callingPackages: Iterable<String?>,
        isSystemCaller: Boolean = false,
    ): Boolean = isSystemCaller ||
        mayOpenImage(callingPackages) ||
        callingPackages.any { it != null && it in presentationConsumerPackages }

    fun maySubmitOfficialImageIdentity(callingPackage: String?): Boolean =
        callingPackage == MODULE_PACKAGE ||
            callingPackage == "com.android.bluetooth"
}
