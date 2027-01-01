import SwiftUI
import ComposeApp

#if DEBUG
private final class DebugUiFixtureHost {
    static let shared = DebugUiFixtureHost()
    private var timer: Timer?
    private var lastSubmittedSeq: Int64 = 0
    private var lastWrittenAckSeq: Int64 = -1

    private var fixtureDir: URL? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)
            .first?
            .appendingPathComponent("ui_fixtures", isDirectory: true)
    }

    func bootstrapIfRequested() {
        let args = ProcessInfo.processInfo.arguments
        var profile = argumentValue("-kira-ui-fixture", in: args)
        var theme = argumentValue("-kira-ui-theme", in: args)
        var locale = argumentValue("-kira-ui-locale", in: args)
        var route = argumentValue("-kira-ui-route", in: args)

        if (profile ?? "").isEmpty, let launchJson = readJsonFile(named: "launch.json") {
            profile = launchJson["profile"] as? String
            theme = theme ?? (launchJson["theme"] as? String)
            locale = locale ?? (launchJson["locale"] as? String)
            route = route ?? (launchJson["route"] as? String)
        }

        guard let activeProfile = profile, !activeProfile.isEmpty else { return }
        let activated = IosUiFixtureBridgeKt.bootstrapDebugUiFixtureIfRequested(
            profile: activeProfile,
            theme: theme,
            locale: locale,
            initialRoute: route
        )
        if activated {
            writeMarkerFile(named: "ready.json", payload: ["ready": true, "profile": activeProfile])
            startCommandWatcher()
        }
    }

    private func startCommandWatcher() {
        guard timer == nil else { return }
        DispatchQueue.main.async {
            self.timer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [weak self] _ in
                self?.pollCommandFile()
            }
        }
    }

    private func pollCommandFile() {
        guard IosUiFixtureBridgeKt.isDebugUiFixtureActive() else { return }
        if let json = readJsonFile(named: "command.json"),
           let rawSeq = json["seq"] as? NSNumber {
            let seq = rawSeq.int64Value
            if seq > lastSubmittedSeq {
                lastSubmittedSeq = seq
                _ = IosUiFixtureBridgeKt.submitDebugUiFixtureCommand(
                    profile: json["profile"] as? String,
                    theme: json["theme"] as? String,
                    locale: json["locale"] as? String,
                    route: json["route"] as? String,
                    seq: seq
                )
            }
        }
        let ack = IosUiFixtureBridgeKt.lastDebugUiFixtureAckSeq()
        if ack != lastWrittenAckSeq {
            lastWrittenAckSeq = ack
            writeMarkerFile(named: "ack.json", payload: ["seq": ack])
        }
    }

    private func argumentValue(_ flag: String, in args: [String]) -> String? {
        guard let idx = args.firstIndex(of: flag), idx + 1 < args.count else { return nil }
        return args[idx + 1]
    }

    private func readJsonFile(named name: String) -> [String: Any]? {
        guard let url = fixtureDir?.appendingPathComponent(name),
              let data = try? Data(contentsOf: url),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        return obj
    }

    private func writeMarkerFile(named name: String, payload: [String: Any]) {
        guard let dir = fixtureDir else { return }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let target = dir.appendingPathComponent(name)
        guard let data = try? JSONSerialization.data(withJSONObject: payload) else { return }
        try? data.write(to: target, options: .atomic)
    }
}
#endif

@main
struct iOSApp: App {

    // Owns the UNUserNotificationCenter delegate (see AppDelegate.swift) so download-progress
    // notifications present correctly while the app is foregrounded.
    @UIApplicationDelegateAdaptor(AppDelegate.self) var appDelegate

    init() {
        // Bootstraps Koin BEFORE any composable is mounted.
        // Calls into composeApp/iosMain `IosKoin.kt` -> `bootstrapIosKoin()`, which delegates to
        // shared/iosMain `KoinHelper.doInitKoin(allReworkModules())`. The indirection exists
        // because `:shared` cannot see `:composeApp`'s `allReworkModules()` aggregator.
        IosKoinKt.bootstrapIosKoin()

        #if DEBUG
        DebugUiFixtureHost.shared.bootstrapIfRequested()
        #endif

        // Register the native reader factory so the Kotlin reader route can embed the native Swift
        // reader when `IosReaderFlags.NATIVE_READER_ENABLED` is on. The flag SHIPS ON (the native
        // reader is the committed iOS default since 69efc2e6); flipping it OFF falls back to the
        // Compose reader. See IOS_NATIVE_READER.md.
        ReaderNativeBridge.shared.setViewControllerFactory { session in
            ReaderHostViewController(session: session)
        }
        ReaderNativeBridge.shared.setThemeApplier { controller, isDark in
            (controller as? ReaderHostViewController)?.applyDarkTheme(isDark.boolValue)
        }
        ReaderNativeBridge.shared.setCacheClearer {
            ReaderImageLoader.shared.clearAllCaches()
        }
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .ignoresSafeArea(.keyboard) // matches Android `windowSoftInputMode=adjustResize`
                // SwiftUI delivers both custom-scheme and Universal Links here, including cold starts.
                // Koin is ready in init; the shared router keeps a pending request until navigation
                // consumes it. Do not replay links from onAppear or scene-phase/foreground callbacks.
                .onOpenURL { url in
                    #if DEBUG
                    if IosUiFixtureBridgeKt.onDebugUiFixtureUrl(url: url.absoluteString) {
                        return
                    }
                    #endif
                    _ = IosSourceActivationBridgeKt.onSourceActivationLink(link: url.absoluteString)
                }
        }
    }
}
