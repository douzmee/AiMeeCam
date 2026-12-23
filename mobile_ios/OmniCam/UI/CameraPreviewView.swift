import AVFoundation
import SwiftUI
import UIKit

/// Hardware-accelerated `AVCaptureVideoPreviewLayer` locked to Landscape with Stealth disable,
/// Tap-to-Focus, and smooth Two-Finger Pinch-to-Zoom.
public struct CameraPreviewView: UIViewRepresentable {
    public let session: AVCaptureSession
    public let videoOrientation: AVCaptureVideoOrientation
    public let stealthActive: Bool
    public let isMirrored: Bool
    public let onTapToFocus: (CGPoint) -> Void
    public let onPinchZoomBegan: () -> Void
    public let onPinchZoomChanged: (CGFloat) -> Void
    public let onPinchZoomEnded: () -> Void

    public func makeUIView(context: Context) -> PreviewContainerView {
        let view = PreviewContainerView()
        view.backgroundColor = .black
        view.videoPreviewLayer.session = session
        view.videoPreviewLayer.videoGravity = .resizeAspectFill
        view.onTap = onTapToFocus
        view.onPinchBegan = onPinchZoomBegan
        view.onPinchChanged = onPinchZoomChanged
        view.onPinchEnded = onPinchZoomEnded
        updateConnection(view)
        return view
    }

    public func updateUIView(_ uiView: PreviewContainerView, context: Context) {
        if uiView.videoPreviewLayer.session !== session {
            uiView.videoPreviewLayer.session = session
        }
        uiView.onTap = onTapToFocus
        uiView.onPinchBegan = onPinchZoomBegan
        uiView.onPinchChanged = onPinchZoomChanged
        uiView.onPinchEnded = onPinchZoomEnded
        updateConnection(uiView)
    }

    private func updateConnection(_ view: PreviewContainerView) {
        guard let conn = view.videoPreviewLayer.connection else { return }
        if conn.isVideoOrientationSupported {
            conn.videoOrientation = videoOrientation
        }
        if conn.isVideoMirroringSupported {
            conn.automaticallyAdjustsVideoMirroring = false
            conn.isVideoMirrored = isMirrored
        }
        // Disable preview layer connection in Stealth Mode to save GPU/battery while VideoToolbox keeps encoding!
        conn.isEnabled = !stealthActive
    }
}

public final class PreviewContainerView: UIView {
    public var onTap: ((CGPoint) -> Void)?
    public var onPinchBegan: (() -> Void)?
    public var onPinchChanged: ((CGFloat) -> Void)?
    public var onPinchEnded: (() -> Void)?

    public override class var layerClass: AnyClass {
        AVCaptureVideoPreviewLayer.self
    }

    public var videoPreviewLayer: AVCaptureVideoPreviewLayer {
        guard let layer = self.layer as? AVCaptureVideoPreviewLayer else {
            fatalError("Expected AVCaptureVideoPreviewLayer")
        }
        return layer
    }

    public override init(frame: CGRect) {
        super.init(frame: frame)
        let tap = UITapGestureRecognizer(target: self, action: #selector(handleTap(_:)))
        let pinch = UIPinchGestureRecognizer(target: self, action: #selector(handlePinch(_:)))
        tap.require(toFail: pinch)
        addGestureRecognizer(tap)
        addGestureRecognizer(pinch)
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
    }

    @objc private func handleTap(_ recognizer: UITapGestureRecognizer) {
        let pt = recognizer.location(in: self)
        let w = max(bounds.width, 1.0)
        let h = max(bounds.height, 1.0)
        let normalized = CGPoint(x: pt.x / w, y: pt.y / h)
        onTap?(normalized)
    }

    @objc private func handlePinch(_ recognizer: UIPinchGestureRecognizer) {
        switch recognizer.state {
        case .began:
            onPinchBegan?()
        case .changed:
            onPinchChanged?(recognizer.scale)
        case .ended, .cancelled, .failed:
            onPinchEnded?()
        default:
            break
        }
    }
}
