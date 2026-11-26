package local.aichat.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.WindowCompat
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import kotlinx.coroutines.flow.StateFlow
import local.aichat.platform.MessageDestination

private const val PENDING_NOTIFICATION_DESTINATION_KEY = "local.aichat.pending_notification_destination"

/** 跨配置变更与进程恢复保存单份通知待跳转目标。 */
internal class NotificationDestinationStore(savedState: SavedStateHandle) : ViewModel() {
    private val stored = savedState.getMutableStateFlow<ArrayList<String>?>(
        key = PENDING_NOTIFICATION_DESTINATION_KEY,
        initialValue = null,
    )

    val state: StateFlow<ArrayList<String>?> = stored

    fun destination(raw: ArrayList<String>? = stored.value): MessageDestination? =
        if (raw != null && raw.size == 2) {
            MessageDestination(identity = raw[0], conversationId = raw[1])
        } else {
            null
        }

    fun set(target: MessageDestination?) {
        stored.value = target?.let { arrayListOf(it.identity, it.conversationId) }
    }

    fun clear(expected: MessageDestination?) {
        if (expected != null && destination(stored.value) == expected) {
            stored.value = null
        }
    }
}

/** Activity 只负责系统生命周期和页面入口。 */
class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels()
    private val pendingDestination: NotificationDestinationStore by viewModels()
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val preference by lazy { getSharedPreferences("notification_permission", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SingletonImageLoader.setSafe { context ->
            ImageLoader.Builder(context).components {
                if (Build.VERSION.SDK_INT >= 28) add(AnimatedImageDecoder.Factory())
                else add(GifDecoder.Factory())
            }.build()
        }
        enableEdgeToEdge(
            statusBarStyle =
                SystemBarStyle.auto(lightScrim = Color.TRANSPARENT, darkScrim = Color.TRANSPARENT),
            navigationBarStyle =
                SystemBarStyle.auto(lightScrim = Color.TRANSPARENT, darkScrim = Color.TRANSPARENT),
        )
        if (savedInstanceState == null) pendingDestination.set(MessageDestination.from(intent))
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val rawDestination by pendingDestination.state.collectAsStateWithLifecycle()
            val target = pendingDestination.destination(rawDestination)
            val media = PageMedia(account = state.accountScope, connected = state.connected)
            CompositionLocalProvider(LocalPageMedia provides media) {
                AppNavigation(
                    state = state,
                    model = model,
                    notificationDestination = target,
                    clearDestination = { pendingDestination.clear(target) },
                    requestNotifications = { requestNotifications(automatic = true) },
                    notificationSettings = { requestNotifications(automatic = false) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingDestination.set(MessageDestination.from(intent))
    }

    private fun requestNotifications(automatic: Boolean) {
        val asked = preference.getBoolean("asked", false)
        val missing = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (missing && (!asked || !automatic && shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            preference.edit().putBoolean("asked", true).apply()
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (!automatic) {
            startActivity(model.notifications.settings())
        }
    }

    override fun onStart() {
        super.onStart()
        model.resume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        // 系统选择器和预览窗口退出时，恢复当前页面的系统栏对比度。
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val light = night != Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    override fun onStop() {
        model.pause()
        super.onStop()
    }
}
