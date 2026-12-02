package com.epd.calendar;

import static com.epd.calendar.EpdViews.*;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@SuppressLint("MissingPermission")
public final class MainActivity extends Activity {
    private static final int PERMISSION_BLE = 10, ENABLE_BT = 11, PICK_IMAGE = 12, PERMISSION_LOCATION = 13;
    private static final String[] TABS = {"设备", "相册", "配网"};
    private static final String[] MODES = {"日历", "相框", "日历+时间", "时钟页"};
    private static final String[] MODES_WITH_STATUS = {"日历", "相框", "日历+时间", "状态页"};
    private static final String[] LEGACY_MODES = {"日历", "相框", "日历+相框", "状态页"};
    private static final String[] ANGLES = {"0°", "90°", "180°", "270°"};
    private static final int TEXT = InputType.TYPE_CLASS_TEXT;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService deviceWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService imageWorker = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<String, BluetoothDevice> devices = new LinkedHashMap<>();
    private final AtomicBoolean cancelUpload = new AtomicBoolean();
    private final int[] scrollPositions = new int[TABS.length];
    private EpdViews views;
    private BleLink link;
    private PhoneLocation phoneLocation;
    private String locationDevice;
    private boolean locating;
    private BluetoothAdapter bluetooth;
    private BluetoothLeScanner scanner;
    private ScanCallback scan;
    private PendingPhoto pendingFile;
    private PhotoTransfer.Job pending;
    private Protocol.Info info;
    private boolean clockPageInfo; // negotiated by deviceWorker on each connection
    private int tab;
    private ScrollView scroll;
    private LinearLayout root;
    private LinearLayout content;
    private TextView epdStatus;
    private TextView progressLabel;
    private ProgressBar progressBar;
    private boolean busy;
    private boolean destroyed;
    private String notice = "";
    private boolean noticeError;

    private Uri source;
    private PhotoCodec.Result prepared;
    private Bitmap preview;
    private Bitmap pendingPreview;
    private int imageTurns;
    private int selectedSlot = -1;
    private int imageVersion;
    private boolean crop = true;
    private boolean preparing;
    private PhotoCodec.Dither dither = PhotoCodec.Dither.FLOYD_STEINBERG;
    private Future<?> imageTask;
    private boolean uploading;
    private boolean committing;
    private int uploadOffset;
    private int uploadBytes;

    private String ssidDraft = "";
    private String passwordDraft = "";
    private Protocol.WifiNetwork selectedWifi;
    private List<Protocol.WifiNetwork> wifiNetworks = Collections.emptyList();
    private int wifiScanId;
    private int wifiScanGeneration;
    private long wifiScanDeadline;
    private boolean wifiScanReading;
    private String wifiScanMessage = "";
    private final Runnable wifiScanTick = this::pollWifiScan;
    private long wifiDeadline;
    private int wifiGeneration;
    private boolean statusPolling;
    private final Runnable statusTick = this::pollStatus;

    private interface IoTask<T> { T run() throws Exception; }
    private interface Form { void save(String[] values); }
    private record Refresh(Protocol.Info info, String message) {}
    private record WifiScanUpdate(int id, List<Protocol.WifiNetwork> results) {}

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        views = new EpdViews(this);
        phoneLocation = new PhoneLocation(getSystemService(LocationManager.class), main);
        pendingFile = new PendingPhoto(this);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        bluetooth = manager == null ? null : manager.getAdapter();
        link = new BleLink(this, address -> post(() -> {
            if (!link.isReady() && address.equals(link.address())) {
                stopWifiPoll();
                link.disconnect();
                assignInfo(null);
                notice("设备已断开，可重新连接后继续", true);
                render();
            }
        }));
        try {
            pending = pendingFile.read();
        } catch (IOException error) {
            pendingFile.clear();
            notice(error.getMessage(), true);
        }
        if (savedInstanceState != null) {
            tab = savedInstanceState.getInt("tab");
            source = Build.VERSION.SDK_INT >= 33
                    ? savedInstanceState.getParcelable("source", Uri.class)
                    : savedInstanceState.getParcelable("source");
            imageTurns = savedInstanceState.getInt("imageTurns");
            selectedSlot = savedInstanceState.getInt("slot", -1);
            crop = savedInstanceState.getBoolean("crop", true);
            dither = PhotoCodec.Dither.values()[savedInstanceState.getInt("dither")];
        }
        configureLayout();
        if (source != null) prepareImage();
        render();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("tab", tab);
        state.putParcelable("source", source);
        state.putInt("imageTurns", imageTurns);
        state.putInt("slot", selectedSlot);
        state.putBoolean("crop", crop);
        state.putInt("dither", dither.ordinal());
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        destroyed = true;
        cancelPhoneLocation();
        stopScan();
        stopWifiPoll();
        main.removeCallbacksAndMessages(null);
        link.dispose();
        deviceWorker.shutdownNow();
        imageWorker.shutdownNow();
        passwordDraft = "";
        super.onDestroy();
    }

    @Override protected void onStop() {
        super.onStop();
        if (locating) {
            cancelPhoneLocation();
            notice("", false);
            render();
        }
    }

    private void configureLayout() {
        root = views.vertical();
        root.setBackgroundColor(PAPER);
        root.setFocusableInTouchMode(true);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            getWindow().setNavigationBarContrastEnforced(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        } else {
            getWindow().setStatusBarColor(PAPER);
            getWindow().setNavigationBarColor(PAPER);
        }
        setContentView(root);
    }

    private void render() {
        if (destroyed) return;
        if (scroll != null) scrollPositions[tab] = scroll.getScrollY();
        progressLabel = null;
        progressBar = null;
        epdStatus = null;
        root.removeAllViews();

        LinearLayout header = views.row();
        header.setPadding(views.dp(22), views.dp(11), views.dp(22), views.dp(9));
        LinearLayout identity = views.vertical();
        identity.addView(views.text("墨屏相册", 25, INK, true));
        identity.addView(views.text("ESP32-C3 · 四色电子纸", 12, MUTED, false));
        header.addView(identity, new LinearLayout.LayoutParams(0, -2, 1));
        TextView badge = views.pill(linkText(), connected());
        header.addView(badge);
        root.addView(header, -1, -2);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout outer = views.vertical();
        outer.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        scroll.addView(outer, -1, -2);
        content = views.vertical();
        content.setPadding(views.dp(19), views.dp(10), views.dp(19), views.dp(19));
        outer.addView(content, -1, -2);
        LinearLayout pageContent = content;
        outer.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = Math.min(right - left, views.dp(630));
            if (width > 0 && pageContent.getLayoutParams().width != width) {
                pageContent.getLayoutParams().width = width;
                pageContent.requestLayout();
            }
        });

        if (!notice.isEmpty()) {
            TextView banner = views.text(notice, 13, noticeError ? RED : GREEN, true);
            banner.setBackground(views.shape(noticeError ? RED_LIGHT : GREEN_LIGHT, Color.TRANSPARENT, 11));
            banner.setPadding(views.dp(12), views.dp(8), views.dp(12), views.dp(8));
            banner.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            content.addView(banner, -1, -2);
            views.gap(content, 12);
        }
        switch (tab) {
            case 0 -> devicePage();
            case 1 -> albumPage();
            case 2 -> wifiPage();
        }

        View line = new View(this);
        line.setBackgroundColor(BORDER);
        root.addView(line, -1, views.dp(1));
        LinearLayout navigation = views.row();
        navigation.setBackgroundColor(CARD);
        navigation.setPadding(views.dp(14), views.dp(8), views.dp(14), views.dp(8));
        for (int i = 0; i < TABS.length; i++) {
            int page = i;
            if (i != 0) views.gap(navigation, 8);
            views.equal(navigation, views.button(TABS[i], false, page == tab, true, () -> {
                if (page == tab) return;
                hideKeyboard();
                scrollPositions[tab] = scroll.getScrollY();
                scroll = null;
                tab = page;
                render();
            }));
        }
        root.addView(navigation, -1, -2);

        ScrollView current = scroll;
        int offset = scrollPositions[tab];
        current.post(() -> current.scrollTo(0, offset));
    }

    private boolean connected() { return link.isReady() && info != null; }
    private boolean canSend() { return connected() && !busy && !locating; }

    private String linkText() {
        if (connected()) return "设备已连接";
        if (scan != null) return "正在搜索";
        return busy ? "正在连接" : "设备未连接";
    }

    private void notice(String message, boolean error) {
        notice = message == null ? "操作未完成" : message;
        noticeError = error;
    }

    private void post(Runnable action) {
        main.post(() -> {
            if (!destroyed) action.run();
        });
    }

    private void hideKeyboard() {
        View focused = getCurrentFocus();
        if (focused != null) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focused.getWindowToken(), 0);
            focused.clearFocus();
        }
    }

    private void primary(LinearLayout card, String label, boolean enabled, Runnable action) {
        card.addView(views.button(label, true, false, enabled, action), -1, -2);
    }

    private void secondary(LinearLayout card, String label, boolean enabled, Runnable action) {
        card.addView(views.button(label, false, false, enabled, action), -1, -2);
    }

    private void note(LinearLayout card, String text) {
        card.addView(views.text(text, 13, MUTED, false));
    }

    private void showEpdStatus(LinearLayout card) {
        if (!connected() || !info.refreshStatusSupported()) return;
        views.gap(card, 7);
        epdStatus = views.text("", 13, MUTED, false);
        epdStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(epdStatus, -1, -2);
        updateEpdStatus();
    }

    private void updateEpdStatus() {
        if (epdStatus == null || info == null) return;
        boolean failed = !info.refreshBusy() && info.refreshFailed();
        epdStatus.setText(info.refreshBusy() ? "墨屏刷新中 · 含等待上一帧"
                : failed ? "墨屏上次刷新失败，可手动重试" : "墨屏空闲");
        epdStatus.setTextColor(failed ? RED : MUTED);
    }

    private void choices(LinearLayout parent, String[] labels, int selected,
                         boolean enabled, java.util.function.IntConsumer onSelected) {
        LinearLayout row = views.row();
        for (int i = 0; i < labels.length; i++) {
            int choice = i;
            if (i > 0) views.gap(row, 6);
            views.equal(row, views.button(labels[i], false, selected == i, enabled,
                    () -> onSelected.accept(choice)));
        }
        parent.addView(row, -1, -2);
    }

    private void devicePage() {
        LinearLayout card = views.card(content, "蓝牙设备");
        if (connected()) {
            views.details(card, "设备", "EPD-Calendar");
            views.details(card, "地址", link.address());
            LinearLayout row = views.row();
            views.equal(row, views.button("读取状态", false, false, !busy, this::refreshInfo));
            views.gap(row, 7);
            views.equal(row, views.button("断开连接", false, false, !busy, this::disconnectDevice));
            card.addView(row, -1, -2);
        } else {
            note(card, "开启墨屏设备并靠近手机，通过蓝牙连接。");
            views.gap(card, 11);
            primary(card, scan != null ? "停止搜索" : "搜索墨屏设备", !busy,
                    scan != null ? this::finishScan : this::checkScanPermission);
            for (BluetoothDevice device : devices.values()) {
                views.gap(card, 7);
                secondary(card, "EPD-Calendar  " + device.getAddress(), !busy, () -> connect(device));
            }
        }
        views.gap(content, 12);
        card = views.card(content, "显示设置");
        note(card, "显示模式");
        views.gap(card, 6);
        String[] modes = MODES;
        if (info != null && !info.clockPageSupported()) {
            modes = info.displayExperimentsSupported() ? MODES_WITH_STATUS : LEGACY_MODES;
        }
        choices(card, modes, info == null ? -1 : info.mode(), canSend(), mode -> {
            if (mode != info.mode()) send(Protocol.SET_MODE, one(mode), "显示模式已更新");
        });
        if (info != null && info.displayExperimentsSupported() && info.mode() == 2) {
            views.gap(card, 12);
            note(card, "日历时钟");
            views.gap(card, 5);
            secondary(card, info.clockEnabled() ? "关闭时钟显示" : "显示时钟", canSend(),
                    () -> saveDisplayOptions(info.experimentalColorGray(), info.fastCalendarClock(),
                            !info.clockEnabled(), false));
            views.gap(card, 6);
            secondary(card, info.clockSeconds() ? "关闭秒显示" : "显示秒",
                    canSend() && info.clockEnabled() && info.fastCalendarClock(),
                    () -> saveDisplayOptions(info.experimentalColorGray(), info.fastCalendarClock(),
                            info.clockEnabled(), !info.clockSeconds()));
            views.gap(card, 6);
            secondary(card, info.fastCalendarClock() ? "关闭局部黑白快刷" : "开启局部黑白快刷",
                    canSend(), () -> saveDisplayOptions(info.experimentalColorGray(),
                            !info.fastCalendarClock(), info.clockEnabled(), false));
        } else if (info != null && info.clockPageSupported() && info.mode() == 3) {
            views.gap(card, 12);
            secondary(card, info.fastClockPage() ? "关闭局部黑白快刷" : "开启局部黑白快刷",
                    canSend(), () -> send(Protocol.SET_CLOCK_PAGE_REFRESH,
                            one(info.fastClockPage() ? 0 : 1), "时钟页刷新设置已保存"));
        }
        views.gap(card, 12);
        note(card, "屏幕方向");
        views.gap(card, 6);
        choices(card, ANGLES, info == null ? -1 : info.rotation(), canSend(), rotation -> {
            if (rotation != info.rotation()) send(Protocol.SET_ROTATION, one(rotation), "屏幕方向已更新");
        });
        views.gap(card, 12);
        if (info != null) views.details(card, "自动刷新间隔", formatInterval(info.refreshSeconds()));
        secondary(card, "刷新墨屏", canSend(), () -> send(Protocol.REFRESH, Protocol.EMPTY, "刷新请求已受理"));
        showEpdStatus(card);
        views.gap(content, 12);
        card = views.card(content, "日历设置");
        if (info != null) {
            views.details(card, "时区", info.timezone());
            views.details(card, "时间状态", info.clockSynced() ? "已同步" : "等待校时");
            String temperature = info.weatherValid() ? String.format(Locale.ROOT, "%.1f °C",
                    info.temperatureC10() / 10.0) + (info.weatherStale() ? " · 待更新" : "") : "待获取";
            views.details(card, "天气", temperature);
        }
        secondary(card, "编辑今日计划", canSend(), this::editPlan);
        views.gap(card, 7);
        secondary(card, "设置时区", canSend(), this::editTimezone);
        views.gap(card, 7);
        if (info != null && (info.latitudeE7() != 0 || info.longitudeE7() != 0)) {
            views.details(card, "天气位置", String.format(Locale.ROOT, "%.2f°, %.2f°",
                    info.latitudeE7() / 1e7, info.longitudeE7() / 1e7));
        }
        secondary(card, locating ? "取消手机定位" : "使用手机定位", locating || canSend(), () -> {
            if (locating) {
                cancelPhoneLocation();
                notice("", false);
                render();
            } else {
                getWeatherLocation();
            }
        });
        views.gap(card, 7);
        secondary(card, "配置和风天气", canSend(), this::editWeatherCredentials);
        views.gap(card, 7);
        secondary(card, "更新天气", canSend(),
                () -> send(Protocol.WEATHER_REFRESH, Protocol.EMPTY, "天气更新请求已受理"));
    }

    private static byte[] one(int value) { return new byte[]{(byte) value}; }

    private String formatInterval(long seconds) {
        return seconds % 60 == 0 ? seconds / 60 + " 分钟" : seconds + " 秒";
    }

    private void albumPage() {
        LinearLayout card = views.card(content, "照片槽位");
        String[] slots = {"槽位 1", "槽位 2", "槽位 3", "槽位 4"};
        int target = pending == null ? selectedSlot : pending.slot();
        choices(card, slots, target, pending == null && !uploading, slot -> {
            selectedSlot = slot;
            render();
        });
        views.gap(card, 8);
        if (info != null) views.details(card, "设备当前相框", slots[info.slot()]);
        else note(card, "连接设备后可查看当前相框。");
        views.gap(card, 7);
        secondary(card, "切换下一张", canSend(), () -> send(Protocol.NEXT_PHOTO,
                Protocol.EMPTY, "设备已切换到下一槽位"));
        showEpdStatus(card);

        views.gap(content, 12);
        card = views.card(content, "照片预览");
        showPreview(card);
        if (info != null && info.displayExperimentsSupported()) {
            views.gap(card, 8);
            secondary(card, info.experimentalColorGray() ? "关闭彩色灰阶" : "开启彩色灰阶",
                    canSend() && pending == null && !uploading,
                    () -> saveDisplayOptions(!info.experimentalColorGray(),
                            info.fastCalendarClock(), info.clockEnabled(), info.clockSeconds()));
            if (info.experimentalColorGray()) {
                note(card, "用 1×1 像素和 16 档配方处理。重新上传照片后生效，墨屏需要多轮刷新。");
            }
        }
        views.gap(card, 10);
        if (pending != null) {
            note(card, "待上传至 " + slots[pending.slot()] + " · " + pending.address());
            if (connected() && pending.address().equals(link.address()) && pending.rotation() != info.rotation()) {
                note(card, "此照片按 " + ANGLES[pending.rotation()] + " 处理。恢复该屏幕方向后可续传。");
            }
        } else {
            LinearLayout row = views.row();
            views.equal(row, views.button(source == null ? "选择照片" : "更换照片",
                    false, false, !uploading, this::pickImage));
            views.gap(row, 7);
            views.equal(row, views.button("旋转照片 90°", false, false, source != null && !uploading, () -> {
                imageTurns = (imageTurns + 1) & 3;
                updateImage();
            }));
            card.addView(row, -1, -2);
            views.gap(card, 12);
            note(card, "画面适配");
            views.gap(card, 5);
            choices(card, new String[]{"居中裁剪", "完整保留"}, crop ? 0 : 1, !uploading, choice -> {
                if (crop != (choice == 0)) {
                    crop = choice == 0;
                    updateImage();
                }
            });
            views.gap(card, 12);
            note(card, "四色量化");
            views.gap(card, 5);
            String[] algorithms = info != null && info.experimentalColorGray()
                    ? new String[]{"Floyd–Steinberg", "Atkinson", "无抖动", "彩色灰阶"}
                    : new String[]{"Floyd–Steinberg", "Atkinson", "无抖动"};
            int selected = dither == PhotoCodec.Dither.R39_EXPERIMENT
                    ? info != null && info.experimentalColorGray() ? 3
                    : PhotoCodec.Dither.FLOYD_STEINBERG.ordinal()
                    : dither.ordinal();
            choices(card, algorithms, selected, !uploading, choice -> {
                if (choice == 3 && (info == null || !info.experimentalColorGray())) return;
                if (selected != choice) {
                    dither = choice == 3 ? PhotoCodec.Dither.R39_EXPERIMENT
                            : PhotoCodec.Dither.values()[choice];
                    updateImage();
                }
            });
        }
        views.gap(card, 13);
        if (uploading) {
            progressLabel = views.text("", 13, INK, true);
            progressLabel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            card.addView(progressLabel);
            progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            progressBar.setMax(uploadBytes);
            card.addView(progressBar, -1, views.dp(12));
            views.gap(card, 6);
            if (!committing) secondary(card, cancelUpload.get() ? "正在取消…" : "取消上传",
                    !cancelUpload.get(), () -> {
                        cancelUpload.set(true);
                        render();
                    });
            updateProgress();
            return;
        }

        boolean currentPending = pending != null && connected() && pending.address().equals(link.address());
        boolean foreignUpload = connected() && info.uploadActive() && (!currentPending || !pending.owns(info));
        boolean uploadReady = canSend() && !foreignUpload && (pending == null
                ? prepared != null && selectedSlot >= 0
                : currentPending && pending.rotation() == info.rotation());
        String uploadLabel = pending == null ? "上传到墨屏" : "继续上传";
        primary(card, uploadLabel, uploadReady, this::confirmUpload);
        if (pending == null && prepared != null && selectedSlot < 0) {
            views.gap(card, 5);
            note(card, "选择一个照片槽位后即可上传。");
        } else if (pending != null) {
            views.gap(card, 7);
            secondary(card, "放弃待上传照片", !busy, this::confirmDiscard);
        }
        if (foreignUpload) {
            views.gap(card, 10);
            note(card, "设备槽位 " + (info.uploadSlot() + 1) + " 有未完成的上传。");
            views.gap(card, 5);
            secondary(card, "清除设备未完成的上传", canSend(), this::confirmClearRemote);
        }
    }

    private void showPreview(LinearLayout card) {
        Bitmap bitmap = preview;
        if (pending != null) {
            if (pendingPreview == null) {
                pendingPreview = ImageEditor.preview(PhotoCodec.unpackPreview(pending.image(), pending.rotation()),
                        pending.rotation());
            }
            bitmap = pendingPreview;
        }
        if (bitmap == null) {
            TextView empty = views.text(preparing ? "正在生成照片预览…" : "选择照片后查看墨屏效果",
                    14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setBackground(views.shape(PAPER, BORDER, 12));
            card.addView(empty, -1, views.dp(152));
            return;
        }
        ImageView image = new ImageView(this);
        image.setImageBitmap(bitmap);
        boolean r39 = pending != null ? R39Photo.validLength(pending.image().length)
                : prepared != null && R39Photo.validLength(prepared.packed().length);
        image.setContentDescription(r39 ? "彩色灰阶近似预览" : "黑、白、黄、红四色预览");
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setBackground(views.shape(PAPER, BORDER, 12));
        image.setPadding(views.dp(6), views.dp(6), views.dp(6), views.dp(6));
        card.addView(image, -1, views.dp(bitmap.getWidth() > bitmap.getHeight() ? 230 : 300));
        views.gap(card, 5);
        note(card, bitmap.getWidth() + " × " + bitmap.getHeight()
                + (r39 ? " · 彩色灰阶，16 档配方" : " · 黑 / 白 / 黄 / 红"));
    }

    private void wifiPage() {
        LinearLayout card = views.card(content, "连接 Wi-Fi");
        String state = info == null ? "等待连接设备" : wifiDeadline != 0 ? "正在连接"
                : info.wifiConnected() ? "已连接" : info.wifiSaved() ? "已保存，未连接" : "未配置";
        views.details(card, "设备网络状态", state);
        note(card, "从墨屏设备扫描 2.4 GHz Wi-Fi，也可以手动填写。");
        views.gap(card, 10);
        boolean scanning = wifiScanDeadline != 0;
        secondary(card, scanning ? "停止等待扫描" : "从墨屏设备扫描 Wi-Fi",
                scanning || canSend(), scanning ? this::stopWifiScan : this::startWifiScan);
        if (!wifiNetworks.isEmpty()) {
            views.gap(card, 7);
            secondary(card, "查看扫描结果（" + wifiNetworks.size() + "）", connected(), this::chooseWifi);
        }
        if (!wifiScanMessage.isEmpty()) {
            views.gap(card, 7);
            note(card, wifiScanMessage);
        }
        views.gap(card, 12);
        card.addView(views.text("Wi-Fi 名称（SSID）", 13, INK, true));
        views.gap(card, 5);
        EditText ssid = views.field("输入 Wi-Fi 名称", ssidDraft, TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        card.addView(ssid, -1, -2);
        views.gap(card, 10);
        card.addView(views.text("Wi-Fi 密码", 13, INK, true));
        views.gap(card, 5);
        EditText password = views.field("开放网络可留空", passwordDraft, TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        password.setEnabled(selectedWifi == null || selectedWifi.security() != Protocol.NETWORK_OPEN);
        keepDraft(password, value -> passwordDraft = value);
        keepDraft(ssid, value -> {
            if (!value.equals(ssidDraft)) {
                selectedWifi = null;
                password.setEnabled(true);
            }
            ssidDraft = value;
        });
        card.addView(password, -1, -2);
        views.gap(card, 12);
        primary(card, "保存并连接 Wi-Fi", canSend() && !scanning, this::submitWifi);
        views.gap(card, 7);
        secondary(card, "清除设备 Wi-Fi 配置", canSend() && !scanning && info.wifiSaved(),
                () -> confirm("清除 Wi-Fi 配置？", "墨屏将从当前 Wi-Fi 断开，并等待重新配网。",
                        "清除", () -> {
                            stopWifiPoll();
                            send(Protocol.WIFI_SET_CREDENTIALS, new byte[2], "设备的 Wi-Fi 配置已清除");
                        }));
        views.gap(card, 10);
        note(card, "固件通过未加密的蓝牙传送 Wi-Fi 密码，请靠近自己的设备配网。");
    }

    private void keepDraft(EditText field, Consumer<String> update) {
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                update.accept(s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void confirm(String title, String message, String accept, Runnable action) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton("返回", null)
                .setPositiveButton(accept, (dialog, which) -> action.run()).show();
    }

    private void editPlan() {
        String plan = info.plan().equals("无") ? "" : info.plan();
        showForm("编辑今日计划", new String[]{"最多 30 个 UTF-8 字节，留空清除"},
                new String[]{plan}, new int[]{TEXT}, values ->
                        send(Protocol.SET_TODAY_PLAN, Protocol.todayPlan(values[0]), "今日计划已更新"));
    }

    private void editTimezone() {
        showForm("设置时区", new String[]{"例如 Asia/Shanghai 或 UTC+8"}, new String[]{info.timezone()},
                new int[]{TEXT}, values -> send(Protocol.SET_TIMEZONE, Protocol.timezone(values[0].trim()),
                        "时区已更新"));
    }

    private boolean locationAllowed() {
        return checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void getWeatherLocation() {
        if (!canSend()) return;
        locationDevice = link.address();
        if (!locationAllowed()) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, PERMISSION_LOCATION);
        } else {
            startPhoneLocation();
        }
    }

    private void startPhoneLocation() {
        if (locationDevice == null || !canSend() || !locationDevice.equals(link.address())) return;
        boolean precise = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        locating = phoneLocation.start(precise, location -> {
            String device = locationDevice;
            cancelPhoneLocation();
            if (device == null || !connected() || !device.equals(link.address())) return;
            if (location == null) {
                notice("没有获取到手机定位，请开启系统定位后重试", true);
                render();
                return;
            }
            double latitude = Math.round(location.getLatitude() * 100) / 100.0;
            double longitude = Math.round(location.getLongitude() * 100) / 100.0;
            send(Protocol.SET_LOCATION, Protocol.location(latitude, longitude),
                    "已将手机位置发送到墨屏");
        });
        if (locating) {
            notice("正在获取手机定位…", false);
        } else {
            cancelPhoneLocation();
            notice("请打开手机系统定位后重试", true);
        }
        render();
    }

    private void cancelPhoneLocation() {
        phoneLocation.stop();
        locationDevice = null;
        locating = false;
    }

    private void editWeatherCredentials() {
        showForm("配置和风天气", new String[]{"API Host，例如 xxx.xy.qweatherapi.com", "API Key（两项留空可清除）"},
                new String[]{"", ""}, new int[]{TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                        TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD}, values -> {
                    byte[] credentials = Protocol.qweatherCredentials(values[0], values[1]);
                    if (!canSend()) return;
                    submit("正在保存天气设置…", () -> {
                        try {
                            Protocol.read(link.exchange(Protocol.SET_QWEATHER, credentials), 0);
                            return refreshAfter(credentials.length == 0 ? "和风天气配置已清除" : "和风天气配置已保存");
                        } finally {
                            Arrays.fill(credentials, (byte) 0);
                        }
                    }, this::showRefresh);
                });
    }

    private void showForm(String title, String[] hints, String[] values, int[] types, Form form) {
        LinearLayout fields = views.vertical();
        int padding = views.dp(18);
        fields.setPadding(padding, padding / 2, padding, 0);
        EditText[] editors = new EditText[hints.length];
        for (int i = 0; i < hints.length; i++) {
            if (i != 0) views.gap(fields, 8);
            fields.addView(views.text(hints[i], 12, MUTED, false));
            editors[i] = views.field(hints[i], values[i], types[i]);
            if ((types[i] & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                editors[i].setSaveEnabled(false);
                editors[i].setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            }
            fields.addView(editors[i], -1, -2);
        }
        TextView error = views.text("", 13, RED, true);
        fields.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(fields)
                .setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String[] result = new String[editors.length];
            for (int i = 0; i < editors.length; i++) result[i] = editors[i].getText().toString();
            try {
                form.save(result);
                dialog.dismiss();
            } catch (IllegalArgumentException invalid) {
                error.setText(invalid.getMessage());
            }
        }));
        dialog.show();
    }


    private String[] scanPermissions() {
        return Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private void checkScanPermission() {
        for (String permission : scanPermissions()) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(scanPermissions(), PERMISSION_BLE);
                return;
            }
        }
        enableOrScan();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == PERMISSION_LOCATION) {
            if (locationAllowed()) startPhoneLocation();
            else {
                cancelPhoneLocation();
                notice("需要手机定位权限才能更新墨屏的天气位置", true);
                render();
            }
            return;
        }
        if (request != PERMISSION_BLE) return;
        for (String permission : scanPermissions()) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                notice("请在系统设置中允许蓝牙扫描所需权限", true);
                render();
                return;
            }
        }
        enableOrScan();
    }

    private void enableOrScan() {
        if (bluetooth == null) {
            notice("此手机不支持蓝牙低功耗", true);
        } else if (!bluetooth.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BT);
            return;
        } else if (Build.VERSION.SDK_INT <= 30
                && !getSystemService(LocationManager.class).isLocationEnabled()) {
            notice("此 Android 版本需要开启系统定位以搜索蓝牙设备", true);
        } else {
            startScan();
            return;
        }
        render();
    }

    private void startScan() {
        stopScan();
        scanner = bluetooth.getBluetoothLeScanner();
        if (scanner == null) {
            notice("蓝牙扫描服务不可用", true);
            render();
            return;
        }
        devices.clear();
        scan = new ScanCallback() {
            @Override public void onScanResult(int callbackType, ScanResult result) {
                post(() -> {
                    if (scan != this) return;
                    BluetoothDevice device = result.getDevice();
                    if (device != null && devices.putIfAbsent(device.getAddress(), device) == null) render();
                });
            }

            @Override public void onScanFailed(int code) {
                post(() -> {
                    if (scan != this) return;
                    stopScan();
                    notice("蓝牙扫描失败（" + code + "）", true);
                    render();
                });
            }
        };
        try {
            scanner.startScan(Arrays.asList(new ScanFilter.Builder()
                            .setServiceUuid(new ParcelUuid(BleLink.SERVICE)).build(),
                    new ScanFilter.Builder().setDeviceName("EPD-Calendar").build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan);
            main.postDelayed(scanTimeout, 12_000);
            notice("", false);
        } catch (SecurityException | IllegalStateException error) {
            stopScan();
            notice("无法开始蓝牙扫描，请检查系统蓝牙与权限", true);
        }
        render();
    }

    private final Runnable scanTimeout = this::finishScan;

    private void finishScan() {
        stopScan();
        if (devices.isEmpty()) notice("未找到墨屏设备，请确认设备已启动并靠近手机", true);
        render();
    }

    private void stopScan() {
        main.removeCallbacks(scanTimeout);
        ScanCallback previous = scan;
        scan = null;
        if (scanner != null && previous != null) {
            try {
                scanner.stopScan(previous);
            } catch (IllegalStateException | SecurityException ignored) {
                // Bluetooth may have been disabled during the scan.
            }
        }
        scanner = null;
    }

    private void connect(BluetoothDevice device) {
        if (busy) return;
        stopScan();
        submit("正在连接墨屏…", () -> {
            link.connect(device);
            clockPageInfo = true;
            try {
                try {
                    return readInfo();
                } catch (Protocol.DeviceError error) {
                    if (error.status != Protocol.INVALID && error.status != Protocol.NOT_SUPPORTED) throw error;
                    clockPageInfo = false;
                    return readInfo();
                }
            } catch (Exception error) {
                link.disconnect();
                throw error;
            }
        }, details -> {
            assignInfo(details);
            devices.clear();
            notice("已连接 EPD-Calendar", false);
        });
    }

    private void disconnectDevice() {
        stopWifiPoll();
        link.disconnect();
        assignInfo(null);
        notice("已断开连接", false);
        render();
    }

    private void refreshInfo() {
        if (canSend()) submit("正在读取设备状态…", this::readInfo, details -> {
            assignInfo(details);
            notice("设备状态已更新", false);
        });
    }

    private Protocol.Info readInfo() throws IOException, InterruptedException {
        return Protocol.info(link.exchange(Protocol.GET_INFO, infoRequest()));
    }

    private byte[] infoRequest() {
        return clockPageInfo ? Protocol.CLOCK_PAGE_INFO : Protocol.EMPTY;
    }

    private void assignInfo(Protocol.Info details) {
        int previousRotation = targetRotation();
        boolean previousR39 = info != null && info.experimentalColorGray();
        info = details;
        if (details == null) {
            cancelPhoneLocation();
            resetWifiScan();
            wifiNetworks = Collections.emptyList();
            wifiScanMessage = "";
        }
        boolean currentR39 = details != null && details.experimentalColorGray();
        if (currentR39 != previousR39) {
            if (currentR39) dither = PhotoCodec.Dither.R39_EXPERIMENT;
            else if (dither == PhotoCodec.Dither.R39_EXPERIMENT) dither = PhotoCodec.Dither.FLOYD_STEINBERG;
        }
        if (source != null && (targetRotation() != previousRotation || currentR39 != previousR39)) {
            prepareImage();
        }
        updateEpdStatus();
        scheduleStatusPoll();
    }

    private int targetRotation() { return info == null ? 0 : info.rotation(); }

    private void send(int command, byte[] payload, String success) {
        if (!canSend()) return;
        submit("正在发送设置…", () -> {
            Protocol.read(link.exchange(command, payload), command == Protocol.NEXT_PHOTO ? 1 : 0);
            return refreshAfter(success);
        }, this::showRefresh);
    }

    private void saveDisplayOptions(boolean colorGray, boolean fastClock,
                                    boolean clockEnabled, boolean clockSeconds) {
        try {
            send(Protocol.SET_DISPLAY_EXPERIMENTS,
                    Protocol.displayExperiments(colorGray, fastClock, clockEnabled, clockSeconds),
                    "显示设置已保存");
        } catch (IllegalArgumentException error) {
            notice(error.getMessage(), true);
            render();
        }
    }

    private Refresh refreshAfter(String message) throws InterruptedException {
        try {
            return new Refresh(Protocol.info(link.exchangeOnce(Protocol.GET_INFO, infoRequest())), message);
        } catch (IOException error) {
            return new Refresh(null, message + "。请重新读取设备状态。");
        }
    }

    private void showRefresh(Refresh result) {
        if (result.info() != null || !link.isReady()) assignInfo(result.info());
        notice(result.message(), false);
    }

    private <T> void submit(String working, IoTask<T> action, Consumer<T> completed) {
        if (busy) return;
        busy = true;
        notice(working, false);
        render();
        deviceWorker.execute(() -> {
            try {
                T result = action.run();
                post(() -> {
                    busy = false;
                    uploading = false;
                    committing = false;
                    completed.accept(result);
                    render();
                });
            } catch (Exception error) {
                post(() -> {
                    busy = false;
                    boolean wasUploading = uploading;
                    uploading = false;
                    committing = false;
                    if (!link.isReady()) {
                        stopWifiPoll();
                        assignInfo(null);
                    }
                    String message = error instanceof SecurityException ? "系统蓝牙访问权限已关闭" : error.getMessage();
                    if (wasUploading && pending != null) message = (message == null ? "上传失败" : message)
                            + "。已保留照片，可再次继续上传。";
                    notice(message, true);
                    render();
                });
            }
        });
    }

    private void submitWifi() {
        if (!canSend() || wifiScanDeadline != 0) return;
        byte[] credentials;
        try {
            if (selectedWifi != null && selectedWifi.security() == Protocol.NETWORK_PASSWORD
                    && passwordDraft.isEmpty()) {
                throw new IllegalArgumentException("此网络需要 Wi-Fi 密码");
            }
            credentials = selectedWifi == null
                    ? Protocol.wifiCredentials(ssidDraft, passwordDraft)
                    : Protocol.wifiCredentials(selectedWifi.ssid(), passwordDraft);
        } catch (IllegalArgumentException error) {
            Toast.makeText(this, error.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        stopWifiPoll();
        hideKeyboard();
        submit("正在向墨屏发送 Wi-Fi 信息…", () -> {
            try {
                Protocol.read(link.exchange(Protocol.WIFI_SET_CREDENTIALS, credentials), 0);
            } finally {
                Arrays.fill(credentials, (byte) 0);
            }
            return link.address();
        }, address -> {
            passwordDraft = "";
            notice("Wi-Fi 配置已保存，等待设备连接", false);
            if (address != null && link.isReady()) {
                wifiDeadline = SystemClock.elapsedRealtime() + 45_000;
                scheduleStatusPoll();
            }
        });
    }

    private void scheduleStatusPoll() {
        main.removeCallbacks(statusTick);
        int interval = statusPollInterval();
        if (interval != 0) main.postDelayed(statusTick, interval);
    }

    private int statusPollInterval() {
        if (destroyed || !connected()) return 0;
        if (wifiDeadline != 0 || info.refreshBusy()) return 2_500;
        if (info.wifiConnected() && !info.clockSynced()) return 2_500;
        return info.wifiSaved() && !info.wifiConnected() ? 10_000 : 0;
    }

    private void pollStatus() {
        if (statusPollInterval() == 0) return;
        if (busy || statusPolling) {
            scheduleStatusPoll();
            return;
        }
        statusPolling = true;
        int generation = wifiGeneration;
        String address = link.address();
        deviceWorker.execute(() -> {
            Protocol.Info result;
            try {
                result = Protocol.info(link.exchangeOnce(Protocol.GET_INFO, infoRequest()));
            } catch (Exception ignored) {
                result = null;
            }
            Protocol.Info updated = result;
            post(() -> {
                statusPolling = false;
                if (!link.isReady() && info != null) {
                    stopWifiPoll();
                    assignInfo(null);
                    notice("蓝牙已断开，可重新连接后查看设备状态", true);
                    if (!busy) render();
                } else if (!busy && connected() && address.equals(link.address()) &&
                        generation == wifiGeneration) {
                    boolean networkStatusChanged = updated != null &&
                            (info.wifiConnected() != updated.wifiConnected() ||
                             info.clockSynced() != updated.clockSynced());
                    if (updated != null) assignInfo(updated);
                    if (wifiDeadline != 0 && updated != null && updated.wifiConnected()) {
                        stopWifiPoll();
                        notice("墨屏已连接 Wi-Fi", false);
                        networkStatusChanged = true;
                    } else if (wifiDeadline != 0 && SystemClock.elapsedRealtime() >= wifiDeadline) {
                        stopWifiPoll();
                        notice("设备尚未连接 Wi-Fi，会继续自动重试。", true);
                        networkStatusChanged = true;
                    }
                    if (networkStatusChanged) render();
                }
                scheduleStatusPoll();
            });
        });
    }

    private void stopWifiPoll() {
        wifiDeadline = 0;
        wifiGeneration++;
        scheduleStatusPoll();
    }

    private void startWifiScan() {
        if (!canSend() || wifiScanDeadline != 0) return;
        hideKeyboard();
        wifiNetworks = Collections.emptyList();
        wifiScanDeadline = SystemClock.elapsedRealtime() + 25_000;
        wifiScanMessage = "正在等待墨屏返回 Wi-Fi 列表…";
        render();
        pollWifiScan();
    }

    private void stopWifiScan() {
        resetWifiScan();
        wifiScanMessage = "";
        render();
    }

    private void resetWifiScan() {
        main.removeCallbacks(wifiScanTick);
        wifiScanDeadline = 0;
        wifiScanId = 0;
        wifiScanGeneration++;
    }

    private void pollWifiScan() {
        if (wifiScanDeadline == 0) return;
        if (!connected()) {
            finishWifiScan(null, "蓝牙已断开，重新连接后可扫描 Wi-Fi。");
            return;
        }
        if (SystemClock.elapsedRealtime() >= wifiScanDeadline) {
            finishWifiScan(null, "等待 Wi-Fi 扫描超时，可以重新扫描或手动填写。");
            return;
        }
        if (busy || statusPolling || wifiScanReading) {
            main.postDelayed(wifiScanTick, 700);
            return;
        }
        wifiScanReading = true;
        int generation = wifiScanGeneration;
        int id = wifiScanId;
        deviceWorker.execute(() -> {
            try {
                WifiScanUpdate update = readWifiScan(id);
                post(() -> {
                    wifiScanReading = false;
                    if (generation != wifiScanGeneration) return;
                    wifiScanId = update.id();
                    if (update.results() == null) {
                        main.postDelayed(wifiScanTick, 700);
                    } else {
                        boolean empty = update.results().isEmpty();
                        finishWifiScan(update.results(), empty
                                ? "墨屏未发现可见 Wi-Fi。隐藏网络可手动填写。" : "");
                        if (!empty && tab == 2 && !busy) chooseWifi();
                    }
                });
            } catch (Exception error) {
                post(() -> {
                    wifiScanReading = false;
                    if (generation != wifiScanGeneration) return;
                    if (error instanceof Protocol.DeviceError deviceError) {
                        if (deviceError.status == Protocol.BUSY) {
                            main.postDelayed(wifiScanTick, 950);
                            return;
                        }
                        if (deviceError.status == Protocol.NOT_SUPPORTED) {
                            finishWifiScan(null, "墨屏固件未实现设备端扫描。请刷入与 App 配套的新版固件后重连，或先手动填写 Wi-Fi。");
                            return;
                        }
                        if (deviceError.status == Protocol.STATE_ERROR) {
                            finishWifiScan(null, "设备的 Wi-Fi 模块当前无法扫描。可重启墨屏后重试，或手动填写 Wi-Fi。");
                            return;
                        }
                    }
                    finishWifiScan(null, "未取得扫描结果。可重新扫描或手动填写。");
                });
            }
        });
    }

    private WifiScanUpdate readWifiScan(int id) throws IOException, InterruptedException {
        if (id == 0) {
            int newId = Protocol.wifiScanId(link.exchangeOnce(Protocol.WIFI_SCAN_START, Protocol.EMPTY));
            return new WifiScanUpdate(newId, null);
        }
        Protocol.WifiScanPage page = readWifiScanPage(id, 0);
        if (page.state() == Protocol.SCAN_RUNNING) return new WifiScanUpdate(id, null);
        if (page.state() == Protocol.SCAN_FAILED) throw new IOException("设备未能完成 Wi-Fi 扫描");
        int total = page.total();
        List<Protocol.WifiNetwork> networks = new ArrayList<>(page.networks());
        while (networks.size() < total) {
            page = readWifiScanPage(id, networks.size());
            if (page.state() != Protocol.SCAN_READY || page.total() != total) {
                throw new IOException("设备上的 Wi-Fi 扫描结果已变化");
            }
            networks.addAll(page.networks());
        }
        return new WifiScanUpdate(id, networks);
    }

    private Protocol.WifiScanPage readWifiScanPage(int id, int offset)
            throws IOException, InterruptedException {
        return Protocol.wifiScanPage(link.exchangeOnce(Protocol.WIFI_SCAN_READ,
                Protocol.wifiScanRequest(id, offset)), offset);
    }

    private void finishWifiScan(List<Protocol.WifiNetwork> results, String message) {
        resetWifiScan();
        wifiNetworks = results == null ? Collections.emptyList() : results;
        wifiScanMessage = message;
        if (tab == 2) render();
    }

    private void chooseWifi() {
        List<Protocol.WifiNetwork> results = wifiNetworks;
        if (!connected() || results.isEmpty()) return;
        String[] labels = new String[results.size()];
        for (int i = 0; i < results.size(); i++) {
            Protocol.WifiNetwork network = results.get(i);
            String security = switch (network.security()) {
                case Protocol.NETWORK_OPEN -> "开放";
                case Protocol.NETWORK_PASSWORD -> "需密码";
                default -> "设备不支持此加密方式";
            };
            labels[i] = network.displayName() + " · " + security + " · " + network.rssi() + " dBm";
        }
        new AlertDialog.Builder(this).setTitle("墨屏扫描到的 Wi-Fi")
                .setItems(labels, (dialog, which) -> {
                    Protocol.WifiNetwork network = results.get(which);
                    if (network.security() == Protocol.NETWORK_UNSUPPORTED) {
                        Toast.makeText(this, "设备无法通过此页面连接该网络", Toast.LENGTH_LONG).show();
                        return;
                    }
                    String name = network.displayName();
                    if (!name.equals(ssidDraft) || network.security() == Protocol.NETWORK_OPEN ||
                            (selectedWifi != null && !Arrays.equals(selectedWifi.ssid(), network.ssid()))) {
                        passwordDraft = "";
                    }
                    ssidDraft = name;
                    selectedWifi = network;
                    wifiScanMessage = "";
                    render();
                })
                .setNegativeButton("关闭", null).show();
    }

    private void pickImage() {
        if (Build.VERSION.SDK_INT >= 33) {
            Intent picker = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*");
            try {
                startActivityForResult(picker, PICK_IMAGE);
                return;
            } catch (ActivityNotFoundException ignored) {
                // Device variants without Photo Picker use the system document provider.
            }
        }
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
                    .addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK_IMAGE);
        } catch (ActivityNotFoundException ignored) {
            notice("此设备没有可用的系统选图应用", true);
            render();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == ENABLE_BT) {
            if (result == RESULT_OK) enableOrScan();
            return;
        }
        if (request != PICK_IMAGE || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri next = data.getData();
        if (source != null && !source.equals(next)) {
            try {
                getContentResolver().releasePersistableUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // The provider may have offered only a temporary grant.
            }
        }
        try {
            getContentResolver().takePersistableUriPermission(next, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // A temporary grant can still be used while the app is active.
        }
        source = next;
        imageTurns = 0;
        updateImage();
    }

    private void updateImage() {
        notice("", false);
        prepareImage();
        render();
    }

    private void prepareImage() {
        if (source == null) return;
        if (imageTask != null) imageTask.cancel(false);
        int generation = ++imageVersion;
        Uri uri = source;
        int turns = imageTurns;
        int rotation = targetRotation();
        boolean fill = crop;
        PhotoCodec.Dither algorithm = dither == PhotoCodec.Dither.R39_EXPERIMENT &&
                (info == null || !info.experimentalColorGray())
                ? PhotoCodec.Dither.FLOYD_STEINBERG : dither;
        prepared = null;
        preview = null;
        preparing = true;
        imageTask = imageWorker.submit(() -> {
            try {
                PhotoCodec.Result generated = ImageEditor.render(getContentResolver(), uri,
                        turns, rotation, fill, algorithm);
                Bitmap image = ImageEditor.preview(generated.preview(), rotation);
                post(() -> {
                    if (generation != imageVersion) {
                        image.recycle();
                        return;
                    }
                    preparing = false;
                    prepared = generated;
                    preview = image;
                    render();
                });
            } catch (IOException | RuntimeException error) {
                post(() -> {
                    if (generation != imageVersion) return;
                    preparing = false;
                    notice("无法读取此照片，请重新选择图片", true);
                    render();
                });
            }
        });
    }


    private void confirmUpload() {
        if (!canSend()) return;
        PhotoTransfer.Job job = pending;
        if (job != null) {
            if (job.address().equals(link.address()) && job.rotation() == info.rotation()) startUpload(job);
            return;
        }
        if (prepared == null || selectedSlot < 0) return;
        PhotoTransfer.Job selected = PhotoTransfer.Job.create(link.address(), selectedSlot, prepared);
        confirm("上传到槽位 " + (selectedSlot + 1) + "？",
                "上传完成后会替换该槽位的照片，并将它设为当前相框。", "上传",
                () -> startUpload(selected));
    }

    private void startUpload(PhotoTransfer.Job job) {
        if (!canSend() || !job.address().equals(link.address())) return;
        uploading = true;
        committing = false;
        uploadOffset = 0;
        uploadBytes = job.image().length;
        cancelUpload.set(false);
        boolean newJob = pending == null;
        submit("正在上传到槽位 " + (job.slot() + 1) + "…", () -> {
            Protocol.Info current = readInfo();
            if (current.uploadActive() && !job.owns(current)) {
                post(() -> assignInfo(current));
                throw new IOException("设备已有另一项未完成的上传");
            }
            if (current.rotation() != job.rotation()) {
                post(() -> assignInfo(current));
                throw new IOException("屏幕方向已变化，请更新照片预览");
            }
            if (newJob) {
                pendingFile.save(job);
                post(() -> {
                    pending = job;
                    pendingPreview = null;
                });
            }
            boolean committed;
            link.fastTransfer(true);
            try {
                if (current.uploadActive() || !cancelUpload.get()) {
                    committed = PhotoTransfer.upload(link, job, cancelUpload::get, new PhotoTransfer.Progress() {
                        private long lastUpdate;

                        @Override public void update(int offset, boolean commit) {
                            long now = SystemClock.elapsedRealtime();
                            if (commit || lastUpdate == 0 || now - lastUpdate >= 130) {
                                lastUpdate = now;
                                post(() -> {
                                    uploadOffset = offset;
                                    if (commit) {
                                        committing = true;
                                        render();
                                    } else {
                                        updateProgress();
                                    }
                                });
                            }
                        }
                    });
                } else {
                    committed = false;
                }
            } finally {
                link.fastTransfer(false);
            }
            pendingFile.clear();
            String result = committed ? "照片已上传，槽位 " + (job.slot() + 1) + " 已选中"
                    : "已取消照片上传";
            return refreshAfter(result);
        }, result -> {
            pending = null;
            pendingPreview = null;
            showRefresh(result);
        });
    }

    private void updateProgress() {
        if (progressBar == null || progressLabel == null) return;
        progressBar.setProgress(uploadOffset);
        int percent = uploadOffset * 100 / uploadBytes;
        progressLabel.setText(committing ? "正在校验并保存照片…"
                : cancelUpload.get() ? "正在取消上传…" : "正在传输图片  " + percent + "%");
    }

    private void confirmDiscard() {
        PhotoTransfer.Job job = pending;
        if (job == null || busy) return;
        boolean sameDevice = connected() && job.address().equals(link.address());
        String message = sameDevice ? "手机将删除这张待上传照片，并结束设备上对应的传输。"
                : "手机将删除待上传照片。设备上的临时进度可在连接后清除。";
        confirm("放弃待上传照片？", message, "放弃", () -> {
            if (pending != job || busy) return;
            submit("正在清除暂存照片…", () -> {
                if (sameDevice && job.address().equals(link.address()) && job.owns(readInfo())) {
                    Protocol.read(link.exchange(Protocol.PHOTO_ABORT, Protocol.EMPTY), 0);
                }
                pendingFile.clear();
                return sameDevice ? refreshAfter("待上传照片已清除")
                        : new Refresh(null, "手机上的待上传照片已清除");
            }, result -> {
                pending = null;
                pendingPreview = null;
                showRefresh(result);
            });
        });
    }

    private void confirmClearRemote() {
        Protocol.Info displayed = info;
        if (!canSend() || !displayed.uploadActive()) return;
        confirm("结束设备上的上传？", "槽位 " + (displayed.uploadSlot() + 1)
                + " 的临时传输数据会被清除。", "清除", () -> {
            if (!canSend()) return;
            submit("正在结束设备上传…", () -> {
                Protocol.Info current = readInfo();
                if (current.uploadActive()) {
                    if (current.uploadId() != displayed.uploadId() || current.uploadSlot() != displayed.uploadSlot()) {
                        post(() -> assignInfo(current));
                        throw new IOException("设备上传状态已变化，请查看后重试");
                    }
                    Protocol.read(link.exchange(Protocol.PHOTO_ABORT, Protocol.EMPTY), 0);
                }
                return refreshAfter("设备临时上传已清除");
            }, this::showRefresh);
        });
    }
}
