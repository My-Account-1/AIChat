package local.aichat.feature.accounts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

private val MAX_ACTIVITY_LIMIT = BigDecimal("10000")
private val ACTIVITY_LIMIT_KEYS = listOf("private", "group", "moments")

private fun resolveActivityLimitsPayload(
    stored: JSONObject,
    directOverride: String?,
    groupOverride: String?,
    momentsOverride: String?,
): JSONObject? {
    val values = listOf(
        directOverride ?: stored.optString("private"),
        groupOverride ?: stored.optString("group"),
        momentsOverride ?: stored.optString("moments"),
    )
    val amounts = values.map { it.replace(',', '.').toBigDecimalOrNull() }
    val valid = amounts.all {
        it != null && it >= BigDecimal.ZERO && it <= MAX_ACTIVITY_LIMIT && it.stripTrailingZeros().scale() <= 4
    }
    if (!valid) return null
    return JSONObject().apply {
        ACTIVITY_LIMIT_KEYS.zip(amounts).forEach { (key, amount) ->
            put(key, amount!!.toPlainString())
        }
    }
}

@Composable
internal fun ActivityLimitsPage(state: AppState, save: (JSONObject, () -> Unit) -> Unit, back: () -> Unit) {
    val busy = state.isBusy(ActionTarget.ActivityLimits)
    val identity = state.identityKey
    val stored = state.chat.activityLimits
    var directOverride by rememberSaveable(identity) { mutableStateOf<String?>(null) }
    var groupOverride by rememberSaveable(identity) { mutableStateOf<String?>(null) }
    var momentsOverride by rememberSaveable(identity) { mutableStateOf<String?>(null) }
    val latestIdentity by rememberUpdatedState(identity)
    val latestStored by rememberUpdatedState(stored)
    val latestBusy by rememberUpdatedState(busy)
    val latestSave by rememberUpdatedState(save)
    val latestBack by rememberUpdatedState(back)

    val direct = directOverride ?: stored.optString("private")
    val group = groupOverride ?: stored.optString("group")
    val moments = momentsOverride ?: stored.optString("moments")
    val valid = resolveActivityLimitsPayload(
        stored = stored,
        directOverride = directOverride,
        groupOverride = groupOverride,
        momentsOverride = momentsOverride,
    ) != null

    Header(title = "自主活动额度", back = back)
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
            .imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AmountField("主动私聊（元）", direct, !busy) {
            if (!latestBusy && latestIdentity == identity) directOverride = it
        }
        AmountField("自主群聊（元）", group, !busy) {
            if (!latestBusy && latestIdentity == identity) groupOverride = it
        }
        AmountField("朋友圈（元）", moments, !busy) {
            if (!latestBusy && latestIdentity == identity) momentsOverride = it
        }
        Text("设为 0 暂停对应场景的自主活动", style = MaterialTheme.typography.bodySmall)
        PrimaryButton(text = "保存", busy = busy, enabled = valid && !busy) {
            if (latestBusy || latestIdentity != identity) return@PrimaryButton
            val payload = resolveActivityLimitsPayload(
                stored = latestStored,
                directOverride = directOverride,
                groupOverride = groupOverride,
                momentsOverride = momentsOverride,
            ) ?: return@PrimaryButton
            latestSave(payload, latestBack)
        }
    }
}

@Composable
private fun AmountField(label: String, value: String, enabled: Boolean, change: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { amount ->
            if (amount.length <= 10 && amount.matches(Regex("[0-9]*([.,][0-9]{0,4})?"))) change(amount)
        },
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}
