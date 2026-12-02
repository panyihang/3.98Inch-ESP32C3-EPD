# 3.98Inch-ESP32C3-EPD

适用于华为 nova14/15 墨水屏手机壳的电子相册/日历

基于 **ESP32-C3 和 3.98 英寸四色墨水屏（768×552，黑／白／黄／红）** 的墨水屏手机壳。支持日历、相框和时钟，可通过 Android App 或兼容小程序使用 BLE 配网、上传照片和修改设置。

---

## 实物照片

<table>
  <tr>
    <td align="center"><img src="docs/device-calendar.webp" width="440" alt="装进华为 nova 手机壳的日历页"><br><sub></sub></td>
    <td align="center"><img src="docs/device-stand.webp" width="220" alt="结构件支架形态的相框模式"><br><sub></sub></td>
  </tr>
</table>

## 功能

- **四种显示模式**：日历 / 相框 / 日历+时间 / 时钟页
- **照片相册**：768×552 四色画面，可选逐像素 16 档彩色灰阶，默认关闭。共有 4 个照片槽位，每槽双 bank 写入，上传中断电不破坏已显示的照片
- **时钟显示**：「时钟页」以大号 24 小时时间为主，搭配日期和星期，默认每分钟局部黑白快刷。「日历+时间」也支持快刷，可选显示秒
- **BLE 控制**：私有 GATT 服务 + 帧协议（Magic `EP`、CRC-16/CCITT、序号去重），共 19 条命令，支持命令结果 Notify
- **BLE 配网**：App 可获取 ESP32 扫描到的 2.4 GHz Wi-Fi 列表。设备有已保存的凭据时自动连接，持续失败后每隔约 30 秒重试
- **本地时钟**：首次校时及较大校正后保存 UTC 时间，通电期间每 30 分钟更新 Flash。离线启动时从最近保存点继续计时，完全断电的时长需要联网校正
- **网络功能**：每次 Wi-Fi 获得 IP 立即向阿里云 `ntp.aliyun.com` 发起 SNTP 校时，腾讯 `ntp.tencent.com` 作为备用。和风天气独立更新
- **今日计划**：最多 30 字节 UTF-8 文本，通过 BLE 下发并持久化
- **旋转与刷新策略**：0/90/180/270° 软件旋转。自动刷新最快 15 分钟一次。待处理请求合并，切换模式、照片或设置时可在波形之间跳过旧画面的剩余刷新
- **内置字库与画布**：固件内自带点阵字库和手写画布渲染，无外部图形库依赖
- **串口测试图样**：不接手机也能通过 USB 串口输入 `1`~`9`、`i`、`A`/`B` 等字符输出自检图样

## 硬件

| 项目 | 说明 |
| --- | --- |
| MCU | ESP32-C3，内置 4 MB Flash，控制台走 USB-Serial/JTAG |
| 屏幕 | 3.98 英寸四色墨水屏，可见区 768×552，控制器内部帧 800×600×2bpp（JD79665 系列） |
| FPC / PCB | [立创开源硬件：3.98 寸四色墨水屏日历相框](https://oshwhub.com/an_ye/project_wgvyuprv) |
| 结构件 | [MakerWorld：4 寸彩色墨水屏日历相框·华为](https://makerworld.com.cn/zh/models/3014683-4cun-cai-se-mo-shui-ping-ri-li-xiang-kuang-hua-wei#profileId-3541528) |


## 目录结构

```
main/
├── main.c              启动流程、任务编排、串口诊断
├── epd_config.h        屏幕几何、引脚、颜色码、时序参数
├── epd_panel.c/.h      JD79665 面板驱动与刷新流程
├── app/                刷新策略、刷新队列、应用状态
├── display/            驱动封装、软件旋转、手写画布、点阵字库
├── ble/                GATT 服务、协议解帧、命令分发、照片上传
├── net/                Wi-Fi、配网、SNTP、天气
├── storage/            NVS 配置存储、照片分区双 bank 存储
├── ui/                 日历 / 相框 / 时钟页渲染
└── test_patterns.c     串口触发的面板自检图样
docs/                   BLE 协议规范与交接说明（中文）+ 实物照片
android/                墨屏相册 Android App 与 Gradle Wrapper
tools/                  照片量化、面板测量与校准脚本；字体子集生成（tools/font）
partitions.csv          nvs / phy_init / factory / photos / fonts / photo_extra + 备用
```

## 构建与烧录

使用 **ESP-IDF 6.0.2**。组件管理器按 `dependencies.lock` 解析 NimBLE 和 cJSON 依赖。打开 ESP-IDF 终端，在仓库根目录运行以下命令，将 `PORT` 替换为实际串口。

```sh
idf.py build
idf.py -p PORT flash
```

`sdkconfig.defaults` 设置了 ESP32-C3、4 MB Flash、自定义分区表和 NimBLE 单连接配置。首次升级到支持 1×1 彩色灰阶的版本时，使用上面的完整烧录命令，以写入新增 `photo_extra` 的分区表。原有 NVS、照片槽位和字库地址保持兼容。

## 字库

`idf.py flash` 会将仓库自带的 `tools/font/fonts.bin` 写入 `fonts` 分区（`0x270000`）。字库覆盖 `charactor_list.txt` 中的常用汉字，以及标点、数字和字母。修改字库后可重新生成，需安装 `fonttools` 和 `pillow`。

    cd tools/font
    python -m pip install fonttools pillow
    python gen_font.py

生成后回到仓库根目录重新构建和烧录。字库缺失时固件仍可启动，缺失字形会显示为空白。

## Android 客户端

墨屏相册支持蓝牙配网、显示设置，以及照片处理和上传。最低系统版本为 Android 9。[安装、构建和签名说明](android/README.md)

天气使用 App 发送的手机位置。在「设备 → 日历设置」配置和风天气 API Host 和 API Key，然后点击「使用手机定位」。可在[和风天气开发服务控制台](https://console.qweather.com/)查看 API Host 并创建 API Key。

「设备 → 日历设置」中的 `Asia/Shanghai` 和 `UTC+8` 均按北京时间显示。切换到「日历+时间」后，可在「设备 → 显示设置」调整时钟、快刷和秒显示。「相册 → 照片预览」可开启彩色灰阶。

## BLE 接口

| 特征 | UUID | 用途 |
| --- | --- | --- |
| Service | `7b4d0001-6a6c-4c61-9f20-65706463616c` | 私有服务 |
| Control RX | `7b4d0002-6a6c-4c61-9f20-65706463616c` | 控制命令写入 |
| Notify TX | `7b4d0003-6a6c-4c61-9f20-65706463616c` | 命令结果通知 |
| Image RX | `7b4d0004-6a6c-4c61-9f20-65706463616c` | `PHOTO_DATA` 图像数据 |

命令一览：`GET_INFO`、`SET_ROTATION`、`SET_MODE`、`REFRESH`、`NEXT_PHOTO`、`SET_TIMEZONE`、`SET_LOCATION`、`WIFI_SET_CREDENTIALS`、`WEATHER_REFRESH`、`PHOTO_BEGIN`、`PHOTO_DATA`、`PHOTO_END`、`PHOTO_ABORT`、`SET_TODAY_PLAN`、`WIFI_SCAN_START`、`WIFI_SCAN_READ`、`SET_QWEATHER`、`SET_DISPLAY_EXPERIMENTS`、`SET_CLOCK_PAGE_REFRESH`。

完整帧格式、状态码、`GET_INFO` 字段布局与照片上传流程见：

- [`docs/ble_protocol.md`](docs/ble_protocol.md) —— 小程序与固件之间的接口契约
- [`docs/ble_handover.md`](docs/ble_handover.md) —— 连接流程、上传参考实现与上板验收清单

## 注意事项

- 当前 GATT 刻意保持开放：**不配对、不绑定、不加密**。协议 CRC 只用于检测传输损坏，不提供机密性或身份认证；Wi-Fi 密码会以明文经过 BLE 空中链路，请仅在可信的近距离环境下配网。
- 设备只允许一个 BLE 连接；响应可能被拆成多条通知，客户端需要按字节流拼帧解析。
- 普通照片为 105984 字节的四色数据，1×1 彩色灰阶照片为 211968 字节的配方索引，兼容 13248 字节的旧版 4×4 配方索引。固件提交前执行 Flash 回读和 CRC32 校验。
