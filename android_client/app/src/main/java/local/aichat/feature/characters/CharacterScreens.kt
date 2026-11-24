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
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.CharacterPreset
import local.aichat.data.Friend
import local.aichat.data.optionalString
import local.aichat.platform.compressedAvatar
import local.aichat.ui.*
import java.io.File
import org.json.JSONObject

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

@Composable
internal fun PresetManager(
    state: AppState,
    back: () -> Unit,
    create: () -> Unit,
    edit: (CharacterPreset) -> Unit,
    delete: (String) -> Unit,
) {
    var deleting by remember { mutableStateOf<String?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { Header(title = "角色预设", back = back) }
        IconButton(onClick = create, enabled = !state.busy) {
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
                PresetRow(preset, open = { edit(preset) }, delete = { deleting = preset.id })
            }
        }
    deleting?.let { id ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除预设？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleting = null
                        delete(id)
                    }
                ) {
                    Text("删除")
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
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

@Composable
internal fun ModelPicker(
    label: String,
    selected: String,
    available: List<JSONObject>,
    enabled: Boolean,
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
                "$label：${available.firstOrNull { it.getString("id") == selected }?.getString("name") ?: "请选择"}",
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
    mode: CharacterEditKind,
    seed: String,
    initialRemark: String,
    back: () -> Unit,
    save: (JSONObject, String) -> Unit,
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
    var avatar by remember(mode, seed) { mutableStateOf(originalAvatar) }
    var loadedAvatarPath by remember(mode, seed) { mutableStateOf<String?>(null) }
    var failedAvatarPath by remember(mode, seed) { mutableStateOf<String?>(null) }
    var imageError by remember { mutableStateOf(false) }
    val context = LocalContext.current
    LaunchedEffect(avatarPath) {
        val path = avatarPath ?: return@LaunchedEffect
        try {
            val loadedAvatar = withContext(Dispatchers.IO) { File(path).readText() }
            if (avatarPath == path) {
                avatar = loadedAvatar
                loadedAvatarPath = path
            }
        } catch (_: java.io.IOException) {
            if (avatarPath == path) failedAvatarPath = path
        }
    }
    val scope = rememberCoroutineScope()
    val sttServices = services(state, "speech_to_text")
    val ttsServices = services(state, "text_to_speech")
    val selectedTts = ttsServices.firstOrNull { it.getString("id") == tts }
    val voices =
        selectedTts
            ?.optJSONArray("voices")
            ?.let { array ->
                List(array.length()) { index ->
                    val id = array.getString(index)
                    JSONObject().put("id", id).put("name", id)
                }
            }
            .orEmpty()
    val disabledService = remember { JSONObject().put("id", "").put("name", "关闭") }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null)
                scope.launch {
                    try {
                        val path = withContext(Dispatchers.IO) {
                            val image = compressedAvatar(context.contentResolver, uri)
                            File.createTempFile("role-avatar-", ".cache", context.cacheDir)
                                .apply { writeText(image) }.path
                        }
                        avatarPath?.let { File(it).delete() }
                        avatarPath = path
                        failedAvatarPath = null
                        imageError = false
                    } catch (error: java.io.IOException) {
                        imageError = true
                    } catch (error: IllegalArgumentException) {
                        imageError = true
                    }
                }
        }
    val available = models(state)
    val preparation = available.firstOrNull { it.getString("id") == prepare }
    val capabilities =
        preparation?.optJSONArray("capabilities")?.let { array ->
            (0 until array.length()).map { array.getString(it) }
        } ?: emptyList()
    val editingRole = mode == CharacterEditKind.EditRole
    val canSave = nickname.isNotBlank() && persona.isNotBlank() &&
        (!quiet || quietStart != quietEnd) &&
        (available.any { it.getString("id") == prepare } || editingRole && prepare == initial.optString("prepare_model")) &&
        (available.any { it.getString("id") == reply } || editingRole && reply == initial.optString("reply_model")) &&
        avatarPath == loadedAvatarPath && !state.busy
    fun submit() {
        val samePreparation = editingRole && prepare == initial.optString("prepare_model")
        val configuration = JSONObject()
            .put("nickname", nickname.trim())
            .put("persona", persona.trim())
            .put("avatar", avatar ?: JSONObject.NULL)
            .put("prepare_model", prepare)
            .put("reply_model", reply)
            .put("search_enabled", search && ("search" in capabilities || samePreparation))
            .put("read_url_enabled", readUrl && ("read_url" in capabilities || samePreparation))
            .put("file_reading", fileReading && ("files" in capabilities || samePreparation))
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
        save(changes, remark.trim())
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
        TextButton(onClick = ::submit, enabled = canSave) {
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
                Modifier.fillMaxWidth().clickable(enabled = !state.busy) {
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
                        enabled = !state.busy,
                        onClick = {
                            if (avatarPath == failedPath) {
                                File(failedPath).delete()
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
        Field(nickname, change = { nickname = it.take(64) }, label = "昵称", enabled = !state.busy)
        if (mode == CharacterEditKind.NewRole)
            Field(remark, change = { remark = it.take(64) }, label = "备注", enabled = !state.busy)
        OutlinedTextField(
            value = persona,
            onValueChange = { persona = it.take(12000) },
            label = { Text("角色设定") },
            enabled = !state.busy,
            minLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        CharacterSection("模型与工具")
        ModelPicker("准备模型", prepare, available, !state.busy) {
            if (prepare != it) {
                prepare = it
                search = false
                readUrl = false
                fileReading = false
            }
        }
        ModelPicker("回复模型", reply, available, !state.busy) { reply = it }
        if ("search" in capabilities) SwitchRow("联网搜索", search, !state.busy) { search = it }
        if ("read_url" in capabilities) SwitchRow("网址阅读", readUrl, !state.busy) { readUrl = it }
        if ("files" in capabilities)
            SwitchRow("文件解析", fileReading, !state.busy) { fileReading = it }
        if (sttServices.isNotEmpty() || ttsServices.isNotEmpty()) CharacterSection("语音")
        if (sttServices.isNotEmpty()) {
            ModelPicker("语音识别", stt, listOf(disabledService) + sttServices, !state.busy) {
                stt = it
            }
        }
        if (ttsServices.isNotEmpty()) {
            ModelPicker("语音合成", tts, listOf(disabledService) + ttsServices, !state.busy) { chosen ->
                tts = chosen
                voice =
                    ttsServices
                        .firstOrNull { it.getString("id") == chosen }
                        ?.optJSONArray("voices")
                        ?.optString(0)
                        .orEmpty()
            }
            if (voices.isNotEmpty()) ModelPicker("声音", voice, voices, !state.busy) { voice = it }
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
            enabled = !state.busy,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        CharacterSection("主动行为")
        Column {
            SwitchRow("主动私聊", proactive, !state.busy) { proactive = it }
            SwitchRow("未回应时追问", followup, !state.busy) { followup = it }
            SwitchRow("主动浏览朋友圈", browseMoments, !state.busy) { browseMoments = it }
            SwitchRow("主动发布朋友圈", publishMoments, !state.busy) { publishMoments = it }
            SwitchRow("静默时段", quiet, !state.busy) { quiet = it }
            if (quiet) {
                QuietTimeRow("开始", quietStart, !state.busy) { quietStart = it }
                QuietTimeRow("结束", quietEnd, !state.busy) { quietEnd = it }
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
            Box(Modifier.padding(horizontal = 24.dp)) { PrimaryButton("发消息", state.busy, true, chat) }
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
    state: AppState,
    friend: Friend,
    model: AppViewModel,
    back: () -> Unit,
    edit: () -> Unit,
) {
    var confirmation by remember { mutableStateOf<JSONObject?>(null) }
    var remaining by remember { mutableIntStateOf(0) }
    LaunchedEffect(confirmation) {
        while (remaining > 0) {
            delay(1000)
            remaining--
        }
    }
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
            SwitchRow("停用联系", friend.state == "inactive", !state.busy) {
                model.contact(friend.id, active = !it)
            }
        }
        Spacer(Modifier.height(18.dp))
        TextButton(
            onClick = {
                model.requestRevocation(friend.id) {
                    remaining = kotlin.math.ceil(it.getDouble("wait_seconds")).toInt()
                    confirmation = it
                }
            },
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("彻底删除角色", color = MaterialTheme.colorScheme.error)
        }
    }
    confirmation?.let { value ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text("彻底删除角色？") },
            text = { Text("注销后将隐藏私聊，角色无法再次添加。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmation = null
                        model.revoke(friend.id, value.getString("confirmation_id"))
                    },
                    enabled = remaining == 0 && !state.busy,
                ) {
                    Text(
                        if (remaining > 0) "确认注销（$remaining）" else "确认注销",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("取消") } },
        )
    }
}

@Composable
internal fun DefaultModelsPage(state: AppState, back: () -> Unit, save: (String, String) -> Unit) {
    var prepare by rememberSaveable {
        mutableStateOf(state.chat.defaults.optString("prepare_model"))
    }
    var reply by rememberSaveable { mutableStateOf(state.chat.defaults.optString("reply_model")) }
    val available = models(state)
    val canSave = available.any { it.getString("id") == prepare } &&
        available.any { it.getString("id") == reply }
    Header("新好友默认模型", back)
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        ModelPicker("准备模型", prepare, available, !state.busy) { prepare = it }
        ModelPicker("回复模型", reply, available, !state.busy) { reply = it }
        PrimaryButton(text = "保存", busy = state.busy, enabled = canSave) {
            save(prepare, reply)
        }
    }
}
