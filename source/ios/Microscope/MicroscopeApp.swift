import SwiftUI

@main
struct MicroscopeApp: App {
    @StateObject private var camera = CameraController()
    @Environment(\.scenePhase) private var phase
    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(camera)
                .onAppear {
                    UIApplication.shared.isIdleTimerDisabled = true   // the phone lives on a stand
                    camera.start()
                }
                .onChange(of: phase) { _, now in if now == .active { camera.server.resume() } }
        }
    }
}
