import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeUIViewController
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.cinterop.autoreleasepool
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSStringFromClass
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDelegateProtocol
import platform.UIKit.UIApplicationDelegateProtocolMeta
import platform.UIKit.UIApplicationMain
import platform.UIKit.UIResponder
import platform.UIKit.UIResponderMeta
import platform.UIKit.UIScene
import platform.UIKit.UISceneConfiguration
import platform.UIKit.UISceneConnectionOptions
import platform.UIKit.UISceneSession
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.UIWindowSceneDelegateProtocol
import platform.UIKit.UIWindowSceneDelegateProtocolMeta
import platform.darwin.DISPATCH_QUEUE_PRIORITY_HIGH
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue

/**
 * Runs the command that it was started with and shows what it prints. Nobody has to touch the
 * phone, see `iphone` in run.py.
 */
@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
fun main() {
    autoreleasepool { UIApplicationMain(0, null, null, NSStringFromClass(AppDelegate)) }
}

private val lines = mutableStateListOf<String>()

private fun show(line: String) {
    println(line)
    dispatch_async(dispatch_get_main_queue()) { lines += line }
}

@OptIn(ExperimentalForeignApi::class)
private fun run() {
    val arguments = NSProcessInfo.processInfo.arguments.drop(1).map { it.toString() }
    val files =
        NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
    val bundle = NSBundle.mainBundle.bundlePath
    execute(arguments, files.first().toString(), { read("$bundle/$it") }, ::show)
    show("done")
}

@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
class AppDelegate @OverrideInit constructor() : UIResponder(), UIApplicationDelegateProtocol {
    companion object : UIResponderMeta(), UIApplicationDelegateProtocolMeta

    override fun application(
        application: UIApplication,
        configurationForConnectingSceneSession: UISceneSession,
        options: UISceneConnectionOptions,
    ): UISceneConfiguration =
        UISceneConfiguration(null, configurationForConnectingSceneSession.role).apply {
            delegateClass = SceneDelegate
        }
}

/** Since iOS 27 an app has to make its window here. */
@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
class SceneDelegate @OverrideInit constructor() : UIResponder(), UIWindowSceneDelegateProtocol {
    companion object : UIResponderMeta(), UIWindowSceneDelegateProtocolMeta

    private var screen: UIWindow? = null

    override fun window() = screen

    override fun setWindow(window: UIWindow?) {
        screen = window
    }

    override fun scene(
        scene: UIScene,
        willConnectToSession: UISceneSession,
        options: UISceneConnectionOptions,
    ) {
        UIApplication.sharedApplication.idleTimerDisabled = true
        screen =
            UIWindow(windowScene = scene as UIWindowScene).apply {
                rootViewController = ComposeUIViewController {
                    Text(lines.joinToString("\n"), Modifier.fillMaxSize().padding(24.dp, 64.dp))
                }
                makeKeyAndVisible()
            }
        // The speed run draws with Compose, which has to stay on the thread of the visible UI. The
        // others would block it, and an update that hangs should look like one.
        val isSpeed = "speed" in NSProcessInfo.processInfo.arguments
        val queue =
            if (isSpeed) dispatch_get_main_queue()
            else dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_HIGH.toLong(), 0u)
        dispatch_async(queue) { run() }
    }
}
