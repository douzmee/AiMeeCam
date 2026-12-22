import SwiftUI
import UIKit

/// UIApplicationDelegate enforcing strict Landscape-only orientation lock and keeping the display awake.
final class OmniCamAppDelegate: NSObject, UIApplicationDelegate {
    static var orientationLock: UIInterfaceOrientationMask = .landscape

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
