# Genagent × Droid-GPT

Nhánh này (`droidgpt`) là Genagent (Mobilerun Portal 0.7.25 đổi tên gói `com.genfarmer.llmagent`, nhánh
`claude/genfarmer`) đúng như bản Droid-GPT đang dùng để AI điều khiển CloudPhone. **Chưa sửa code Portal** —
Droid-GPT chỉ dùng tính năng có sẵn. Tài liệu này ghi lại Droid-GPT cần gì để sau này sửa APK không làm hỏng.

## Droid-GPT dùng Genagent thế nào

```
Genagent trên máy ──WebSocket (Reverse Connection, từ máy đi ra)──▶ worker Droid-GPT (device hub :8096)
                                                                     └─ mobilerun + DeepSeek gửi lệnh JSON-RPC
```

- Genagent tự mở WebSocket tới `ws(s)://<server>/v1/device-hub/join?phone=<phone_id>` kèm
  `Authorization: Bearer <token>` (token riêng từng máy = HMAC(HUB_SECRET, phone_id), server cấp).
- Server gửi `{"id", "method", "params"}`, Genagent trả `{"id", "status": "success"|"error", "result"|"error"}`
  (xem `docs/reverse-connection.md`, `docs/local-api.md`).
- Không dùng ADB, không mở cổng nào trên máy.

### Lệnh Droid-GPT đang gọi

| method | params | Dùng để |
| --- | --- | --- |
| `version` | – | kiểm tra máy đã nối |
| `state` | `filter: false` | đọc cây giao diện + app đang mở + kích thước màn hình |
| `tap` | `x, y` | chạm |
| `swipe` | `startX, startY, endX, endY, duration` | vuốt / cuộn |
| `keyboard/input` | `base64_text, clear` | gõ chữ (có tiếng Việt, qua bàn phím Genagent) |
| `keyboard/key` | `key_code` | Back 4, Home 3, Recents 187, Enter 66 |
| `app` | `package, activity?` | mở app |
| `app/stop` | `package` | đóng app |
| `packages` | – | danh sách app (lấy tên hiển thị) |
| `screenshot` | `hideOverlay: true` | ảnh sau mỗi bước + chế độ nhìn ảnh cho game |
| `time` | – | giờ máy |

Sửa APK thì **giữ nguyên tên và dạng trả về của các lệnh trên**, và giữ Reverse Connection.

## Bật Genagent cho một máy

Cần 3 việc: bật accessibility, bật bàn phím Genagent, trỏ Reverse Connection về server.

```sh
settings put secure enabled_accessibility_services com.genfarmer.llmagent/com.mobilerun.portal.service.MobilerunAccessibilityService
settings put secure accessibility_enabled 1
ime enable com.genfarmer.llmagent/com.mobilerun.portal.input.MobilerunKeyboardIME
content insert --uri content://com.genfarmer.llmagent/configure_reverse_connection \
  --bind url_base64:s:<base64 url> --bind token_base64:s:<base64 token> --bind enabled:b:true
```

Droid-GPT chạy các lệnh này theo 2 cách:

1. **App Droid-GPT, nút "Bật AI trên máy"** — lấy lệnh từ `POST /v1/devices/{phone_id}/agent/setup`, gửi qua
   kênh điều khiển WebRTC của GenPlay (`{"type":"adb_command","command":"adb shell …"}`, cùng kênh app GenPlay
   dùng đổi độ phân giải). Chạy trên chính máy người dùng đang thuê, không cần ADB TCP.
2. **Máy test của team** — qua ADB (`python -m app.agent.cli token --phone <id> --b64` trong backend để lấy url/token).

## Gợi ý khi mod Genagent

- **Tự nối khi khởi động**: đọc `phone_id` của GenPlay trên ROM, tự bật accessibility + Reverse Connection tới
  server Droid-GPT → người dùng không phải bấm "Bật AI". Token lấy từ backend GenPlay/Droid-GPT theo `phone_id`.
- **Không hiện overlay** (khung đánh số phần tử) cho người dùng cuối; ảnh chụp đã dùng `hideOverlay`.
- **Bỏ tự cập nhật từ GitHub của mobilerun** (nhánh `claude/genfarmer` đã đổi sang `updateApi` riêng).
- Có thể đổi địa chỉ server mặc định để khỏi phải cấu hình từng máy.

## Build

```sh
./gradlew :app:assembleRelease -PversionName=0.7.25-droidgpt   # APK: app/build/outputs/apk/release/GenAgent-*.apk
```
