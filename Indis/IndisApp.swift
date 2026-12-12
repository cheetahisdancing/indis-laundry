import SwiftUI
import UserNotifications

@main
struct IndisApp: App {
    @State private var store = LaundryStore()

    init() {
        UNUserNotificationCenter.current().delegate = NotificationManager.shared
    }

    var body: some Scene {
        WindowGroup {
            HomeView()
                .environment(store)
                .tint(Theme.primary)
                // 아이폰 카메라로 세탁기 QR(indis://machine/...)을 찍으면 그 기기 화면 열기
                .onOpenURL { url in store.openFromQR(url.absoluteString) }
        }
    }
}
