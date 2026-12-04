package com.local.quizassist.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

/**
 * 无障碍服务状态诊断。
 *
 * 关键场景：Android 14（API 34）对**侧载安装**且声明了无障碍服务的应用，
 * 系统会在「设置 → 无障碍」里禁用该开关并提示「出于安全考虑，此设置暂时不可用」。
 * 侧载判定依据是 installer 包名（非商店安装即视为侧载）。
 *
 * 本类负责：
 * 1. 判断服务是否已在系统里被启用（唯一权威依据）；
 * 2. 判断服务是否已连接；
 * 3. 在被限制时给出可执行的解锁指引（而不是笼统的"请开启无障碍"）。
 */
object AccessibilityDiagnosis {

    const val PKG = "com.local.quizassist"
    const val SERVICE_CLASS = "com.local.quizassist.a11y.QuizAccessibilityService"

    /** 无障碍服务在系统中的启用状态 */
    enum class State {
        /** 已启用且服务已连接 —— 可以开始练习 */
        ACTIVE,

        /** 系统里已启用，但服务还没连上（通常需要等一两秒） */
        ENABLED_NOT_CONNECTED,

        /** 服务存在但开关被系统限制（Android 14 侧载限制 / MIUI 二次校验） */
        RESTRICTED,

        /** 开关没开 */
        NOT_ENABLED,

        /** 找不到服务（安装异常） */
        NOT_INSTALLED
    }

    data class Result(
        val state: State,
        /** 触发限制的安装来源包名（null 表示未受限） */
        val installerPackage: String?,
        /** 是否被系统判定为「侧载安装」 */
        val isSideloaded: Boolean
    ) {
        val canStart: Boolean get() = state == State.ACTIVE
    }

    /** 商店安装器白名单：来自这些 installer 的包不受侧载限制 */
    private val trustedInstallers = setOf(
        "com.android.vending",       // Google Play
        "com.xiaomi.market",         // 小米应用商店
        "com.huawei.appmarket",      // 华为应用市场
        "com.oppo.market",           // OPPO 软件商店
        "com.vivo.store",            // vivo 商店
        "com.tencent.qqpimsecure",   // 应用宝
        "com.coolapk.market",        // 酷安
        "com.baidu.appstore"         // 百度手机助手
    )

    fun diagnose(context: Context): Result {
        val pm = context.packageManager
        val installer = try {
            pm.getInstallSourceInfo(PKG).installingPackageName
        } catch (e: Throwable) {
            null
        }
        val sideloaded = installer == null || installer !in trustedInstallers

        // 服务是否被系统注册
        val serviceInfo = try {
            pm.getServiceInfo(
                android.content.ComponentName(PKG, SERVICE_CLASS),
                PackageManager.GET_META_DATA
            )
        } catch (e: Throwable) {
            null
        }
        if (serviceInfo == null) {
            return Result(State.NOT_INSTALLED, installer, sideloaded)
        }

        // 是否已在系统设置里启用（唯一权威依据）
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val enabled = enabledServices.split(':')
            .any { it.equals("$PKG/$SERVICE_CLASS", ignoreCase = true) ||
                   it.equals(SERVICE_CLASS, ignoreCase = true) ||
                   it.equals("$PKG/.a11y.QuizAccessibilityService", ignoreCase = true) }

        if (enabled) {
            val connected = com.local.quizassist.a11y.QuizAccessibilityService.instance?.isReady?.get() == true
            return Result(
                if (connected) State.ACTIVE else State.ENABLED_NOT_CONNECTED,
                installer, sideloaded
            )
        }

        return Result(State.NOT_ENABLED, installer, sideloaded)
    }

    /** 侧载/系统限制解锁路径（2026-12-04 明确化：用户实测可执行的完整步骤） */
    private const val RESTRICT_GUIDE =
        "解锁步骤：\n" +
            "1. 打开 设置 → 应用管理（应用列表）\n" +
            "2. 找到并点击「晋开题库答题」\n" +
            "3. 点击右上角「更多」（⋮）按钮\n" +
            "4. 选择「允许受限制的设置」\n" +
            "5. 按提示验证锁屏密码，完成后回到 设置 → 无障碍 开启本服务开关"

    /** 生成给用户看的诊断说明 */
    fun explain(result: Result): String = when (result.state) {
        State.ACTIVE -> "无障碍服务已开启，可以开始练习。"
        State.ENABLED_NOT_CONNECTED -> "无障碍已启用，服务正在连接，请稍候再试。"
        State.NOT_INSTALLED -> "未检测到无障碍服务，请重新安装应用。"
        State.NOT_ENABLED -> {
            if (result.isSideloaded && Build.VERSION.SDK_INT >= 34) {
                "检测到问题：系统把本应用判定为「侧载安装」（安装来源：${result.installerPackage ?: "未知"}），\n" +
                    "Android 14 会因此禁用无障碍开关并提示「出于安全考虑，此设置暂时不可用」。\n\n" + RESTRICT_GUIDE
            } else {
                "无障碍服务尚未开启，请到 设置 → 无障碍 → 已下载的应用 → 晋开题库答题 中开启。\n" +
                    "若开关呈灰色不可点，按以下步骤解锁：\n" + RESTRICT_GUIDE
            }
        }
        State.RESTRICTED -> "无障碍开关被系统限制（侧载安全策略）。\n\n$RESTRICT_GUIDE"
    }
}
