import AVFoundation
import SwiftUI
import UIKit

/// Hardware-accelerated `AVCaptureVideoPreviewLayer` locked to Landscape with Stealth preview disable & Tap-to-Focus.
public struct CameraPreviewView: UIViewRepresentable {
    public let session: AVCaptureSession
    public let videoOrientation: AVCaptureVideoOrientation
    public let stealthActive: Bool
    public let onTapToFocus: (CGPoint) -> Void

    public func makeUIView(context: Context) -> PreviewContainerView {
        let view = PreviewContainerView()
        view.backgroundColor = .black
        view.videoPreviewLayer.session = session
        view.videoPreviewLayer.videoGravity = .resizeAspectFill
        view.onTap = onTapToFocus
        updateConnection(view)
        return view
    }

    public func updateUIView(_ uiView: PreviewContainerView, context: Context) {
        if uiView.videoPreviewLayer.session !== session {
            uiView.videoPreviewLayer.session = session
        }
        uiView.onTap = onTapToFocus
        updateConnection(uiView)
    }

    private func updateConnection(_ view: PreviewContainerView) {
        guard let conn = view.videoPreviewLayer.connection else { return }
        if conn.isVideoOrientationSupported {
            conn.videoOrientation = videoOrientation
        }
        // Disable preview layer connection in Stealth Mode to save GPU/battery while VideoToolbox keeps encoding!
        conn.isEnabled = !stealthActive
    }
}

public final class PreviewContainerView: UIView {
    public var onTap: ((CGPoint) -> Void)?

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
        addGestureRecognizer(tap)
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
}
