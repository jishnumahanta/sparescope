import AVFoundation
import CoreImage
import CryptoKit
import ImageIO
import Photos
import UIKit

/// AVFoundation side of the microscope. Runs the capture session, encodes the
/// stream (with the 1:1 "sensor crop"), takes full-resolution photos and applies
/// manual focus / exposure / white balance from the viewer.
final class CameraController: NSObject, ObservableObject, MicroscopeBackend {
    struct Cam {
        let id: String
        let name: String
        let device: AVCaptureDevice
        let minFocusMm: Int
        let manualFocus: Bool
        let manualExposure: Bool
    }

    let session = AVCaptureSession()
    let server = MicroServer()
    private let sessionQueue = DispatchQueue(label: "mscope.session")
    private let videoQueue = DispatchQueue(label: "mscope.video", qos: .userInitiated)
    private let videoOutput = AVCaptureVideoDataOutput()
    private let photoOutput = AVCapturePhotoOutput()
    private let ciContext = CIContext(options: [.cacheIntermediates: false])
    private var input: AVCaptureDeviceInput?
    private lazy var h264 = H264Encoder(ci: ciContext)     // camera queue
    private let readQueue = DispatchQueue(label: "mscope.read", qos: .userInitiated)
    private let jpegQueue = DispatchQueue(label: "mscope.jpeg", qos: .utility)
    private var jpegBusy = false, lastSideJpeg: CFTimeInterval = 0     // camera queue
    private(set) var cameras: [Cam] = []
    private var photoDelegates: [Int64: PhotoDelegate] = [:]
    private var photos: [(String, Data)] = []

    @Published var status = "Starting…"
    @Published var focusValue: Double = 0.5
    @Published var manualFocusOn = false
    @Published var torchOn = false
    @Published var cameraName = ""

    // Settings, shared by the server thread, camera queue and UI. Guarded by `lock`.
    private let lock = NSLock()
    private var settings: [String: Any] = [
        "camera": "", "res": "1080", "q": 65, "fps": 24,
        "focusMode": "auto", "focus": 0.5,
        "aeMode": "auto", "ev": 0, "aeLock": false, "iso": 100, "shutterUs": 10000,
        "awb": "auto", "torch": false, "zoom": 1.0, "fixedFps": false, "autoQ": true,
        "crop": 1, "cx": 0.5, "cy": 0.5,
    ]
    private func get(_ k: String) -> Any? { lock.lock(); defer { lock.unlock() }; return settings[k] }
    private func num(_ k: String, _ d: Double = 0) -> Double {
        switch get(k) { case let n as NSNumber: return n.doubleValue; case let s as String: return Double(s) ?? d; default: return d }
    }
    private func str(_ k: String) -> String { (get(k) as? String) ?? "\(get(k) ?? "")" }

    // Stream bookkeeping (camera queue)
    private var lastEncode: CFTimeInterval = 0
    private var fpsCount = 0
    private var fpsT0 = CACurrentMediaTime()
    private var measuredFps = 0.0
    private var streamSize = (w: 0, h: 0)
    private var cropNorm = (x: 0.0, y: 0.0, w: 1.0, h: 1.0)
    /// Output format currently requested from the camera: "jpeg" = the hardware encoder
    /// delivers ready JPEGs (fast), "yuv" = raw frames we crop and encode ourselves.
    private var outputMode = ""
    private var fastFormat = false          // session queue: a 60 fps camera format is in use
    private var outputQuality = -1
    /// JPEG quality in use. With autoQ on it drops below the chosen "q" when the Wi-Fi can't keep up.
    /// Guarded by `lock`.
    private var qNow = 65.0
    private var goodSeconds = 0             // server queue
    private var lastQChange = Date.distantPast

    override init() {
        super.init()
        if let saved = UserDefaults.standard.dictionary(forKey: "settings") {
            for (k, v) in saved where settings[k] != nil { settings[k] = v }
        }
        _ = pageBuild
        server.backend = self
        qNow = num("q", 65)
        server.onVideoViewersChanged = { [weak self] in
            guard let self else { return }
            self.sessionQueue.async { self.updateOutputFormat() }
            if self.server.videoViewers == 0 { self.videoQueue.async { self.h264.stop() } }
        }
        server.onLinkReport = { [weak self] ms in self?.adaptQuality(linkMs: ms) }
        // UIDevice is read on the main thread only; the server reads these copies.
        DispatchQueue.main.async {
            UIDevice.current.isBatteryMonitoringEnabled = true
            Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [weak self] _ in self?.readBattery() }.fire()
        }
    }

    private var batteryPct = -1
    private var charging = false
    private func readBattery() {
        let level = UIDevice.current.batteryLevel
        batteryPct = level >= 0 ? Int(level * 100) : -1
        charging = UIDevice.current.batteryState == .charging || UIDevice.current.batteryState == .full
        if server.viewers > 0 { server.broadcastState() }     // keeps battery and temperature current in the viewer
    }

    private func save() { lock.lock(); let s = settings; lock.unlock(); UserDefaults.standard.set(s, forKey: "settings") }

    // MARK: - Start

    private var started = false
    func start() {
        guard !started else { return }
        started = true
        AVCaptureDevice.requestAccess(for: .video) { ok in
            guard ok else { DispatchQueue.main.async { self.status = "Camera access is off. Turn it on in Settings › SpareScope." }; return }
            self.sessionQueue.async {
                self.cameras = self.discover()
                if !self.cameras.contains(where: { $0.id == self.str("camera") }) {
                    self.lock.lock(); self.settings["camera"] = self.defaultCameraId(); self.lock.unlock()
                }
                self.configure()
                self.session.startRunning()
            }
        }
        server.start()
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { _ in }
    }

    private func discover() -> [Cam] {
        let types: [AVCaptureDevice.DeviceType] = [.builtInUltraWideCamera, .builtInWideAngleCamera, .builtInTelephotoCamera,
                                                   .builtInDualWideCamera, .builtInTripleCamera, .builtInDualCamera]
        let found = AVCaptureDevice.DiscoverySession(deviceTypes: types, mediaType: .video, position: .back).devices
        return found.map { d -> Cam in
            var name: String
            switch d.deviceType {
            case .builtInUltraWideCamera: name = "Ultra Wide 0.5×"
            case .builtInWideAngleCamera: name = "Main 1×"
            case .builtInTelephotoCamera: name = "Telephoto"
            default: name = "Auto lens switching (\(d.localizedName))"
            }
            let mm = d.minimumFocusDistance
            if mm > 0 { name += " · focus from \(mm < 100 ? String(format: "%.1f", Double(mm) / 10) : String(mm / 10)) cm" }
            if !d.isLockingFocusWithCustomLensPositionSupported { name += " · no manual focus" }
            return Cam(id: d.uniqueID, name: name, device: d, minFocusMm: mm,
                       manualFocus: d.isLockingFocusWithCustomLensPositionSupported,
                       manualExposure: d.isExposureModeSupported(.custom))
        }
    }

    /// The closest-focusing single lens: on recent iPhones the ultra wide (macro).
    private func defaultCameraId() -> String {
        let physical = cameras.filter { !$0.device.isVirtualDevice && $0.minFocusMm > 0 }
        return (physical.min(by: { $0.minFocusMm < $1.minFocusMm }) ?? cameras.first)?.id ?? ""
    }

    private var currentCam: Cam? { cameras.first { $0.id == str("camera") } }

    // MARK: - Session

    private func configure() {
        guard let cam = currentCam else { DispatchQueue.main.async { self.status = "No back camera found" }; return }
        session.beginConfiguration()
        if let i = input { session.removeInput(i) }
        if let i = try? AVCaptureDeviceInput(device: cam.device), session.canAddInput(i) { session.addInput(i); input = i }

        if !session.outputs.contains(videoOutput), session.canAddOutput(videoOutput) {
            videoOutput.alwaysDiscardsLateVideoFrames = true
            videoOutput.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange]
            videoOutput.setSampleBufferDelegate(self, queue: videoQueue)
            session.addOutput(videoOutput)
        }
        if !session.outputs.contains(photoOutput), session.canAddOutput(photoOutput) {
            session.addOutput(photoOutput)
            photoOutput.maxPhotoQualityPrioritization = .quality
        }

        let res = str("res")
        let presets: [String: AVCaptureSession.Preset] = ["480": .vga640x480, "720": .hd1280x720, "1080": .hd1920x1080, "2160": .hd4K3840x2160]
        let preset = presets[res] ?? .hd1920x1080
        if res == "max" || res == "1440" {
            // Pick the biggest video format the lens has (often 4K; some lenses offer more).
            session.sessionPreset = .inputPriority
            let best = cam.device.formats.filter { f in
                let dims = CMVideoFormatDescriptionGetDimensions(f.formatDescription)
                let fps = f.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 0
                return fps >= 15 && (res == "max" || dims.height <= 1440)
            }.max { a, b in
                let da = CMVideoFormatDescriptionGetDimensions(a.formatDescription), db = CMVideoFormatDescriptionGetDimensions(b.formatDescription)
                return Int(da.width) * Int(da.height) < Int(db.width) * Int(db.height)
            }
            if let best, (try? cam.device.lockForConfiguration()) != nil { cam.device.activeFormat = best; cam.device.unlockForConfiguration() }
        } else if session.canSetSessionPreset(preset) {
            session.sessionPreset = preset
        } else {
            session.sessionPreset = .high
        }
        // Presets stop at 30 fps. For more, pick the camera format of the same size that can do it.
        fastFormat = num("fps", 24) > 30
        if fastFormat {
            let want = CMVideoFormatDescriptionGetDimensions(cam.device.activeFormat.formatDescription)
            let fast = cam.device.formats.filter { f in
                let d = CMVideoFormatDescriptionGetDimensions(f.formatDescription)
                return d.width == want.width && d.height == want.height && f.videoSupportedFrameRateRanges.contains { $0.maxFrameRate >= 59 }
            }.min { a, b in      // the slowest that is fast enough keeps the most light and detail
                (a.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 0) < (b.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 0)
            }
            if let fast, (try? cam.device.lockForConfiguration()) != nil {
                session.sessionPreset = .inputPriority
                cam.device.activeFormat = fast
                cam.device.unlockForConfiguration()
            }
        }
        // On a stand, stabilisation only crops and wobbles the image.
        if let c = videoOutput.connection(with: .video) {
            if c.isVideoStabilizationSupported { c.preferredVideoStabilizationMode = .off }
            if c.isVideoRotationAngleSupported(0) { c.videoRotationAngle = 0 }   // sensor-native landscape, like Android
        }
        if let c = photoOutput.connection(with: .video), c.isVideoRotationAngleSupported(0) { c.videoRotationAngle = 0 }
        session.commitConfiguration()
        // Largest still size the (now active) format allows; 48 MP on the iPhone 17's lenses.
        // Must come after commit, when the preset has picked the active format.
        if let maxDims = cam.device.activeFormat.supportedMaxPhotoDimensions.max(by: { Int($0.width) * Int($0.height) < Int($1.width) * Int($1.height) }) {
            photoOutput.maxPhotoDimensions = maxDims
        }
        applyAll()
        outputMode = ""   // the session was rebuilt; request the output format again
        updateOutputFormat()
        DispatchQueue.main.async { self.cameraName = cam.name; self.status = "Ready" }
        server.broadcastState()
    }

    // MARK: - Controls

    private func applyAll() {
        guard let cam = currentCam else { return }
        let d = cam.device
        guard (try? d.lockForConfiguration()) != nil else { return }
        defer { d.unlockForConfiguration() }

        // Focus. lensPosition 0 = closest, 1 = farthest; the viewer's 1 = closest.
        if str("focusMode") == "manual" && cam.manualFocus {
            d.setFocusModeLocked(lensPosition: Float(1 - num("focus", 0.5)).clamped(0, 1), completionHandler: nil)
        } else if d.isFocusModeSupported(.continuousAutoFocus) {
            d.focusMode = .continuousAutoFocus
        }
        // Exposure
        if str("aeMode") == "manual" && cam.manualExposure {
            let f = d.activeFormat
            let iso = Float(num("iso", 100)).clamped(f.minISO, f.maxISO)
            var dur = CMTime(value: CMTimeValue(num("shutterUs", 10000)), timescale: 1_000_000)
            if dur < f.minExposureDuration { dur = f.minExposureDuration }
            if dur > f.maxExposureDuration { dur = f.maxExposureDuration }
            d.setExposureModeCustom(duration: dur, iso: iso, completionHandler: nil)
        } else {
            let bias = Float(num("ev") / 3).clamped(d.minExposureTargetBias, d.maxExposureTargetBias)
            if d.isExposureModeSupported(.continuousAutoExposure) { d.exposureMode = .continuousAutoExposure }
            d.setExposureTargetBias(bias, completionHandler: nil)
            if (get("aeLock") as? Bool) == true, d.isExposureModeSupported(.locked) { d.exposureMode = .locked }
        }
        // Fixed frame rate: stops auto exposure from slowing the camera down in dim light
        // (long exposures look like lag). Costs some brightness; raise light or ISO to compensate.
        if (get("fixedFps") as? Bool) == true {
            let maxFps = d.activeFormat.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 30
            let target = min(maxFps, max(5, num("fps", 24)))
            let dur = CMTime(value: 1000, timescale: CMTimeScale((target * 1000).rounded()))
            d.activeVideoMinFrameDuration = dur
            d.activeVideoMaxFrameDuration = dur
        } else {
            d.activeVideoMinFrameDuration = .invalid
            d.activeVideoMaxFrameDuration = .invalid
        }
        // White balance
        let awb = str("awb")
        let temps: [String: Float] = ["daylight": 5500, "cloudy": 6500, "shade": 7500, "incandescent": 2850, "fluorescent": 4000, "warmled": 3000, "coolled": 5600]
        if awb == "lock", d.isWhiteBalanceModeSupported(.locked) {
            d.whiteBalanceMode = .locked
        } else if let t = temps[awb], d.isLockingWhiteBalanceWithCustomDeviceGainsSupported {
            var g = d.deviceWhiteBalanceGains(for: AVCaptureDevice.WhiteBalanceTemperatureAndTintValues(temperature: t, tint: 0))
            let m = d.maxWhiteBalanceGain
            g.redGain = g.redGain.clamped(1, m); g.greenGain = g.greenGain.clamped(1, m); g.blueGain = g.blueGain.clamped(1, m)
            d.setWhiteBalanceModeLocked(with: g, completionHandler: nil)
        } else if d.isWhiteBalanceModeSupported(.continuousAutoWhiteBalance) {
            d.whiteBalanceMode = .continuousAutoWhiteBalance
        }
        // Torch and zoom
        let torch = (get("torch") as? Bool) == true
        if d.hasTorch {
            if torch { try? d.setTorchModeOn(level: AVCaptureDevice.maxAvailableTorchLevel) } else { d.torchMode = .off }
        }
        let z = CGFloat(num("zoom", 1)).clamped(d.minAvailableVideoZoomFactor, min(d.maxAvailableVideoZoomFactor, 10))
        d.videoZoomFactor = z

        let manual = str("focusMode") == "manual", f = num("focus", 0.5)
        DispatchQueue.main.async { self.manualFocusOn = manual; self.focusValue = f; self.torchOn = torch }
    }

    func set(_ key: String, _ value: Any?) throws {
        lock.lock()
        guard settings[key] != nil else { lock.unlock(); throw MicroscopeError("unknown setting '\(key)'") }
        switch key {
        case "camera", "res", "focusMode", "aeMode", "awb":
            settings[key] = (value as? String) ?? "\(value ?? "")"
        case "torch", "aeLock", "fixedFps", "autoQ":
            settings[key] = (value as? Bool) ?? ((value as? NSNumber)?.boolValue ?? false)
        case "q", "fps", "ev", "iso", "shutterUs", "crop":
            settings[key] = Int(((value as? NSNumber)?.doubleValue ?? Double("\(value ?? "")") ?? 0).rounded())
        default:
            settings[key] = (value as? NSNumber)?.doubleValue ?? Double("\(value ?? "")") ?? 0
        }
        lock.unlock()
        save()
        sessionQueue.async {
            switch key {
            case "camera", "res": self.configure()
            case "fps" where (self.num("fps", 24) > 30) != self.fastFormat: self.configure()
            case "q", "autoQ": self.setQualityNow(self.num("q", 65)); self.updateOutputFormat()
            case "crop": self.updateOutputFormat()
            case "cx", "cy": break
            default: self.applyAll()
            }
            self.server.broadcastState()
        }
    }

    func command(_ msg: [String: Any], reply: @escaping ([String: Any]) -> Void) throws {
        let x = (msg["x"] as? NSNumber)?.doubleValue ?? 0.5, y = (msg["y"] as? NSNumber)?.doubleValue ?? 0.5
        switch msg["c"] as? String {
        case "capture": sessionQueue.async { self.capture(reply) }
        case "read":
            // Called on the server queue, so `latest` is safe to use here.
            guard let jpeg = server.latest?.jpeg else { throw MicroscopeError("no picture yet") }
            let area = CGRect(x: x, y: y, width: (msg["w"] as? NSNumber)?.doubleValue ?? 1, height: (msg["h"] as? NSNumber)?.doubleValue ?? 1)
            readQueue.async {
                let items = CIImage(data: jpeg).map { ChipReader.read($0, region: area, context: self.ciContext) } ?? []
                reply(["t": "read", "items": items.map { i -> [String: Any] in
                    ["text": i.text, "kind": i.kind, "conf": i.confidence,
                     "x": area.minX + i.box.minX * area.width, "y": area.minY + i.box.minY * area.height,
                     "w": i.box.width * area.width, "h": i.box.height * area.height]
                }])
            }
        case "af": sessionQueue.async { self.focus(at: CGPoint(x: x, y: y), lockAfter: false, reply: reply) }
        case "afLock": sessionQueue.async { self.focus(at: CGPoint(x: x, y: y), lockAfter: true, reply: reply) }
        default: throw MicroscopeError("unknown command")
        }
    }

    /// Tap-to-focus. The point is 0..1 in the sensor-native (uncropped) frame, which is
    /// the same space AVFoundation uses for focusPointOfInterest.
    func focus(at p: CGPoint, lockAfter: Bool, reply: @escaping ([String: Any]) -> Void) {
        guard let cam = currentCam else { return }
        let d = cam.device
        lock.lock(); settings["focusMode"] = "auto"; lock.unlock()
        guard (try? d.lockForConfiguration()) != nil else { return }
        if d.isFocusPointOfInterestSupported { d.focusPointOfInterest = p }
        if d.isFocusModeSupported(.autoFocus) { d.focusMode = .autoFocus }
        d.unlockForConfiguration()
        // Wait for the lens to settle, then optionally lock it there.
        let start = Date()
        func poll() {
            if d.isAdjustingFocus && Date().timeIntervalSince(start) < 3 {
                sessionQueue.asyncAfter(deadline: .now() + 0.1) { poll() }; return
            }
            if lockAfter && cam.manualFocus {
                lock.lock(); settings["focus"] = Double(1 - d.lensPosition); settings["focusMode"] = "manual"; lock.unlock()
                save(); applyAll()
                reply(["t": "info", "msg": "Focused and locked"])
            } else {
                reply(["t": "info", "msg": "Focused"])
            }
            server.broadcastState()
            let manual = str("focusMode") == "manual", f = num("focus", 0.5)
            DispatchQueue.main.async { self.manualFocusOn = manual; self.focusValue = f }
        }
        sessionQueue.asyncAfter(deadline: .now() + 0.15) { poll() }
    }

    // MARK: - Photos

    func capture(_ reply: @escaping ([String: Any]) -> Void) {
        let s = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.jpeg])
        s.maxPhotoDimensions = photoOutput.maxPhotoDimensions
        s.photoQualityPrioritization = .quality
        let del = PhotoDelegate { [weak self] data, err in
            guard let self else { return }
            self.sessionQueue.async { self.photoDelegates[s.uniqueID] = nil }
            guard let data else { reply(["t": "error", "msg": "photo failed: \(err?.localizedDescription ?? "unknown")"]); return }
            let f = DateFormatter(); f.dateFormat = "yyyyMMdd_HHmmss"
            let name = "MICRO_\(f.string(from: Date())).jpg"
            self.lock.lock(); self.photos.append((name, data)); if self.photos.count > 6 { self.photos.removeFirst() }; self.lock.unlock()
            PHPhotoLibrary.shared().performChanges({
                PHAssetCreationRequest.forAsset().addResource(with: .photo, data: data, options: nil)
            }, completionHandler: nil)
            let img = UIImage(data: data)
            reply(["t": "photo", "name": name, "url": "/photos/\(name)",
                   "w": Int((img?.size.width ?? 0) * (img?.scale ?? 1)), "h": Int((img?.size.height ?? 0) * (img?.scale ?? 1))])
        }
        photoDelegates[s.uniqueID] = del
        photoOutput.capturePhoto(with: s, delegate: del)
    }

    func photo(named: String) -> Data? {
        lock.lock(); defer { lock.unlock() }
        return photos.first { $0.0 == named }?.1
    }

    /// Changes whenever the viewer page does, so an open page knows to reload after an app update.
    private lazy var pageBuild: String = SHA256.hash(data: viewerHTML()).prefix(6).map { String(format: "%02x", $0) }.joined()

    func viewerHTML() -> Data {
        guard let url = Bundle.main.url(forResource: "index", withExtension: "html"), let d = try? Data(contentsOf: url) else {
            return Data("viewer page missing from the app bundle".utf8)
        }
        return d
    }

    // MARK: - State

    func state() -> [String: Any] {
        lock.lock(); let s = settings; lock.unlock()
        var caps: [String: Any] = ["res": ["480", "720", "1080", "1440", "2160", "max"],
                                   "awb": ["auto", "lock", "daylight", "cloudy", "shade", "incandescent", "fluorescent", "warmled", "coolled"]]
        var live: [String: Any] = [:]
        if let d = currentCam?.device {
            let f = d.activeFormat
            caps["iso"] = [Int(f.minISO), Int(f.maxISO)]
            caps["shutterUs"] = [max(1, Int(f.minExposureDuration.seconds * 1e6)), min(Int(f.maxExposureDuration.seconds * 1e6), 500_000)]
            caps["ev"] = [Int((d.minExposureTargetBias * 3).rounded(.up)), Int((d.maxExposureTargetBias * 3).rounded(.down))]
            caps["evStep"] = 1.0 / 3.0
            caps["zoom"] = [Double(d.minAvailableVideoZoomFactor), Double(min(d.maxAvailableVideoZoomFactor, 10))]
            caps["torch"] = d.hasTorch
            caps["fixedFps"] = true
            caps["autoQ"] = true
            caps["h264"] = true
            caps["maxFps"] = 60
            caps["read"] = true
            caps["zoomNative"] = Double(d.activeFormat.videoZoomFactorUpscaleThreshold)
            live = ["iso": Double(d.iso), "shutterUs": d.exposureDuration.seconds * 1e6, "focus": Double(1 - d.lensPosition)]
        }
        let thermal: String = {
            switch ProcessInfo.processInfo.thermalState {
            case .nominal: return "normal"; case .fair: return "warm"; case .serious: return "hot"; case .critical: return "critical"
            @unknown default: return "unknown"
            }
        }()
        return [
            "t": "state", "app": "microscope", "ver": 1, "platform": "ios",
            "device": deviceModel(),          // stable id: the viewer stores calibration under it
            "deviceName": deviceName(),
            "cameras": cameras.map { c -> [String: Any] in
                ["id": c.id, "name": c.name, "manualFocus": c.manualFocus,
                 "manualExposure": c.manualExposure, "minFocusMm": c.minFocusMm, "focusCalibrated": false]
            },
            "caps": caps,
            "settings": s,
            "stream": ["w": streamSize.w, "h": streamSize.h, "rot": 0, "fps": measuredFps,
                       "crop": ["x": cropNorm.x, "y": cropNorm.y, "w": cropNorm.w, "h": cropNorm.h] as [String: Any]] as [String: Any],
            "live": live,
            "page": pageBuild,
            "link": ["q": Int(qualityNow())] as [String: Any],
            "phone": ["battery": batteryPct >= 0 ? batteryPct as Any : NSNull(), "thermal": thermal, "charging": charging] as [String: Any],
        ]
    }

    /// Uncropped frames come straight from the camera's hardware JPEG encoder, which is several
    /// times faster than encoding with Core Image. Sensor crop needs the raw pixels, so it
    /// switches to the slower path. Runs on the session queue.
    private func updateOutputFormat() {
        let wantJpeg = num("crop", 1) <= 1 && server.videoViewers == 0 && videoOutput.availableVideoCodecTypes.contains(.jpeg)
        let q = Int(max(25, min(100, qualityNow())))
        let mode = wantJpeg ? "jpeg" : "yuv"
        if mode == outputMode && (mode == "yuv" || q == outputQuality) { return }
        outputMode = mode; outputQuality = q
        session.beginConfiguration()
        if wantJpeg {
            videoOutput.videoSettings = [AVVideoCodecKey: AVVideoCodecType.jpeg,
                                         AVVideoCompressionPropertiesKey: [AVVideoQualityKey: Double(q) / 100]]
        } else {
            videoOutput.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange]
        }
        session.commitConfiguration()
    }

    private func qualityNow() -> Double { lock.lock(); defer { lock.unlock() }; return qNow }
    private func setQualityNow(_ q: Double) { lock.lock(); qNow = q; lock.unlock() }

    /// Lowers JPEG quality quickly when frames take too long to arrive, and raises it slowly,
    /// so a weak link costs a little detail instead of seconds of delay. Server queue.
    private func adaptQuality(linkMs: Double) {
        guard (get("autoQ") as? Bool) == true else { return }
        let chosen = num("q", 65), now = qualityNow()
        var next = now
        // Video already needs little Wi-Fi, so short hiccups aren't a reason to blur it.
        let video = server.videoViewers > 0
        if linkMs > (video ? 350 : 130) {
            goodSeconds = 0
            if Date().timeIntervalSince(lastQChange) >= 2 { next = min(now, max(min(video ? 50 : 30, chosen), now - (linkMs > 300 ? 20 : 10))) }
        } else if linkMs < (video ? 200 : 80) {
            goodSeconds += 1
            if goodSeconds >= (video ? 2 : 8) { goodSeconds = 0; next = min(chosen, now + 5) }
        } else { goodSeconds = 0 }
        guard next != now else { return }
        lastQChange = Date()
        setQualityNow(next)
        sessionQueue.async { self.updateOutputFormat(); self.server.broadcastState() }
    }

    /// Marketing name for Apple's internal model number (an iPhone 17 calls itself "iPhone18,3").
    private func deviceName() -> String {
        let names = ["iPhone18,3": "iPhone 17"]
        let id = String(deviceModel().dropFirst("Apple ".count))
        return names[id] ?? UIDevice.current.model
    }

    private func deviceModel() -> String {
        var info = utsname(); uname(&info)
        let id = withUnsafeBytes(of: &info.machine) { String(decoding: $0.prefix(while: { $0 != 0 }), as: UTF8.self) }
        return "Apple \(id)"
    }
}

// MARK: - Frames

extension CameraController: AVCaptureVideoDataOutputSampleBufferDelegate {
    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        let now = CACurrentMediaTime()
        let fpsCap = max(1, min(60, num("fps", 24)))
        let interval = server.viewers > 0 ? 1 / fpsCap : 1.0   // 1 fps for /snapshot.jpg when nobody watches
        if now - lastEncode < interval - 0.003 { return }

        // Hardware-encoded JPEG straight from the camera: no pixel buffer, just the bytes.
        if CMSampleBufferGetImageBuffer(sampleBuffer) == nil {
            guard let block = CMSampleBufferGetDataBuffer(sampleBuffer),
                  let fmt = CMSampleBufferGetFormatDescription(sampleBuffer) else { return }
            lastEncode = now
            let dims = CMVideoFormatDescriptionGetDimensions(fmt)
            var length = 0
            var ptr: UnsafeMutablePointer<Int8>?
            guard CMBlockBufferGetDataPointer(block, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &length, dataPointerOut: &ptr) == kCMBlockBufferNoErr,
                  let ptr else { return }
            let jpeg = Data(bytes: ptr, count: length)
            let (cw, ch) = (Int(dims.width), Int(dims.height))
            cropNorm = (0, 0, 1, 1)
            streamSize = (cw, ch)
            let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer).seconds
            let age = pts.isFinite ? max(0, min(2, now - pts)) : 0
            server.publish(jpeg: jpeg, width: cw, height: ch, timeMs: Int64((Date().timeIntervalSince1970 - age) * 1000))
            countFrame(now, cw, ch)
            return
        }
        guard let px = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let video = server.videoViewers > 0
        if video && !server.videoReady { return }     // link busy: skip before encoding
        lastEncode = now

        let w = CVPixelBufferGetWidth(px), h = CVPixelBufferGetHeight(px)
        let crop = max(1, min(8, num("crop", 1)))
        let cw = crop <= 1 ? w : max(16, (Int(Double(w) / crop) / 2) * 2)
        let ch = crop <= 1 ? h : max(16, (Int(Double(h) / crop) / 2) * 2)
        let cx = num("cx", 0.5), cy = num("cy", 0.5)
        let x = max(0, min(w - cw, Int(cx * Double(w) - Double(cw) / 2))) & ~1
        let y = max(0, min(h - ch, Int(cy * Double(h) - Double(ch) / 2))) & ~1
        cropNorm = (Double(x) / Double(w), Double(y) / Double(h), Double(cw) / Double(w), Double(ch) / Double(h))

        let shotAt = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        if video {
            streamSize = (cw, ch)
            let shotAge = shotAt.seconds.isFinite ? max(0, min(2, now - shotAt.seconds)) : 0
            let shotMs = Int64((Date().timeIntervalSince1970 - shotAge) * 1000)
            // 12 Mbit/s for 1080p at quality 65, scaled by quality and picture size.
            let rate = Int(12_000_000 * qualityNow() / 65 * pow(Double(cw * ch) / 2_073_600, 0.75))
            let key = server.takeKeyRequest()
            h264.encode(px, crop: crop <= 1 ? nil : CGRect(x: x, y: y, width: cw, height: ch), pts: shotAt,
                        bitrate: max(1_000_000, rate), fps: Int(fpsCap), key: key) { [weak self] data, isKey in
                if let data { self?.server.publishVideo(data, key: isKey, width: cw, height: ch, timeMs: shotMs) }
            }
            countFrame(now, cw, ch)
            // Other viewers and /snapshot.jpg still need JPEGs; make a few on the side.
            let gap = server.viewers > server.videoViewers ? 0.2 : 1.0
            if jpegBusy || now - lastSideJpeg < gap { return }
            jpegBusy = true; lastSideJpeg = now
            let side = CIImage(cvPixelBuffer: px).cropped(to: CGRect(x: x, y: h - y - ch, width: cw, height: ch))
            jpegQueue.async {
                if let space = CGColorSpace(name: CGColorSpace.sRGB),
                   let jpeg = self.ciContext.jpegRepresentation(of: side, colorSpace: space,
                        options: [CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String): 0.65]) {
                    self.server.publish(jpeg: jpeg, width: cw, height: ch, timeMs: shotMs)
                }
                self.videoQueue.async { self.jpegBusy = false }
            }
            return
        }

        // CoreImage's origin is bottom-left, so flip y for the crop.
        let img = CIImage(cvPixelBuffer: px).cropped(to: CGRect(x: x, y: h - y - ch, width: cw, height: ch))
        let q = max(0.25, min(1.0, qualityNow() / 100))
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let jpeg = ciContext.jpegRepresentation(of: img, colorSpace: space,
                                                      options: [CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String): q])
        else { return }
        streamSize = (cw, ch)
        // Exposure time of this frame, on the wall clock the viewer compares with.
        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer).seconds
        let age = pts.isFinite ? max(0, min(2, now - pts)) : 0
        let ms = Int64((Date().timeIntervalSince1970 - age) * 1000)
        server.publish(jpeg: jpeg, width: cw, height: ch, timeMs: ms)

        countFrame(now, cw, ch)
    }

    private func countFrame(_ now: CFTimeInterval, _ cw: Int, _ ch: Int) {
        fpsCount += 1
        if now - fpsT0 >= 1 {
            measuredFps = Double(fpsCount) / (now - fpsT0); fpsCount = 0; fpsT0 = now
            let txt = "\(cw)×\(ch) · \(Int(measuredFps.rounded())) fps · \(server.viewers) viewer(s)"
            DispatchQueue.main.async { self.status = txt }
        }
    }
}

final class PhotoDelegate: NSObject, AVCapturePhotoCaptureDelegate {
    private let done: (Data?, Error?) -> Void
    init(done: @escaping (Data?, Error?) -> Void) { self.done = done }
    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        done(error == nil ? photo.fileDataRepresentation() : nil, error)
    }
}

extension Comparable {
    func clamped(_ lo: Self, _ hi: Self) -> Self { min(max(self, lo), hi) }
}
