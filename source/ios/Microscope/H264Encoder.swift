import CoreImage
import CoreMedia
import VideoToolbox

/// Low-latency hardware H.264 for the optional "smooth video" stream. Used from the camera queue.
/// Output is Annex B (start codes), with the parameter sets in front of every keyframe,
/// which is what the browser's VideoDecoder takes without any extra setup.
final class H264Encoder {
    private var session: VTCompressionSession?
    private var size = (w: 0, h: 0)
    private var bitrate = 0
    private var fps = 0
    private let ci: CIContext
    init(ci: CIContext) { self.ci = ci }

    func stop() {
        if let s = session { VTCompressionSessionInvalidate(s) }
        session = nil; size = (0, 0); bitrate = 0; fps = 0
    }

    private func prepare(w: Int, h: Int) -> VTCompressionSession? {
        if let s = session, size == (w, h) { return s }
        stop()
        var s: VTCompressionSession?
        let spec = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true] as CFDictionary
        let attrs = [kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                     kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary] as [CFString: Any] as CFDictionary
        guard VTCompressionSessionCreate(allocator: nil, width: Int32(w), height: Int32(h), codecType: kCMVideoCodecType_H264,
                                         encoderSpecification: spec, imageBufferAttributes: attrs, compressedDataAllocator: nil,
                                         outputCallback: nil, refcon: nil, compressionSessionOut: &s) == noErr, let s else { return nil }
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_High_AutoLevel)
        // Keyframes are big, and TCP never loses a frame, so only send one when a viewer needs it.
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: 100_000 as CFNumber)
        VTCompressionSessionPrepareToEncodeFrames(s)
        session = s; size = (w, h)
        return s
    }

    /// `crop` is in pixels with a top-left origin; nil encodes the whole buffer untouched.
    /// Calls `done` with nil when the frame could not be encoded.
    func encode(_ px: CVPixelBuffer, crop: CGRect?, pts: CMTime, bitrate wanted: Int, fps wantedFps: Int, key: Bool,
                done: @escaping (Data?, _ isKey: Bool) -> Void) {
        let w = crop.map { Int($0.width) } ?? CVPixelBufferGetWidth(px), h = crop.map { Int($0.height) } ?? CVPixelBufferGetHeight(px)
        guard let s = prepare(w: w, h: h) else { done(nil, false); return }
        if wanted != bitrate { bitrate = wanted; VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: wanted as CFNumber) }
        if wantedFps != fps { fps = wantedFps; VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: wantedFps as CFNumber) }
        var buf = px
        if let crop {
            guard let pool = VTCompressionSessionGetPixelBufferPool(s) else { done(nil, false); return }
            var out: CVPixelBuffer?
            CVPixelBufferPoolCreatePixelBuffer(nil, pool, &out)
            guard let out else { done(nil, false); return }
            // CoreImage's origin is bottom-left.
            let y = CGFloat(CVPixelBufferGetHeight(px)) - crop.maxY
            ci.render(CIImage(cvPixelBuffer: px).transformed(by: CGAffineTransform(translationX: -crop.minX, y: -y)), to: out)
            buf = out
        }
        let opts = key ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        let st = VTCompressionSessionEncodeFrame(s, imageBuffer: buf, presentationTimeStamp: pts, duration: .invalid,
                                                 frameProperties: opts, infoFlagsOut: nil) { status, _, sample in
            guard status == noErr, let sample, let r = Self.annexB(sample) else { done(nil, false); return }
            done(r.data, r.key)
        }
        if st != noErr { stop(); done(nil, false) }
    }

    private static func annexB(_ sample: CMSampleBuffer) -> (data: Data, key: Bool)? {
        guard let block = CMSampleBufferGetDataBuffer(sample) else { return nil }
        let att = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        let key = !((att?.first?[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false)
        let start: [UInt8] = [0, 0, 0, 1]
        var out = Data()
        if key, let fmt = CMSampleBufferGetFormatDescription(sample) {
            var count = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: 0, parameterSetPointerOut: nil,
                                                               parameterSetSizeOut: nil, parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil)
            for i in 0..<count {
                var p: UnsafePointer<UInt8>?; var n = 0
                if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: i, parameterSetPointerOut: &p,
                                                                      parameterSetSizeOut: &n, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let p {
                    out.append(contentsOf: start); out.append(p, count: n)
                }
            }
        }
        let total = CMBlockBufferGetDataLength(block)
        var raw = [UInt8](repeating: 0, count: total)
        guard CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: total, destination: &raw) == kCMBlockBufferNoErr else { return nil }
        var i = 0
        while i + 4 <= total {
            let n = Int(raw[i]) << 24 | Int(raw[i + 1]) << 16 | Int(raw[i + 2]) << 8 | Int(raw[i + 3])
            guard n > 0, i + 4 + n <= total else { return nil }
            out.append(contentsOf: start); out.append(contentsOf: raw[(i + 4)..<(i + 4 + n)])
            i += 4 + n
        }
        return (out, key)
    }
}
