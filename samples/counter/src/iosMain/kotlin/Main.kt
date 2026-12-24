import androidx.compose.ui.window.ComposeUIViewController
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.cinterop.autoreleasepool
import platform.Foundation.NSBundle
import platform.Foundation.NSStringFromClass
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

/** An app without an Xcode project: `./gradlew iosSimulatorApp` or `iosApp` packs it. */
@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
fun main() {
    autoreleasepool { UIApplicationMain(0, null, null, NSStringFromClass(AppDelegate)) }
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
        screen =
            UIWindow(windowScene = scene as UIWindowScene).apply {
                val server = NSBundle.mainBundle.objectForInfoDictionaryKey("OverdubServer")
                rootViewController = ComposeUIViewController {
                    OverdubDev(OverdubApp, server.toString()) { App() }
                }
                makeKeyAndVisible()
            }
    }
}
