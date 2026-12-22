// Reads recorded frames with the Mac's own video decoder. Built and run by camera.py.
// stdin: {"file","kind","sizes":[bytes per frame],"mode":"motion"|"pick","idx":[..],"crop":[x,y,w,h],"width":N,"out":dir}
// motion: every frame as 160x90 grey bytes on stdout.  pick: chosen frames as out/0001.jpg ...
import AVFoundation
import CoreImage
import VideoToolbox

struct Job: Decodable { let file: String; let kind: String; let sizes: [Int]; let mode: String; let idx: [Int]?; let crop: [Double]?; let width: Double?; let out: String? }
func fail(_ s: String) -> Never { FileHandle.standardError.write(Data((s + "\n").utf8)); exit(1) }
guard let job = try? JSONDecoder().decode(Job.self, from: FileHandle.standardInput.readDataToEndOfFile()),
      let file = try? Data(contentsOf: URL(fileURLWithPath: job.file), options: .alwaysMapped) else { fail("bad job or missing clip") }
let ci = CIContext(options: [.cacheIntermediates: false]), srgb = CGColorSpace(name: CGColorSpace.sRGB)!
let wanted = Dictionary(uniqueKeysWithValues: (job.idx ?? []).enumerated().map { ($1, $0) }), last = job.idx?.max() ?? .max

func use(_ n: Int, _ src: CIImage) {
    var im = src.transformed(by: .init(translationX: -src.extent.minX, y: -src.extent.minY))
    if job.mode == "motion" {
        im = im.clampedToExtent().applyingGaussianBlur(sigma: im.extent.width / 130).cropped(to: src.extent)
            .transformed(by: .init(scaleX: 160 / src.extent.width, y: 90 / src.extent.height))
        var px = [UInt8](repeating: 0, count: 14400)
        ci.render(im, toBitmap: &px, rowBytes: 160, bounds: CGRect(x: 0, y: 0, width: 160, height: 90), format: .L8, colorSpace: CGColorSpace(name: CGColorSpace.linearGray).flatMap { _ in CGColorSpaceCreateDeviceGray() })
        FileHandle.standardOutput.write(Data(px))
    } else if let k = wanted[n] {
        if let c = job.crop {
            let r = CGRect(x: c[0], y: im.extent.height - c[1] - c[3], width: c[2], height: c[3]).intersection(im.extent).integral
            im = im.cropped(to: r).transformed(by: .init(translationX: -r.minX, y: -r.minY))
        }
        let s = (job.width ?? 520) / im.extent.width, h = (im.extent.height * s).rounded(.down)
        im = im.applyingFilter("CILanczosScaleTransform", parameters: [kCIInputScaleKey: s]).cropped(to: CGRect(x: 0, y: 0, width: job.width ?? 520, height: h))
        try? ci.writeJPEGRepresentation(of: im, to: URL(fileURLWithPath: job.out! + String(format: "/%04d.jpg", k)), colorSpace: srgb, options: [CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String): 0.9])
    }
}

var format: CMVideoFormatDescription?, session: VTDecompressionSession?, at = 0
func nals(_ d: [UInt8]) -> [ArraySlice<UInt8>] {
    var out: [ArraySlice<UInt8>] = [], s = -1, i = 0
    while i + 3 < d.count {
        if d[i] == 0, d[i + 1] == 0, d[i + 2] == 0, d[i + 3] == 1 { if s >= 0 { out.append(d[s..<i]) }; s = i + 4; i += 4 } else { i += 1 }
    }
    if s >= 0 { out.append(d[s...]) }
    return out
}
for (n, size) in job.sizes.enumerated() {
    if n > last { break }
    let chunk = file.subdata(in: at..<(at + size)); at += size
    if job.kind == "mjpeg" { if job.mode == "motion" || wanted[n] != nil, let im = CIImage(data: chunk) { use(n, im) }; continue }
    let list = nals([UInt8](chunk))
    if let sps = list.first(where: { $0.first! & 31 == 7 }).map(Array.init), let pps = list.first(where: { $0.first! & 31 == 8 }).map(Array.init) {
        var f: CMVideoFormatDescription?
        sps.withUnsafeBufferPointer { a in pps.withUnsafeBufferPointer { b in
            _ = CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: nil, parameterSetCount: 2, parameterSetPointers: [a.baseAddress!, b.baseAddress!],
                                                                    parameterSetSizes: [a.count, b.count], nalUnitHeaderLength: 4, formatDescriptionOut: &f) } }
        if let f, format == nil || !CMFormatDescriptionEqual(f, otherFormatDescription: format!) {
            format = f; if let s = session { VTDecompressionSessionInvalidate(s) }; session = nil
            VTDecompressionSessionCreate(allocator: nil, formatDescription: f, decoderSpecification: nil, imageBufferAttributes: nil, outputCallback: nil, decompressionSessionOut: &session)
        }
    }
    guard let s = session, let format else { continue }
    var body = Data()
    for u in list where ![6, 7, 8, 9].contains(u.first! & 31) { withUnsafeBytes(of: UInt32(u.count).bigEndian) { body.append(contentsOf: $0) }; body.append(contentsOf: u) }
    var block: CMBlockBuffer?, sample: CMSampleBuffer?, len = body.count
    CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: len, blockAllocator: nil, customBlockSource: nil, offsetToData: 0, dataLength: len, flags: 0, blockBufferOut: &block)
    body.withUnsafeBytes { _ = CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block!, offsetIntoDestination: 0, dataLength: len) }
    CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: 1, sampleTimingEntryCount: 0, sampleTimingArray: nil, sampleSizeEntryCount: 1, sampleSizeArray: &len, sampleBufferOut: &sample)
    // No async flag: the handler has run by the time this returns, so frames stay in order.
    let st = VTDecompressionSessionDecodeFrame(s, sampleBuffer: sample!, flags: [], infoFlagsOut: nil) { status, _, image, _, _ in
        if status == noErr, let image { use(n, CIImage(cvImageBuffer: image)) } else { fail("frame \(n) could not be decoded (\(status))") }
    }
    if st != noErr { fail("decoder error \(st) at frame \(n)") }
}
