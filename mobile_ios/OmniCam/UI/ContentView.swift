import SwiftUI
import UIKit

public struct ContentView: View {
    @ObservedObject var viewModel: OmniCamViewModel
    @State private var showSettingsSheet: Bool = false
    @State private var showExposurePanel: Bool = false

    public init(viewModel: OmniCamViewModel) {
        self.viewModel = viewModel
    }

    public var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if viewModel.cameraPermissionGranted {
                // Fullscreen Landscape Camera Preview (Tap-to-Focus + Two-Finger Pinch-to-Zoom)
                CameraPreviewView(
                    session: viewModel.cameraManager.session,
                    videoOrientation: viewModel.lockedVideoOrientation,
                    stealthActive: viewModel.stealthActive,
                    isMirrored: viewModel.isMirrored,
                    onTapToFocus: { pt in
                        viewModel.handleTapToFocus(normalizedPoint: pt)
                    },
                    onPinchZoomBegan: {
                        viewModel.handlePinchZoomBegan()
                    },
                    onPinchZoomChanged: { scale in
                        viewModel.handlePinchZoomChanged(scale: scale)
                    },
                    onPinchZoomEnded: {
                        viewModel.handlePinchZoomEnded()
                    }
                )
                .ignoresSafeArea()

                // Framing Grid Overlay (Rule of Thirds 3x3 & 9:16 Safe Zone)
                if !viewModel.stealthActive && viewModel.gridMode > 0 {
                    FramingGridOverlay(mode: viewModel.gridMode)
                        .ignoresSafeArea()
                        .allowsHitTesting(false)
                }

                // Floating Zoom Badge during Pinch-to-Zoom
                if !viewModel.stealthActive && viewModel.showZoomBadge {
                    Text(String(format: "%.1fx", viewModel.currentZoom))
                        .font(.title3.monospacedDigit().weight(.bold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 8)
                        .background(Color.black.opacity(0.72), in: Capsule())
                        .allowsHitTesting(false)
                }

                // Tap-to-Focus Reticle Overlay
                if let pt = viewModel.focusReticlePoint, !viewModel.stealthActive {
                    GeometryReader { geo in
                        RoundedRectangle(cornerRadius: 6)
                            .stroke(Color.yellow, lineWidth: 2)
                            .frame(width: 64, height: 64)
                            .position(x: pt.x * geo.size.width, y: pt.y * geo.size.height)
                    }
                    .allowsHitTesting(false)
                }

                // Tally Light Fullscreen Border (Program = Red #EF4444, Preview = Green #22C55E)
                if !viewModel.stealthActive, let tallyColor = tallyBorderColor {
                    Rectangle()
                        .stroke(tallyColor, lineWidth: 6)
                        .ignoresSafeArea()
                        .allowsHitTesting(false)
                }

                // Pro Broadcast Dark HUD
                if !viewModel.stealthActive {
                    broadcastHUD
                }

                // Remote Standby Overlay
                if viewModel.standbyActive && !viewModel.stealthActive {
                    standbyOverlay
                }

                // Stealth Black Screen Overlay (OLED-Off, Double-Tap to Wake)
                if viewModel.stealthActive {
                    stealthOverlay
                }
            } else {
                cameraPermissionView
            }
        }
        .sheet(isPresented: $showSettingsSheet) {
            ServerSettingsSheet(viewModel: viewModel)
                .preferredColorScheme(.dark)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIDevice.orientationDidChangeNotification)) { _ in
            viewModel.syncInterfaceOrientation()
        }
    }

    // MARK: - Broadcast HUD (Landscape Layout)

    private var broadcastHUD: some View {
        VStack(spacing: 0) {
            topStatusBar
                .padding(.horizontal, 16)
                .padding(.top, 10)

            if !viewModel.bannerMessage.isEmpty {
                Text(viewModel.bannerMessage)
                    .font(.caption.weight(.semibold))
                    .foregroundColor(.yellow)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 4)
                    .background(Color.black.opacity(0.72), in: Capsule())
                    .padding(.top, 6)
            }

            Spacer()

            bottomControlDock
                .padding(.horizontal, 16)
                .padding(.bottom, 12)
        }
    }

    private var topStatusBar: some View {
        HStack(spacing: 8) {
            // Tally + Connection Status Pill (always pinned left)
            HStack(spacing: 6) {
                Circle()
                    .fill(statusDotColor)
                    .frame(width: 9, height: 9)
                Text(tallyBadgeText)
                    .font(.caption.weight(.bold))
                    .foregroundColor(.white)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(tallyBadgeBackground, in: Capsule())

            // Horizontally scrollable middle pills so Portrait (375pt) never clips Settings/Stealth buttons
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    // Slot & Server IP Indicator
                    Button {
                        showSettingsSheet = true
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "network")
                                .font(.caption.weight(.semibold))
                            Text(serverSummaryText)
                                .font(.caption.monospacedDigit().weight(.semibold))
                        }
                        .foregroundColor(.white.opacity(0.92))
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Color(red: 0.08, green: 0.11, blue: 0.17).opacity(0.85), in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                    }

                    // Live FPS / Bitrate / Latency Telemetry Pill
                    HStack(spacing: 10) {
                        Text("\(viewModel.selectedResolution.shortLabel)\(viewModel.selectedFps)")
                            .font(.caption2.weight(.bold))
                            .foregroundColor(.cyan)

                        Text(String(format: "%.1f fps", viewModel.actualFps))
                            .font(.caption.monospacedDigit().weight(.bold))
                            .foregroundColor(viewModel.actualFps >= Double(viewModel.selectedFps) * 0.9 ? .green : .white)

                        Text(String(format: "%.1f Mbps", viewModel.actualBitrateMbps))
                            .font(.caption.monospacedDigit().weight(.bold))
                            .foregroundColor(.blue.opacity(0.95))

                        if viewModel.isHubConnected {
                            Text("\(viewModel.latencyMs)ms")
                                .font(.caption2.monospacedDigit())
                                .foregroundColor(.gray)
                        }

                        Divider()
                            .frame(height: 12)
                            .background(Color.white.opacity(0.25))

                        Text("BAT \(viewModel.batteryPct)%\(viewModel.isCharging ? "+" : "")")
                            .font(.caption2.monospacedDigit())
                            .foregroundColor(viewModel.batteryPct <= 20 ? .red : .white.opacity(0.8))

                        Text(String(format: "%.0f°C", viewModel.thermalC))
                            .font(.caption2.monospacedDigit())
                            .foregroundColor(viewModel.thermalC >= 42.0 ? .red : .white.opacity(0.75))
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Color(red: 0.07, green: 0.09, blue: 0.14).opacity(0.86), in: Capsule())
                    .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))
                }
            }

            // Stealth Mode Button (always pinned right)
            Button {
                viewModel.setStealthMode(true)
            } label: {
                Image(systemName: "moon.fill")
                    .font(.subheadline)
                    .foregroundColor(.white.opacity(0.9))
                    .frame(width: 34, height: 34)
                    .background(Color(red: 0.08, green: 0.11, blue: 0.17).opacity(0.85), in: Circle())
                    .overlay(Circle().stroke(Color.white.opacity(0.14), lineWidth: 1))
            }

            // Settings Button (always pinned right)
            Button {
                showSettingsSheet = true
            } label: {
                Image(systemName: "gearshape.fill")
                    .font(.subheadline)
                    .foregroundColor(.white.opacity(0.9))
                    .frame(width: 34, height: 34)
                    .background(Color(red: 0.08, green: 0.11, blue: 0.17).opacity(0.85), in: Circle())
                    .overlay(Circle().stroke(Color.white.opacity(0.14), lineWidth: 1))
            }
        }
    }

    private var bottomControlDock: some View {
        VStack(spacing: 8) {
            // Exposure Compensation (EV Slider + -/+ + AE Lock)
            if showExposurePanel {
                HStack(spacing: 10) {
                    Text("EV")
                        .font(.caption.weight(.bold))
                        .foregroundColor(.white.opacity(0.7))

                    Button {
                        viewModel.stepExposureEV(delta: -0.3)
                    } label: {
                        Image(systemName: "minus")
                            .font(.caption.weight(.bold))
                            .foregroundColor(.white)
                            .frame(width: 28, height: 28)
                            .background(Color.white.opacity(0.14), in: Circle())
                    }

                    Slider(
                        value: Binding(
                            get: { viewModel.currentEV },
                            set: { viewModel.updateExposureEV($0) }
                        ),
                        in: viewModel.minEV...viewModel.maxEV
                    )
                    .tint(.yellow)
                    .frame(maxWidth: 240)

                    Button {
                        viewModel.stepExposureEV(delta: 0.3)
                    } label: {
                        Image(systemName: "plus")
                            .font(.caption.weight(.bold))
                            .foregroundColor(.white)
                            .frame(width: 28, height: 28)
                            .background(Color.white.opacity(0.14), in: Circle())
                    }

                    // Tap EV value to reset to 0.0 EV
                    Button {
                        viewModel.resetExposureEV()
                    } label: {
                        Text(String(format: "%+.1f EV", viewModel.currentEV))
                            .font(.caption.monospacedDigit().weight(.bold))
                            .foregroundColor(abs(viewModel.currentEV) < 0.05 ? .white.opacity(0.85) : .yellow)
                            .frame(width: 62)
                            .padding(.vertical, 4)
                            .background(Color.white.opacity(0.10), in: RoundedRectangle(cornerRadius: 6))
                    }

                    Divider()
                        .frame(height: 18)
                        .background(Color.white.opacity(0.22))

                    // Hardware AE Lock Toggle
                    Button {
                        viewModel.toggleAELock()
                    } label: {
                        HStack(spacing: 4) {
                            Image(systemName: viewModel.aeLocked ? "lock.fill" : "lock.open.fill")
                                .font(.caption2.weight(.bold))
                            Text(viewModel.aeLocked ? "AE LOCKED" : "AE AUTO")
                                .font(.caption.weight(.bold))
                        }
                        .foregroundColor(viewModel.aeLocked ? .black : .white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(
                            viewModel.aeLocked ? Color.yellow : Color.white.opacity(0.14),
                            in: Capsule()
                        )
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 7)
                .background(Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84), in: Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))
            }

            // Manual Focus Slider Panel (1-tap MACRO / INF buttons + continuous slider)
            if viewModel.manualFocusEnabled {
                HStack(spacing: 8) {
                    Button {
                        viewModel.updateManualFocusDistance(0.0)
                    } label: {
                        Text("MACRO")
                            .font(.caption2.weight(.bold))
                            .foregroundColor(viewModel.manualFocusDistance <= 0.05 ? .black : .white.opacity(0.85))
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(
                                viewModel.manualFocusDistance <= 0.05 ? Color.cyan : Color.white.opacity(0.14),
                                in: Capsule()
                            )
                    }

                    Slider(
                        value: Binding(
                            get: { viewModel.manualFocusDistance },
                            set: { viewModel.updateManualFocusDistance($0) }
                        ),
                        in: 0.0...1.0
                    )
                    .tint(.cyan)
                    .frame(maxWidth: 220)

                    Button {
                        viewModel.updateManualFocusDistance(1.0)
                    } label: {
                        Text(String(format: "INF %.2f", viewModel.manualFocusDistance))
                            .font(.caption2.monospacedDigit().weight(.bold))
                            .foregroundColor(viewModel.manualFocusDistance >= 0.95 ? .black : .cyan)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(
                                viewModel.manualFocusDistance >= 0.95 ? Color.cyan : Color.white.opacity(0.12),
                                in: Capsule()
                            )
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 7)
                .background(Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84), in: Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))
            }

            // Main Action Row: Horizontally Scrollable Pro Controls + Fixed Start/Stop Button
            HStack(spacing: 8) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        // Seamless Lens Switcher (0.5x / 1x / Tele / Front; tapping active lens resets zoom to 1.0x)
                        HStack(spacing: 4) {
                            ForEach(viewModel.availableLenses) { lens in
                                let selected = (viewModel.activeLens?.id == lens.id)
                                let showLiveZoom = selected && viewModel.currentZoom > 1.05
                                Button {
                                    viewModel.selectLens(lens)
                                } label: {
                                    Text(showLiveZoom ? String(format: "%.1fx", viewModel.currentZoom) : lens.label)
                                        .font(.caption.monospacedDigit().weight(.bold))
                                        .foregroundColor(selected ? .black : .white.opacity(0.9))
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 7)
                                        .background(
                                            selected ? Color.white : Color.white.opacity(0.14),
                                            in: Capsule()
                                        )
                                }
                            }

                            Button {
                                viewModel.flipFrontBack()
                            } label: {
                                Image(systemName: "arrow.triangle.2.circlepath.camera.fill")
                                    .font(.caption.weight(.bold))
                                    .foregroundColor(.white)
                                    .padding(.horizontal, 9)
                                    .padding(.vertical, 7)
                                    .background(Color.white.opacity(0.16), in: Capsule())
                            }
                        }
                        .padding(.horizontal, 6)
                        .padding(.vertical, 4)
                        .background(Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84), in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))

                        // Exposure Panel Toggle
                        Button {
                            withAnimation(.easeInOut(duration: 0.15)) {
                                showExposurePanel.toggle()
                            }
                        } label: {
                            Text(String(format: "EV %+.1f", viewModel.currentEV))
                                .font(.caption.monospacedDigit().weight(.bold))
                                .foregroundColor(showExposurePanel ? .black : .white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(
                                    showExposurePanel ? Color.yellow : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                    in: Capsule()
                                )
                                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        }

                        // AE Lock
                        Button {
                            viewModel.toggleAELock()
                        } label: {
                            Text(viewModel.aeLocked ? "AE🔒" : "AE")
                                .font(.caption.weight(.bold))
                                .foregroundColor(viewModel.aeLocked ? .black : .white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(
                                    viewModel.aeLocked ? Color.yellow : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                    in: Capsule()
                                )
                                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        }

                        // AWB Lock (Prevents color tint shifting)
                        Button {
                            viewModel.toggleAWBLock()
                        } label: {
                            Text(viewModel.awbLocked ? "AWB🔒" : "AWB")
                                .font(.caption.weight(.bold))
                                .foregroundColor(viewModel.awbLocked ? .black : .white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(
                                    viewModel.awbLocked ? Color.orange : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                    in: Capsule()
                                )
                                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        }

                        // AF Lock
                        Button {
                            viewModel.toggleAFLock()
                        } label: {
                            Text(viewModel.afLocked ? "AF🔒" : "AF-C")
                                .font(.caption.weight(.bold))
                                .foregroundColor(viewModel.afLocked ? .black : .white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(
                                    viewModel.afLocked ? Color.cyan : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                    in: Capsule()
                                )
                                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        }

                        // Manual Focus Toggle
                        Button {
                            viewModel.toggleManualFocus()
                        } label: {
                            Text("MF")
                                .font(.caption.weight(.bold))
                                .foregroundColor(viewModel.manualFocusEnabled ? .black : .white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(
                                    viewModel.manualFocusEnabled ? Color.cyan : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                    in: Capsule()
                                )
                                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        }

                        // Framing Grid (OFF / 3x3 / 9:16 Safe Zone)
                        Button {
                            viewModel.cycleGridMode()
                        } label: {
                            Text(viewModel.gridMode == 0 ? "GRID" : (viewModel.gridMode == 1 ? "3×3" : "9:16"))
                                .font(.caption.weight(.bold))
                                .foregroundColor(viewModel.gridMode > 0 ? .black : .white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(
                                    viewModel.gridMode > 0 ? Color.white : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                    in: Capsule()
                                )
                                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        }

                        // LED Torch Toggle
                        if viewModel.torchSupported {
                            Button {
                                viewModel.toggleTorch()
                            } label: {
                                Image(systemName: viewModel.torchEnabled ? "flashlight.on.fill" : "flashlight.off.fill")
                                    .font(.caption.weight(.bold))
                                    .foregroundColor(viewModel.torchEnabled ? .black : .white)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 8)
                                    .background(
                                        viewModel.torchEnabled ? Color.yellow : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                        in: Capsule()
                                    )
                                    .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                            }
                        }

                        // Horizontal Mirror Toggle
                        Button {
                            viewModel.toggleMirror()
                        } label: {
                            Text("FLIP")
                                .font(.caption.weight(.bold))
                                .foregroundColor(viewModel.isMirrored ? .black : .white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 8)
                                .background(
                                    viewModel.isMirrored ? Color.green : Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84),
                                    in: Capsule()
                                )
                                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))
                        }

                        // Quick CAM Slot Picker (C1..C4)
                        HStack(spacing: 4) {
                            ForEach(1...4, id: \.self) { slot in
                                let active = (viewModel.assignedSlotId ?? viewModel.preferredSlot) == slot
                                Button {
                                    viewModel.preferredSlot = slot
                                    if viewModel.isStreaming {
                                        viewModel.stopStreaming()
                                        viewModel.startStreaming()
                                    }
                                } label: {
                                    Text("C\(slot)")
                                        .font(.caption2.weight(.bold))
                                        .foregroundColor(active ? .white : .white.opacity(0.6))
                                        .frame(width: 26, height: 26)
                                        .background(active ? Color.blue : Color.white.opacity(0.10), in: Circle())
                                }
                            }
                        }
                        .padding(.horizontal, 6)
                        .padding(.vertical, 4)
                        .background(Color(red: 0.06, green: 0.08, blue: 0.13).opacity(0.84), in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))
                    }
                }

                // Primary Start / Stop Broadcast Stream Button (Always pinned on the right)
                Button {
                    if viewModel.serverIP.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !viewModel.isStreaming {
                        showSettingsSheet = true
                    } else {
                        viewModel.toggleStreaming()
                    }
                } label: {
                    HStack(spacing: 6) {
                        Image(systemName: viewModel.isStreaming ? "stop.fill" : "dot.radiowaves.left.and.right")
                            .font(.subheadline.weight(.bold))
                        Text(viewModel.isStreaming ? "STOP" : "START")
                            .font(.subheadline.weight(.heavy))
                    }
                    .foregroundColor(.white)
                    .padding(.horizontal, 18)
                    .padding(.vertical, 10)
                    .background(
                        viewModel.isStreaming ? Color(red: 0.86, green: 0.15, blue: 0.15) : Color(red: 0.09, green: 0.64, blue: 0.29),
                        in: Capsule()
                    )
                    .shadow(color: .black.opacity(0.45), radius: 6, y: 2)
                }
            }
        }
    }

    // MARK: - Stealth & Standby & Permission Overlays

    private var stealthOverlay: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            VStack {
                HStack {
                    if viewModel.tallyState.state == "program" {
                        Circle()
                            .fill(Color.red.opacity(0.65))
                            .frame(width: 8, height: 8)
                            .padding(14)
                    }
                    Spacer()
                }
                Spacer()
                Text("STEALTH MODE • DOUBLE-TAP TO WAKE")
                    .font(.caption2.weight(.semibold))
                    .foregroundColor(.white.opacity(0.18))
                    .padding(.bottom, 16)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture(count: 2) {
            viewModel.setStealthMode(false)
        }
    }

    private var standbyOverlay: some View {
        ZStack {
            Color.black.opacity(0.88).ignoresSafeArea()
            VStack(spacing: 8) {
                Image(systemName: "zzz")
                    .font(.largeTitle)
                    .foregroundColor(.yellow)
                Text("REMOTE STANDBY")
                    .font(.headline.weight(.bold))
                    .foregroundColor(.white)
                Text("Camera paused by PC Hub (WebSocket connected)")
                    .font(.caption)
                    .foregroundColor(.gray)
            }
        }
    }

    private var cameraPermissionView: some View {
        VStack(spacing: 14) {
            Image(systemName: "video.slash.fill")
                .font(.system(size: 44))
                .foregroundColor(.red)
            Text("OmniCam ต้องการสิทธิ์ใช้งานกล้อง")
                .font(.headline)
                .foregroundColor(.white)
            Text("กรุณาอนุญาตสิทธิ์กล้องใน Settings > OmniCam เพื่อเริ่มสตรีม 1080p@60fps")
                .font(.subheadline)
                .foregroundColor(.gray)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 32)
            if viewModel.cameraPermissionDenied {
                Button("Open iOS Settings") {
                    if let url = URL(string: UIApplication.openSettingsURLString) {
                        UIApplication.shared.open(url)
                    }
                }
                .buttonStyle(.borderedProminent)
            }
        }
    }

    // MARK: - Styling Helpers

    private var tallyBorderColor: Color? {
        switch viewModel.tallyState.state {
        case "program": return Color(red: 0.94, green: 0.27, blue: 0.27) // #EF4444
        case "preview": return Color(red: 0.13, green: 0.77, blue: 0.37) // #22C55E
        default: return nil
        }
    }

    private var tallyBadgeText: String {
        if !viewModel.isStreaming { return "READY" }
        switch viewModel.tallyState.state {
        case "program": return "LIVE PGM"
        case "preview": return "PREVIEW"
        default: return viewModel.isMediaConnected ? "ONLINE" : "CONNECTING"
        }
    }

    private var tallyBadgeBackground: Color {
        if !viewModel.isStreaming { return Color(red: 0.15, green: 0.19, blue: 0.27).opacity(0.88) }
        switch viewModel.tallyState.state {
        case "program": return Color(red: 0.85, green: 0.15, blue: 0.15)
        case "preview": return Color(red: 0.09, green: 0.50, blue: 0.24)
        default: return viewModel.isMediaConnected ? Color.blue.opacity(0.85) : Color.orange.opacity(0.85)
        }
    }

    private var statusDotColor: Color {
        if !viewModel.isStreaming { return .gray }
        if viewModel.isMediaConnected { return .white }
        return .yellow
    }

    private var serverSummaryText: String {
        let slot = viewModel.assignedSlotId ?? viewModel.preferredSlot
        let ip = viewModel.serverIP.isEmpty ? "Set Server IP" : viewModel.serverIP
        return "CAM \(slot) • \(ip):\(viewModel.serverPortText)"
    }
}

// MARK: - Framing Grid Overlay (Rule of Thirds 3x3 & 9:16 Vertical Safe Zone)

private struct FramingGridOverlay: View {
    let mode: Int // 1 = 3x3, 2 = 3x3 + 9:16 Safe Zone

    var body: some View {
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            ZStack {
                Path { path in
                    // Rule of thirds lines
                    path.move(to: CGPoint(x: w / 3, y: 0))
                    path.addLine(to: CGPoint(x: w / 3, y: h))
                    path.move(to: CGPoint(x: 2 * w / 3, y: 0))
                    path.addLine(to: CGPoint(x: 2 * w / 3, y: h))
                    path.move(to: CGPoint(x: 0, y: h / 3))
                    path.addLine(to: CGPoint(x: w, y: h / 3))
                    path.move(to: CGPoint(x: 0, y: 2 * h / 3))
                    path.addLine(to: CGPoint(x: w, y: 2 * h / 3))
                }
                .stroke(Color.white.opacity(0.32), lineWidth: 1)

                if mode == 2 {
                    let safeW = h * (9.0 / 16.0)
                    let leftX = max(0, (w - safeW) / 2.0)
                    Rectangle()
                        .stroke(Color.yellow.opacity(0.75), style: StrokeStyle(lineWidth: 1.5, dash: [6, 4]))
                        .frame(width: min(safeW, w), height: h)
                        .position(x: leftX + min(safeW, w) / 2.0, y: h / 2.0)
                }
            }
        }
    }
}

// MARK: - Dark Mode Server Settings Sheet

private struct ServerSettingsSheet: View {
    @ObservedObject var viewModel: OmniCamViewModel
    @Environment(\.dismiss) private var dismiss

    @State private var draftResolution: VideoResolutionPreset
    @State private var draftFps: Int
    @State private var draftBitrateMbps: Double
    @State private var draftOrientationMode: OutputOrientationMode

    init(viewModel: OmniCamViewModel) {
        self.viewModel = viewModel
        _draftResolution = State(initialValue: viewModel.selectedResolution)
        _draftFps = State(initialValue: viewModel.selectedFps)
        _draftBitrateMbps = State(initialValue: viewModel.selectedBitrateMbps)
        _draftOrientationMode = State(initialValue: viewModel.orientationMode)
    }

    var body: some View {
        NavigationView {
            Form {
                Section("Video Quality (Synced With PC Hub)") {
                    Picker("Resolution", selection: $draftResolution) {
                        ForEach(VideoResolutionPreset.allCases) { preset in
                            Text(preset.displayName).tag(preset)
                        }
                    }

                    Picker("Frame Rate", selection: $draftFps) {
                        Text("30 fps").tag(30)
                        Text("60 fps").tag(60)
                    }
                    .pickerStyle(.segmented)

                    Picker("Output Orientation", selection: $draftOrientationMode) {
                        ForEach(OutputOrientationMode.allCases) { mode in
                            Text(mode.shortLabel).tag(mode)
                        }
                    }
                    .pickerStyle(.segmented)

                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text("Bitrate (CBR)")
                            Spacer()
                            Text("\(Int(draftBitrateMbps)) Mbps")
                                .font(.subheadline.monospacedDigit().weight(.bold))
                                .foregroundColor(.cyan)
                        }
                        Slider(value: $draftBitrateMbps, in: 5...50, step: 1)
                            .tint(.cyan)
                        Text("แนะนำ: 720p30 = 8 Mbps • 1080p60 = 18 Mbps • 4K = 28–35 Mbps")
                            .font(.caption2)
                            .foregroundColor(.secondary)
                    }

                    Button {
                        viewModel.applyOrientationMode(draftOrientationMode, syncToHub: true)
                        viewModel.applyVideoSettings(
                            resolution: draftResolution,
                            fps: draftFps,
                            bitrateMbps: draftBitrateMbps,
                            syncToHub: true
                        )
                    } label: {
                        Text("Apply Video Settings Now")
                            .fontWeight(.semibold)
                    }
                }

                Section("Python Server (OmniCam PC Hub)") {
                    HStack {
                        Text("Server IP")
                            .frame(width: 90, alignment: .leading)
                        TextField("192.168.1.10", text: $viewModel.serverIP)
                            .keyboardType(.decimalPad)
                            .disableAutocorrection(true)
                            .textInputAutocapitalization(.never)
                    }
                    HStack {
                        Text("Control Port")
                            .frame(width: 90, alignment: .leading)
                        TextField("8765", text: $viewModel.serverPortText)
                            .keyboardType(.numberPad)
                    }
                    Picker("Camera Slot", selection: $viewModel.preferredSlot) {
                        ForEach(1...4, id: \.self) { slot in
                            Text("CAM \(slot) (Media TCP :\(OmniCamProtocolConstants.tcpIngestBasePort + slot))")
                                .tag(slot)
                        }
                    }
                }

                Section("Auto-Discovered PC Hubs (mDNS)") {
                    if viewModel.discoveredHubs.isEmpty {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("Searching _omnicam._tcp.local. ...")
                                .font(.footnote)
                                .foregroundColor(.secondary)
                        }
                    } else {
                        ForEach(viewModel.discoveredHubs) { hub in
                            Button {
                                viewModel.selectDiscoveredHub(hub)
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(hub.name)
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundColor(.white)
                                        Text("\(hub.host):\(hub.port)")
                                            .font(.caption.monospacedDigit())
                                            .foregroundColor(.secondary)
                                    }
                                    Spacer()
                                    if viewModel.serverIP == hub.host {
                                        Image(systemName: "checkmark.circle.fill")
                                            .foregroundColor(.green)
                                    }
                                }
                            }
                        }
                    }
                }

                Section("Low-Latency Engine") {
                    HStack {
                        Text("Encoder Mode")
                        Spacer()
                        Text("H.264 HW CBR • 0 B-Frames • 1s IDR")
                            .font(.footnote)
                            .foregroundColor(.secondary)
                    }
                    HStack {
                        Text("Wire Protocol")
                        Spacer()
                        Text("OMNI-RAW Annex-B (TCP_NODELAY)")
                            .font(.footnote)
                            .foregroundColor(.secondary)
                    }
                }
            }
            .onChange(of: draftResolution) { newRes in
                // Suggest a clean default bitrate when switching presets (user can still adjust slider freely)
                switch newRes {
                case .p720: draftBitrateMbps = (draftFps >= 60) ? 12.0 : 8.0
                case .p1080: draftBitrateMbps = (draftFps >= 60) ? 18.0 : 12.0
                case .p1440: draftBitrateMbps = (draftFps >= 60) ? 24.0 : 18.0
                case .p4k: draftBitrateMbps = (draftFps >= 60) ? 35.0 : 25.0
                }
            }
            .navigationTitle("OmniCam Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button {
                        viewModel.applyOrientationMode(draftOrientationMode, syncToHub: true)
                        viewModel.applyVideoSettings(
                            resolution: draftResolution,
                            fps: draftFps,
                            bitrateMbps: draftBitrateMbps,
                            syncToHub: true
                        )
                        if !viewModel.isStreaming {
                            viewModel.startStreaming()
                        }
                        dismiss()
                    } label: {
                        Text(viewModel.isStreaming ? "Save & Apply" : "Save & Start")
                            .fontWeight(.bold)
                    }
                }
            }
        }
        .navigationViewStyle(.stack)
    }
}
