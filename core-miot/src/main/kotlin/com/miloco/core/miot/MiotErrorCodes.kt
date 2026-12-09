package com.miloco.core.miot

/**
 * Clean-room MIoT-Spec-v2 error code & HTTP status classifier.
 * Distinguishes definite rejection (offline, unsupported, permission denied) from
 * outcome-unknown timeouts (where the physical appliance MAY have already actuated)
 * and permanent authentication revocation (requiring fresh QR re-login).
 */
data class MiotErrorInfo(
    val code: Int,
    val summaryZh: String,
    val isOutcomeUnknown: Boolean = false,
    val isAuthFailure: Boolean = false,
)

object MiotErrorCodes {
    fun isWriteSuccessCode(code: Int): Boolean = code == 0 || code == 1

    fun explainMiotCode(code: Int): MiotErrorInfo = when (code) {
        0 -> MiotErrorInfo(0, "成功")
        1 -> MiotErrorInfo(1, "指令已受理，设备正在异步执行中")
        -704000000 -> MiotErrorInfo(code, "请求参数格式有误")
        -704010000, -704012000, -704013000, -4004001 ->
            MiotErrorInfo(code, "米家账号登录态已失效或无权访问，请重新扫码授权", isAuthFailure = true)
        -704030013 -> MiotErrorInfo(code, "该属性为只读属性，不支持写入")
        -704030023 -> MiotErrorInfo(code, "该属性为只写属性，不支持读取")
        -704040002, -704042001 -> MiotErrorInfo(code, "设备不存在或已从家庭解绑")
        -704040003 -> MiotErrorInfo(code, "设备不支持该服务或属性")
        -704040004, -704040005 -> MiotErrorInfo(code, "设备不支持该动作或方法")
        -704040999 -> MiotErrorInfo(code, "设备当前固件不支持此操作")
        -704042011, -704042012 -> MiotErrorInfo(code, "设备当前离线或蓝牙网关未连接")
        -704053036 -> MiotErrorInfo(code, "该设备暂不支持此操作模式")
        -704083036 -> MiotErrorInfo(code, "设备执行响应超时（物理动作可能已生效，请勿盲目重试）", isOutcomeUnknown = true)
        -704090001 -> MiotErrorInfo(code, "设备正忙于其他指令，请稍后再试")
        -704220008 -> MiotErrorInfo(code, "属性值类型或格式非法")
        -704220025 -> MiotErrorInfo(code, "设备控制参数超出允许范围")
        -704220035 -> MiotErrorInfo(code, "当前账号或设备权限不允许执行该控制")
        -704220043 -> MiotErrorInfo(code, "属性值不合法或超出量程")
        -704222034 -> MiotErrorInfo(code, "动作执行被设备拒绝或条件未满足")
        -705004000 -> MiotErrorInfo(code, "设备正处于休眠或物理关闭状态")
        -705004501 -> MiotErrorInfo(code, "红外或子设备未应答，请检查红外发射器视线", isOutcomeUnknown = true)
        -705201013, -706012000, -706014006 ->
            MiotErrorInfo(code, "米家云端与设备通信超时（动作结果未知，建议刷新核对状态）", isOutcomeUnknown = true)
        -706014001 -> MiotErrorInfo(code, "请求过于频繁，已被米家云端限流，请稍后再试")
        -706014002 -> MiotErrorInfo(code, "设备离线，无法送达指令")
        -8, -9, -10 -> MiotErrorInfo(code, "小米登录凭证已过期或被吊销，请重新扫码授权", isAuthFailure = true)
        else -> when {
            code in -704089999..-704080000 ->
                MiotErrorInfo(code, "设备通信超时（结果未知，请刷新核对状态）", isOutcomeUnknown = true)
            code in -704019999..-704010000 ->
                MiotErrorInfo(code, "米家登录态认证失败，请重新扫码授权", isAuthFailure = true)
            else -> MiotErrorInfo(code, "设备返回错误码 $code")
        }
    }

    fun isHttpAuthFailure(httpStatus: Int): Boolean = httpStatus == 401 || httpStatus == 403

    fun formatError(code: Int, contextLabel: String, serverMsg: String? = null): String {
        val info = explainMiotCode(code)
        val extra = serverMsg?.trim()?.takeIf { it.isNotEmpty() && it != "ok" }?.let { " [$it]" }.orEmpty()
        return "$contextLabel：${info.summaryZh} (code=$code)$extra"
    }
}
