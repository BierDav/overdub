import androidx.compose.ui.window.ComposeUIViewController
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.cinterop.autoreleasepool
import platform.Foundation.NSStringFromClass
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDelegateProtocol
import platform.UIKit.UIApplicationDelegateProtocolMeta
import platform.UIKit.UIApplicationMain
import platform.UIKit.UIResponder
import platform.UIKit.UIResponderMeta
import platform.UIKit.UIScreen
import platform.UIKit.UIWindow

/** An app without an Xcode project: `./gradlew iosSimulatorApp` packs it. */
@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
fun main() {
    autoreleasepool { UIApplicationMain(0, null, null, NSStringFromClass(AppDelegate)) }
}

@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
class AppDelegate @OverrideInit constructor() : UIResponder(), UIApplicationDelegateProtocol {
    companion object : UIResponderMeta(), UIApplicationDelegateProtocolMeta

    private var screen: UIWindow? = null

    override fun window() = screen

    override fun setWindow(window: UIWindow?) {
        screen = window
    }

    override fun application(
        application: UIApplication,
        didFinishLaunchingWithOptions: Map<Any?, *>?,
    ): Boolean {
        screen =
            UIWindow(frame = UIScreen.mainScreen.bounds).apply {
                rootViewController = ComposeUIViewController { OverdubDev(OverdubApp) { App() } }
                makeKeyAndVisible()
            }
        return true
    }
}
