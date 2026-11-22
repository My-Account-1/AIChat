package local.aichat.ui

import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.aichat.data.Profile

@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    change: (Boolean) -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 54.dp).toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = change,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun Header(
    title: String,
    back: (() -> Unit)? = null,
    subtitle: String? = null,
    wideActions: Boolean = false,
    centerTitle: Boolean = back != null,
    titleEnd: (@Composable () -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.background,
    backLabel: String? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    val side = if (wideActions) 96.dp else 76.dp
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).background(containerColor),
    ) {
        if (back != null) {
            if (backLabel != null) {
                TextButton(onClick = back, modifier = Modifier.align(Alignment.CenterStart)) { Text(backLabel) }
            } else {
                IconButton(onClick = back, modifier = Modifier.align(Alignment.CenterStart)) {
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = "返回")
                }
            }
        }
        Column(
            Modifier.align(Alignment.Center).fillMaxWidth().padding(
                start = if (centerTitle) side else 18.dp,
                end = if (centerTitle || wideActions) side else 64.dp,
            ),
            horizontalAlignment =
                if (centerTitle) Alignment.CenterHorizontally else Alignment.Start,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    modifier = Modifier.weight(1f, fill = false),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                titleEnd?.invoke()
            }
            if (subtitle != null)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
        }
        if (actions != null) {
            Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                actions()
            }
        }
    }
}

@Composable
internal fun SettingRow(
    title: String,
    value: String = "",
    icon: ImageVector? = null,
    iconTint: Color = MaterialTheme.colorScheme.onSurface,
    showChevron: Boolean = true,
    trailing: @Composable (() -> Unit)? = null,
    click: (() -> Unit)? = null,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .then(if (click != null) Modifier.clickable(onClick = click) else Modifier)
                .heightIn(min = 58.dp)
                .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                icon,
                contentDescription = null,
                modifier = Modifier.size(23.dp),
                tint = iconTint,
            )
            Spacer(Modifier.width(18.dp))
        }
        Text(title, modifier = Modifier.weight(1f), fontSize = 16.sp)
        if (value.isNotEmpty()) {
            Spacer(Modifier.width(12.dp))
            Text(
                value,
                modifier = Modifier.widthIn(max = 176.dp),
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (click != null && showChevron) {
            if (value.isNotEmpty()) Spacer(Modifier.width(4.dp))
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun OptionSegments(labels: List<String>, selected: Int, select: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(colors.surfaceVariant).padding(3.dp).selectableGroup(),
    ) {
        labels.forEachIndexed { index, label ->
            val active = selected == index
            Box(
                Modifier.weight(1f).heightIn(min = 44.dp).clip(shape)
                    .background(if (active) colors.surface else Color.Transparent)
                    .selectable(selected = active, role = Role.Tab, onClick = { select(index) })
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, textAlign = TextAlign.Center, color = if (active) colors.primary else colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun CompactSearch(value: String, onChange: (String) -> Unit, hint: String) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { input ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceVariant).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Search, null, Modifier.size(18.dp), colors.onSurfaceVariant)
                Box(Modifier.padding(start = 8.dp).weight(1f)) {
                    if (value.isEmpty()) Text(hint, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    input()
                }
                if (value.isNotEmpty()) IconButton(onClick = { onChange("") }) {
                    Icon(Icons.Outlined.Close, contentDescription = "清除搜索")
                }
            }
        },
    )
}

@Composable
internal fun Avatar(
    profile: Profile? = null,
    size: Int,
    imageData: String? = profile?.avatar,
    description: String? = "头像",
) {
    val bytes = key(imageData) {
        val result by produceState<ByteArray?>(null) {
            value = withContext(Dispatchers.IO) { imageData?.let { Base64.decode(it, Base64.DEFAULT) } }
        }
        result
    }
    val modifier =
        Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.secondaryContainer)
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (bytes == null) {
            Icon(
                Icons.Outlined.PersonOutline,
                contentDescription = description,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size((size * 0.65f).dp),
            )
        } else {
            AsyncImage(
                model = bytes,
                contentDescription = description,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

@Composable
internal fun GroupAvatar(avatars: List<String?>, size: Int = 48) {
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (avatars.size < 2) {
            Icon(
                Icons.Outlined.Groups,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size((size * .65f).dp),
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (row in avatars.take(4).chunked(2)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
                    ) {
                        row.forEach {
                            Avatar(size = (size - 8) / 2, imageData = it, description = null)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Field(
    value: String,
    change: (String) -> Unit,
    label: String,
    enabled: Boolean,
    keyboard: KeyboardType = KeyboardType.Text,
) {
    TextField(
        value = value,
        onValueChange = change,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        colors = accountFieldColors(),
    )
}

@Composable
internal fun accountFieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
    disabledIndicatorColor = Color.Transparent,
)

@Composable
internal fun PrimaryButton(text: String, busy: Boolean, enabled: Boolean, click: () -> Unit) {
    Button(
        onClick = click,
        enabled = enabled && !busy,
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
        else Text(text, fontSize = 17.sp)
    }
}
