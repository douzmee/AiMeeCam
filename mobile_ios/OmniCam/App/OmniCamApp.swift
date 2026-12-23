import SwiftUI
import UIKit

/// UIApplicationDelegate managing dynamic orientation policy (Auto / 16:9 / 9:16) and keeping the display awake.
final class OmniCamAppDelegate: NSObject, UIApplicationDelegate {
    static var orientationLock: UIInterfaceOrientationMask = .landscape

    static func applyOrientationPolicy(_ mode: OutputOrientationMode) {
        switch mode {
        case .landscape:
            orientationLock = .landscape
        case .portrait:
            orientationLock = .portrait
        case .auto:
            orientationLock = .allButUpsideDown
        }

        DispatchQueue.main.async {
            if #available(iOS 16.0, *) {
                for scene in UIApplication.shared.connectedScenes {
                    if let windowScene = scene as? UIWindowScene {
                        windowScene.requestGeometryUpdate(.iOS(interfaceOrientations: orientationLock)) { _ in }
                        windowScene.windows.first?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                    }
                }
            } else {
                switch mode {
                case .landscape:
                    UIDevice.current.setValue(UIInterfaceOrientation.landscapeRight.rawValue, forKey: "orientation")
                case .portrait:
                    UIDevice.current.setValue(UIInterfaceOrientation.portrait.rawValue, forKey: "orientation")
                case .auto:
                    break
                }
                UIViewController.attemptRotationToDeviceOrientation()
            }
        }
    }

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        application.isIdleTimerDisabled = true
        UIDevice.current.isBatteryMonitoringEnabled = true
        return true
    }

    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        return Self.orientationLock
    }
}

@main
struct OmniCamApp: App {
    @UIApplicationDelegateAdaptor(OmniCamAppDelegate.self) private var appDelegate
    @StateObject private var viewModel = OmniCamViewModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView(viewModel: viewModel)
                .preferredColorScheme(.dark)
                .statusBar(hidden: true)
                .hideHomeIndicatorCompat()
                .onAppear {
                    UIApplication.shared.isIdleTimerDisabled = true
                    viewModel.onAppAppear()
                }
                .onChange(of: scenePhase) { newPhase in
                    switch newPhase {
                    case .active:
                        UIApplication.shared.isIdleTimerDisabled = true
                        viewModel.syncInterfaceOrientation()
                    case .background:
                        viewModel.handleEnterBackground()
                    default:
                        break
                    }
                }
        }
    }
}

private extension View {
    @ViewBuilder
    func hideHomeIndicatorCompat() -> some View {
        if #available(iOS 16.0, *) {
            self.persistentSystemOverlays(.hidden)
        } else {
            self
        }
    }
}
