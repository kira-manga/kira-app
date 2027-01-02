import UIKit
import ComposeApp

/// Root native reader VC (the object Swift's factory returns to Kotlin's `UIKitViewController`).
///
/// Uses a per-VC attachment to the destination-owned `ReaderNativeSession`: observes snapshots,
/// renders the right child (continuous vs paged), overlays UIKit chrome **bars** (never the middle), and
/// forwards user actions back as intents. All list/append/resume/history/progress logic stays in the
/// shared `ReaderViewModel`; this VC is a renderer. The scroll view sits at z-index 0 and fills the
/// screen, so it always owns the pan; chrome bars float above it at the edges.
final class ReaderHostViewController: UIViewController, UIGestureRecognizerDelegate {
    private let session: ReaderNativeSession
    private var attachment: ReaderNativeAttachment?
    private weak var observedScene: UIWindowScene?
    private var sceneObservers: [NSObjectProtocol] = []
    private var accessibilityObservers: [NSObjectProtocol] = []
    private let chrome = ReaderChromeBars()
    private let loadingSpinner = UIActivityIndicatorView(style: .large)
    private let errorLabel = UILabel()
    private let retryButton = UIButton(type: .system)
    private lazy var errorStack = UIStackView(arrangedSubviews: [errorLabel, retryButton])
    private var child: ReaderChildController?
    private var currentMode = ""
    private var didResume = false
    private var lastAnchorChapterUrl: String?
    private var hasPages = false
    /// Last applied feed signature — the page/feed arrays are re-mapped + re-sent only when this changes
    /// (append / chapter jump), never on a page-scroll snapshot. `.min` forces a re-send into a new child.
    private var lastFeedSignature: Int = .min
    /// Feed index of the active chapter's first page (from the latest snapshot) — maps a within-chapter
    /// scrubber position back to an absolute page index.
    private var activeChapterStart = 0
    /// Current `ReadingMode.name` from the latest snapshot — drives the picker's checkmark.
    private var currentReadingMode = ""
    /// Active chapter URL + source api from the latest snapshot — for the per-page "Open in WebView".
    private var activeChapterUrl = ""
    private var sourceApi = ""
    private var autoHide: DispatchWorkItem?
    private var currentErrorMessage: String?
    private weak var lastAppliedStringsRef: AnyObject?
    private var lastLocaleIdentifier: String = Locale.current.identifier
    private var isDarkTheme: Bool = ReaderNativeBridge.shared.isDarkTheme

    override var preferredStatusBarStyle: UIStatusBarStyle {
        isDarkTheme ? .lightContent : .darkContent
    }

    /// Syncs UIKit reader chrome (`UIVisualEffectView`, pills, icons, labels, alerts, status bar)
    /// with Kira's active Dark vs Light theme rather than inheriting the simulator/OS default.
    func applyDarkTheme(_ isDark: Bool) {
        isDarkTheme = isDark
        let style: UIUserInterfaceStyle = isDark ? .dark : .light
        if overrideUserInterfaceStyle != style {
            overrideUserInterfaceStyle = style
        }
        if isViewLoaded {
            view.backgroundColor = isDark ? .black : .systemBackground
        }
        child?.applyTheme(isDark: isDark)
        presentedViewController?.overrideUserInterfaceStyle = style
        setNeedsStatusBarAppearanceUpdate()
        parent?.setNeedsStatusBarAppearanceUpdate()
    }

    /// `ReadingMode.name`s in picker order; labels come from `ReaderStrings` (localized).
    private let readingModeNames = ["DEFAULT", "RIGHT_TO_LEFT", "LEFT_TO_RIGHT", "VERTICAL", "WEBTOON", "CONTINUOUS_VERTICAL"]

    init(session: ReaderNativeSession) {
        self.session = session
        super.init(nibName: nil, bundle: nil)
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        applyDarkTheme(ReaderNativeBridge.shared.isDarkTheme)

        // Install loading/error overlays BEFORE chrome bars so errorStack sits beneath topBar/bottomBar;
        // the scroll view is inserted beneath both (index 0) in ensureChild.
        installLoadingAndError()
        chrome.install(in: view)
        wireChrome()
        observeAssistiveTechnology()
        updateControlsAccessibilityAction(uiVisible: chrome.visible)

        attachment = session.start(
            onSnapshot: { [weak self] snapshot in self?.apply(snapshot) },
            onShowNotInLibrary: { [weak self] in self?.toast(ReaderStrings.addToLibraryFirst) },
            onShowError: { [weak self] message in
                let text = message.isEmpty ? ReaderStrings.couldntLoadChapter : message
                self?.toast(text)
            }
        )
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        applyDarkTheme(ReaderNativeBridge.shared.isDarkTheme)
        observeReaderScene()
        attachment?.onVisibilityChanged(visible: true)
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        autoHide?.cancel()
        autoHide = nil
        if presentedViewController != nil {
            dismiss(animated: false)
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        attachment?.onVisibilityChanged(visible: false)
        removeSceneObservers()
    }

    deinit {
        autoHide?.cancel()
        sceneObservers.forEach { NotificationCenter.default.removeObserver($0) }
        accessibilityObservers.forEach { NotificationCenter.default.removeObserver($0) }
        // The remembered session may already serve a replacement VC. Detach only this VC's lease.
        // Keep the Kotlin gate main-confined even if the last interop reference is released elsewhere.
        let oldAttachment = attachment
        if Thread.isMainThread {
            oldAttachment?.detach()
        } else {
            DispatchQueue.main.async { oldAttachment?.detach() }
        }
    }

    private func observeReaderScene() {
        let scene = viewIfLoaded?.window?.windowScene
        // A duplicate didAppear must not overwrite an explicit willDeactivate edge with a stale
        // activationState sample. Existing observation already owns this scene's subsequent edges.
        guard observedScene !== scene else { return }
        removeSceneObservers()
        observedScene = scene
        if let scene = scene {
            let events: [(Notification.Name, Bool)] = [
                (UIScene.didActivateNotification, true),
                (UIScene.willDeactivateNotification, false),
                (UIScene.didEnterBackgroundNotification, false),
                (UIScene.didDisconnectNotification, false),
            ]
            sceneObservers = events.map { name, active in
                NotificationCenter.default.addObserver(forName: name, object: scene, queue: .main) {
                    [weak self, weak scene] _ in
                    guard let self = self, let scene = scene, self.observedScene === scene else { return }
                    // willDeactivate can arrive before activationState changes. Trust the event,
                    // and never begin for a scene this Reader is no longer attached to.
                    let isActive = active && self.viewIfLoaded?.window?.windowScene === scene
                    self.attachment?.onSceneActiveChanged(active: isActive)
                }
            }
        }
        // Register before sampling: an initially inactive mount waits for didActivate. There is no
        // application-global fallback or guessed connected scene when the view has no window.
        attachment?.onSceneActiveChanged(active: scene?.activationState == .foregroundActive)
    }

    private func removeSceneObservers() {
        sceneObservers.forEach { NotificationCenter.default.removeObserver($0) }
        sceneObservers.removeAll()
        observedScene = nil
        attachment?.onSceneActiveChanged(active: false)
    }

    /// Full-screen loading + error overlay, shown while the chapter is still resolving its image URLs
    /// (no pages yet) — so the reader never looks like an empty/un-padded black screen (#4).
    private func installLoadingAndError() {
        loadingSpinner.color = .label
        loadingSpinner.hidesWhenStopped = true
        loadingSpinner.transform = CGAffineTransform(scaleX: 1.6, y: 1.6)
        loadingSpinner.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(loadingSpinner)

        // Localized via the shared compose-resources bridge (ReaderStrings), matching every other
        // reader string — refreshed in applyLocalizedStrings() so late setStrings or live locale
        // switches never leave stale labels.
        errorLabel.textColor = .secondaryLabel
        errorLabel.font = UIFont.preferredFont(forTextStyle: .subheadline)
        errorLabel.adjustsFontForContentSizeCategory = true
        errorLabel.textAlignment = .center
        errorLabel.numberOfLines = 0
        retryButton.titleLabel?.font = UIFont.preferredFont(forTextStyle: .body)
        retryButton.titleLabel?.adjustsFontForContentSizeCategory = true
        retryButton.tintColor = .tintColor
        retryButton.translatesAutoresizingMaskIntoConstraints = false
        retryButton.addTarget(self, action: #selector(retryTapped), for: .touchUpInside)
        lastAppliedStringsRef = ReaderNativeBridge.shared.strings
        lastLocaleIdentifier = Locale.current.identifier
        applyLocalizedStrings()
        errorStack.axis = .vertical
        errorStack.spacing = 12
        errorStack.alignment = .center
        errorStack.isHidden = true
        errorStack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(errorStack)

        let safe = view.safeAreaLayoutGuide
        let errorCenterY = errorStack.centerYAnchor.constraint(equalTo: safe.centerYAnchor)
        errorCenterY.priority = .defaultHigh
        NSLayoutConstraint.activate([
            loadingSpinner.centerXAnchor.constraint(equalTo: safe.centerXAnchor),
            loadingSpinner.centerYAnchor.constraint(equalTo: safe.centerYAnchor),
            retryButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            errorStack.centerXAnchor.constraint(equalTo: safe.centerXAnchor),
            errorCenterY,
            errorStack.topAnchor.constraint(greaterThanOrEqualTo: safe.topAnchor, constant: 64),
            errorStack.bottomAnchor.constraint(lessThanOrEqualTo: safe.bottomAnchor, constant: -64),
            errorStack.leadingAnchor.constraint(greaterThanOrEqualTo: safe.leadingAnchor, constant: 24),
            errorStack.trailingAnchor.constraint(lessThanOrEqualTo: safe.trailingAnchor, constant: -24),
        ])
    }

    @objc private func retryTapped() { session.onRetry() }

    // MARK: - Chrome wiring

    private func wireChrome() {
        chrome.onBack = { [weak self] in self?.session.onBackClick() }
        chrome.onToggleBookmark = { [weak self] in self?.session.onToggleBookmark() }
        chrome.onPrevChapter = { [weak self] in self?.session.onPrevChapter() }
        chrome.onNextChapter = { [weak self] in self?.session.onNextChapter() }
        chrome.onShare = { [weak self] in self?.shareCurrentPage() }
        chrome.onPickReadingMode = { [weak self] in self?.presentReadingModePicker() }
        chrome.onSeek = { [weak self] index in
            guard let self = self else { return }
            // The scrubber is scoped to the active chapter (0-based within-chapter); map it back to an
            // absolute feed index so seeking works across appended chapters in continuous mode.
            let feedIndex = self.activeChapterStart + index
            self.child?.scrollToPage(feedIndex, animated: false)
            self.session.onPageChanged(index: Int32(feedIndex))
        }
        chrome.onSeekingChanged = { [weak self] seeking in
            guard let self = self else { return }
            if seeking {
                self.autoHide?.cancel()
            } else if self.chrome.visible {
                self.scheduleAutoHide()
            }
        }
    }

    @objc private func handleTap() { session.onUiToggle() }

    // MARK: - Snapshot → UI

    private func apply(_ snapshot: IosReaderSnapshot) {
        ReaderPerfLog.mainTask("apply feed=\(snapshot.feedSignature) pages=\(snapshot.pages.count)") {
            applyInner(snapshot)
        }
    }

    private func applyInner(_ snapshot: IosReaderSnapshot) {
        ensureChild(forMode: snapshot.readingMode)

        // Re-map + re-send the page/feed arrays ONLY when the feed actually changed (append / chapter
        // jump) — never on a page-scroll snapshot. This is the hot path while scrolling (every
        // onPageChanged emits a snapshot); doing the O(n) bridge map + setContent here was the iOS-only
        // main-thread cost Android avoids via `remember`. `snapshot.pages.count/.isEmpty` stay O(1).
        let feedSig = Int(snapshot.feedSignature)
        if feedSig != lastFeedSignature {
            lastFeedSignature = feedSig
            let trustedHosts = snapshot.trustedHosts
            let pages: [ReaderPageItem] = snapshot.pages.map {
                ReaderPageItem(url: $0.url, headers: $0.headers, trustedHosts: trustedHosts)
            }
            let rows: [ReaderFeedRowItem] = snapshot.feedRows.map { row in
                row.isBoundary
                    ? .boundary(finished: row.finishedLabel, next: row.nextLabel)
                    : .image(
                        ReaderPageItem(url: row.url, headers: row.headers, trustedHosts: trustedHosts),
                        pageIndex: Int(row.pageIndex)
                    )
            }
            child?.setContent(pages: pages, rows: rows)
            // Resume on first fill AND whenever the anchor chapter changes (next/prev replaces the
            // feed with a new chapter URL, even when consecutive chapters share an intro image).
            // Appends keep the same anchor chapter URL, so they never re-trigger a jump.
            let anchorChapterUrl: String? = pages.isEmpty
                ? nil
                : (snapshot.pageChapters.first ?? (snapshot.activeChapterUrl.isEmpty ? nil : snapshot.activeChapterUrl))
            if anchorChapterUrl != lastAnchorChapterUrl {
                lastAnchorChapterUrl = anchorChapterUrl
                didResume = false
            }
            if !didResume && !pages.isEmpty {
                didResume = true
                child?.setResume(Int(snapshot.currentPageIndex))
            }
        }

        hasPages = !snapshot.pages.isEmpty

        activeChapterStart = Int(snapshot.activeChapterStartIndex)
        // Keep the paged child's auto-advance gate in sync with the shared state (no next chapter ⇒
        // swiping past the last page just bounces; the boundary/last-chapter panel is continuous-only).
        (child as? PagedReaderViewController)?.canGoNext = snapshot.canGoNext
        currentReadingMode = snapshot.readingMode
        activeChapterUrl = snapshot.activeChapterUrl
        sourceApi = snapshot.sourceApi
        chrome.update(
            title: snapshot.mangaTitle,
            chapter: snapshot.chapterLabel,
            // Per-chapter (segment-scoped) HUD, not flat-feed — so the indicator and scrubber reflect the
            // chapter in view and update immediately on chapter nav (driven by the VM snapshot, not scroll).
            page: Int(snapshot.activeChapterPageNumber),
            count: Int(snapshot.activeChapterPageCount),
            bookmarked: snapshot.isBookmarked,
            canPrev: snapshot.canGoPrev,
            canNext: snapshot.canGoNext
        )
        chrome.setVisible(snapshot.isUiVisible)
        updateControlsAccessibilityAction(uiVisible: snapshot.isUiVisible)

        // Full-screen loading / error state while the chapter has no pages yet (#4).
        // Avoid walking the entire child view hierarchy on every scroll snapshot; refresh strings only
        // when the error text, shared strings instance, or current locale actually changed.
        let stringsRef: AnyObject? = ReaderNativeBridge.shared.strings
        let localeId = Locale.current.identifier
        if snapshot.errorMessage != currentErrorMessage
            || stringsRef !== lastAppliedStringsRef
            || localeId != lastLocaleIdentifier {
            currentErrorMessage = snapshot.errorMessage
            lastAppliedStringsRef = stringsRef
            lastLocaleIdentifier = localeId
            applyLocalizedStrings()
        }
        let initialLoading = snapshot.isInitialLoading
        if initialLoading { loadingSpinner.startAnimating() } else { loadingSpinner.stopAnimating() }
        errorStack.isHidden = !(snapshot.hasError && snapshot.pages.isEmpty)

        if snapshot.isUiVisible && hasPages && presentedViewController == nil && !chrome.isSeeking {
            scheduleAutoHide()
        } else {
            autoHide?.cancel()
        }
    }

    private func ensureChild(forMode mode: String) {
        guard mode != currentMode || child == nil else { return }
        currentMode = mode
        child?.willMove(toParent: nil)
        child?.view.removeFromSuperview()
        child?.removeFromParent()

        let onPageChanged: (Int) -> Void = { [weak self] index in
            self?.session.onPageChanged(index: Int32(index))
        }
        let newChild: ReaderChildController
        switch mode {
        case "WEBTOON", "CONTINUOUS_VERTICAL":
            newChild = WebtoonReaderViewController(
                onPageChanged: onPageChanged,
                onReachedEnd: { [weak self] in self?.session.onAppendNextChapter() }
            )
        case "LEFT_TO_RIGHT":
            newChild = PagedReaderViewController(axis: .horizontal, rtl: false, onPageChanged: onPageChanged)
        case "RIGHT_TO_LEFT":
            newChild = PagedReaderViewController(axis: .horizontal, rtl: true, onPageChanged: onPageChanged)
        default: // VERTICAL, DEFAULT
            newChild = PagedReaderViewController(axis: .vertical, rtl: false, onPageChanged: onPageChanged)
        }

        newChild.onOpenInWebView = { [weak self] in
            guard let self = self, !self.activeChapterUrl.isEmpty else { return }
            self.session.onOpenInWebView(url: self.activeChapterUrl, api: self.sourceApi)
        }
        // Paged-only: swiping forward past the last page advances to the next chapter (OnNextChapter
        // replaces the page set — the continuous modes instead APPEND via onReachedEnd above).
        (newChild as? PagedReaderViewController)?.onAdvanceNextChapter = { [weak self] in
            self?.session.onNextChapter()
        }

        addChild(newChild)
        newChild.view.frame = view.bounds
        newChild.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        // Beneath the chrome bars (index 0), full-screen — so the scroll view always owns the pan and the
        // middle is never covered by an overlay (the root cause of the prior dead-scroll / dead-tap bug).
        view.insertSubview(newChild.view, at: 0)
        newChild.didMove(toParent: self)
        newChild.applyTheme(isDark: isDarkTheme)
        lastAnchorChapterUrl = nil // force a resume into the freshly-created child
        lastFeedSignature = .min // force re-sending the feed into the freshly-created child

        // Tap-to-toggle lives on the SCROLL view, never on a gesture wrapping it — so the pan is never
        // stolen. cancelsTouchesInView=false keeps scrolling intact; delegate ignores UIControl taps
        // (e.g. Retry / Open in WebView buttons inside ReaderPageErrorView).
        let tap = UITapGestureRecognizer(target: self, action: #selector(handleTap))
        tap.cancelsTouchesInView = false
        tap.delegate = self
        // Let the double-tap-to-zoom win first — otherwise a double-tap would toggle the chrome on its
        // first tap before zooming. Both paged and continuous (webtoon) modes have a zoom double-tap.
        if let paged = newChild as? PagedReaderViewController {
            tap.require(toFail: paged.zoomDoubleTap)
        }
        if let webtoon = newChild as? WebtoonReaderViewController {
            tap.require(toFail: webtoon.zoomDoubleTap)
        }
        newChild.view.addGestureRecognizer(tap)

        child = newChild
        didResume = false
        updateControlsAccessibilityAction(uiVisible: chrome.visible)
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        var current: UIView? = touch.view
        while let view = current {
            if view is UIControl { return false }
            current = view.superview
        }
        return true
    }

    private var isAssistiveTechnologyActive: Bool {
        UIAccessibility.isVoiceOverRunning || UIAccessibility.isSwitchControlRunning
    }

    private func observeAssistiveTechnology() {
        let names: [Notification.Name] = [
            UIAccessibility.voiceOverStatusDidChangeNotification,
            UIAccessibility.switchControlStatusDidChangeNotification,
        ]
        accessibilityObservers = names.map { name in
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                guard let self = self else { return }
                if self.isAssistiveTechnologyActive {
                    self.autoHide?.cancel()
                } else if self.chrome.visible {
                    self.scheduleAutoHide()
                }
            }
        }
    }

    private func updateControlsAccessibilityAction(uiVisible: Bool) {
        let actionName = uiVisible ? ReaderStrings.hideControls : ReaderStrings.showControls
        let action = UIAccessibilityCustomAction(name: actionName) { [weak self] _ in
            self?.session.onUiToggle()
            return true
        }
        view.accessibilityCustomActions = [action]
        child?.view.accessibilityCustomActions = [action]
    }

    private func scheduleAutoHide() {
        autoHide?.cancel()
        guard hasPages, presentedViewController == nil, !chrome.isSeeking, !isAssistiveTechnologyActive else { return }
        let work = DispatchWorkItem { [weak self] in
            guard let self = self,
                  self.chrome.visible,
                  self.hasPages,
                  self.presentedViewController == nil,
                  !self.chrome.isSeeking,
                  !self.isAssistiveTechnologyActive else { return }
            self.session.onUiToggle()
        }
        autoHide = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 3, execute: work)
    }

    private func applyLocalizedStrings() {
        let resolvedError = (currentErrorMessage?.isEmpty == false)
            ? currentErrorMessage
            : ReaderStrings.couldntLoadChapter
        errorLabel.text = resolvedError
        retryButton.setTitle(ReaderStrings.retry, for: .normal)
        refreshVisiblePageErrorViews(in: child?.view)
    }

    private func refreshVisiblePageErrorViews(in root: UIView?) {
        guard let root = root else { return }
        for subview in root.subviews {
            if let pageError = subview as? ReaderPageErrorView {
                pageError.applyStrings()
            } else {
                refreshVisiblePageErrorViews(in: subview)
            }
        }
    }

    /// Reading-mode picker (parity with the Compose `ReadingModeDialog`). Selecting a mode dispatches
    /// `onReadingModeChanged`; the VM persists it, the observer re-emits, and the next snapshot swaps the
    /// child VC (continuous ↔ paged) via `ensureChild`, resuming to the same page.
    private func presentReadingModePicker() {
        guard presentedViewController == nil else { return }
        autoHide?.cancel()
        let sheet = UIAlertController(title: ReaderStrings.readingMode, message: nil, preferredStyle: .actionSheet)
        sheet.overrideUserInterfaceStyle = isDarkTheme ? .dark : .light
        for name in readingModeNames {
            let selected = name == currentReadingMode
            let label = ReaderStrings.readingModeLabel(name)
            sheet.addAction(UIAlertAction(title: selected ? "✓ \(label)" : label, style: .default) { [weak self] _ in
                self?.session.onReadingModeChanged(modeName: name)
            })
        }
        sheet.addAction(UIAlertAction(title: ReaderStrings.cancel, style: .cancel) { [weak self] _ in
            guard let self = self, self.chrome.visible else { return }
            self.scheduleAutoHide()
        })
        // iPad only: anchor the popover so presentation doesn't crash on iPad while preserving the
        // native bottom action sheet (with Cancel button) on iPhone (including iOS 26+).
        if traitCollection.userInterfaceIdiom == .pad, let pop = sheet.popoverPresentationController {
            pop.sourceView = view
            pop.sourceRect = CGRect(x: view.bounds.midX, y: 72, width: 0, height: 0)
            pop.permittedArrowDirections = .up
        }
        present(sheet, animated: true)
    }

    private func shareCurrentPage() {
        guard let image = child?.currentImage() else { return }
        guard presentedViewController == nil else { return }
        autoHide?.cancel()
        let activity = UIActivityViewController(activityItems: [image], applicationActivities: nil)
        activity.overrideUserInterfaceStyle = isDarkTheme ? .dark : .light
        activity.completionWithItemsHandler = { [weak self] _, _, _, _ in
            guard let self = self, self.chrome.visible else { return }
            self.scheduleAutoHide()
        }
        if let pop = activity.popoverPresentationController {
            pop.sourceView = view
            pop.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.maxY - 72, width: 0, height: 0)
            pop.permittedArrowDirections = .down
        }
        present(activity, animated: true)
    }

    private func toast(_ message: String) {
        guard presentedViewController == nil, viewIfLoaded?.window != nil else { return }
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.overrideUserInterfaceStyle = isDarkTheme ? .dark : .light
        present(alert, animated: true)
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.6) { [weak alert] in
            alert?.dismiss(animated: true)
        }
    }
}
