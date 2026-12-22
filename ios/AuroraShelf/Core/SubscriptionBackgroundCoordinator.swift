import BackgroundTasks
import Foundation
import UserNotifications

private final class UncheckedTaskBox: @unchecked Sendable {
    let task: BGAppRefreshTask
    init(_ task: BGAppRefreshTask) { self.task = task }
}

/// Coordinates 60-minute background subscription refreshes and privacy-safe local notifications.
public final class SubscriptionBackgroundCoordinator: Sendable {
    public static let shared = SubscriptionBackgroundCoordinator()
    public static let taskIdentifier = "com.aurorashelf.app.subscription-refresh"

    private init() {}

    public func register() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.taskIdentifier, using: nil) { task in
            guard let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            self.handleRefresh(task: refreshTask)
        }
        scheduleNext()
    }

    public func scheduleNext() {
        let request = BGAppRefreshTaskRequest(identifier: Self.taskIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 60 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    public func requestNotificationPermissionIfNeeded() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    private func handleRefresh(task: BGAppRefreshTask) {
        scheduleNext()
        let box = UncheckedTaskBox(task)
        let work = Task { @MainActor in
            AuroraCoreManager.shared.start()
            let result = await AuroraCoreManager.shared.runDueSubscriptions(forceAll: false, intervalMinutes: 60, workerId: "ios-bg")
            if case .success = result {
                await Self.postUndeliveredNotifications()
            }
            box.task.setTaskCompleted(success: true)
        }
        task.expirationHandler = {
            work.cancel()
        }
    }

    @MainActor
    public static func postUndeliveredNotifications() async {
        let rows = await AuroraCoreManager.shared.popUndeliveredNotifications(limit: 10)
        let center = UNUserNotificationCenter.current()
        for row in rows {
            let content = UNMutableNotificationContent()
            // Privacy-safe generic lockscreen summary
            content.title = "Netgrey 订阅更新"
            content.body = "有新的追更内容可用，打开应用查看详情。"
            content.sound = .default
            let id = (row["event_key"] as? String) ?? UUID().uuidString
            let req = UNNotificationRequest(identifier: id, content: content, trigger: nil)
            try? await center.add(req)
        }
    }
}
