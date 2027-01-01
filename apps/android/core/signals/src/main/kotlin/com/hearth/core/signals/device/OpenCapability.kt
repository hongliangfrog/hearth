package com.hearth.core.signals.device

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.serialization.json.JsonElement
import javax.inject.Inject
import javax.inject.Singleton

/*
 * `device_open`（需求 10.1、10.3，R05 W9.1）：替主人打开缴费页、政务页、订票页。
 *
 * 这是手机上最容易被滥用的一个动作，所以三道硬约束：
 *  1) 地址必须过 [UrlAllowlist]——主流银行 / 支付 / 政务的 https 页面，或支付宝、微信官方深链；
 *  2) 只负责“把页面打开”，绝不代替主人点确认、付款、发送（需求 5.4、10.1.3）；
 *  3) 工具名以 `device_open` 开头，服务端的 `requiresDecisionMemo` 会要求管家先写下决策说明。
 */
@Singleton
class OpenCapability @Inject constructor(private val usage: DeviceUsageLog) : DeviceCapability {
    override val id = "open"
    override val title = "打开缴费页"
    override val description = "替你把水电煤、话费、社保、车票这些页面在手机上打开（只允许银行、支付、政务的官方地址）。" +
        "页面打开后停在需要你自己确认的位置，我不会替你点任何确认或付款按钮"
    override val kind = "tool"

    override fun permitted(context: Context) = true

    override val actions = listOf(
        action(
            "link",
            "在主人手机上打开一个缴费 / 政务 / 银行页面或支付宝、微信深链。只到页面打开为止，不点确认、不付款",
            "external",
            Param("url", "string", "要打开的网址（https）或深链（alipays://、weixin://）"),
            Param("why", "string", "为什么要打开它，给主人看的一句话，例如“这个月燃气费 86 元，到期 10 月 15 日”", required = false),
        ),
        action(
            "allowed", "看管家能打开哪些网站（白名单范围），不在范围内的请主人自己操作", "read",
        ),
    )

    @SuppressLint("QueryPermissionsNeeded")
    override suspend fun execute(context: Context, action: String, args: Map<String, JsonElement>): String = when (action) {
        "link" -> {
            val raw = args.str("url")?.trim().orEmpty()
            if (raw.isEmpty()) error("缺少网址")
            UrlAllowlist.reason(raw)?.let { error("这个地址我不打开：$it。${UrlAllowlist.EXPLANATION}") }
            val why = args.str("why")?.take(200)
            usage.record("open", "管家打开了页面：${UrlAllowlist.host(raw) ?: raw.take(60)}")
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(raw)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                error("手机上没有能打开这个链接的 App（${e.message ?: "找不到"}）")
            } catch (e: SecurityException) {
                error("系统拒绝打开这个链接：${e.message ?: "安全限制"}")
            }
            buildString {
                append("已在主人手机上打开「${UrlAllowlist.host(raw) ?: raw.take(60)}」。")
                if (!why.isNullOrBlank()) append("理由：$why。")
                append("页面停在需要主人自己确认的地方，我没有点任何按钮。")
            }
        }
        "allowed" -> "${UrlAllowlist.EXPLANATION}。付款、转账、退款一类的操作永远由主人自己完成。"
        else -> super.execute(context, action, args)
    }
}
