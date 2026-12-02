# BLE 控制协议 v1

本文是固件与微信小程序的接口契约。协议核心实现在 `main/ble/ble_protocol.c`、命令在 `main/ble/ble_commands.c`，BLE 服务在 `main/ble/ble_service.cpp`。

## GATT 与安全

| 特征 | UUID | 属性与用途 |
| --- | --- | --- |
| Service | `7b4d0001-6a6c-4c61-9f20-65706463616c` | 私有服务 |
| Control RX | `7b4d0002-6a6c-4c61-9f20-65706463616c` | 普通 GATT 写入控制命令；除 `PHOTO_DATA` 外均写这里 |
| Notify TX | `7b4d0003-6a6c-4c61-9f20-65706463616c` | 普通 GATT 读取/订阅命令结果通知 |
| Image RX | `7b4d0004-6a6c-4c61-9f20-65706463616c` | 普通 GATT 写入 `PHOTO_DATA` |

固件使用开放的常规 GATT，不要求配对、绑定或链路加密；小程序连接后可直接发现特征、订阅 Notify 并写入 Control/Image。协议仍使用 CRC16、序号、长度和命令参数校验，但这些机制不提供机密性或身份认证。Wi-Fi 密码通过开放 BLE 明文传输并保存到设备 NVS；仅应在可信、近距离配网环境使用，不能把 CRC 当作安全保护。每条请求得到同序号响应；响应通知若超过对端 ATT MTU，会拆成连续字节片段，小程序应拼接字节流后按帧头、长度和 CRC 解帧。ATT 单次值长度为 `协商 MTU - 3`。如果没有启用 Notify 订阅，写入虽可能成功，结果通知不会到达。

## 帧格式

| 偏移 | 长度 | 字段 |
| ---: | ---: | --- |
| 0 | 2 | Magic：`45 50`（ASCII `EP`） |
| 2 | 1 | 协议版本：`01` |
| 3 | 1 | 命令类型；响应类型为请求类型 OR `80` |
| 4 | 2 | 序号，小端 |
| 6 | 2 | Payload 长度，小端 |
| 8 | N | Payload |
| 8+N | 2 | CRC-16/CCITT，小端，覆盖帧头和 Payload；初值 `FFFF`、多项式 `1021`、不反射、无最终异或 |

协议整数均为小端。请求和解析器最大 Payload 为 1024 字节。一个 GATT 写可以只含帧的一部分，也可以与相邻帧粘连；固件按每个特征分别缓存和解帧。序号按 16 位回绕，由客户端分配；固件回显，并缓存最近 4 个序号对应的命令结果。相同序号/类型/长度/内容的重试会重放原响应而不再次执行副作用；相同序号但内容不同返回 `01`。因此客户端应在新命令或对忙状态重新尝试时使用新序号。收到 CRC 错误的帧不会执行命令，也不会发送响应。

## 响应约定

响应 Payload 首字节是状态码，其余是命令数据：`00` 成功、`01` 参数/CRC 无效、`02` NVS/Flash 错误、`03` 当前状态不允许、`04` 不支持、`05` 资源忙/队列满。响应帧类型是请求类型 `| 0x80`，序号原样回显。异步操作的成功表示已受理，不保证网络事务已完成；例如 Wi-Fi 凭据命令返回成功表示已保存且已请求连接，是否取得 IP 应随后用 `GET_INFO` 查询。

## 命令

所有响应数据在状态码之后。除特别注明，未列出的 Payload 长度必须为 0。

| ID | 命令 | 请求 Payload | 成功响应数据 | 特征/效果 |
| ---: | --- | --- | --- | --- |
| `01` | `GET_INFO` | 空，或 `01` 请求时钟页能力及设置 | 见下文 | Control，读取运行状态和设置 |
| `02` | `SET_ROTATION` | `u8`：0/1/2/3 对应 0/90/180/270° | 空 | Control，NVS 持久化并强制排队刷新 |
| `03` | `SET_MODE` | `u8`：0 日历、1 相框、2 日历+时钟、3 时钟页 | 空 | Control，NVS 持久化并刷新。旧固件的 3 对应状态页 |
| `04` | `REFRESH` | 空 | 空 | Control，显式请求全屏刷新；全刷已在执行时由该轮合并处理 |
| `05` | `NEXT_PHOTO` | 空 | `u8` 新槽位 | Control，槽位 0..3 环绕，持久化并刷新 |
| `06` | `SET_TIMEZONE` | 1..63 字节 ASCII，例如 `Asia/Shanghai` 或 `UTC+8` | 空 | Control，持久化时区并刷新 |
| `07` | `SET_LOCATION` | `i32 lat_e7, i32 lon_e7` | 空 | Control，范围纬度 ±90°、经度 ±180°；保存并请求天气更新 |
| `08` | `WIFI_SET_CREDENTIALS` | `u8 ssid_len, u8 password_len, ssid[], password[]` | 空 | Control，校验后先保存到 NVS，再配置 STA 并发起连接；两个长度均为 0 时清除凭据 |
| `09` | `WEATHER_REFRESH` | 空 | 空 | Control，异步请求天气更新 |
| `0A` | `PHOTO_BEGIN` | `u32 photo_id, u8 slot, u32 total_len, u32 crc32` | `u8 slot, u32 next_offset, u32 total_len` | Control，创建临时上传；105984 字节为四色，211968 字节为 1×1 彩色灰阶，13248 字节为旧版 4×4 灰阶 |
| `0B` | `PHOTO_DATA` | `u32 offset, bytes[]` | `u32 next_offset` | Image，按偏移接收，可乱序/重发 |
| `0C` | `PHOTO_END` | `u32 crc32` | `u8 slot, u32 photo_id, u32 total_len` | Control，完整性和 CRC 校验后原子提交，选中该槽并刷新 |
| `0D` | `PHOTO_ABORT` | 空 | 空 | Control，丢弃当前临时上传 |
| `0E` | `SET_TODAY_PLAN` | 0..30 字节 UTF-8，无结尾 NUL | 空 | Control，更新并持久化今日计划；空字符串恢复“无” |
| `0F` | `WIFI_SCAN_START` | 空 | `u16 scan_id` | Control，启动 ESP32 的异步 Wi-Fi 扫描；已有活动扫描时返回其编号 |
| `10` | `WIFI_SCAN_READ` | `u16 scan_id, u8 offset` | 见下文 | Control，读取扫描状态与一页结果 |
| `12` | `SET_QWEATHER` | `u8 host_len, host[host_len], key[]`；也可为空 | 空 | Control，保存和风天气配置并请求更新，空值清除 |
| `13` | `SET_DISPLAY_EXPERIMENTS` | `u8 color_gray, u8 fast_clock, u8 clock_enabled, u8 seconds`；各 0/1 | 空 | Control，持久化彩色灰阶、局部黑白快刷、时钟和秒显示设置 |
| `14` | `SET_CLOCK_PAGE_REFRESH` | `u8 fast_clock_page`：0 关闭，1 开启 | 空 | Control，持久化时钟页的独立快刷开关，默认开启 |

`SET_TIMEZONE` 支持 `Asia/Shanghai` 等内置别名、`UTC+8` 或 `UTC+08:00` 等固定偏移，以及 POSIX TZ 规则。`Asia/Shanghai` 和 `UTC+8` 在固件中均转换为东八区规则。未内置的 IANA 区域名返回 `01`。位置与计划校验失败也返回 `01`。配置保存成功后更新内存并将屏幕刷新请求放入串行队列。

### Wi-Fi 凭据命令 `08`

Payload 按字节紧密排列：`ssid_len:u8`、`password_len:u8`、SSID 原始字节、密码原始字节。SSID 长度为 1..32，密码长度为 0..64；密码长度 0 表示开放网络。清除凭据使用 `[00, 00]`，不带后续字节。总 Payload 长度必须严格等于 `2 + ssid_len + password_len`。拒绝 NUL、ASCII 控制字符和 DEL，以免 NVS 与 ESP-IDF 的 NUL 结尾字段发生截断。SSID/密码字节按 UTF-8/ASCII 原样保存，固件不回传凭据。SSID 的 32 字节上限按字节计，固件会完整传给 Wi-Fi 驱动，不要求在 32 字节 SSID 缓冲区中额外保留 NUL。

命令成功后，固件将新配置提交到 NVS 并安排 STA 异步应用。最终结果由 `GET_INFO` 查询。有已保存 SSID 时，设备启动后自动连接，失败后按约 2 秒、5 秒、30 秒的间隔重试，后续继续以约 30 秒为间隔。主动扫描 Wi-Fi 时暂缓重连。清除凭据会断开连接并停止重试。

每次 STA 取得 IP 都立即发起 SNTP 请求。时钟可从 Flash 中恢复，`GET_INFO` 的 flags bit1 在本次开机收到 SNTP 响应后才置位。

### 设备端 Wi-Fi 扫描 `0F` / `10`

ESP32 扫描附近可见的 2.4 GHz Wi-Fi，并按信号强度返回最多 20 个网络。相同 SSID 字节和安全类别的接入点合并，保留最强信号。扫描不会更改已保存的配置。若 STA 正在建立连接，`0F` 可返回 `05`，客户端应稍后用新序号重试。旧固件对这两个命令返回 `04`，客户端可回退到手动录入。

`10` 的响应数据为 `u8 state, u8 total, u8 offset, u8 count`，后跟 `count` 个条目。状态 `0` 表示扫描中、`1` 表示完成、`2` 表示失败。扫描中或失败时 `total=offset=count=0`。完成后每页最多 5 个条目，下一页偏移为 `offset + count`。扫描编号失效或偏移越界返回 `01`。

每个条目格式为 `u8 ssid_len, i8 rssi_dbm, u8 security, ssid[ssid_len]`。SSID 是原始的 1–32 字节。安全类别 `0` 表示开放网络、`1` 表示 WPA/WPA2/WPA3 Personal、`2` 表示当前配网方式无法配置。点选后将 SSID 原始字节用于凭据命令 `08`，扫描响应不包含密码。

### 天气设置

Android App 按需获取手机当前位置，通过 `07 SET_LOCATION` 保存保留两位小数的 WGS‑84 经纬度。设备用和风天气 `/weather/v1/current/{lat}/{lon}` 查询该位置。

`12 SET_QWEATHER` 的 Host 是和风天气控制台分配的 ASCII 域名（最多 96 字节，以 `.qweatherapi.com` 结尾）。其后为原始 API Key（1～64 字节 ASCII，允许字母、数字、连字符和下划线）。固件通过 `X-QW-Api-Key` 请求头认证，不会在 `GET_INFO` 回传凭据。当前 BLE 链路没有加密，请在可信的近距离环境中设置。设备联网并校时后可拉取数据，`09 WEATHER_REFRESH` 可主动请求更新。

### `GET_INFO` 数据格式

状态码之后的数据按顺序紧密排列：

| 字段 | 类型/说明 |
| --- | --- |
| schema | `u8`，当前为 1 |
| mode, rotation, photo_slot | 各 `u8`，枚举见命令 02/03/05 |
| flags | `u8`：bit0 Wi-Fi 已连接、bit1 NTP 已同步、bit2 有有效天气、bit3 天气过期、bit4 已保存 Wi-Fi SSID、bit5 支持刷新状态、bit6 屏幕有正在执行或排队的刷新、bit7 上一次实际刷新失败 |
| Wi-Fi TX、BLE TX | 各有符号 `i8`；Wi-Fi 单位 0.25 dBm，BLE 单位 dBm |
| auto_refresh_sec | `u32`，自动刷新间隔，最小 900 秒 |
| latitude_e7, longitude_e7 | 各 `i32` |
| temperature_c10 | `i16`，摄氏度乘 10；没有有效天气时为 0 |
| weather_updated_unix | `u64`，UTC Unix 秒；无缓存时为 0 |
| timezone | `u8 byte_len` + UTF-8/ASCII 字节 |
| today_plan | `u8 byte_len` + UTF-8 字节；默认 `无` |
| upload_active, upload_slot | 各 `u8`；无活动上传时 slot 为 `FF` |
| upload_photo_id, upload_total_len, upload_next_offset | 各 `u32`；无活动上传时为 0 |

TX 功率为配置/固件请求的有效等级报告，不是射频仪实测值。
仅在 bit5 置位时解释 bit6 和 bit7。刷新命令成功表示已受理，客户端可查询 bit6，等其清零后查看 bit7。面板一次只执行一轮波形，等待中的请求合并为一次刷新。切换模式、照片或显示设置后，固件可取消已过时的全刷。取消期间 bit6 保持置位，bit7 保留上一次实际刷新结果。
状态响应的 settings 字节中，bit0 为相册彩色灰阶，bit1 为日历局部黑白快刷，bit2 为日历时钟显示，bit3 为秒显示。新配置默认启用时钟与快刷，关闭彩色灰阶与秒显示。客户端可据此扩展字段判断设备是否提供这些设置。

请求 payload 为单字节 `01` 时，settings 中 bit4 表示支持独立时钟页，bit5 表示时钟页快刷已开启。空请求保留旧版响应。旧固件对 `01` payload 返回 `01` 参数错误，客户端可回退为空请求。

R27 profile 27 逐字节沿用实验仓库生成的 Mode0 黑向 6 scans、Mode1 白向 12 scans LUT，变化像素重复获取两次。历史完整画面日志的人为测量周期为 1 fps，局部窗口不承诺相同刷新率。局部残影和器件差异仍须实板目视验证。

时钟文字单独显示为 `hh:mm` 或 `hh:mm ss`。秒显示需同时启用时钟和 R27 局部刷新，避免开启每秒一次的全屏更新。

独立时钟页显示 `hh:mm`、日期和星期。快刷开启时每分钟仅更新时分区域，切换模式、旋转或跨日时执行全屏刷新。

彩色灰阶沿用 R39 的 16 个配方。App 在原生 1×1 像素上逐点选择配方并使用蛇形 Floyd–Steinberg 扩散误差。旧版 4×4 色点的实测混色响应对应原来的网格尺寸，1×1 预览以配方代表色近似。固件先执行原厂白底和原厂家族起态，再执行完整 60 次配方波形，包括空掩模。

## 照片上传与恢复

普通照片为 768×552、2bpp，共 105984 字节。彩色灰阶格式为 768×552、4bpp，共 211968 字节，兼容旧版 192×138 个 4×4 像素色点（13248 字节）。两个灰阶格式每字节先高半字节，再低半字节，索引 0..15 顺序对应配方 0、16、17、18、21、25、32、34、37、40、41、44、46、48、49、60。关闭彩色灰阶后按每个配方的原厂家族颜色显示。

`PHOTO_BEGIN` 中 CRC32 使用 IEEE/ZIP CRC-32（初值和最终异或均 `FFFFFFFF`，反射多项式 `EDB88320`），并携带固定目标槽位 0..3。照片先写入该槽的非活动 Flash bank；提交前不影响已显示的照片。客户端应按当前协商 MTU 选择数据段，单个 Image GATT 值中的帧不能超过 `MTU - 3`，所以本命令最大图片数据通常为 `MTU - 10 - 4` 字节（ATT 开销 3、协议帧开销 10、偏移 4）。

`PHOTO_DATA` 偏移从 0 开始。接受乱序和重复片段；每次响应给出从 0 起第一个尚未收到的字节位置，可用于滑动窗口/断点续传。上传状态和收到位图保存在 RAM，只能在本次开机进程存活期间（包括 BLE 断连后重连）续传，断电/复位会丢弃临时进度。客户端可重发相同参数的 `PHOTO_BEGIN` 查询当前 offset。`PHOTO_END` 需全部字节到齐，并且请求 CRC、上传开始 CRC 和 Flash 回读 CRC 全部一致；通过后元数据切换到新 bank，旧照片在提交前保持有效。CRC/提交失败应重新查询状态或重新开始上传。成功后当前槽更新为目标槽。

照片存储由 4 个槽、每槽双 bank 组成。1×1 彩色灰阶的前 105984 字节存入 `photos`，后 105984 字节存入 `photo_extra` 的对应 bank。元数据保留在 `photos` 原位置。使用旧分区表时 `PHOTO_BEGIN` 会以 `04` 拒绝 1×1 灰阶图像。完整烧录更新分区表后即可上传。

## 今日计划与显示

主页显示 `今日计划:<内容>`，默认 `今日计划:无`。其 UTF-8 字节长度最多 30，固件保留 `today_plan` NVS 字段。设备不会按日期清空它；小程序负责按需要覆盖或发送空 Payload 恢复默认值。字库是固件内置子集，缺字可能留空。

## 实现与验收提示

- 19 个命令均已接入命令分发和状态码响应。照片命令访问照片分区，普通配置访问 NVS。
- GATT 写入回调只解帧并把命令复制进队列；NVS、网络请求、照片提交不在 NimBLE 写回调中同步执行。
- 设备只允许一个 BLE 连接。响应帧可能分成多条通知；客户端需要一个面向 Notify 特征的协议流解析器，不能假设一条通知就是一条完整帧。
- `GET_INFO`/其它响应只有在 Notify 已订阅且存在 BLE 连接时发送。Notify 失败时固件日志会记录，但不会回滚已经执行成功的命令。
- 显式 `REFRESH` 与配置更新可越过 15 分钟自动刷新门限。固件在 SPI 帧传输完毕、下一轮波形发出之前检查是否已有更新的显示请求。已启动的波形等待 BUSY 释放，彩色灰阶会跳过剩余轮次，然后由队列渲染最新状态。秒钟和后台网络更新不会打断全刷。
