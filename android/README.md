# 墨屏相册 Android App

这套客户端适配本仓库 ESP32-C3 固件的 BLE v1 私有 GATT 服务，最低系统版本为 Android 9（API 28）。

## 安装

发布版支持 Android 9 及以上。在手机上安装签名 APK，或执行 `adb install -r epd-calendar-1.0.9.apk`。如果之前安装过同包名的调试版，需要先卸载调试版，因为签名不同。卸载会清除手机中的待上传照片。

## 构建

需要 JDK 17 和 Android SDK Platform 35。用 Android Studio 打开此目录，或设置 `JAVA_HOME` 和 `ANDROID_HOME` 后执行：

```powershell
.\gradlew.bat :app:assembleRelease :app:verifyCore :app:lintRelease
```

在 Linux 或 macOS 将 `.\gradlew.bat` 换成 `./gradlew`。构建产物位于 `app/build/outputs/apk/release/app-release-unsigned.apk`。本地调试可执行 `:app:assembleDebug`。

### 签名发布

使用 Android SDK Build Tools 35.0.0 的 `apksigner` 对发布产物签名。以下是在 Windows 上从 `android` 目录执行的示例。先在本机设置 `EPD_ANDROID_KEYSTORE`、`EPD_ANDROID_KEY_ALIAS`、`EPD_ANDROID_KEYSTORE_PASSWORD` 和 `EPD_ANDROID_KEY_PASSWORD`，分别指向发布用密钥库、别名及对应密码。

```powershell
$apksigner = Join-Path $env:ANDROID_HOME 'build-tools/35.0.0/apksigner.bat'
$release = 'app/build/outputs/apk/release'
& $apksigner sign --ks "$env:EPD_ANDROID_KEYSTORE" --ks-key-alias "$env:EPD_ANDROID_KEY_ALIAS" `
    --ks-pass env:EPD_ANDROID_KEYSTORE_PASSWORD --key-pass env:EPD_ANDROID_KEY_PASSWORD `
    --out "$release/epd-calendar-1.0.9.apk" "$release/app-release-unsigned.apk"
& $apksigner verify --verbose --print-certs "$release/epd-calendar-1.0.9.apk"
```

签名 APK 可作为 GitHub Release 附件发布。密钥库和密码应保存在仓库外，并备份到安全位置。后续版本使用同一签名密钥，以支持覆盖升级。

## 操作

1. 在「设备」搜索并连接 `EPD-Calendar`。连接后可读取设备状态，切换日历、相框、日历+时间和时钟页，设置屏幕方向、时区和今日计划。
2. 在「配网」点击「从墨屏设备扫描 Wi-Fi」，从列表选取 ESP32 扫到的网络，App 会填入 SSID。加密网络填写密码，开放网络可直接连接。隐藏网络或旧固件可手动填写。App 通过 BLE 下发配置，然后查询设备是否连上 Wi-Fi。固件配网链路未加密，请靠近可信设备操作。
3. 在「相册」选照片和目标槽位。可旋转原图、选择居中裁剪或完整保留，并切换 Floyd–Steinberg、Atkinson、无抖动或彩色灰阶。
4. 上传会替换所选槽位，并在设备上选中该槽位。在「设备」切换到相框模式即可全屏显示照片，空槽显示白屏。「日历+时间」模式显示日期、月历和时钟。相册页可用「切换下一张」按四个槽位循环。
5. 断开后重新连接同一设备，在相册页点击「继续上传」。待传图像和任务号保存在 App 私有目录。设备掉电后会重新从 0 上传。正常提交或取消后会清除待传数据。

在「设备 → 日历设置」点击「配置和风天气」，填写和风天气控制台分配的 API Host 和 API Key。点击「使用手机定位」并授予定位权限，App 会把当前位置发送给墨屏。手机移动后可再次点选更新设备位置。设备联网并校时后可查询天气。两项凭据留空保存可清除配置。

「设备 → 日历设置」可将时区设为 `Asia/Shanghai` 或 `UTC+8`，两者均显示北京时间。

设备保存 Wi-Fi 后会自动重连。每次联网即发起校时，App 在等待网络连接或校时时会自动读取设备状态。设备无网时可从 Flash 恢复上次保存的日期和时间。

- 切换到「日历+时间」后，可在「设备 → 显示设置」调整时钟、局部黑白快刷和秒显示。默认开启局部黑白快刷并关闭秒显示。秒显示需要时钟和快刷同时开启。
- 「时钟页」以大号时分为主，搭配日期和星期。默认按分钟局部黑白快刷，跨日全刷更新日期。快刷开关位于「设备 → 显示设置」，设置独立保存。关闭后按自动刷新间隔更新。
- 「相册 → 照片预览」提供「彩色灰阶」开关，默认关闭。开启后重新处理并上传照片。彩色灰阶在原生 1×1 像素上进行误差扩散，每像素从 16 档配方中选择。App 预览为近似颜色，面板通过多轮波形完成显示。
- 使用 1×1 彩色灰阶前需从同一份工程运行 `idf.py -p PORT flash` 更新固件和分区表，`PORT` 换成实际端口。烧录后在 App 重新连接。

## 协议校验

普通图像按 768×552 的 2bpp 打包（105984 字节）。彩色灰阶图像为 768×552 的 4bpp 配方索引（211968 字节）。仍可读取旧版 192×138 的配方索引（13248 字节）。逻辑预览尺寸随屏幕方向切换为 768×552 或 552×768。

支持刷新状态的固件会让 App 显示屏幕忙碌和上一次刷新结果。照片提交成功后屏幕仍可能在执行全刷。固件串口的 `EPD start`、`strip frame sent` 和 `refresh complete` 分别给出排队、组帧传输及面板刷新耗时。

`verifyCore` 校验 CRC、通知拼帧、配置字段、四种方向的像素位置、误差扩散，以及模拟设备上的 MTU 分片、取消和断点续传。硬件联调可按 [BLE 协议](../docs/ble_protocol.md) 验证。
