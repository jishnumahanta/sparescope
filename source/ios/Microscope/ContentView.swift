import AVFoundation
import CoreImage.CIFilterBuiltins
import SwiftUI

struct ContentView: View {
    @EnvironmentObject var camera: CameraController
    @State private var addresses: [String] = []
    @State private var port: UInt16 = 0
    @State private var showQR = true
    @State private var showGrid = false
    @State private var dark = false
    @State private var message = ""

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            CameraPreview(session: camera.session).ignoresSafeArea()
            if showGrid { GridShape().stroke(Color.white.opacity(0.35), lineWidth: 1).ignoresSafeArea().allowsHitTesting(false) }

            VStack(spacing: 0) {
                HStack(alignment: .top) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(urls.isEmpty ? "Join the same Wi-Fi as your computer (or turn on Personal Hotspot)" : "Open in a browser:  " + urls.joined(separator: "   "))
                            .font(.headline).foregroundColor(.white)
                        Text(message.isEmpty ? camera.status : message).font(.caption).foregroundColor(.gray)
                        Text(camera.cameraName).font(.caption2).foregroundColor(.gray)
                    }
                    .padding(8).background(Color.black.opacity(0.6)).cornerRadius(8)
                    Spacer()
                    if showQR, let url = urls.first, let img = qrImage(url) {
                        Image(uiImage: img).interpolation(.none).resizable().frame(width: 130, height: 130)
                            .padding(6).background(Color.white).cornerRadius(6)
                            .onTapGesture { showQR = false }
                    }
                }
                .padding(8)
                Spacer()
                controls
            }

            if dark {
                Color.black.ignoresSafeArea().onTapGesture { setDark(false) }
            }
        }
        .statusBarHidden(true)
        .persistentSystemOverlays(.hidden)
        .onAppear {
            camera.server.onPortReady = { p in port = p; addresses = NetworkInfo.addresses() }
            addresses = NetworkInfo.addresses()
        }
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { _ in
            let a = NetworkInfo.addresses(); if a != addresses { addresses = a }
            if port == 0 { port = camera.server.port }
            camera.server.broadcastState()   // live exposure/focus readout in the viewer
        }
    }

    private var urls: [String] { port == 0 ? [] : addresses.map { "http://\($0):\(port)/" } }

    private var controls: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                Button(camera.manualFocusOn ? "MF" : "AF") { try? camera.set("focusMode", camera.manualFocusOn ? "auto" : "manual") }
                Button("−") { step(-0.005) }
                Slider(value: Binding(get: { camera.focusValue }, set: { v in
                    try? camera.set("focusMode", "manual"); try? camera.set("focus", v)
                }), in: 0...1).frame(width: 220)
                Button("+") { step(0.005) }
                Button("AF lock") { try? camera.command(["c": "afLock"]) { m in DispatchQueue.main.async { message = m["msg"] as? String ?? "" } } }
                Button("Torch") { try? camera.set("torch", !camera.torchOn) }
                Menu("Lens") {
                    ForEach(camera.cameras, id: \.id) { c in Button(c.name) { try? camera.set("camera", c.id) } }
                }
                Button("Grid") { showGrid.toggle() }
                Button("Photo") {
                    try? camera.command(["c": "capture"]) { m in
                        DispatchQueue.main.async { message = (m["t"] as? String) == "photo" ? "Saved \(m["name"] ?? "") to Photos" : "\(m["msg"] ?? "")" }
                    }
                }
                Button("QR") { showQR.toggle() }
                Button("Dark") { setDark(true) }
            }
            .buttonStyle(.bordered).tint(.white)
            .padding(.horizontal, 10).padding(.vertical, 6)
        }
        .background(Color.black.opacity(0.6))
    }

    private func step(_ d: Double) {
        try? camera.set("focusMode", "manual")
        try? camera.set("focus", min(1, max(0, camera.focusValue + d)))
    }

    /// "Stand mode": black screen at the lowest brightness to cut heat while streaming.
    private static var savedBrightness: CGFloat = 0.5
    private func setDark(_ on: Bool) {
        if on { Self.savedBrightness = UIScreen.main.brightness; UIScreen.main.brightness = 0 }
        else { UIScreen.main.brightness = Self.savedBrightness }
        dark = on
    }

    private func qrImage(_ s: String) -> UIImage? {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(s.utf8); f.correctionLevel = "M"
        guard let out = f.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)),
              let cg = CIContext().createCGImage(out, from: out.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}

struct GridShape: Shape {
    func path(in r: CGRect) -> Path {
        var p = Path()
        for i in 1..<10 {
            let x = r.minX + r.width * CGFloat(i) / 10, y = r.minY + r.height * CGFloat(i) / 10
            p.move(to: CGPoint(x: x, y: r.minY)); p.addLine(to: CGPoint(x: x, y: r.maxY))
            p.move(to: CGPoint(x: r.minX, y: y)); p.addLine(to: CGPoint(x: r.maxX, y: y))
        }
        return p
    }
}

/// Live camera preview, kept upright with AVFoundation's rotation coordinator.
struct CameraPreview: UIViewRepresentable {
    let session: AVCaptureSession

    final class PreviewUIView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
        var coordinator: AVCaptureDevice.RotationCoordinator?
        var observation: NSKeyValueObservation?
        var timer: Timer?

        func attach(_ session: AVCaptureSession) {
            previewLayer.session = session
            previewLayer.videoGravity = .resizeAspect
            // The device can change when the lens is switched; re-check once a second.
            timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in self?.updateCoordinator() }
        }

        private var currentDevice: AVCaptureDevice?
        func updateCoordinator() {
            let dev = (previewLayer.session?.inputs.first as? AVCaptureDeviceInput)?.device
            guard dev !== currentDevice, let dev else { return }
            currentDevice = dev
            let c = AVCaptureDevice.RotationCoordinator(device: dev, previewLayer: previewLayer)
            coordinator = c
            apply(c.videoRotationAngleForHorizonLevelPreview)
            observation = c.observe(\.videoRotationAngleForHorizonLevelPreview, options: [.new]) { [weak self] c, _ in
                DispatchQueue.main.async { self?.apply(c.videoRotationAngleForHorizonLevelPreview) }
            }
        }

        private func apply(_ angle: CGFloat) {
            if let conn = previewLayer.connection, conn.isVideoRotationAngleSupported(angle) { conn.videoRotationAngle = angle }
        }
    }

    func makeUIView(context: Context) -> PreviewUIView {
        let v = PreviewUIView()
        v.backgroundColor = .black
        v.attach(session)
        return v
    }

    func updateUIView(_ uiView: PreviewUIView, context: Context) {}
}

enum NetworkInfo {
    /// IPv4 addresses on Wi-Fi (en0) and Personal Hotspot (bridge*) interfaces.
    static func addresses() -> [String] {
        var out: [String] = []
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return out }
        defer { freeifaddrs(ifaddr) }
        for ptr in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let ifa = ptr.pointee
            guard let addr = ifa.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) else { continue }
            let name = String(cString: ifa.ifa_name)
            guard name == "en0" || name.hasPrefix("bridge") || name == "en1" else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                let ip = String(cString: host)
                if !ip.hasPrefix("169.254") { out.append(ip) }
            }
        }
        return Array(Set(out)).sorted()
    }
}
