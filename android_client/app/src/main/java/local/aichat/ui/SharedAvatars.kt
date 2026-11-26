package local.aichat.ui

import android.database.sqlite.SQLiteException
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import java.io.IOException
import local.aichat.app.AppViewModel
import local.aichat.app.LocalPageMedia
import local.aichat.data.SharedGroup

/** 共享群资料只携带头像标识，当前可见的头像按需加载。 */
@Composable
internal fun sharedAvatarData(
    groupId: String, avatarId: String?, connected: Boolean, model: AppViewModel,
): String? {
    val account = LocalPageMedia.current.account
    return key(account, groupId, avatarId) {
        produceState<String?>(null, connected) {
            if (account != null && avatarId != null) {
                try {
                    value = model.sharedAvatar(account = account, groupId = groupId, avatarId = avatarId)
                } catch (_: IOException) {
                    // 保留空头像，重连后重新加载。
                } catch (_: SQLiteException) {
                    // 本地缓存存储异常时仅该头像保留占位图。
                }
            }
        }.value
    }
}

@Composable
internal fun SharedGroupAvatar(group: SharedGroup, model: AppViewModel, connected: Boolean, size: Int = 48) {
    val faces = group.members.take(4).map { member ->
        key(member.id) { sharedAvatarData(group.id, member.avatarId, connected, model) }
    }
    GroupAvatar(faces, size = size)
}
