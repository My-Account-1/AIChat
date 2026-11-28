package local.aichat.feature.characters

import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.DestructiveAction
import local.aichat.feature.groups.PendingDestructiveDialog
import local.aichat.data.CharacterPreset
import local.aichat.data.Friend
import local.aichat.data.optionalString
import local.aichat.platform.compressedAvatar
import local.aichat.ui.*
import java.io.File
import java.util.UUID
import local.aichat.data.AccountScope
import org.json.JSONObject

@Serializable
internal enum class CharacterEditKind(val preset: Boolean) {
    NewRole(false),
    EditRole(false),
    NewPreset(true),
    EditPreset(true),
}

@Composable
internal fun PresetChooser(state: AppState, back: () -> Unit, choose: (JSONObject?) -> Unit) {
    Header(title = "添加好友", back = back)
    SettingRow(title = "从零配置", icon = Icons.Outlined.PersonAdd, click = { choose(null) })
    Spacer(Modifier.height(12.dp))
    LazyColumn {
        items(state.chat.presets, key = { it.id }) { preset ->
            PresetRow(preset, open = { choose(JSONObject(preset.config.toString())) })
        }
    }
}

private data class PendingPresetDelete(
    val intentId: String,
    val account: AccountScope,
    val presetId: String,
)

@Composable
internal fun PresetManager(
    state: AppState,
    model: AppViewModel,
    back: () -> Unit,
    create: () -> Unit,
    edit: (CharacterPreset) -> Unit,
    delete: (AccountScope, String) -> Boolean,
) {
    var pendingDelete by remember(state.accountScope) { mutableStateOf<PendingPresetDelete?>(null) }
    fun isPresetDeleteValid(current: AppState, intent: PendingPresetDelete): Boolean =
        current.accountScope === intent.account &&
            model.isCurrentAccount(intent.account) &&
            current.chat.presets.any { it.id == intent.presetId }
    fun clearDelete(intent: PendingPresetDelete) {
        if (pendingDelete?.intentId == intent.intentId) pendingDelete = null
    }
    val activeDelete = pendingDelete?.takeIf { isPresetDeleteValid(state, it) }
    LaunchedEffect(pendingDelete, activeDelete) {
        val stale = pendingDelete
        if (stale != null && activeDelete == null) clearDelete(stale)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { Header(title = "角色预设", back = back) }
        IconButton(onClick = create) {
            Icon(Icons.Outlined.Add, contentDescription = "新建预设")
        }
    }
    if (state.chat.presets.isEmpty()) {
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("还没有预设", color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = create) { Text("新建预设") }
        }
    } else
        LazyColumn {
            items(state.chat.presets, key = { it.id }) { preset ->
                PresetRow(
                    preset,
                    open = { edit(preset) },
                    delete = {
                        val pageAccount = state.accountScope
                        val live = model.state.value
                        val account = live.accountScope
                        if (
                            pageAccount != null &&
                            account === pageAccount &&
                            model.isCurrentAccount(account) &&
                            live.chat.presets.any { it.id == preset.id }
                        ) {
                            pendingDelete = PendingPresetDelete(
                                intentId = UUID.randomUUID().toString(),
                                account = account,
                                presetId = preset.id,
                            )
                        }
                    },
                )
            }
        }
    activeDelete?.let { intent ->
        AlertDialog(
            onDismissRequest = { clearDelete(intent) },
            title = { Text("删除预设？") },
            confirmButton = {
                TextButton(
                    enabled = !state.isBusy(ActionTarget.Preset(intent.presetId)),
                    onClick = {
                        if (pendingDelete?.intentId != intent.intentId) return@TextButton
                        val live = model.state.value
                        if (!isPresetDeleteValid(live, intent)) {
                            clearDelete(intent)
                            return@TextButton
                        }
                        val accepted = delete(intent.account, intent.presetId)
                        if (accepted || !isPresetDeleteValid(model.state.value, intent)) {
                            clearDelete(intent)
                        }
                    },
                ) {
                    Text("删除")
                }
            },
            dismissButton = { TextButton(onClick = { clearDelete(intent) }) { Text("取消") } },
        )
    }
}

@Composable
private fun PresetRow(preset: CharacterPreset, open: () -> Unit, delete: (() -> Unit)? = null) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .clickable(onClick = open)
                .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(
            size = 44,
            imageData =
                if (preset.config.isNull("avatar")) null else preset.config.optString("avatar"),
        )
        Text(
            preset.config.getString("nickname"),
            Modifier.weight(1f).padding(start = 16.dp),
            fontSize = 17.sp,
        )
        if (delete != null)
            IconButton(onClick = delete) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "删除预设")
            }
    }
    HorizontalDivider(thickness = 0.5.dp)
}

private fun models(state: AppState): List<JSONObject> {
    return services(state, "models")
}

private fun services(state: AppState, kind: String): List<JSONObject> {
    val array = state.chat.catalog.optJSONArray(kind) ?: return emptyList()
    return (0 until array.length()).map { array.getJSONObject(it) }
}

private fun serviceVoices(service: JSONObject?): List<JSONObject> =
    service
        ?.optJSONArray("voices")
        ?.let { array ->
            List(array.length()) { index ->
                val id = array.getString(index)
                JSONObject().put("id", id).put("name", id)
            }
        }
        .orEmpty()

private fun isSttValid(
    stt: String,
    initialStt: String,
    editingRole: Boolean,
    sttServices: List<JSONObject>,
): Boolean =
    stt.isBlank() ||
        sttServices.any { it.getString("id") == stt } ||
        (editingRole && stt == initialStt)

private fun isTtsPairValid(
    tts: String,
    voice: String,
    initialTts: String,
    initialVoice: String,
    editingRole: Boolean,
    ttsServices: List<JSONObject>,
): Boolean {
    if (editingRole && tts == initialTts && voice == initialVoice) return true
    if (tts.isBlank()) return voice.isBlank()
    val service = ttsServices.firstOrNull { it.getString("id") == tts } ?: return false
    val voices = serviceVoices(service)
    return voice.isNotBlank() && voices.any { it.getString("id") == voice }
}

@Composable
internal fun ModelPicker(
    label: String,
    selected: String,
    available: List<JSONObject>,
    enabled: Boolean,
    fallbackLabel: String = "请选择",
    choose: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled && available.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
        ) {
            Text(
                "$label：${available.firstOrNull { it.getString("id") == selected }?.getString("name") ?: fallbackLabel}",
                modifier = Modifier.weight(1f),
            )
            Icon(Icons.Outlined.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            available.forEach { model ->
                DropdownMenuItem(
                    text = { Text(model.getString("name")) },
                    onClick = {
                        expanded = false
                        choose(model.getString("id"))
                    },
                )
            }
        }
    }
}

@Composable
internal fun CharacterEditor(
    state: AppState,
    busy: Boolean,
    mode: CharacterEditKind,
    seed: String,
    initialRemark: String,
    back: () -> Unit,
    save: (JSONObject, String) -> Unit,
    onAvatarCacheChanged: (String?) -> Unit = {},
) {
    val initial = remember(seed) { JSONObject(seed) }
    var nickname by rememberSaveable(mode, seed) { mutableStateOf(initial.optString("nickname")) }
    var persona by rememberSaveable(mode, seed) { mutableStateOf(initial.optString("persona")) }
    var remark by rememberSaveable(mode, seed) { mutableStateOf(initialRemark) }
    var prepare by
        rememberSaveable(mode, seed) { mutableStateOf(initial.optString("prepare_model")) }
    var reply by rememberSaveable(mode, seed) { mutableStateOf(initial.optString("reply_model")) }
    var search by
        rememberSaveable(mode, seed) { mutableStateOf(initial.optBoolean("search_enabled")) }
    var readUrl by
        rememberSaveable(mode, seed) { mutableStateOf(initial.optBoolean("read_url_enabled")) }
    var fileReading by
        rememberSaveable(mode, seed) { mutableStateOf(initial.optBoolean("file_reading")) }
    var stt by
        rememberSaveable(mode, seed) {
            mutableStateOf(initial.optionalString("stt_service").orEmpty())
        }
    var tts by
        rememberSaveable(mode, seed) {
            mutableStateOf(initial.optionalString("tts_service").orEmpty())
        }
    var voice by
        rememberSaveable(mode, seed) {
            mutableStateOf(initial.optionalString("tts_voice").orEmpty())
        }
    var budget by
        rememberSaveable(mode, seed) {
            mutableStateOf(
                if (initial.isNull("memory_budget")) ""
                else initial.getInt("memory_budget").toString()
            )
        }
    val initialHours = remember(seed) { initial.optJSONObject("quiet_hours") }
    var proactive by rememberSaveable(mode, seed) { mutableStateOf(initial.optBoolean("proactive_private")) }
    var followup by rememberSaveable(mode, seed) { mutableStateOf(initial.optBoolean("unanswered_followup")) }
    var browseMoments by rememberSaveable(mode, seed) { mutableStateOf(initial.optBoolean("browse_moments")) }
    var publishMoments by rememberSaveable(mode, seed) { mutableStateOf(initial.optBoolean("publish_moments")) }
    var quiet by rememberSaveable(mode, seed) { mutableStateOf(initialHours != null) }
    var quietStart by rememberSaveable(mode, seed) { mutableIntStateOf(initialHours?.getInt("start") ?: 1380) }
    var quietEnd by rememberSaveable(mode, seed) { mutableIntStateOf(initialHours?.getInt("end") ?: 480) }
    val originalAvatar = if (initial.isNull("avatar")) null else initial.optString("avatar")
    var avatarPath by rememberSaveable(mode, seed) { mutableStateOf<String?>(null) }
    var pendingAvatarUri by rememberSaveable(mode, seed) { mutableStateOf<String?>(null) }
    var pendingAvatarRequestId by rememberSaveable(mode, seed) { mutableLongStateOf(0L) }
    var avatar by remember(mode, seed) { mutableStateOf(originalAvatar) }
    var loadedAvatarPath by remember(mode, seed) { mutableStateOf<String?>(null) }
    var failedAvatarPath by remember(mode, seed) { mutableStateOf<String?>(null) }
    var imageError by remember { mutableStateOf(false) }
    val latestBusy by rememberUpdatedState(busy)
    val latestAvatarCacheChanged by rememberUpdatedState(onAvatarCacheChanged)
    val context = LocalContext.current
    LaunchedEffect(avatarPath) {
        val path = avatarPath ?: return@LaunchedEffect
        if (loadedAvatarPath == path) return@LaunchedEffect
        try {
            val loadedAvatar = withContext(Dispatchers.IO) { File(path).readText() }
            ensureActive()
            if (avatarPath == path) {
                avatar = loadedAvatar
                loadedAvatarPath = path
                failedAvatarPath = null
            }
        } catch (_: java.io.IOException) {
            if (avatarPath == path) failedAvatarPath = path
        }
    }
    LaunchedEffect(mode, seed, pendingAvatarRequestId, pendingAvatarUri) {
        val requestUri = pendingAvatarUri ?: return@LaunchedEffect
        val requestId = pendingAvatarRequestId
        var createdPath: String? = null
        var adopted = false
        try {
            val (image, path) = withContext(Dispatchers.IO) {
                val compressed = compressedAvatar(context.contentResolver, requestUri.toUri())
                ensureActive()
                val file = File.createTempFile("role-avatar-", ".cache", context.cacheDir)
                createdPath = file.path
                var written = false
                try {
                    file.writeText(compressed)
                    ensureActive()
                    written = true
                } finally {
                    if (!written) file.delete()
                }
                compressed to file.path
            }
            ensureActive()
            if (pendingAvatarRequestId == requestId && pendingAvatarUri == requestUri) {
                val previousPath = avatarPath
                avatarPath = path
                loadedAvatarPath = path
                avatar = image
                failedAvatarPath = null
                imageError = false
                pendingAvatarUri = null
                adopted = true
                latestAvatarCacheChanged(path)
                if (previousPath != null && previousPath != path) {
                    withContext(NonCancellable + Dispatchers.IO) { File(previousPath).delete() }
                }
            }
        } catch (_: java.io.IOException) {
            if (pendingAvatarRequestId == requestId && pendingAvatarUri == requestUri) {
                pendingAvatarUri = null
                imageError = true
            }
        } catch (_: IllegalArgumentException) {
            if (pendingAvatarRequestId == requestId && pendingAvatarUri == requestUri) {
                pendingAvatarUri = null
                imageError = true
            }
        } catch (_: SecurityException) {
            if (pendingAvatarRequestId == requestId && pendingAvatarUri == requestUri) {
                pendingAvatarUri = null
                imageError = true
            }
        } finally {
            if (!adopted) {
                createdPath?.let { path ->
                    withContext(NonCancellable + Dispatchers.IO) { File(path).delete() }
                }
            }
        }
    }
    val initialStt = remember(seed) { initial.optionalString("stt_service").orEmpty() }
    val initialTts = remember(seed) { initial.optionalString("tts_service").orEmpty() }
    val initialVoice = remember(seed) { initial.optionalString("tts_voice").orEmpty() }
    val sttServices = services(state, "speech_to_text")
    val ttsServices = services(state, "text_to_speech")
    val latestSttServices by rememberUpdatedState(sttServices)
    val latestTtsServices by rememberUpdatedState(ttsServices)
    val latestSave by rememberUpdatedState(save)
    val selectedTts = ttsServices.firstOrNull { it.getString("id") == tts }
    val voices = serviceVoices(selectedTts)
    val sttUnavailable = stt.isNotBlank() && sttServices.none { it.getString("id") == stt }
    val ttsUnavailable = tts.isNotBlank() && selectedTts == null
    val orphanVoice = tts.isBlank() && voice.isNotBlank()
    val voiceUnavailable = when {
        orphanVoice -> true
        tts.isNotBlank() && selectedTts != null -> voice.isBlank() || voices.none { it.getString("id") == voice }
        else -> false
    }
    val showStt = sttServices.isNotEmpty() || stt.isNotBlank() || initialStt.isNotBlank()
    val showTts =
        ttsServices.isNotEmpty() || tts.isNotBlank() || voice.isNotBlank() ||
            initialTts.isNotBlank() || initialVoice.isNotBlank()
    val disabledService = remember { JSONObject().put("id", "").put("name", "关闭") }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                pendingAvatarRequestId++
                pendingAvatarUri = uri.toString()
                imageError = false
            }
        }
    val available = models(state)
    val latestAvailable by rememberUpdatedState(available)
    val preparation = available.firstOrNull { it.getString("id") == prepare }
    val capabilities =
        preparation?.optJSONArray("capabilities")?.let { array ->
            (0 until array.length()).map { array.getString(it) }
        } ?: emptyList()
    val editingRole = mode == CharacterEditKind.EditRole
    fun canSaveNow(): Boolean {
        val currentModels = latestAvailable
        return nickname.isNotBlank() && persona.isNotBlank() &&
            (!quiet || quietStart != quietEnd) &&
            (currentModels.any { it.getString("id") == prepare } || editingRole && prepare == initial.optString("prepare_model")) &&
            (currentModels.any { it.getString("id") == reply } || editingRole && reply == initial.optString("reply_model")) &&
            isSttValid(stt, initialStt, editingRole, latestSttServices) &&
            isTtsPairValid(tts, voice, initialTts, initialVoice, editingRole, latestTtsServices) &&
            pendingAvatarUri == null &&
            avatarPath == loadedAvatarPath &&
            !latestBusy
    }
    fun submit() {
        if (!canSaveNow()) return
        val currentPreparation = latestAvailable.firstOrNull { it.getString("id") == prepare }
        val currentCapabilities =
            currentPreparation?.optJSONArray("capabilities")?.let { array ->
                (0 until array.length()).map { array.getString(it) }
            } ?: emptyList()
        val samePreparation = editingRole && prepare == initial.optString("prepare_model")
        val configuration = JSONObject()
            .put("nickname", nickname.trim())
            .put("persona", persona.trim())
            .put("avatar", avatar ?: JSONObject.NULL)
            .put("prepare_model", prepare)
            .put("reply_model", reply)
            .put("search_enabled", search && ("search" in currentCapabilities || samePreparation))
            .put("read_url_enabled", readUrl && ("read_url" in currentCapabilities || samePreparation))
            .put("file_reading", fileReading && ("files" in currentCapabilities || samePreparation))
            .put(
                "stt_service",
                stt.takeIf(String::isNotBlank)
                    ?: JSONObject.NULL,
            )
            .put(
                "tts_service",
                tts.takeIf(String::isNotBlank) ?: JSONObject.NULL,
            )
            .put(
                "tts_voice",
                voice.takeIf(String::isNotBlank)
                    ?: JSONObject.NULL,
            )
            .put("memory_budget", budget.toIntOrNull() ?: JSONObject.NULL)
            .put("proactive_private", proactive)
            .put("unanswered_followup", followup)
            .put("browse_moments", browseMoments)
            .put("publish_moments", publishMoments)
            .put(
                "quiet_hours",
                if (quiet) JSONObject().put("start", quietStart).put("end", quietEnd)
                else JSONObject.NULL,
            )
        val changes = if (editingRole) JSONObject().also { result ->
            for (field in configuration.keys()) {
                val before = initial.opt(field) ?: JSONObject.NULL
                val value = configuration.get(field)
                if (before.toString() != value.toString()) {
                    result.put(field, JSONObject().put("before", before).put("value", value))
                }
            }
        } else configuration
        latestSave(changes, remark.trim())
    }
    Header(
        title =
            when (mode) {
                CharacterEditKind.NewRole -> "添加好友"
                CharacterEditKind.EditRole -> "角色配置"
                CharacterEditKind.NewPreset -> "新建预设"
                CharacterEditKind.EditPreset -> "编辑预设"
            },
        back = back,
    ) {
        TextButton(onClick = ::submit, enabled = canSaveNow()) {
            Text(if (mode == CharacterEditKind.NewRole) "添加" else "保存")
        }
    }
    Column(
        modifier =
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth().clickable(enabled = !busy) {
                    picker.launch("image/*")
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("头像", Modifier.weight(1f))
            Avatar(size = 56, imageData = avatar)
        }
        val failedPath = failedAvatarPath?.takeIf { it == avatarPath }
        if (imageError || failedPath != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("图片读取失败", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                if (failedPath != null) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            if (avatarPath == failedPath) {
                                File(failedPath).delete()
                                latestAvatarCacheChanged(null)
                                pendingAvatarRequestId++
                                pendingAvatarUri = null
                                avatarPath = null
                                loadedAvatarPath = null
                                failedAvatarPath = null
                                imageError = false
                                avatar = originalAvatar
                            }
                        },
                    ) { Text("放弃更换") }
                }
            }
        }
        Field(nickname, change = { nickname = it.take(64) }, label = "昵称", enabled = !busy)
        if (mode == CharacterEditKind.NewRole)
            Field(remark, change = { remark = it.take(64) }, label = "备注", enabled = !busy)
        OutlinedTextField(
            value = persona,
            onValueChange = { persona = it.take(12000) },
            label = { Text("角色设定") },
            enabled = !busy,
            minLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        CharacterSection("模型与工具")
        ModelPicker("准备模型", prepare, available, !busy) {
            if (prepare != it) {
                prepare = it
                search = false
                readUrl = false
                fileReading = false
            }
        }
        ModelPicker("回复模型", reply, available, !busy) { reply = it }
        if ("search" in capabilities) SwitchRow("联网搜索", search, !busy) { search = it }
        if ("read_url" in capabilities) SwitchRow("网址阅读", readUrl, !busy) { readUrl = it }
        if ("files" in capabilities)
            SwitchRow("文件解析", fileReading, !busy) { fileReading = it }
        if (showStt || showTts) CharacterSection("语音")
        if (showStt) {
            ModelPicker(
                label = "语音识别",
                selected = stt,
                available = listOf(disabledService) + sttServices,
                enabled = !busy,
                fallbackLabel = if (sttUnavailable) "当前不可用" else "请选择",
            ) { stt = it }
            if (sttUnavailable) {
                Text(
                    "当前不可用，可重新选择或关闭",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (showTts) {
            ModelPicker(
                label = "语音合成",
                selected = tts,
                available = listOf(disabledService) + ttsServices,
                enabled = !busy,
                fallbackLabel = if (ttsUnavailable) "当前不可用" else "请选择",
            ) { chosen ->
                tts = chosen
                voice =
                    if (chosen.isBlank()) ""
                    else latestTtsServices
                        .firstOrNull { it.getString("id") == chosen }
                        ?.optJSONArray("voices")
                        ?.optString(0)
                        .orEmpty()
            }
            if (ttsUnavailable) {
                Text(
                    "当前不可用，可重新选择或关闭",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (orphanVoice) {
                ModelPicker(
                    label = "声音",
                    selected = voice,
                    available = listOf(disabledService),
                    enabled = !busy,
                    fallbackLabel = "当前不可用",
                ) { chosen ->
                    if (chosen.isBlank()) voice = ""
                }
                Text(
                    "当前不可用，可关闭",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (tts.isNotBlank() && selectedTts != null) {
                ModelPicker(
                    label = "声音",
                    selected = voice,
                    available = voices,
                    enabled = !busy,
                    fallbackLabel = if (voiceUnavailable) "当前不可用" else "请选择",
                ) { voice = it }
                if (voiceUnavailable) {
                    Text(
                        if (voices.isNotEmpty()) "当前不可用，可重新选择或关闭语音合成"
                        else "当前不可用，可关闭语音合成",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        CharacterSection("记忆")
        OutlinedTextField(
            value = budget,
            onValueChange = { value ->
                if (value.isEmpty() || value.toIntOrNull()?.let { it in 0..8000 } == true)
                    budget = value
            },
            label = { Text("记忆检索预算（token）") },
            placeholder = { Text("服务器默认") },
            enabled = !busy,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        CharacterSection("主动行为")
        Column {
            SwitchRow("主动私聊", proactive, !busy) { proactive = it }
            SwitchRow("未回应时追问", followup, !busy) { followup = it }
            SwitchRow("主动浏览朋友圈", browseMoments, !busy) { browseMoments = it }
            SwitchRow("主动发布朋友圈", publishMoments, !busy) { publishMoments = it }
            SwitchRow("静默时段", quiet, !busy) { quiet = it }
            if (quiet) {
                QuietTimeRow("开始", quietStart, !busy) { quietStart = it }
                QuietTimeRow("结束", quietEnd, !busy) { quietEnd = it }
                if (quietStart == quietEnd) {
                    Text("开始和结束时间应不同", color = MaterialTheme.colorScheme.error)
                }
            }
        }

    }
}

@Composable
private fun CharacterSection(title: String) {
    Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun QuietTimeRow(
    label: String,
    minute: Int,
    enabled: Boolean,
    change: (Int) -> Unit,
) {
    val context = LocalContext.current
    val time = LocalTime.of(minute / 60, minute % 60)
    SettingRow(
        title = label,
        value = time.format(DateTimeFormatter.ofPattern("HH:mm")),
        click = if (!enabled) null else {
            {
                TimePickerDialog(
                    context,
                    { _, hour, selected -> change(hour * 60 + selected) },
                    time.hour,
                    time.minute,
                    DateFormat.is24HourFormat(context),
                ).show()
            }
        },
    )
}

@Composable
internal fun FriendPage(
    state: AppState,
    friend: Friend,
    back: () -> Unit,
    chat: () -> Unit,
    edit: () -> Unit,
    memory: () -> Unit,
    remark: () -> Unit,
    commonGroups: () -> Unit,
) {
    Header("好友资料", back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(size = 64, imageData = friend.avatar)
            Column(Modifier.padding(start = 20.dp)) {
                Text(friend.displayName, fontSize = 22.sp, fontWeight = FontWeight.Medium)
                if (friend.remark.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "昵称：${friend.nickname}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (friend.state != "revoked") {
            Box(Modifier.padding(horizontal = 24.dp)) { PrimaryButton("发消息", state.connectionBusy, true, chat) }
            Spacer(Modifier.height(12.dp))
        }
        SettingRow("添加时间", value = shortDate(friend.addedAt))
        val personalCount =
            state.chat.groups.count { group ->
                group.state != "dissolved" &&
                    group.members.any { it.active && it.roleId == friend.id }
            }
        val sharedCount = state.chat.sharedGroups.count { group ->
            group.active && group.members.any { it.id == friend.id }
        }
        SettingRow(
            "共同群聊",
            value = (personalCount + sharedCount).toString(),
            click = commonGroups.takeIf { personalCount + sharedCount > 0 },
        )
        if (friend.state == "revoked") {
            SettingRow("该账号已注销")
            return@Column
        }
        SettingRow("备注", value = friend.remark, click = remark)
        SettingRow("记忆", click = memory)
        SettingRow("好友设置", click = edit)
    }
}

@Composable
internal fun FriendSettings(
    origin: ActionOrigin,
    state: AppState,
    friend: Friend,
    model: AppViewModel,
    back: () -> Unit,
    edit: () -> Unit,
) {
    Header("好友设置", back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SettingRow("角色配置", click = edit)
        SwitchRow(
            "消息免打扰",
            checked = friend.conversationId in state.alerts.muted,
            enabled = true,
            modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp),
        ) { model.setMuted(friend.conversationId, it) }
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp)) {
            SwitchRow("停用联系", friend.state == "inactive", !state.isBusy(ActionTarget.Role(friend.id))) {
                model.contact(origin, friend.id, active = !it)
            }
        }
        Spacer(Modifier.height(18.dp))
        TextButton(
            onClick = {
                state.accountScope?.let { model.requestRevocation(it, origin, friend.id) }
            },
            enabled = !state.isBusy(ActionTarget.Role(friend.id)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("彻底删除角色", color = MaterialTheme.colorScheme.error)
        }
    }
    PendingDestructiveDialog(
        state = state, model = model, origin = origin,
        action = DestructiveAction.RevokeRole, targetId = friend.id,
        title = "彻底删除角色？", text = "注销后将隐藏私聊，角色无法再次添加。",
        confirmLabel = "确认注销",
    )
}

private fun resolveDefaultModels(
    defaults: JSONObject,
    available: List<JSONObject>,
    prepareOverride: String?,
    replyOverride: String?,
): Pair<String, String>? {
    val prepare = prepareOverride ?: defaults.optString("prepare_model")
    val reply = replyOverride ?: defaults.optString("reply_model")
    if (prepare.isBlank() || reply.isBlank()) return null
    if (available.none { it.getString("id") == prepare } ||
        available.none { it.getString("id") == reply }
    ) return null
    return prepare to reply
}

@Composable
internal fun DefaultModelsPage(state: AppState, back: () -> Unit, save: (String, String) -> Unit) {
    val busy = state.isBusy(ActionTarget.ModelDefaults)
    val identity = state.identityKey
    val defaults = state.chat.defaults
    val available = models(state)
    var prepareOverride by rememberSaveable(identity) { mutableStateOf<String?>(null) }
    var replyOverride by rememberSaveable(identity) { mutableStateOf<String?>(null) }
    val latestIdentity by rememberUpdatedState(identity)
    val latestDefaults by rememberUpdatedState(defaults)
    val latestAvailable by rememberUpdatedState(available)
    val latestBusy by rememberUpdatedState(busy)
    val latestSave by rememberUpdatedState(save)

    val prepare = prepareOverride ?: defaults.optString("prepare_model")
    val reply = replyOverride ?: defaults.optString("reply_model")
    val canSave = resolveDefaultModels(
        defaults = defaults,
        available = available,
        prepareOverride = prepareOverride,
        replyOverride = replyOverride,
    ) != null
    Header("新好友默认模型", back)
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        ModelPicker("准备模型", prepare, available, !busy) {
            if (!latestBusy && latestIdentity == identity) prepareOverride = it
        }
        ModelPicker("回复模型", reply, available, !busy) {
            if (!latestBusy && latestIdentity == identity) replyOverride = it
        }
        PrimaryButton(text = "保存", busy = busy, enabled = canSave && !busy) {
            if (latestBusy || latestIdentity != identity) return@PrimaryButton
            val selected = resolveDefaultModels(
                defaults = latestDefaults,
                available = latestAvailable,
                prepareOverride = prepareOverride,
                replyOverride = replyOverride,
            ) ?: return@PrimaryButton
            latestSave(selected.first, selected.second)
        }
    }
}
