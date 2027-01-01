package com.hearth.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * 自主管家（docs/STEWARD.md）：手机能力清单、授权、观察、设备指令、管家工作台。
 */

/** 手机能力的一个动作。params 为 JSON Schema（object）。 */
@Serializable
data class DeviceActionSpec(
    val name: String,
    val description: String,
    /** read / write / external */
    val risk: String,
    val params: JsonObject,
)

/** 手机上报的一项能力。 */
@Serializable
data class DeviceCapabilitySpec(
    val id: String,
    /** sense / tool / both */
    val kind: String,
    val title: String,
    val description: String,
    /** 系统权限是否已授予 */
    val permitted: Boolean,
    val actions: List<DeviceActionSpec> = emptyList(),
)

@Serializable
data class DeviceManifest(val capabilities: List<DeviceCapabilitySpec>)

@Serializable
enum class CapabilityState {
    @SerialName("enabled") Enabled,
    @SerialName("available") Available,
    @SerialName("needs_permission") NeedsPermission,
    @SerialName("coming_soon") ComingSoon,
}

/** 服务端返回的能力目录项（含授权状态）。 */
@Serializable
data class CapabilityView(
    val id: String,
    val title: String,
    val description: String,
    val kind: String = "sense",
    /** device / server */
    val origin: String = "device",
    val state: CapabilityState = CapabilityState.Available,
)

@Serializable
data class CapabilitiesResponse(val capabilities: List<CapabilityView> = emptyList())

/** 一条观察：交给管家看的原始信息。 */
@Serializable
data class ObservationInput(
    val source: String,
    val kind: String,
    val title: String? = null,
    val body: String,
    val dedupeKey: String? = null,
    val occurredAt: String? = null,
)

@Serializable
data class ObservationsBody(val observations: List<ObservationInput>)

/** 管家要手机执行的一个动作。 */
@Serializable
data class DeviceCommand(
    val id: String,
    val capability: String,
    val action: String,
    val args: Map<String, JsonElement> = emptyMap(),
)

@Serializable
data class DeviceCommandsResponse(val commands: List<DeviceCommand> = emptyList())

@Serializable
data class StewardRun(
    val id: String,
    val trigger: String,
    val observations: Int = 0,
    val toolCalls: Int = 0,
    val summary: String? = null,
    /** running / done / failed / idle */
    val status: String,
    val startedAt: String,
)

@Serializable
data class StewardNote(
    val id: String,
    val content: String,
    /** steward / owner */
    val origin: String,
    val createdAt: String,
)

@Serializable
data class StewardWake(val at: String, val reason: String)

/** 对话搜索的一条结果（docs/BENCHMARK.md T7）。 */
@Serializable
data class ConversationHit(val conversation: Conversation, val snippet: String, val at: String)

/** 管家眼中的我（画像）的一栏（docs/BENCHMARK.md T2）。 */
@Serializable
data class PortraitField(val field: String, val value: String)

@Serializable
data class StewardState(
    val enabled: Boolean = false,
    val runs: List<StewardRun> = emptyList(),
    val notes: List<StewardNote> = emptyList(),
    val wakes: List<StewardWake> = emptyList(),
    val unseen: Int = 0,
    val conversationId: String? = null,
)

// ---------------- 计划（docs/BENCHMARK_MUSE.md M1） ----------------

@Serializable
data class Milestone(val title: String, val due: String? = null, val done: Boolean = false)

@Serializable
data class PlanProgress(val at: String, val note: String)

@Serializable
data class Plan(
    val id: String,
    val title: String,
    val why: String? = null,
    val goalId: String? = null,
    /** active / paused / done / dropped */
    val status: String = "active",
    val milestones: List<Milestone> = emptyList(),
    val progress: List<PlanProgress> = emptyList(),
    val next: String? = null,
    val updatedAt: String = "",
) {
    val doneCount: Int get() = milestones.count { it.done }
}

@Serializable
data class PlansResponse(val plans: List<Plan> = emptyList())

// ---------------- 预算（M4） ----------------

@Serializable
data class BudgetStatusItem(
    val category: String,
    val monthlyAmount: Double,
    val spent: Double = 0.0,
    val forecast: Double = 0.0,
    /** ok / warning / over */
    val state: String = "ok",
)

@Serializable
data class BudgetsResponse(val total: String = "*", val status: List<BudgetStatusItem> = emptyList())
