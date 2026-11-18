package local.aichat.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    actions: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).background(PageGray),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null)
            IconButton(onClick = back) {
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = "返回")
            }
        Column(
            Modifier.weight(1f).padding(horizontal = if (back == null) 18.dp else 6.dp),
            horizontalAlignment =
                if (back == null) Alignment.Start else Alignment.CenterHorizontally,
        ) {
            Text(
                title,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
        }
        if (actions != null) actions() else if (back != null) Spacer(Modifier.width(48.dp))
    }
}

@Composable
internal fun SettingRow(
    title: String,
    value: String = "",
    icon: ImageVector? = null,
    showChevron: Boolean = true,
    click: (() -> Unit)? = null,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(Color.White)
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
                tint = if (title == "朋友圈") ChatGreen else MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.width(18.dp))
        }
        Text(title, modifier = Modifier.weight(1f), fontSize = 16.sp)
        if (value.isNotEmpty()) {
            Spacer(Modifier.width(12.dp))
            Text(
                value,
                modifier = Modifier.weight(1f),
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (click != null && showChevron) {
            if (value.isNotEmpty()) Spacer(Modifier.width(4.dp))
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = Color.Gray,
            )
        }
    }
}

@Composable
internal fun Avatar(
    profile: Profile? = null,
    size: Int,
    imageData: String? = profile?.avatar,
    description: String? = "头像",
) {
    val image =
        remember(imageData) {
            imageData?.let {
                val bytes = Base64.decode(it, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
        }
    val modifier =
        Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFFD8E9DE))
    if (image == null) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Icon(
                Icons.Outlined.PersonOutline,
                contentDescription = description,
                tint = Color(0xFF52755E),
                modifier = Modifier.size((size * 0.65f).dp),
            )
        }
    } else
        Image(
            bitmap = image,
            contentDescription = description,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
}

@Composable
internal fun GroupAvatar(avatars: List<String?>, size: Int = 48) {
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFFD8E9DE)),
        contentAlignment = Alignment.Center,
    ) {
        if (avatars.size < 2) {
            Icon(
                Icons.Outlined.Groups,
                contentDescription = null,
                tint = Color(0xFF52755E),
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
    OutlinedTextField(
        value = value,
        onValueChange = change,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun PrimaryButton(text: String, busy: Boolean, enabled: Boolean, click: () -> Unit) {
    Button(
        onClick = click,
        enabled = enabled && !busy,
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier.fillMaxWidth().height(50.dp),
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
        else Text(text, fontSize = 17.sp)
    }
}
