package com.hearth.core.data.endpoint

/*
 * 端点路由（docs/R05_PLAN.md W11.1，任务 17）。
 *
 * 一句话说明：同一个问题可以交给「家里的 Hearth」也可以交给「手机上的 Hearth」，
 * 主人选哪种就哪种；只有主人明确同意，家庭数据才允许走会出网的端点。
 * 这里只有判断，没有 I/O —— 可达性、令牌、地址都由 EndpointStore / EndpointSwitch 喂进来。
 *
 * 不许「悄悄换」：主人选了家里而家里连不上，就如实告诉他连不上，
 * 而不是转头把数据发给手机上的云端模型（需求 17.3、Property 6）。
 */

enum class EndpointKind { Home, Local }

/** 主人选的「在哪里办」。 */
enum class RunLocation { Auto, Home, Local }

/**
 * 一个可用端点。令牌不落明文，只存 Keystore 里的别名（需求 17.1）。
 *
 * @param sendsToCloud 这个端点处理时会不会把内容送到云端模型。
 *   Local（手机 Phone_Core）的模型在云端，恒为 true；
 *   Home 取决于家里配的模型来源（诊断接口的 models[].zone 是 home/device 就不出网）。
 */
data class Endpoint(
    val id: String,
    val kind: EndpointKind,
    val baseUrl: String,
    val tokenAlias: String,
    val sendsToCloud: Boolean = kind == EndpointKind.Local,
    /** 展示用名字（「家里」/「本机」），设置页与顶栏共用 */
    val label: String = if (kind == EndpointKind.Home) "家里" else "本机",
) {
    /** 端点地址要能拼出 api v1 接口；空地址视为没配对。 */
    val usable: Boolean get() = baseUrl.isNotBlank() && tokenAlias.isNotBlank()
}

data class RouteInput(
    val pref: RunLocation = RunLocation.Auto,
    /** 主人是否同意家庭数据交给云端模型（首次开启要弹同意，记录时间） */
    val cloudForHouseholdData: Boolean = false,
    val homeReachable: Boolean = false,
    val localReachable: Boolean = false,
    /** 这件事要不要用家里的数据（记忆、账目、事务…）。纯闲聊不算 */
    val needsHouseholdData: Boolean = true,
    val homeSendsToCloud: Boolean = false,
    val localSendsToCloud: Boolean = true,
)

sealed interface RouteResult {
    /** 用这个端点。 */
    data class Use(val kind: EndpointKind) : RouteResult

    /** 不能做，原因直接给主人看（不静默降级、不换个端点偷偷做）。 */
    data class Blocked(val reason: String) : RouteResult
}

private const val NO_HOME = "连不上家里，你要的是只在家里办，所以没有发出这个问题"
private const val NO_LOCAL = "手机上的 Hearth 没有运行（本机端点连不上），可以改选「家里」"
private const val NO_ENDPOINT = "现在既连不上家里，手机上也没有运行"
private const val CLOUD_BLOCKED = "这件事要用家里的数据，而你还没同意把数据交给云端模型处理"

/** 这个端点能不能碰家庭数据（隐私约束，需求 17.4 / Property 6）。 */
private fun allowsHouseholdData(e: Endpoint, i: RouteInput): Boolean =
    !i.needsHouseholdData || !e.sendsToCloud || i.cloudForHouseholdData

/**
 * 选端点。规则按主人选的档位来，隐私约束在任何一档都生效：
 * 只要要用家庭数据、又没同意走云端，所有会出网的路径一律 Blocked。
 */
fun route(i: RouteInput): RouteResult {
    val home = Endpoint("home", EndpointKind.Home, "", "", sendsToCloud = i.homeSendsToCloud)
    val local = Endpoint("local", EndpointKind.Local, "", "", sendsToCloud = i.localSendsToCloud)

    return when (i.pref) {
        // 1. 指定家里：可达就家里，不可达如实说明，绝不换到本机
        RunLocation.Home -> when {
            !i.homeReachable -> RouteResult.Blocked(if (i.localReachable) NO_HOME else NO_ENDPOINT)
            !allowsHouseholdData(home, i) -> RouteResult.Blocked(CLOUD_BLOCKED)
            else -> RouteResult.Use(EndpointKind.Home)
        }

        // 2. 指定本机：本机的模型在云端，所以没同意时涉及家庭数据的事做不了
        RunLocation.Local -> when {
            !i.localReachable -> RouteResult.Blocked(NO_LOCAL)
            !allowsHouseholdData(local, i) -> RouteResult.Blocked(CLOUD_BLOCKED)
            else -> RouteResult.Use(EndpointKind.Local)
        }

        // 3. 自动：优先家里，家里不行再本机；两个都不合规就如实说明
        RunLocation.Auto -> autoRoute(i, home, local)
    }
}

private fun autoRoute(i: RouteInput, home: Endpoint, local: Endpoint): RouteResult {
    var cloudReason: String? = null
    if (i.homeReachable) {
        if (allowsHouseholdData(home, i)) return RouteResult.Use(EndpointKind.Home)
        cloudReason = CLOUD_BLOCKED
    }
    if (i.localReachable) {
        if (allowsHouseholdData(local, i)) return RouteResult.Use(EndpointKind.Local)
        cloudReason = CLOUD_BLOCKED
    }
    if (cloudReason != null) return RouteResult.Blocked(cloudReason)
    return RouteResult.Blocked(NO_ENDPOINT)
}
