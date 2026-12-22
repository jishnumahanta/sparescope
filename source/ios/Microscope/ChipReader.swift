import CoreImage
import Vision

/// Reads chip markings, labels and barcodes with Apple's on-device models. Nothing leaves the phone.
enum ChipReader {
    struct Item { var text: String; var kind: String; var confidence: Double; var box: CGRect; var turn: Int }   // box: 0..1 in the region, top-left origin

    /// `region` is 0..1 with a top-left origin. Boards lie at any angle, so all four turns are tried.
    static func read(_ image: CIImage, region: CGRect, context: CIContext) -> [Item] {
        let e = image.extent
        let cut = CGRect(x: e.minX + region.minX * e.width, y: e.minY + (1 - region.maxY) * e.height,
                         width: region.width * e.width, height: region.height * e.height).intersection(e).integral
        guard cut.width > 8, cut.height > 8 else { return [] }
        // Small print needs enlarging; the model likes letters 30 pixels tall or more.
        let scale = min(4, max(1, 3000 / max(cut.width, cut.height)))
        let up = image.cropped(to: cut).transformed(by: CGAffineTransform(translationX: -cut.minX, y: -cut.minY))
            .applyingFilter("CILanczosScaleTransform", parameters: [kCIInputScaleKey: scale, kCIInputAspectRatioKey: 1])
        guard let cg = context.createCGImage(up, from: up.extent.integral) else { return [] }
        var found: [Item] = []
        let turns: [(CGImagePropertyOrientation, Int)] = [(.up, 0), (.left, 90), (.down, 180), (.right, 270)]
        for (o, deg) in turns {
            let r = VNRecognizeTextRequest()
            r.recognitionLevel = .accurate; r.usesLanguageCorrection = false; r.minimumTextHeight = 0
            r.recognitionLanguages = ["en-US"]
            try? VNImageRequestHandler(cgImage: cg, orientation: o).perform([r])
            for t in r.results ?? [] {
                guard let c = t.topCandidates(1).first else { continue }
                let b = t.boundingBox, x = b.minX, y = 1 - b.maxY, w = b.width, h = b.height
                // Lines much taller than wide are sideways text misread in this turn.
                let box: CGRect
                switch deg {
                case 90: box = CGRect(x: 1 - y - h, y: x, width: h, height: w)
                case 180: box = CGRect(x: 1 - x - w, y: 1 - y - h, width: w, height: h)
                case 270: box = CGRect(x: y, y: 1 - x - w, width: h, height: w)
                default: box = CGRect(x: x, y: y, width: w, height: h)
                }
                // Chip print is plain A-Z and 0-9; the model sometimes answers with lookalike letters.
                let plain = c.string.applyingTransform(.toLatin, reverse: false)?.applyingTransform(.stripDiacritics, reverse: false) ?? c.string
                found.append(Item(text: plain, kind: "text", confidence: Double(c.confidence), box: box, turn: deg))
            }
        }
        // The same spot read in several turns: keep the most convincing reading.
        func score(_ i: Item) -> Double { i.confidence * Double(min(12, i.text.filter { $0.isLetter || $0.isNumber }.count)) }
        var keep: [Item] = []
        for i in found.sorted(by: { score($0) > score($1) }) where i.confidence >= 0.5 && score(i) >= 2.5 {
            let clash = keep.contains { k in
                let x = k.box.intersection(i.box); guard !x.isNull else { return false }
                return x.width * x.height > 0.3 * min(k.box.width * k.box.height, i.box.width * i.box.height)
            }
            if !clash { keep.append(i) }
        }
        let bar = VNDetectBarcodesRequest()
        try? VNImageRequestHandler(cgImage: cg).perform([bar])
        for b in bar.results ?? [] {
            guard let s = b.payloadStringValue else { continue }
            let q = b.boundingBox
            keep.append(Item(text: s, kind: "code", confidence: Double(b.confidence), box: CGRect(x: q.minX, y: 1 - q.maxY, width: q.width, height: q.height), turn: 0))
        }
        return keep.sorted { ($0.box.minY, $0.box.minX) < ($1.box.minY, $1.box.minX) }
    }
}
