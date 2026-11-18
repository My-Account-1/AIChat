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
import local.aichat.app.AppState
import local.aichat.ui.Header
import local.aichat.ui.PrimaryButton
import org.json.JSONObject

@Composable
internal fun ActivityLimitsPage(state: AppState, save: (JSONObject, () -> Unit) -> Unit, back: () -> Unit) {
    val stored = state.chat.activityLimits
    var direct by rememberSaveable { mutableStateOf(stored.optString("private")) }
    var group by rememberSaveable { mutableStateOf(stored.optString("group")) }
    var moments by rememberSaveable { mutableStateOf(stored.optString("moments")) }
    val amounts = listOf(direct, group, moments).map { it.replace(',', '.').toBigDecimalOrNull() }
    val valid = amounts.all {
        it != null && it >= BigDecimal.ZERO && it <= BigDecimal("10000") && it.stripTrailingZeros().scale() <= 4
    }

    Header(title = "自主活动额度", back = back)
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
            .imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AmountField("主动私聊（元）", direct, !state.busy) { direct = it }
        AmountField("自主群聊（元）", group, !state.busy) { group = it }
        AmountField("朋友圈（元）", moments, !state.busy) { moments = it }
        Text("设为 0 暂停对应场景的自主活动", style = MaterialTheme.typography.bodySmall)
        PrimaryButton(text = "保存", busy = state.busy, enabled = valid) {
            val value = JSONObject()
            listOf("private", "group", "moments").zip(amounts).forEach { (key, amount) ->
                value.put(key, amount!!.toPlainString())
            }
            save(value, back)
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
