import UIKit

/// 轻量提示条。照着 Android 版 Toast 的观感做：底部浮起、半透明黑底、1.9 秒自动消失。
enum Toast {

    private static weak var current: UIView?

    static func show(_ message: String, in view: UIView, duration: TimeInterval = 1.9) {
        current?.removeFromSuperview()

        let container = UIView()
        container.backgroundColor = UIColor.black.withAlphaComponent(0.82)
        container.layer.cornerRadius = 12
        container.translatesAutoresizingMaskIntoConstraints = false
        container.alpha = 0
        container.isUserInteractionEnabled = false

        let label = UILabel()
        label.text = message
        label.textColor = .white
        label.font = .systemFont(ofSize: 14)
        label.numberOfLines = 0
        label.textAlignment = .center
        label.translatesAutoresizingMaskIntoConstraints = false

        container.addSubview(label)
        view.addSubview(container)

        NSLayoutConstraint.activate([
            label.topAnchor.constraint(equalTo: container.topAnchor, constant: 10),
            label.bottomAnchor.constraint(equalTo: container.bottomAnchor, constant: -10),
            label.leadingAnchor.constraint(equalTo: container.leadingAnchor, constant: 16),
            label.trailingAnchor.constraint(equalTo: container.trailingAnchor, constant: -16),
            container.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            container.bottomAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -44
            ),
            container.widthAnchor.constraint(
                lessThanOrEqualTo: view.widthAnchor, multiplier: 0.82
            )
        ])

        current = container

        UIView.animate(withDuration: 0.16, animations: {
            container.alpha = 1
        }, completion: { _ in
            UIView.animate(withDuration: 0.22, delay: duration, options: [], animations: {
                container.alpha = 0
            }, completion: { _ in
                container.removeFromSuperview()
            })
        })
    }
}
