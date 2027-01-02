import UIKit

/// Per-page loading indicator: an indeterminate spinner that upgrades to a determinate ring + "NN%" once
/// the loader reports a download fraction (parity with the Compose reader's determinate/indeterminate
/// `CircularProgressIndicator`). Shared by the webtoon and paged cells.
final class ReaderPageProgressView: UIView {
    private let spinner = UIActivityIndicatorView(style: .large)
    private let trackLayer = CAShapeLayer()
    private let progressLayer = CAShapeLayer()
    private let percentLabel = UILabel()

    override init(frame: CGRect) {
        super.init(frame: frame)
        translatesAutoresizingMaskIntoConstraints = false
        widthAnchor.constraint(equalToConstant: 56).isActive = true
        heightAnchor.constraint(equalToConstant: 56).isActive = true

        spinner.color = .label
        spinner.hidesWhenStopped = true
        spinner.transform = CGAffineTransform(scaleX: 1.4, y: 1.4)
        spinner.translatesAutoresizingMaskIntoConstraints = false
        addSubview(spinner)

        for shape in [trackLayer, progressLayer] {
            shape.fillColor = UIColor.clear.cgColor
            shape.lineWidth = 4
            shape.lineCap = .round
            layer.addSublayer(shape)
        }
        updateRingColors()
        progressLayer.strokeEnd = 0
        progressLayer.actions = ["strokeEnd": NSNull()] // no implicit animation per update

        percentLabel.font = UIFontMetrics(forTextStyle: .caption2).scaledFont(for: .systemFont(ofSize: 12, weight: .medium))
        percentLabel.adjustsFontForContentSizeCategory = true
        percentLabel.textColor = .label
        percentLabel.textAlignment = .center
        percentLabel.translatesAutoresizingMaskIntoConstraints = false
        addSubview(percentLabel)

        NSLayoutConstraint.activate([
            spinner.centerXAnchor.constraint(equalTo: centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: centerYAnchor),
            percentLabel.centerXAnchor.constraint(equalTo: centerXAnchor),
            percentLabel.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
        showRing(false)
        isHidden = true
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        if traitCollection.hasDifferentColorAppearance(comparedTo: previousTraitCollection) {
            updateRingColors()
        }
    }

    private func updateRingColors() {
        trackLayer.strokeColor = UIColor.tertiaryLabel.resolvedColor(with: traitCollection).cgColor
        progressLayer.strokeColor = UIColor.label.resolvedColor(with: traitCollection).cgColor
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let r = min(bounds.width, bounds.height) / 2 - 3
        let path = UIBezierPath(arcCenter: CGPoint(x: bounds.midX, y: bounds.midY), radius: r,
                                startAngle: -.pi / 2, endAngle: .pi * 1.5, clockwise: true).cgPath
        trackLayer.path = path; trackLayer.frame = bounds
        progressLayer.path = path; progressLayer.frame = bounds
    }

    func startIndeterminate() {
        isHidden = false
        showRing(false)
        spinner.startAnimating()
    }

    /// `fraction` in 0…1. Near-0 or near-1 falls back to the spinner to avoid an empty/full-ring flash
    /// (and keeps an indeterminate spinner visible while a downloaded image waits for / runs decode).
    func setFraction(_ fraction: Double) {
        guard fraction > 0.01, fraction < 0.99 else {
            startIndeterminate()
            return
        }
        isHidden = false
        spinner.stopAnimating()
        showRing(true)
        progressLayer.strokeEnd = CGFloat(fraction)
        percentLabel.text = "\(Int(fraction * 100))%"
    }

    func hide() {
        isHidden = true
        spinner.stopAnimating()
    }

    private func showRing(_ show: Bool) {
        trackLayer.isHidden = !show
        progressLayer.isHidden = !show
        percentLabel.isHidden = !show
    }
}

/// Per-page error slot: a message with **Retry** and **Open in WebView** actions (the latter opens the
/// current chapter in the WebView for Cloudflare recovery, via the shared reader effect path).
final class ReaderPageErrorView: UIView {
    var onRetry: (() -> Void)?
    var onOpenInWebView: (() -> Void)?

    private let label = UILabel()
    private let retryButton = UIButton(type: .system)
    private let webButton = UIButton(type: .system)

    override var isHidden: Bool {
        didSet {
            if !isHidden { applyStrings() }
        }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        label.textColor = .secondaryLabel
        label.font = UIFont.preferredFont(forTextStyle: .subheadline)
        label.adjustsFontForContentSizeCategory = true
        label.numberOfLines = 0
        label.textAlignment = .center
        retryButton.titleLabel?.font = UIFont.preferredFont(forTextStyle: .body)
        retryButton.titleLabel?.adjustsFontForContentSizeCategory = true
        retryButton.tintColor = .label
        retryButton.translatesAutoresizingMaskIntoConstraints = false
        retryButton.addTarget(self, action: #selector(retry), for: .touchUpInside)
        webButton.titleLabel?.font = UIFont.preferredFont(forTextStyle: .body)
        webButton.titleLabel?.adjustsFontForContentSizeCategory = true
        webButton.tintColor = .label
        webButton.translatesAutoresizingMaskIntoConstraints = false
        webButton.addTarget(self, action: #selector(web), for: .touchUpInside)
        applyStrings()
        let stack = UIStackView(arrangedSubviews: [label, retryButton, webButton])
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 8
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        NSLayoutConstraint.activate([
            retryButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            webButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            stack.topAnchor.constraint(equalTo: topAnchor),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor),
        ])
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil { applyStrings() }
    }

    func applyStrings() {
        label.text = ReaderStrings.failedToLoadImage
        retryButton.setTitle(ReaderStrings.retry, for: .normal)
        webButton.setTitle(ReaderStrings.openInWebView, for: .normal)
    }

    @objc private func retry() { onRetry?() }
    @objc private func web() { onOpenInWebView?() }
}
