package com.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthCard
import com.hearth.core.designsystem.component.HearthTopBar
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.model.FamilyMember as HouseholdMember
import com.hearth.core.ui.LocalSessionUi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import javax.inject.Inject

@Serializable
data object FamilyDestination

fun NavGraphBuilder.familyScreen(onBack: () -> Unit) {
    composable<FamilyDestination> { FamilyRoute(onBack) }
}

data class FamilyUiState(
    val loading: Boolean = true,
    val members: List<HouseholdMember> = emptyList(),
    val error: String? = null,
    /** 刚生成的邀请码（只显示这一次） */
    val invite: Pair<HouseholdMember, String>? = null,
    val message: String? = null,
)

/**
 * 家庭成员（docs/PRODUCT_BACKLOG.md 3F.1）：管理员添加家人并生成一次性邀请码，
 * 家人在自己手机的配对页填入服务器地址和邀请码即可，各自的记忆、提醒、账目互不可见。
 */
@HiltViewModel
class FamilyViewModel @Inject constructor(
    private val repo: ButlerRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(FamilyUiState())
    val state: StateFlow<FamilyUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        _state.update { it.copy(loading = it.members.isEmpty(), error = null) }
        viewModelScope.launch {
            repo.members()
                .onSuccess { list -> _state.update { it.copy(loading = false, members = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }

    fun add(name: String, role: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            repo.addMember(name.trim(), role)
                .onSuccess { m ->
                    load()
                    invite(m)
                }
                .onFailure { e -> _state.update { it.copy(message = e.message ?: "添加失败") } }
        }
    }

    fun invite(member: HouseholdMember) {
        viewModelScope.launch {
            repo.invite(member.id)
                .onSuccess { code -> _state.update { it.copy(invite = member to code) } }
                .onFailure { e -> _state.update { it.copy(message = e.message ?: "生成邀请码失败") } }
        }
    }

    fun dismissInvite() = _state.update { it.copy(invite = null) }

    fun messageShown() = _state.update { it.copy(message = null) }
}

private val ROLES = listOf("adult" to "大人", "elder" to "长辈", "teen" to "少年", "child" to "孩子")

private fun roleLabel(role: String) = when (role) {
    "admin" -> "管理员"
    else -> ROLES.firstOrNull { it.first == role }?.second ?: role
}

@Composable
fun FamilyRoute(onBack: () -> Unit, viewModel: FamilyViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val session = LocalSessionUi.current
    val snackbar = remember { SnackbarHostState() }
    var adding by remember { mutableStateOf(false) }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.messageShown()
        }
    }

    Scaffold(
        topBar = {
            HearthTopBar(
                "家庭成员",
                onBack = onBack,
                actions = {
                    if (session.isAdmin) {
                        TextButton(onClick = { adding = true }) {
                            Icon(Icons.Rounded.PersonAdd, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(4.dp))
                            Text("添加家人")
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val error = state.error
        when {
            state.loading -> SkeletonList(Modifier.padding(padding))
            error != null && state.members.isEmpty() -> ErrorState(error, viewModel::load, Modifier.padding(padding))
            else -> LazyColumn(
                Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                item {
                    Text(
                        "每位家人用自己的手机配对，记忆、提醒、账目各自独立；标记为“家庭共享”的记忆大家都能看到。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(state.members, key = { it.id }) { m ->
                    MemberRow(m, canInvite = session.isAdmin && !m.me, onInvite = { viewModel.invite(m) })
                }
            }
        }
    }

    if (adding) AddMemberDialog(onDismiss = { adding = false }, onAdd = { name, role ->
        adding = false
        viewModel.add(name, role)
    })
    state.invite?.let { (member, code) -> InviteDialog(member, code, viewModel::dismissInvite) }
}

@Composable
private fun MemberRow(m: HouseholdMember, canInvite: Boolean, onInvite: () -> Unit) {
    HearthCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Person, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(Spacing.md))
            Column(Modifier.weight(1f)) {
                Text(m.name + if (m.me) "（我）" else "", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "${roleLabel(m.role)} · " + if (m.devices > 0) "${m.devices} 台设备" else "还没有配对手机",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (canInvite) TextButton(onClick = onInvite) { Text(if (m.devices > 0) "再配一台" else "邀请") }
        }
    }
}

@Composable
private fun AddMemberDialog(onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("adult") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加家人") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(40) },
                    label = { Text("称呼，例如 老婆、儿子、妈") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    ROLES.forEach { (id, label) ->
                        FilterChip(selected = role == id, onClick = { role = id }, label = { Text(label) })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(name, role) }, enabled = name.isNotBlank()) { Text("添加并邀请") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun InviteDialog(member: HouseholdMember, code: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("给${member.name}的邀请码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(code, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
                Text(
                    "在${member.name}的手机上安装 Hearth，配对时填写同一个服务器地址，令牌处填这个邀请码。24 小时内有效，只能用一次。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(code))
                onDismiss()
            }) { Text("复制并关闭") }
        },
    )
}

