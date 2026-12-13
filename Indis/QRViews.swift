import AVFoundation
import CoreImage.CIFilterBuiltins
import SwiftUI

/// QR 코드 그림 (CoreImage로 만들어서 픽셀이 뭉개지지 않게 확대)
struct QRCodeImage: View {
    let content: String

    var body: some View {
        if let image = QRCodeImage.make(content) {
            Image(uiImage: image)
                .interpolation(.none)
                .resizable()
                .scaledToFit()
                .accessibilityLabel("QR 코드")
        } else {
            Text("QR 코드를 만들 수 없어요")
                .foregroundStyle(Theme.subtle)
        }
    }

    static func make(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 10, y: 10))
        guard let cg = CIContext().createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}

/// 기기 QR 코드 보기 (세탁기에 붙이는 용도)
struct MachineQRSheet: View {
    let title: String
    let content: String
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                Text(title)
                    .font(.title3.weight(.bold))
                    .foregroundStyle(Theme.ink)
                QRCodeImage(content: content)
                    .frame(width: 240, height: 240)
                    .padding(12)
                    .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
                Text("세탁기에 붙여 두면 앱이 없는 사람도 카메라로 찍어서 웹에서 이 기기 상태와 남은 시간을 볼 수 있어요. 앱의 'QR 스캔'으로 찍으면 앱에서 바로 이 화면이 열려요.")
                    .font(.footnote)
                    .foregroundStyle(Theme.subtle)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 24)
                if let url = URL(string: content) {
                    Link("웹으로 보기", destination: url)
                        .font(.subheadline.weight(.semibold))
                }
                Spacer()
            }
            .padding(.top, 24)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("닫기") { dismiss() } }
            }
        }
    }
}

/// 카메라로 세탁기 QR 스캔하는 화면
struct QRScannerSheet: View {
    let onFound: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var failure: String?

    var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()
                if let failure {
                    Text(failure)
                        .foregroundStyle(.white)
                        .multilineTextAlignment(.center)
                        .padding(32)
                } else {
                    QRCameraView(
                        onFound: { code in
                            onFound(code)
                            dismiss()
                        },
                        onFailure: { failure = $0 }
                    )
                    .ignoresSafeArea()
                    RoundedRectangle(cornerRadius: 20)
                        .strokeBorder(Color.white, lineWidth: 3)
                        .frame(width: 240, height: 240)
                    VStack {
                        Spacer()
                        Text("세탁기에 붙은 QR 코드를 네모 안에 맞춰 주세요")
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.white)
                            .padding(.bottom, 40)
                    }
                }
            }
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("닫기") { dismiss() }.tint(.white)
                }
            }
        }
    }
}

/// AVFoundation 카메라 미리보기 + QR 인식
struct QRCameraView: UIViewControllerRepresentable {
    let onFound: (String) -> Void
    let onFailure: (String) -> Void

    func makeUIViewController(context: Context) -> QRCameraController {
        let vc = QRCameraController()
        vc.onFound = onFound
        vc.onFailure = onFailure
        return vc
    }

    func updateUIViewController(_ vc: QRCameraController, context: Context) {}
}

final class QRCameraController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onFound: ((String) -> Void)?
    var onFailure: ((String) -> Void)?

    private let session = AVCaptureSession()
    private var preview: AVCaptureVideoPreviewLayer?
    private var found = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            setUp()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                DispatchQueue.main.async {
                    granted ? self.setUp() : self.onFailure?("카메라 권한이 필요해요.\n설정 → 인디스에서 카메라를 허용해 주세요.")
                }
            }
        default:
            onFailure?("카메라 권한이 필요해요.\n설정 → 인디스에서 카메라를 허용해 주세요.")
        }
    }

    private func setUp() {
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else {
            onFailure?("카메라를 쓸 수 없어요.\n(시뮬레이터에서는 카메라가 없어요)")
            return
        }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else {
            onFailure?("QR 인식을 시작할 수 없어요")
            return
        }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]

        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        preview = layer
        DispatchQueue.global(qos: .userInitiated).async { self.session.startRunning() }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if session.isRunning {
            DispatchQueue.global(qos: .userInitiated).async { self.session.stopRunning() }
        }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject],
                        from connection: AVCaptureConnection) {
        guard !found,
              let code = (metadataObjects.first as? AVMetadataMachineReadableCodeObject)?.stringValue else { return }
        found = true
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        onFound?(code)
    }
}
