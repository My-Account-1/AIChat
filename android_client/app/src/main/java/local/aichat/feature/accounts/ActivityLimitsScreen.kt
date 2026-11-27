package local.aichat.feature.accounts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.ui.Header
import local.aichat.ui.PrimaryButton
import org.json.JSONObject

private enum class ActivityScene(val key: String, val label: String) {
    Private("private", "主动私聊（元）"),
    Group("group", "自主群聊（元）"),
    Moments("moments", "朋友圈（元）"),
}

/** 额度页使用服务目录中的写入规则。 */
private data class ActivityLimitRules(val maxAmount: BigDecimal, val decimalPlaces: Int) {
    val maxInputLength = maxAmount.toBigInteger().toString().length + 1 + decimalPlaces

    fun parse(text: String): BigDecimal? = text.replace(',', '.').toBigDecimalOrNull()?.takeIf {
        it >= BigDecimal.ZERO && it <= maxAmount && it.stripTrailingZeros().scale() <= decimalPlaces
    }
}

/** 保留第一次编辑时看到的金额，直到本次提交结束。 */
private data class ActivityLimitDraft(val before: String, val text: String)

private val limitDraftsSaver = listSaver<Map<String, ActivityLimitDraft>, String>(
    save = { drafts -> drafts.flatMap { (key, draft) -> listOf(key, draft.before, draft.text) } },
    restore = { values -> values.chunked(3).associate { (key, before, text) -> key to ActivityLimitDraft(before, text) } },
)

private val amountText = Regex("[0-9]*([.,][0-9]*)?")

private fun resolveActivityLimitsPayload(
    rules: ActivityLimitRules,
    drafts: Map<String, ActivityLimitDraft>,
): JSONObject? {
    val payload = JSONObject()
    for ((key, draft) in drafts) {
        val value = rules.parse(draft.text) ?: return null
        if (value.compareTo(draft.before.toBigDecimal()) == 0) continue
        payload.put(key, JSONObject().put("before", draft.before).put("value", value.toPlainString()))
    }
    return payload.takeIf { it.length() > 0 }
}

@Composable
internal fun ActivityLimitsPage(state: AppState, save: (JSONObject, () -> Unit) -> Unit, back: () -> Unit) {
    val busy = state.isBusy(ActionTarget.ActivityLimits)
    val identity = state.identityKey
    val stored = state.chat.activityLimits
    val rules = remember(state.chat.catalog) {
        state.chat.catalog.optJSONObject("activity_limit_rules")?.let {
            ActivityLimitRules(
                maxAmount = it.getString("max_amount").toBigDecimal(),
                decimalPlaces = it.getInt("decimal_places"),
            )
        }
    }
    val ready = rules != null && ActivityScene.entries.all { stored.has(it.key) }
    var drafts by rememberSaveable(identity, stateSaver = limitDraftsSaver) {
        mutableStateOf(emptyMap<String, ActivityLimitDraft>())
    }
    val latestIdentity by rememberUpdatedState(identity)
    val latestStored by rememberUpdatedState(stored)
    val latestRules by rememberUpdatedState(rules)
    val latestEditable by rememberUpdatedState(ready && !busy)
    val latestSave by rememberUpdatedState(save)
    val latestBack by rememberUpdatedState(back)
    val canSave = rules?.let { resolveActivityLimitsPayload(rules = it, drafts = drafts) } != null

    Header(title = "自主活动额度", back = back)
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
            .imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        for (scene in ActivityScene.entries) {
            AmountField(
                label = scene.label,
                value = drafts[scene.key]?.text ?: stored.optString(scene.key),
                enabled = ready && !busy,
                maxLength = rules?.maxInputLength ?: 0,
            ) { text ->
                if (latestEditable && latestIdentity == identity) {
                    val before = drafts[scene.key]?.before ?: latestStored.getString(scene.key)
                    val partialDecimal = text.endsWith('.') || text.endsWith(',')
                    val matchesBefore = latestRules?.parse(text)?.compareTo(before.toBigDecimal()) == 0
                    drafts = if (!partialDecimal && matchesBefore) {
                        drafts - scene.key
                    } else {
                        drafts + (scene.key to ActivityLimitDraft(before = before, text = text))
                    }
                }
            }
        }
        Text("设为 0 暂停对应场景的自主活动", style = MaterialTheme.typography.bodySmall)
        PrimaryButton(text = "保存", busy = busy, enabled = ready && canSave && !busy) {
            if (!latestEditable || latestIdentity != identity) return@PrimaryButton
            val payload = resolveActivityLimitsPayload(
                rules = latestRules ?: return@PrimaryButton,
                drafts = drafts,
            ) ?: return@PrimaryButton
            latestSave(payload, latestBack)
        }
    }
}

@Composable
private fun AmountField(
    label: String,
    value: String,
    enabled: Boolean,
    maxLength: Int,
    change: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { amount ->
            if (amount.length <= maxLength && amount.matches(amountText)) change(amount)
        },
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}
