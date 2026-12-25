import Foundation
import ComposeApp

/// Single home for the native reader's user-facing strings. They come from the shared compose-resources
/// (resolved in `ReaderHostSwitch.ios` and handed over via `ReaderNativeBridge`), so they match the
/// Compose reader's translations in every locale; the English literals are only a fallback for the brief
/// window before the bridge strings are set.
enum ReaderStrings {
    private static var s: IosReaderStrings? { ReaderNativeBridge.shared.strings }

    static var failedToLoadImage: String { s?.failedToLoadImage ?? "Failed to load image" }
    static var retry: String { s?.retry ?? "Retry" }
    static var openInWebView: String { s?.openInWebView ?? "Open in WebView" }
    static var readingMode: String { s?.readingMode ?? "Reading mode" }
    static var cancel: String { s?.cancel ?? "Cancel" }
    static var back: String { s?.back ?? "Back" }
    static var bookmark: String { s?.bookmark ?? "Bookmark" }
    static var bookmarkSaved: String { s?.bookmarkSaved ?? "Bookmarked" }
    static var bookmarkUnsaved: String { s?.bookmarkUnsaved ?? "Not bookmarked" }
    static var previousChapter: String { s?.previousChapter ?? "Previous chapter" }
    static var share: String { s?.share ?? "Share" }
    static var pageSlider: String { s?.pageSlider ?? "Page" }
    static var showControls: String { s?.showControls ?? "Show reader controls" }
    static var hideControls: String { s?.hideControls ?? "Hide reader controls" }
    static var couldntLoadChapter: String { s?.couldntLoadChapter ?? "Couldn't load this chapter" }
    static var addToLibraryFirst: String { s?.addToLibraryFirst ?? "Add this manga to your library first" }
    static var nextChapter: String { s?.nextChapter ?? "Next chapter" }
    static var lastChapter: String { s?.lastChapter ?? "You're at the last chapter" }

    static func finished(_ chapter: String) -> String { "\(s?.finishedPrefix ?? "Finished:") \(chapter)" }

    static func pageSliderValue(page: Int, count: Int) -> String {
        let template = s?.pageSliderValueTemplate ?? "Page %1$d of %2$d"
        return template
            .replacingOccurrences(of: "%1$d", with: "\(page)")
            .replacingOccurrences(of: "%2$d", with: "\(count)")
    }

    /// `ReadingMode.name` → display label (parity with the Compose `ReadingModeDialog`).
    static func readingModeLabel(_ name: String) -> String {
        switch name {
        case "DEFAULT": return s?.modeDefault ?? "Default"
        case "RIGHT_TO_LEFT": return s?.modeRtl ?? "Right to left"
        case "LEFT_TO_RIGHT": return s?.modeLtr ?? "Left to right"
        case "VERTICAL": return s?.modeVertical ?? "Vertical"
        case "WEBTOON": return s?.modeWebtoon ?? "Webtoon"
        case "CONTINUOUS_VERTICAL": return s?.modeContinuous ?? "Continuous vertical"
        default: return name
        }
    }
}
