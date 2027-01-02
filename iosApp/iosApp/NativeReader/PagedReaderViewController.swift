import UIKit

/// Paged reader for DEFAULT / VERTICAL (vertical paging) and LEFT_TO_RIGHT / RIGHT_TO_LEFT (horizontal
/// paging). One page per swipe, `ContentScale.Fit` (whole page in the viewport). RTL is a visual flip
/// (`transform = scaleX:-1` on the collection, counter-flipped per cell) so the page **index space stays
/// canonical** — matching the Compose `HorizontalPager(reverseLayout=true)` semantics. Chapter advance is
/// driven by the chrome's prev/next buttons, plus auto-advance when the user swipes forward PAST the last
/// page and the shared reader state has a next chapter (see [canGoNext] / [onAdvanceNextChapter]).
final class PagedReaderViewController: UIViewController,
                                       UICollectionViewDataSource,
                                       UICollectionViewDelegateFlowLayout,
                                       UICollectionViewDataSourcePrefetching,
                                       ReaderChildController {
    enum Axis { case horizontal, vertical }

    private let axis: Axis
    private let rtl: Bool
    private let onPageChanged: (Int) -> Void
    private let imageLoader: ReaderImageLoading
    var onOpenInWebView: (() -> Void)?

    private var pages: [ReaderPageItem] = []
    private var prefetchTokens: [IndexPath: String] = [:]
    private let zoomDecodeFactor: CGFloat = 2.5
    private var lastReportedPage = -1
    private var pendingResume: Int?
    private var lastLayoutBoundsSize: CGSize = .zero

    /// Set from the host snapshot: whether the shared reader state has a next chapter to advance to.
    var canGoNext: Bool = false
    /// Invoked when the user swipes forward past the last page while [canGoNext]; wired to OnNextChapter.
    var onAdvanceNextChapter: (() -> Void)?
    /// One-shot guard so a forward-overscroll past the end fires the advance once (reset when new content
    /// arrives, or after a short cooldown / settling back within bounds if the chapter fetch failed).
    private var advanceTriggered = false
    private var advanceResetWorkItem: DispatchWorkItem?

    /// Double-tap-to-zoom recognizer (exposed so the host's single-tap-to-toggle-chrome can require it to
    /// fail — otherwise a double-tap would also toggle the chrome on its first tap).
    let zoomDoubleTap = UITapGestureRecognizer()

    private let layout = UICollectionViewFlowLayout()
    private lazy var collectionView = UICollectionView(frame: .zero, collectionViewLayout: layout)

    init(axis: Axis, rtl: Bool, onPageChanged: @escaping (Int) -> Void,
         imageLoader: ReaderImageLoading = ReaderImageLoader.shared) {
        self.axis = axis
        self.rtl = rtl
        self.onPageChanged = onPageChanged
        self.imageLoader = imageLoader
        super.init(nibName: nil, bundle: nil)
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    deinit {
        advanceResetWorkItem?.cancel()
        cancelPrefetches()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        cancelPrefetches()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        layout.scrollDirection = (axis == .horizontal) ? .horizontal : .vertical
        layout.minimumLineSpacing = 0
        layout.minimumInteritemSpacing = 0
        collectionView.backgroundColor = .systemBackground
        collectionView.isPagingEnabled = true
        collectionView.alwaysBounceHorizontal = (axis == .horizontal)
        collectionView.alwaysBounceVertical = (axis == .vertical)
        collectionView.showsHorizontalScrollIndicator = false
        collectionView.showsVerticalScrollIndicator = false
        collectionView.contentInsetAdjustmentBehavior = .never
        collectionView.dataSource = self
        collectionView.delegate = self
        collectionView.prefetchDataSource = self
        collectionView.register(ReaderPagedCell.self, forCellWithReuseIdentifier: ReaderPagedCell.reuseID)
        collectionView.frame = view.bounds
        collectionView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        if axis == .horizontal && rtl {
            collectionView.transform = CGAffineTransform(scaleX: -1, y: 1)
        }
        view.addSubview(collectionView)

        zoomDoubleTap.numberOfTapsRequired = 2
        zoomDoubleTap.addTarget(self, action: #selector(handleDoubleTap(_:)))
        collectionView.addGestureRecognizer(zoomDoubleTap)
    }

    @objc private func handleDoubleTap(_ g: UITapGestureRecognizer) {
        let loc = g.location(in: collectionView)
        guard let ip = collectionView.indexPathForItem(at: loc),
              let cell = collectionView.cellForItem(at: ip) as? ReaderPagedCell else { return }
        cell.toggleZoom(at: g.location(in: cell))
    }

    override func viewWillLayoutSubviews() {
        super.viewWillLayoutSubviews()
        let newSize = view.bounds.size
        let sizeChanged = newSize != lastLayoutBoundsSize
        let wasZeroSized = lastLayoutBoundsSize.width <= 0 || lastLayoutBoundsSize.height <= 0
        if sizeChanged {
            layout.invalidateLayout()
        }
        if sizeChanged && newSize.width > 0 && newSize.height > 0 {
            cancelPrefetches()
            lastLayoutBoundsSize = newSize
            collectionView.frame = view.bounds
            collectionView.layoutIfNeeded()
            if lastReportedPage >= 0 && lastReportedPage < pages.count {
                let targetOffset: CGPoint = (axis == .horizontal)
                    ? CGPoint(x: CGFloat(lastReportedPage) * newSize.width, y: 0)
                    : CGPoint(x: 0, y: CGFloat(lastReportedPage) * newSize.height)
                collectionView.setContentOffset(targetOffset, animated: false)
            }
            if wasZeroSized && !pages.isEmpty {
                let visible = collectionView.indexPathsForVisibleItems
                if !visible.isEmpty {
                    collectionView.reloadItems(at: visible)
                }
            }
        }
    }

    private var displayScale: CGFloat {
        traitCollection.displayScale > 0 ? traitCollection.displayScale : UIScreen.main.scale
    }

    private var effectiveWidthPt: CGFloat {
        let width = collectionView.bounds.width > 0 ? collectionView.bounds.width : view.bounds.width
        let fallbackWidth = view.window?.windowScene?.screen.bounds.width ?? UIScreen.main.bounds.width
        return max(width > 0 ? width : fallbackWidth, 1)
    }

    func applyTheme(isDark: Bool) {
        let bg: UIColor = isDark ? .black : .systemBackground
        if isViewLoaded {
            view.backgroundColor = bg
            collectionView.backgroundColor = bg
        }
    }

    // Paged modes render the flat page list; the interleaved feed (boundary panels) is continuous-only.
    func setContent(pages newPages: [ReaderPageItem], rows: [ReaderFeedRowItem]) {
        // Full-item equality (ReaderPageItem includes HEADERS): a no-op resend is still dropped,
        // but a post-Cloudflare-solve re-fetch — SAME urls, FRESH cookies — must rebind (audit P1:
        // the old url-only guard kept errored cells 403-ing on stale cookies until reopen).
        guard newPages != pages else { return }
        let urlsChanged = newPages.map({ $0.url }) != pages.map({ $0.url })
        cancelPrefetches()
        pages = newPages
        if urlsChanged {
            advanceResetWorkItem?.cancel()
            advanceResetWorkItem = nil
            advanceTriggered = false // new chapter/content → re-arm the swipe-past-last-page advance
            collectionView.reloadData()
            if let resume = pendingResume { pendingResume = nil; scrollToPage(resume, animated: false) }
        } else {
            // Header-only refresh: rebind the visible cells (off-screen cells bind fresh headers
            // on dequeue); keep position and the advance latch — the content didn't change.
            collectionView.reloadItems(at: collectionView.indexPathsForVisibleItems)
        }
    }

    func setResume(_ index: Int) {
        if pages.isEmpty { pendingResume = index } else { scrollToPage(index, animated: false) }
    }

    func scrollToPage(_ index: Int, animated: Bool) {
        guard index >= 0, index < pages.count else { return }
        // Sync the current-page marker so a programmatic resume/seek doesn't get re-reported as a change.
        lastReportedPage = index
        collectionView.layoutIfNeeded()
        let pos: UICollectionView.ScrollPosition = (axis == .horizontal)
            ? (rtl ? .right : .left)
            : .top
        collectionView.scrollToItem(at: IndexPath(item: index, section: 0), at: pos, animated: animated)
    }

    func currentImage() -> UIImage? {
        // Mid-transition two cells are visible and `visibleCells.first` may be the OUTGOING page —
        // share would then capture the neighbor. Pick the cell nearest the viewport center instead.
        let center = CGPoint(
            x: collectionView.contentOffset.x + collectionView.bounds.width / 2,
            y: collectionView.contentOffset.y + collectionView.bounds.height / 2
        )
        let nearest = collectionView.visibleCells.min { a, b in
            hypot(a.center.x - center.x, a.center.y - center.y) <
                hypot(b.center.x - center.x, b.center.y - center.y)
        }
        return (nearest as? ReaderPagedCell)?.imageView.image
    }

    func collectionView(_ collectionView: UICollectionView, numberOfItemsInSection section: Int) -> Int { pages.count }

    func collectionView(_ collectionView: UICollectionView, cellForItemAt indexPath: IndexPath) -> UICollectionViewCell {
        let cell = collectionView.dequeueReusableCell(withReuseIdentifier: ReaderPagedCell.reuseID, for: indexPath) as! ReaderPagedCell
        cell.contentView.transform = (axis == .horizontal && rtl) ? CGAffineTransform(scaleX: -1, y: 1) : .identity
        let page = pages[indexPath.item]
        cell.imageLoader = imageLoader
        cell.onOpenInWebView = onOpenInWebView
        cell.configure(
            url: page.url, headers: page.headers, trustedHosts: page.trustedHosts, widthPt: effectiveWidthPt
        )
        return cell
    }

    // MARK: - UICollectionViewDataSourcePrefetching

    func collectionView(_ collectionView: UICollectionView, prefetchItemsAt indexPaths: [IndexPath]) {
        let targetWidthPx = effectiveWidthPt * displayScale * zoomDecodeFactor
        var indices = Set<Int>()
        for ip in indexPaths where ip.item >= 0 && ip.item < pages.count {
            indices.insert(ip.item)
            if ip.item + 1 < pages.count { indices.insert(ip.item + 1) }
        }
        for index in indices.sorted() {
            let ip = IndexPath(item: index, section: 0)
            guard prefetchTokens[ip] == nil else { continue }
            let page = pages[index]
            let token = imageLoader.load(
                url: page.url, headers: page.headers, trustedHosts: page.trustedHosts,
                targetWidthPx: targetWidthPx, onProgress: nil
            ) { _ in }
            if !token.isEmpty { prefetchTokens[ip] = token }
        }
    }

    func collectionView(_ collectionView: UICollectionView, cancelPrefetchingForItemsAt indexPaths: [IndexPath]) {
        for ip in indexPaths {
            if let token = prefetchTokens.removeValue(forKey: ip) {
                imageLoader.cancel(token: token)
            }
        }
    }

    private func cancelPrefetches() {
        let tokens = prefetchTokens.values
        prefetchTokens.removeAll()
        tokens.forEach { imageLoader.cancel(token: $0) }
    }

    // Reset a page's zoom once it scrolls off-screen, so returning to it starts at fit (matches Compose's
    // per-page zoom state).
    func collectionView(_ collectionView: UICollectionView, didEndDisplaying cell: UICollectionViewCell, forItemAt indexPath: IndexPath) {
        (cell as? ReaderPagedCell)?.resetZoom()
    }

    func collectionView(_ collectionView: UICollectionView, layout: UICollectionViewLayout, sizeForItemAt indexPath: IndexPath) -> CGSize {
        let width = collectionView.bounds.width > 0 ? collectionView.bounds.width : max(view.bounds.width, 1)
        let height = collectionView.bounds.height > 0 ? collectionView.bounds.height : max(view.bounds.height, 1)
        return CGSize(width: width, height: height)
    }

    func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
        reportPage()
        if advanceTriggered {
            let offset = (axis == .horizontal) ? scrollView.contentOffset.x : scrollView.contentOffset.y
            let maxOffset = (axis == .horizontal)
                ? (scrollView.contentSize.width - scrollView.bounds.width)
                : (scrollView.contentSize.height - scrollView.bounds.height)
            if offset <= maxOffset + 1 {
                scheduleAdvanceReset(delay: 0.75)
            }
        }
    }
    func scrollViewDidEndScrollingAnimation(_ scrollView: UIScrollView) { reportPage() }

    private func scheduleAdvanceReset(delay: TimeInterval) {
        advanceResetWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            self?.advanceTriggered = false
            self?.advanceResetWorkItem = nil
        }
        advanceResetWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
    }

    /// Auto-advance: when the user lifts after dragging forward PAST the trailing edge (the canonical last
    /// page is always at `maxOffset` — the RTL `scaleX:-1` is purely visual, so this is correct for LTR,
    /// RTL, and vertical paging alike), and the shared state has a next chapter, advance to it. One-shot
    /// per content set; only fires on a deliberate over-drag (≥30% of the viewport), never on a
    /// programmatic resume/seek (those don't end user dragging) or a normal page-to-page swipe.
    func scrollViewDidEndDragging(_ scrollView: UIScrollView, willDecelerate decelerate: Bool) {
        // A drag that ends EXACTLY at a page boundary settles with decelerate=false, so neither
        // didEndDecelerating nor didEndScrollingAnimation fires — report the page here or the
        // progress stays one page stale until the next scroll event.
        if !decelerate { reportPage() }
        guard canGoNext, !advanceTriggered, !pages.isEmpty else { return }
        let offset: CGFloat
        let maxOffset: CGFloat
        let viewport: CGFloat
        if axis == .horizontal {
            offset = scrollView.contentOffset.x
            maxOffset = scrollView.contentSize.width - scrollView.bounds.width
            viewport = scrollView.bounds.width
        } else {
            offset = scrollView.contentOffset.y
            maxOffset = scrollView.contentSize.height - scrollView.bounds.height
            viewport = scrollView.bounds.height
        }
        if viewport > 0, offset - maxOffset > viewport * 0.3 {
            advanceTriggered = true
            scheduleAdvanceReset(delay: 1.5)
            onAdvanceNextChapter?()
        }
    }

    private func reportPage() {
        guard !pages.isEmpty else { return }
        // contentOffset → canonical page index (the RTL transform is purely visual).
        let raw: Int = (axis == .horizontal)
            ? Int((collectionView.contentOffset.x / max(collectionView.bounds.width, 1)).rounded())
            : Int((collectionView.contentOffset.y / max(collectionView.bounds.height, 1)).rounded())
        let clamped = max(0, min(raw, pages.count - 1))
        if clamped != lastReportedPage {
            lastReportedPage = clamped
            onPageChanged(clamped)
        }
    }
}
