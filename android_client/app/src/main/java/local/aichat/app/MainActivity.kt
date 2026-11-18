package local.aichat.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels

/** Activity 只负责系统生命周期和页面入口。 */
class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle =
                SystemBarStyle.light(scrim = Color.TRANSPARENT, darkScrim = Color.BLACK),
            navigationBarStyle =
                SystemBarStyle.light(scrim = Color.TRANSPARENT, darkScrim = Color.BLACK),
        )
        setContent { AppNavigation(model = model) }
    }

    override fun onStart() {
        super.onStart()
        model.resume()
    }

    override fun onStop() {
        model.pause()
        super.onStop()
    }
}
