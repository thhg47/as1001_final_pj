# Hướng dẫn tích hợp Module Android VPN/DNS (`android-vpn-dns`)

Thư mục `android-vpn-dns/` là module cắm-là-chạy dành cho ứng dụng Android của nhóm (`package com.example.parentalcontrol`), được tách riêng để **không gây xung đột `build.gradle.kts` / `AndroidManifest.xml`** với nhánh của các thành viên khác.

---

## 1. Cấu trúc file cần copy vào project Android của nhóm

Copy nguyên 2 thư mục `src/main/java/com/example/parentalcontrol/...` và `src/test/java/com/example/parentalcontrol/...` vào thư mục `app/` của project Android:

- `app/src/main/java/com/example/parentalcontrol/dns/`
  - `DnsPacketCodec.kt`
  - `DomainMatcher.kt`
  - `DnsPolicyEngine.kt`
  - `DnsBackendBridge.kt`
- `app/src/main/java/com/example/parentalcontrol/vpn/`
  - `DnsVpnService.kt`
  - `TunPacketHandler.kt`
  - `VpnState.kt`
  - `VpnController.kt`
- `app/src/main/java/com/example/parentalcontrol/ui/vpn/`
  - `VpnDashboardSection.kt`
- `app/src/test/java/com/example/parentalcontrol/dns/` *(Unit Test)*
  - `DnsPacketCodecTest.kt`
  - `DomainMatcherTest.kt`
  - `DnsPolicyEngineTest.kt`

### Kiểm tra `app/build.gradle.kts`
Module chỉ dùng Android SDK chuẩn + Jetpack Compose Material 3 + Coroutines + JUnit4 (không thêm Retrofit/OkHttp/Hilt). Đảm bảo project có sẵn:
- `minSdk >= 26`, `compileSdk >= 34`
- `androidx.compose.material3:material3`
- `androidx.activity:activity-compose`
- `androidx.core:core-ktx`
- `testImplementation("junit:junit:4.13.2")`

---

## 2. Quyền & Service cần dán vào `AndroidManifest.xml`

Dán các quyền sau vào trong `<manifest ...>` (trước `<application>`):

```xml
<!-- Quyền mạng & chạy dịch vụ nền cho Local VPN DNS -->
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
```

Trong thẻ `<application ...>`:
1. Bật `android:usesCleartextTraffic="true"` để gọi Backend FastAPI qua HTTP trong lúc demo (`http://10.0.2.2:8080` hoặc IP LAN).
2. Dán khai báo `<service>` cho `DnsVpnService`:

```xml
<application
    ...
    android:usesCleartextTraffic="true">

    ...

    <service
        android:name="com.example.parentalcontrol.vpn.DnsVpnService"
        android:exported="false"
        android:foregroundServiceType="specialUse"
        android:permission="android.permission.BIND_VPN_SERVICE">
        <intent-filter>
            <action android:name="android.net.VpnService" />
        </intent-filter>
        <property
            android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
            android:value="dns_vpn_parental_control" />
    </service>
</application>
```

---

## 3. 3 dòng gọi hàm cần dán vào `MainActivity.kt`

Chỉ cần 3 dòng gọi hàm vào `MainActivity.kt` (lớp kế thừa `ComponentActivity`):

```kotlin
// 1. Khởi tạo bộ điều khiển & đăng ký xin quyền VPN/Notification (đặt trong onCreate trước setContent)
val vpnController = VpnController(this)

// 2. Kết nối tới Backend FastAPI hiện có (dùng token ghép nối thật hoặc "demo-device-token" khi test)
vpnController.configureBackend(baseUrl = "http://10.0.2.2:8080/api/v1", deviceToken = "demo-device-token")

// 3. Nhúng card bật/tắt VPN, log DNS & ô test domain vào giao diện Compose (trong setContent { ... })
VpnDashboardSection(controller = vpnController)
```

Ví dụ minh họa ngắn gọn trong `MainActivity.kt`:

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val vpnController = VpnController(this)
        vpnController.configureBackend(
            baseUrl = "http://10.0.2.2:8080/api/v1",
            deviceToken = "demo-device-token"
        )

        setContent {
            // Đặt bên trong Column / LazyColumn màn hình chính của nhóm
            VpnDashboardSection(controller = vpnController)
        }
    }
}
```

---

## 4. Cách chạy kiểm thử sau khi ghép vào Android Studio

1. **Chạy Unit Test (JVM):**
   ```bash
   ./gradlew testDebugUnitTest
   ```
   Kiểm tra các test `DnsPacketCodecTest`, `DomainMatcherTest`, `DnsPolicyEngineTest`.
2. **Test tích hợp với Backend & Emulator:**
   - Chạy backend ở cổng `8080`: `cd backends && uvicorn main:app --reload --host 0.0.0.0 --port 8080`.
   - Trên máy ảo Android: giữ nguyên `http://10.0.2.2:8080/api/v1`. Trên máy thật cùng Wi-Fi: đổi thành `http://<IP_LAN_MAY_TINH>:8080/api/v1`.
   - Từ Web phụ huynh (`web-parent`), thêm quy tắc dạng `tiktok.com` hoặc `domain:tiktok.com` (mức `Danger`), sau đó bấm **Đồng bộ** trên card VPN ở app Android.
   - Bật công tắc **Bảo vệ DNS (Local VPN)** -> mở Chrome trên Android truy cập `tiktok.com` -> trang bị chặn ngay ở tầng DNS, log hiện trên app và đồng thời đẩy sự kiện về `POST /api/v1/device/messages`.
   - *Lưu ý Android 9+:* nếu thiết bị đang bật **Private DNS** (DNS-over-TLS), hệ điều hành có thể gửi truy vấn DNS qua cổng 853 bỏ qua VPN cục bộ; card giao diện đã có cảnh báo tự động nhắc tắt Private DNS trong Cài đặt mạng khi phát hiện trạng thái này.
