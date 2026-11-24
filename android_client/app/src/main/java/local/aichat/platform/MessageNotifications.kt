package local.aichat.platform

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.annotation.RequiresPermission
import local.aichat.R
import local.aichat.data.MessageAlert
import local.aichat.data.MessageAlertTarget

private const val ChannelId = "chat_messages"
private const val OpenMessage = "local.aichat.OPEN_MESSAGE"
private const val Identity = "account_identity"
private const val Conversation = "conversation_id"
private const val Sequence = "message_sequence"
private const val Message = "message_id"
private const val Snapshot = "snapshot_epoch"

/** 通知入口绑定原账号和会话，切换账号时由导航核对。 */
internal data class MessageDestination(val identity: String, val conversationId: String) {
    companion object {
        fun from(intent: Intent): MessageDestination? {
            if (intent.action != OpenMessage) return null
            val identity = intent.getStringExtra(Identity) ?: return null
            val conversation = intent.getStringExtra(Conversation) ?: return null
            return MessageDestination(identity, conversation)
        }
    }
}

/** 每个会话在系统通知栏保留一条新消息，已读或停用后清除。 */
internal class MessageNotifications(private val context: Context, private val activity: Class<out Activity>) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(
            NotificationChannel(ChannelId, "聊天消息", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    fun settings(): Intent =
        Intent(
            if (manager.areNotificationsEnabled()) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
            else Settings.ACTION_APP_NOTIFICATION_SETTINGS
        )
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, ChannelId)

    fun post(identity: String, alert: MessageAlert) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!manager.areNotificationsEnabled()) return
        notify(identity, alert)
    }

    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    private fun notify(identity: String, alert: MessageAlert) {
        val tag = "$identity/${alert.target.conversationId}"
        val intent = Intent(context, activity)
            .setAction(OpenMessage)
            .setData(Uri.Builder().scheme("aichat").authority("notification").appendPath(tag).build())
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(Identity, identity)
            .putExtra(Conversation, alert.target.conversationId)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val public = Notification.Builder(context, ChannelId)
            .setSmallIcon(R.drawable.ic_message_notification)
            .setContentTitle("AIChat")
            .setContentText("收到新消息")
            .build()
        val notification = Notification.Builder(context, ChannelId)
            .setSmallIcon(R.drawable.ic_message_notification)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentTitle(alert.title)
            .setContentText(alert.text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .addExtras(Bundle().apply {
                putString(Identity, identity)
                putString(Conversation, alert.target.conversationId)
                putString(Message, alert.target.messageId)
                putLong(Sequence, alert.target.sequence)
                putLong(Snapshot, alert.target.snapshotEpoch)
            })
            .build()
        manager.notify(tag, 1, notification)
    }

    fun cancel(identity: String, conversationId: String) = manager.cancel("$identity/$conversationId", 1)

    fun clear() {
        for (item in manager.activeNotifications) {
            if (item.notification.channelId == ChannelId) manager.cancel(item.tag, item.id)
        }
    }

    fun reconcile(identity: String, accepts: (MessageAlertTarget) -> Boolean) {
        for (item in manager.activeNotifications) {
            if (item.notification.channelId != ChannelId) continue
            val extras = item.notification.extras
            val conversation = extras.getString(Conversation)
            val message = extras.getString(Message)
            if (extras.getString(Identity) != identity || conversation == null || message == null ||
                !accepts(MessageAlertTarget(
                    messageId = message, sequence = extras.getLong(Sequence),
                    conversationId = conversation, snapshotEpoch = extras.getLong(Snapshot),
                ))
            ) manager.cancel(item.tag, item.id)
        }
    }
}
