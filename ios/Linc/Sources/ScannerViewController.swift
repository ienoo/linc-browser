import AVFoundation
import ImageIO
import PhotosUI
import UIKit
import Vision

/// 扫一扫：相机实时识别 + 相册图片识别。
/// 对应 Android 版 ScanActivity / ScanOverlayView；
/// iOS 不需要 ZXing，AVCaptureMetadataOutput 和 Vision 都是系统自带。
final class ScannerViewController: UIViewController {

    var onResult: ((String) -> Void)?

    // MARK: - 相机

    private let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "com.doing.browser.scan.session")
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var cameraDevice: AVCaptureDevice?
    private var isConfigured = false

    // MARK: - 视图

    private let dimLayer = CAShapeLayer()
    private let frameLayer = CAShapeLayer()
    private let scanLine = UIView()
    private let titleLabel = UILabel()
    private let hintLabel = UILabel()
    private let closeButton = UIButton(type: .system)
    private let torchButton = UIButton(type: .system)
    private let galleryButton = UIButton(type: .system)

    // MARK: - 状态

    private var hasHandledResult = false
    private var isTorchOn = false
    private var isSessionRunning = false

    private var scanRect: CGRect {
        let side = min(view.bounds.width * 0.68, 280)
        return CGRect(
            x: (view.bounds.width - side) / 2,
            y: (view.bounds.height - side) / 2 - 24,
            width: side,
            height: side
        )
    }

    // MARK: - 生命周期

    override func viewDidLoad() {
        super.viewDidLoad()
        // 取景页固定深色，不跟随系统切浅色，否则夜间会白闪（同 Android 的 Theme.DoingBrowser.Scan）
        overrideUserInterfaceStyle = .dark
        view.backgroundColor = UIColor(red: 0x0B / 255.0, green: 0x0F / 255.0, blue: 0x16 / 255.0, alpha: 1)

        setUpViews()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
        updateOverlay()
        layoutScanLine()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        requestCameraAndStart()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        stopSession()
        turnOffTorch()
    }

    // MARK: - 界面

    private func setUpViews() {
        titleLabel.text = "扫一扫"
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 17, weight: .semibold)
        titleLabel.textAlignment = .center
        titleLabel.translatesAutoresizingMaskIntoConstraints = false

        hintLabel.text = "将二维码放入框内，自动识别"
        hintLabel.textColor = UIColor.white.withAlphaComponent(0.72)
        hintLabel.font = .systemFont(ofSize: 13)
        hintLabel.textAlignment = .center
        hintLabel.numberOfLines = 0
        hintLabel.translatesAutoresizingMaskIntoConstraints = false

        configureRoundButton(closeButton, symbol: "xmark", label: "关闭扫一扫",
                             action: #selector(closeTapped))
        configureRoundButton(torchButton, symbol: "flashlight.off.fill", label: "手电筒",
                             action: #selector(torchTapped))
        configureRoundButton(galleryButton, symbol: "photo.on.rectangle", label: "从相册选择图片",
                             action: #selector(galleryTapped))
        torchButton.isEnabled = false
        torchButton.alpha = 0.35

        // 遮罩：全屏压暗 + 中间镂空
        dimLayer.fillColor = UIColor.black.withAlphaComponent(0.65).cgColor
        dimLayer.fillRule = .evenOdd
        view.layer.addSublayer(dimLayer)

        // 取景框描边
        frameLayer.strokeColor = UIColor.white.cgColor
        frameLayer.fillColor = UIColor.clear.cgColor
        frameLayer.lineWidth = 2
        view.layer.addSublayer(frameLayer)

        scanLine.backgroundColor = UIColor(red: 0x1F / 255.0, green: 0x6F / 255.0, blue: 0xEB / 255.0, alpha: 1)
        scanLine.layer.cornerRadius = 1
        scanLine.layer.shadowColor = UIColor(red: 0x1F / 255.0, green: 0x6F / 255.0, blue: 0xEB / 255.0, alpha: 1).cgColor
        scanLine.layer.shadowOpacity = 0.9
        scanLine.layer.shadowRadius = 6
        scanLine.layer.shadowOffset = .zero
        view.addSubview(scanLine)

        view.addSubview(titleLabel)
        view.addSubview(hintLabel)
        view.addSubview(closeButton)
        view.addSubview(torchButton)
        view.addSubview(galleryButton)

        let safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            titleLabel.topAnchor.constraint(equalTo: safe.topAnchor, constant: 12),
            titleLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor),

            closeButton.centerYAnchor.constraint(equalTo: titleLabel.centerYAnchor),
            closeButton.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: 12),

            hintLabel.bottomAnchor.constraint(equalTo: safe.bottomAnchor, constant: -132),
            hintLabel.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: 32),
            hintLabel.trailingAnchor.constraint(equalTo: safe.trailingAnchor, constant: -32),

            galleryButton.bottomAnchor.constraint(equalTo: safe.bottomAnchor, constant: -48),
            galleryButton.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: 52),

            torchButton.bottomAnchor.constraint(equalTo: safe.bottomAnchor, constant: -48),
            torchButton.trailingAnchor.constraint(equalTo: safe.trailingAnchor, constant: -52)
        ])
    }

    private func configureRoundButton(
        _ button: UIButton, symbol: String, label: String, action: Selector
    ) {
        let configuration = UIImage.SymbolConfiguration(pointSize: 19, weight: .semibold)
        button.setImage(UIImage(systemName: symbol, withConfiguration: configuration), for: .normal)
        button.tintColor = .white
        button.backgroundColor = UIColor.white.withAlphaComponent(0.14)
        button.layer.cornerRadius = 22
        button.accessibilityLabel = label
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
        NSLayoutConstraint.activate([
            button.widthAnchor.constraint(equalToConstant: 44),
            button.heightAnchor.constraint(equalToConstant: 44)
        ])
    }

    private func updateOverlay() {
        let rect = scanRect

        let path = UIBezierPath(rect: view.bounds)
        path.append(UIBezierPath(roundedRect: rect, cornerRadius: 16))
        dimLayer.path = path.cgPath
        frameLayer.path = UIBezierPath(roundedRect: rect, cornerRadius: 16).cgPath
    }

    private func layoutScanLine() {
        let rect = scanRect
        scanLine.layer.removeAllAnimations()
        scanLine.frame = CGRect(x: rect.minX + 10, y: rect.minY + 12, width: rect.width - 20, height: 2)

        let animation = CABasicAnimation(keyPath: "transform.translation.y")
        animation.fromValue = 0
        animation.toValue = rect.height - 26
        animation.duration = 1.8
        animation.autoreverses = true
        animation.repeatCount = .infinity
        animation.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)
        scanLine.layer.add(animation, forKey: "scan")
    }

    // MARK: - 权限与相机

    private func requestCameraAndStart() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            startSession()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    guard let self = self else { return }
                    if granted {
                        self.startSession()
                    } else {
                        self.showPermissionDenied()
                    }
                }
            }
        default:
            showPermissionDenied()
        }
    }

    private func showPermissionDenied() {
        hintLabel.text = "未获得相机权限，只能从相册识别"
        torchButton.isEnabled = false
        torchButton.alpha = 0.35

        let alert = UIAlertController(
            title: "需要相机权限",
            message: "扫一扫要用相机取景。你可以授权，也可以直接从相册选择二维码图片。",
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: "从相册选择", style: .default) { [weak self] _ in
            self?.openGallery()
        })
        alert.addAction(UIAlertAction(title: "去授权", style: .default) { _ in
            guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
            UIApplication.shared.open(url, options: [:], completionHandler: nil)
        })
        alert.addAction(UIAlertAction(title: "取消", style: .cancel))
        present(alert, animated: true)
    }

    private func startSession() {
        hintLabel.text = "将二维码放入框内，自动识别"

        if !isConfigured {
            guard configureSession() else {
                hintLabel.text = "相机不可用，可从相册选择图片识别"
                return
            }
            isConfigured = true
        }

        guard !isSessionRunning else { return }
        isSessionRunning = true

        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            self.session.startRunning()
        }
    }

    private func stopSession() {
        guard isSessionRunning else { return }
        isSessionRunning = false
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            if self.session.isRunning {
                self.session.stopRunning()
            }
        }
    }

    private func configureSession() -> Bool {
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else {
            return false
        }
        cameraDevice = device
        session.beginConfiguration()
        session.sessionPreset = .high
        session.addInput(input)

        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else {
            session.commitConfiguration()
            return false
        }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)

        // 只能设置设备实际支持的类型，否则 iOS 直接抛异常
        let wanted: [AVMetadataObject.ObjectType] = [
            .qr, .ean8, .ean13, .code128, .code39, .code93,
            .itf14, .dataMatrix, .pdf417, .aztec, .upce
        ]
        let available = output.availableMetadataObjectTypes
        let usable = wanted.filter { available.contains($0) }
        output.metadataObjectTypes = usable.isEmpty ? available : usable

        session.commitConfiguration()

        let preview = AVCaptureVideoPreviewLayer(session: session)
        preview.videoGravity = .resizeAspectFill
        preview.frame = view.bounds
        view.layer.insertSublayer(preview, at: 0)
        previewLayer = preview

        // 手电筒可用性
        if device.hasTorch {
            torchButton.isEnabled = true
            torchButton.alpha = 1
        }

        return true
    }

    // MARK: - 动作

    @objc private func closeTapped() {
        stopSession()
        dismiss(animated: true)
    }

    @objc private func torchTapped() {
        guard let device = cameraDevice, device.hasTorch else { return }
        do {
            try device.lockForConfiguration()
            isTorchOn.toggle()
            device.torchMode = isTorchOn ? .on : .off
            device.unlockForConfiguration()

            let symbol = isTorchOn ? "flashlight.on.fill" : "flashlight.off.fill"
            let configuration = UIImage.SymbolConfiguration(pointSize: 19, weight: .semibold)
            torchButton.setImage(UIImage(systemName: symbol, withConfiguration: configuration), for: .normal)
        } catch {
            hintLabel.text = "手电筒打不开"
        }
    }

    private func turnOffTorch() {
        guard isTorchOn, let device = cameraDevice, device.hasTorch else { return }
        if (try? device.lockForConfiguration()) != nil {
            device.torchMode = .off
            device.unlockForConfiguration()
        }
        isTorchOn = false
    }

    @objc private func galleryTapped() {
        openGallery()
    }

    private func openGallery() {
        var configuration = PHPickerConfiguration()
        configuration.filter = .images
        configuration.selectionLimit = 1
        let picker = PHPickerViewController(configuration: configuration)
        picker.delegate = self
        present(picker, animated: true)
    }

    // MARK: - 结果

    private func finish(with text: String) {
        guard !hasHandledResult else { return }
        hasHandledResult = true
        stopSession()
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        onResult?(text)
    }

    private func decode(image: UIImage) {
        hintLabel.text = "正在识别图片…"
        guard let cgImage = image.cgImage else {
            hintLabel.text = "图片读取失败"
            return
        }

        let request = VNDetectBarcodesRequest()
        request.symbologies = [
            .qr, .ean8, .ean13, .code128, .code39, .code93,
            .itf14, .dataMatrix, .pdf417, .aztec, .upce
        ]
        let handler = VNImageRequestHandler(
            cgImage: cgImage,
            orientation: cgOrientation(from: image.imageOrientation),
            options: [:]
        )

        do {
            try handler.perform([request])
            let payload = request.results?
                .compactMap { $0.payloadStringValue }
                .first { !$0.isEmpty }
            if let payload = payload {
                finish(with: payload)
            } else {
                hintLabel.text = "没有识别到二维码或条形码"
            }
        } catch {
            hintLabel.text = "图片读取失败"
        }
    }

    private func cgOrientation(from orientation: UIImage.Orientation) -> CGImagePropertyOrientation {
        switch orientation {
        case .up: return .up
        case .down: return .down
        case .left: return .left
        case .right: return .right
        case .upMirrored: return .upMirrored
        case .downMirrored: return .downMirrored
        case .leftMirrored: return .leftMirrored
        case .rightMirrored: return .rightMirrored
        @unknown default: return .up
        }
    }
}

// MARK: - 相机回调

extension ScannerViewController: AVCaptureMetadataOutputObjectsDelegate {

    func metadataOutput(
        _ output: AVCaptureMetadataOutput,
        didOutput metadataObjects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        for object in metadataObjects {
            guard let readable = object as? AVMetadataMachineReadableCodeObject,
                  let value = readable.stringValue,
                  !value.isEmpty else { continue }
            finish(with: value)
            return
        }
    }
}

// MARK: - 相册

extension ScannerViewController: PHPickerViewControllerDelegate {

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)

        guard let provider = results.first?.itemProvider,
              provider.canLoadObject(ofClass: UIImage.self) else {
            return
        }

        provider.loadObject(ofClass: UIImage.self) { [weak self] object, _ in
            guard let image = object as? UIImage else { return }
            DispatchQueue.main.async {
                self?.decode(image: image)
            }
        }
    }
}
