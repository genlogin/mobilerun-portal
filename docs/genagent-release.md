# Phát hành GenAgent (com.genfarmer.llmagent) để máy tự update

## 1. Version

Sửa `gradle.properties`:

- `versionCode`: **bắt buộc lớn hơn** bản đang chạy trên máy (máy chỉ cài khi `version_code` server > bản đang cài). Không có rollback: muốn quay về code cũ thì build lại với versionCode cao hơn.
- `versionName`: chỉ để hiển thị.

Build trực tiếp bằng gradle (`assembleRelease`). Không dùng `rom-guide/tools/genagent.sh build`: script nhân versionCode ×100 (9601 → 960100).

## 2. Signing key (bắt buộc đúng key)

| | |
|---|---|
| Keystore | `keystore/genagent.jks` |
| Cấu hình | `signing.properties` (`genagent.storeFile`, `genagent.storePassword`, `genagent.keyAlias=genagent`, `genagent.keyPassword`) |
| Cert SHA-256 | `f1718e068e873337e1efecde84c5fb9b8806ffdf697c433322b802462ac40b7e` (= `rom-guide/patches/genagent/CERT_SHA256`) |

- Cả hai file không nằm trong git (`.git/info/exclude`). **Không commit, không gửi đi, không in mật khẩu ra log.**
- Cả `release` lẫn `debug` đều ký bằng key này (`app/build.gradle.kts`).
- Thiếu keystore hoặc `signing.properties` → **dừng lại, báo chủ repo**. Không tự tạo key mới, không ký bằng debug key: máy sẽ báo `INSTALL_FAILED_UPDATE_INCOMPATIBLE` và không bao giờ update được.

Kiểm tra sau khi build:

```bash
BT=$(ls -d ~/Android/sdk/build-tools/*/ | tail -1)
${BT}aapt dump badging <apk> | head -1                    # package + versionCode/versionName
${BT}apksigner verify --print-certs <apk> | grep SHA-256  # phải đúng cert ở trên
sha1sum <apk>; sha256sum <apk>
```

## 3. Upload + khai báo signal-api

Nếu có quyền gọi API upload thì tự làm. Nếu không, **giao cho dev** bằng mẫu dưới đây (kèm file APK):

```
[GenAgent release] <versionName> / <versionCode>
File          : GenAgent-<versionName>-release.apk
package_name  : com.genfarmer.llmagent
version_code  : <versionCode>
version_name  : <versionName>
checksum sha1 : <sha1>          # điền vào signal-api
sha256        : <sha256>
cert sha256   : f1718e06…40b7e  (đã kiểm tra khớp)
Thay đổi      : <tóm tắt>
Đã test trên  : <ip:port máy test, kết quả>
```

Dev cần làm:

1. Upload APK lên `static.genplay.io/apk_android/`.
2. Cập nhật signal-api cho `com.genfarmer.llmagent`: `version_code`, `download_link`, `checksum` (SHA-1).
3. Kiểm tra:
   `curl -s 'https://signal-api.genplay.io/apk/latest?package=com.genfarmer.llmagent'`

Lưu ý: lên server là **toàn farm** tự update trong khoảng 5 phút. Test trên 1 máy trước.

## 4. Xác nhận trên máy

Máy tự kiểm tra mỗi 5 phút (`UPDATE_INTERVAL_MINUTES`, đổi bằng `-PupdateIntervalMinutes=`) và khoảng 1–5 phút sau boot. Cài bằng `su` (ROM chạy `gcu add com.genfarmer.llmagent` lúc boot). Ép chạy ngay:

```bash
adb -s <ip:port> shell cmd jobscheduler run -f com.genfarmer.llmagent 7227905
adb -s <ip:port> logcat -s GenAgent/AutoUpdate GenAgent/Update GenAgent/Root
adb -s <ip:port> shell dumpsys package com.genfarmer.llmagent | grep versionName
```

Log đúng: `installing <mới> over <cũ>`, sau đó `no update (installed <mới>)`.
`Root access is required` → máy không có su cho GenAgent.

## 5. Sau khi phát hành

Commit `gradle.properties` cùng code để biết versionCode nào ứng với code nào.
