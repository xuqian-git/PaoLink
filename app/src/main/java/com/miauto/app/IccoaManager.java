package com.miauto.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.Surface;

import com.share.connect.WifiOwnerConfig;
import com.ucar.vehiclesdk.ICarConnectListener;
import com.ucar.vehiclesdk.ICarInitCallback;
import com.ucar.vehiclesdk.IPhoneDataListener;
import com.ucar.vehiclesdk.UCarAdapter;
import com.ucar.vehiclesdk.UCarCommon;
import com.ucar.vehiclesdk.UCarConfig;

import java.util.List;
import java.util.Random;

/**
 * MiAuto 车机端 ICCOA CarLink（小米 CarWith）SDK 生命周期管理器。
 *
 * <p>本类只管 SDK：初始化 / 广播 / 投屏 Surface / 回调转发。UI 与 BYD 输出通过
 * {@link Listener} 解耦（由 Activity 或 {@code IccoaNavigationBridge} 实现）。
 *
 * <p><b>★ init-once 状态机</b>：{@link UCarAdapter#init} 在 SDK 内部是「进程一次性」
 * （{@code sIsServiceInitialized} 守门）。重启只 {@code startAdvertise()}，绝不重复 init，
 * 否则 BLE 广播状态残留，手机扫不到、{@code onPinCode} 不再触发。
 * {@link #stop()} 断开但保留初始化标志。
 */
public class IccoaManager {

    private static final String TAG = "MiAuto/ICCOA";

    /** 事件回调。由 UI / 导航桥接实现。 */
    public interface Listener {
        void onLog(String msg);
        /** 已连接状态变化：0 断开 / 1 连接中 / 2 已连接 / 3 已建立 */
        void onConnectionState(int state);
        void onPinCode(String pinCode, String carDeviceName);
        void onCastStarted();
        /** 手机导航信息（POC-2 / BYD 仪表与 HUD 的数据源）。 */
        void onNavigation(UCarCommon.NavigationInfo info);
        /** 手机正在放的歌（歌名、歌手、封面、进度、播放状态），给跑跑桌面的音乐卡和方向盘按键用。 */
        void onMusic(UCarCommon.MusicInfo info);
        /** 手机音乐的声音焦点被别的 App 永久拿走（比如容器里开始放汽水音乐）：SDK 已停了声音，但手机还在放。 */
        void onMusicFocusLost();
    }

    private final Context appCtx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private UCarAdapter adapter = null;
    private Surface surface = null;

    /** {@link #tryStartCast()} 的重试预算（×500ms = 最长 10 秒）。 */
    private static final int CAST_RETRY_MAX = 20;
    private int castRetry = 0;

    // UCarConnectState 的状态码（编译用的 SDK 存根里不是编译期常量，switch 用不了）。
    private static final int STATE_DISCONNECT = 1;
    private static final int STATE_CONNECTED = 2;
    private static final int STATE_CONNECT_FAILED = 3;
    private static final int STATE_CAST_CONNECTED = 4;
    private static final int STATE_CAST_DISCONNECTED = 5;

    // ---- 状态机 ----
    private volatile boolean sdkInitialized = false;
    private volatile boolean sdkReady = false;
    private volatile boolean castStarted = false;
    /** 收到「投屏通道已连」（状态 4）后才为 true，会话结束清掉。 */
    private volatile boolean castChannelReady = false;
    private volatile String lastPinCode = null;
    /** 当前连着的手机（SDK 回调里的设备号），回到投屏时要用。 */
    private volatile String connectedDeviceId = null;

    /** 会话结束后重新广播的延时：留出 SDK 内部收尾时间，避免与断连流程竞争。 */
    private static final long RE_ADVERTISE_DELAY_MS = 1200L;

    /**
     * 配对码自动刷新周期。
     *
     * <p>车机一直在广播并不足以把手机叫回来：BLE 广播帧内容不变时，手机端 CarWith 不会重新
     * 弹出配对界面。用户一旦关掉那个弹窗，之后就必须手动去 CarWith 里找车机才能重连。
     * 荣耀车联 / HiCar 的车机端做法是周期性重播，本常量即那个周期。
     */
    private static final long AUTO_REFRESH_INTERVAL_MS = 30_000L;
    /** 手机蓝牙连上来看过车机后，这么久内不自动换码。 */
    private static final long PROBE_HOLD_MS = 60_000L;

    /** 会话是否正在进行（手机连接中或已连接）。由连接回调维护，看门狗据此避让。 */
    private volatile boolean sessionActive = false;

    /**
     * 会话结束后的重新广播。
     *
     * <p>车机端必须一直可被发现：手机断开后若不再广播，用户就得手动重启 App 才能重连。
     * 重新广播时会清掉旧配对码，手机因此走一次全新配对并下发【新的】配对码 —— 这就是
     * 「断开后自动刷新链接码」。
     */
    private final Runnable reAdvertiseRunnable = () -> {
        if (sdkReady && adapter != null) {
            log("会话结束 → 重新广播（等待手机再次连接，届时下发新的配对码）");
            reAdvertise();
        }
    };

    private void scheduleReAdvertise() {
        main.removeCallbacks(reAdvertiseRunnable);
        main.postDelayed(reAdvertiseRunnable, RE_ADVERTISE_DELAY_MS);
    }

    /**
     * 配对码看门狗：每隔 {@link #AUTO_REFRESH_INTERVAL_MS} 检查一次，仍未连上就重播一次。
     *
     * <p>这是「刷新出来的新码没人来连，之后就再也不刷新」的解法 —— 那种情况下手机端弹窗
     * 已经关掉，车机只能靠重播把它重新叫出来，否则用户点开 CarWith 也发现不了车机。
     *
     * <p>避让规则：手机正在连接或已连上（{@link #sessionActive}）、或画面已经投出去
     * （{@code castStarted}）时一律跳过，绝不打断进行中的会话。新码下发时计时会重置，
     * 保证用户拿到完整的 30 秒去输入。
     */
    private final Runnable autoRefreshRunnable = () -> {
        if (!sdkReady || adapter == null) return;
        if (sessionActive || castStarted) {
            log("自动刷新：会话进行中，跳过本轮");
            scheduleAutoRefresh();
            return;
        }
        // 有手机刚连上来看过车机（OPPO 先读信息、再让用户在手机上确认）：这时换码会让手机拿到的信息过期，先不换。
        if (com.paopao.paolink.core.BleProbe.probedWithin(PROBE_HOLD_MS)) {
            log("自动刷新：手机 " + (PROBE_HOLD_MS / 1000) + " 秒内连上来看过，先不换码");
            scheduleAutoRefresh();
            return;
        }
        log("★ 自动刷新：超过 " + (AUTO_REFRESH_INTERVAL_MS / 1000) + " 秒未连接 → 重播以重新触发手机弹窗");
        reAdvertise();
        scheduleAutoRefresh();
    };

    private void scheduleAutoRefresh() {
        main.removeCallbacks(autoRefreshRunnable);
        main.postDelayed(autoRefreshRunnable, AUTO_REFRESH_INTERVAL_MS);
    }

    private void cancelAutoRefresh() {
        main.removeCallbacks(autoRefreshRunnable);
    }

    // ---- 屏幕尺寸 ----
    private int screenW = 1920, screenH = 720, videoW = 1920, videoH = 720;

    public IccoaManager(Context ctx, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public void setScreenSize(int w, int h) {
        int[] panel = resolvePanelSize();
        screenW = panel[0];
        screenH = panel[1];
        videoW = panel[0];
        videoH = panel[1];
        log("setScreenSize: 使用面板可用区域 " + panel[0] + "x" + panel[1]
                + "（调用方传入 " + w + "x" + h + "）");
        if (adapter != null) {
            try {
                setField(adapter, "mVideoDisplayWidth", panel[0]);
                setField(adapter, "mVideoDisplayHeight", panel[1]);
            } catch (Throwable t) {
                log("更新投屏尺寸失败: " + t);
            }
        }
    }

    /**
     * 读取车机面板的可用区域（不含系统栏/底部 dock），并归一化为“长边 x 短边”。
     * 用 getMetrics 而不是 getRealMetrics：多屏/分屏或带底部 dock 的车机上，
     * 这样拿到的就是实际能显示的区域，不会把画面画到 system bar 下面。
     */
    private int[] resolvePanelSize() {
        try {
            android.view.WindowManager wm =
                    (android.view.WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                wm.getDefaultDisplay().getMetrics(dm);
                int w = Math.max(1, dm.widthPixels);
                int h = Math.max(1, dm.heightPixels);
                return new int[]{Math.max(w, h), Math.min(w, h)};
            }
        } catch (Throwable t) {
            log("读取面板尺寸失败: " + t);
        }
        android.util.DisplayMetrics dm = appCtx.getResources().getDisplayMetrics();
        int w = Math.max(1, dm.widthPixels);
        int h = Math.max(1, dm.heightPixels);
        return new int[]{Math.max(w, h), Math.min(w, h)};
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, int value) throws ReflectiveOperationException {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.setInt(target, value);
    }

    /** 帧率，SDK 只认 15..60；init 时写进配置，进程内只生效一次。 */
    private int fps = 60;

    public void setFps(int value) {
        fps = value;
    }

    /**
     * 车机触摸转给手机。动作码、手指编号原样交给 SDK（SDK 自带的 UCarSurfaceView 也是这么做的），
     * 坐标换算到投屏尺寸：SDK 再按「投屏尺寸 → 手机画面尺寸」映射一次。
     */
    /**
     * 失去焦点后 SDK 只丢声音、不会自己再要焦点；用户要接着听手机的歌时调一次，下一段声音到来时 SDK 重新申请。
     */
    public void allowMusicFocus() {
        if (adapter == null) return;
        try { adapter.allowGainAudioFocus(); } catch (Throwable t) { log("allowGainAudioFocus 异常: " + t); }
    }

    /** 媒体键（播放/暂停/上一首/下一首）发给手机：和原车 Carlink 一样先按下再抬起。 */
    public void sendMediaKey(UCarCommon.KeyCodeType code) {
        if (adapter == null || !sessionActive) return;
        try {
            adapter.sendKeyEvent(UCarCommon.KeyEventActionType.KEY_EVENT_ACTION_DOWN, code, 0);
            adapter.sendKeyEvent(UCarCommon.KeyEventActionType.KEY_EVENT_ACTION_UP, code, 0);
        } catch (Throwable t) {
            log("sendKeyEvent 异常: " + t);
        }
    }

    public boolean sendTouch(android.view.MotionEvent event, int viewWidth, int viewHeight) {
        UCarAdapter a = adapter;
        if (a == null || !castStarted || viewWidth <= 0 || viewHeight <= 0) return false;
        int count = event.getPointerCount();
        int[] ids = new int[count];
        int[] xs = new int[count];
        int[] ys = new int[count];
        for (int i = 0; i < count; i++) {
            ids[i] = event.getPointerId(i);
            xs[i] = Math.max(0, Math.min(videoW - 1, Math.round(event.getX(i) * videoW / viewWidth)));
            ys[i] = Math.max(0, Math.min(videoH - 1, Math.round(event.getY(i) * videoH / viewHeight)));
        }
        try {
            return a.sendTouchEvent(event.getAction(), count, ids, xs, ys);
        } catch (Throwable t) {
            log("sendTouchEvent 异常: " + t);
            return false;
        }
    }

    public boolean isCasting() {
        return castStarted;
    }

    public String getLastPinCode() { return lastPinCode; }

    /**
     * Surface 被销毁（分区改尺寸、换分辨率时 SurfaceView 会重建）。解码器跟着旧 Surface 一起失效，
     * 这里先停投；新 Surface 到了由 {@link #setSurface} 重新起投，SDK 发现解码器出错会自己重建。
     */
    public void clearSurface() {
        surface = null;
        if (castStarted && adapter != null) {
            try { adapter.pauseCast(); } catch (Throwable t) { log("pauseCast(Surface 销毁) 异常: " + t); }
        }
        castStarted = false;
    }

    /** Surface 就绪 / 变化（Activity 的 surfaceChanged 回调里调用）。 */
    public void setSurface(Surface s) {
        this.surface = s;
        castRetry = 0;          // 新 Surface 到位，重试预算重置
        tryStartCast();
    }

    // ==================================================================
    // 主入口
    // ==================================================================

    /** 启动（或重启）投屏链路。权限由调用方（Activity）负责。 */
    public void start() {
        log("=== 启动（ICCOA CarWith）===");
        if (sdkInitialized && adapter != null) {
            log("重启：SDK 已初始化，仅重新广播");
            reAdvertise();
            return;
        }
        UCarConfig config;
        try {
            config = buildConfig();
        } catch (Throwable t) {
            log("✗ 配置构造失败: " + t);
            return;
        }
        try {
            adapter = UCarAdapter.getInstance();
            adapter.registerCarConnectListener(connectListener);
            adapter.registerPhoneDataListener(phoneDataListener);
        } catch (Throwable t) {
            log("✗ getInstance/register 异常: " + t);
            return;
        }
        initSdk(config);
    }

    private void initSdk(UCarConfig config) {
        boolean posted = adapter.init(appCtx, config, new ICarInitCallback() {
            @Override
            public void onInitSuccess() {
                log("★ onInitSuccess()");
                sdkReady = true;
                sdkInitialized = true;   // ★ init-once 守门
                main.post(() -> safe("doAdvertise", IccoaManager.this::doAdvertise));
                main.post(IccoaManager.this::scheduleAutoRefresh);   // ★ 启动配对码看门狗
            }

            @Override
            public void onInitFailed(int errCode) {
                log("✗ onInitFailed(" + errCode + ")"
                        + (errCode == 10001 ? " ← HandlerThread 启动失败" : ""));
            }
        });
        if (!posted) log("✗ init() 返回 false —— 任务未提交");
    }

    /**
     * 重播：先停旧广播，再启新广播。
     *
     * <p><b>必须先 {@code stopAdvertise()}</b> —— 对一条已经在广播中的链路重复调用
     * {@code startAdvertise()} 会被 SDK 直接忽略，广播帧内容不变，手机端因此不会重新发现
     * 车机、也就不会重新弹窗。只有「停-启」才是一次真正的重播。
     */
    private void reAdvertise() {
        if (adapter == null) return;
        try {
            adapter.registerCarConnectListener(connectListener);
            adapter.registerPhoneDataListener(phoneDataListener);
        } catch (Throwable t) {
            log("reAdvertise 重新注册异常: " + t);
        }
        try { adapter.stopAdvertise(); } catch (Throwable t) { log("stopAdvertise(重播前) 异常: " + t); }
        sdkReady = true;
        castStarted = false;
        castChannelReady = false;
        castRetry = 0;
        lastPinCode = null;
        doAdvertise();
    }

    /**
     * 用户主动「刷新配对码」：立刻重播一次，不必等看门狗的 30 秒周期。
     *
     * <p>与自动刷新走同一条路径，重播后看门狗重新计时。
     */
    public void refreshPairing() {
        log("=== 手动刷新配对码 ===");
        if (!sdkReady || adapter == null) {
            log("刷新失败：SDK 尚未就绪");
            return;
        }
        reAdvertise();
        scheduleAutoRefresh();
    }

    public void stop() {
        log("=== 停止 ===");
        if (adapter != null) {
            try { adapter.pauseCast(); } catch (Throwable t) { log("pauseCast 异常: " + t); }
            try { adapter.disconnect(); } catch (Throwable t) { log("disconnect 异常: " + t); }
            try { adapter.stopAdvertise(); } catch (Throwable t) { log("stopAdvertise 异常: " + t); }
            try {
                adapter.unregisterCarConnectListener(connectListener);
                adapter.unregisterPhoneDataListener(phoneDataListener);
            } catch (Throwable ignored) { }
        }
        main.removeCallbacks(reAdvertiseRunnable);
        cancelAutoRefresh();
        sessionActive = false;
        castStarted = false;
        castChannelReady = false;
        sdkReady = false;
        lastPinCode = null;
        // 保留 sdkInitialized —— init() 进程一次性，重启只走 reAdvertise()。
    }

    /**
     * 仅断开当前会话（用户主动点「断开」），保持广播 —— 手机可立即重新连接。
     *
     * <p>与 {@link #stop()} 的区别：{@code stop()} 会停掉广播（相当于彻底关机位），
     * 本方法只拆会话，车机仍可被发现。
     */
    /**
     * 手机上点了「返回车机」（状态 6）之后，用户在车机上点「回到手机投屏」：让手机接着投屏。
     * 原车 Carlink 也是这样回来的：resumeApp(设备, 普通投屏) 再允许拿声音焦点。
     */
    public void resumeCast() {
        String device = connectedDeviceId;
        log("=== 回到手机投屏 device=" + device + " ===");
        if (adapter == null || device == null) return;
        try {
            boolean ok = adapter.resumeApp(device, 0);
            log((ok ? "✓ " : "✗ ") + "resumeApp() = " + ok);
            adapter.allowGainAudioFocus();
        } catch (Throwable t) {
            log("resumeApp 异常: " + t);
        }
    }

    public void disconnectSession() {
        log("=== 断开当前会话（保持广播）===");
        if (adapter != null) {
            try { adapter.pauseCast(); } catch (Throwable t) { log("pauseCast 异常: " + t); }
            try { adapter.disconnect(); } catch (Throwable t) { log("disconnect 异常: " + t); }
        }
        sessionActive = false;
        castStarted = false;
        castChannelReady = false;
        lastPinCode = null;
        scheduleReAdvertise();
        scheduleAutoRefresh();
    }

    // ==================================================================
    // 广播 / 投屏
    // ==================================================================

    private void doAdvertise() {
        if (adapter == null) return;
        boolean ok = adapter.startAdvertise();
        log((ok ? "✓ " : "✗ ") + "startAdvertise() = " + ok);
    }

    /**
     * 尝试起投。
     *
     * <p>重试有上限：停车待机页没有 Surface，无上限重试会变成一个永不停止的 500ms 定时器
     * （待机页常驻，等于白耗电）。Surface 稍后就绪的常见情形由 {@link #setSurface} 兜底，
     * 这里的十秒预算只用于「Surface 已设但尚未 valid」的短暂窗口。
     */
    private void tryStartCast() {
        // 投屏通道起来前不能交 Surface：SDK 那时不知道视频格式，会留下一个没有解码器的播放器，
        // 之后整场会话都复用它，结果首次连接黑屏（断开重连才好）。
        if (!sdkReady || !castChannelReady || castStarted || adapter == null) return;
        Surface s = surface;
        if (s == null || !s.isValid()) {
            if (castRetry < CAST_RETRY_MAX) {
                castRetry++;
                main.postDelayed(this::tryStartCast, 500);
            }
            return;
        }
        castRetry = 0;
        boolean ok = adapter.startCast(s, videoW, videoH);
        castStarted = ok;
        log((ok ? "✓ " : "✗ ") + "startCast(" + videoW + "x" + videoH + ") = " + ok);
        if (ok) {
            main.post(listener::onCastStarted);
        }
    }

    // ==================================================================
    // SDK 回调
    // ==================================================================

    private final ICarConnectListener connectListener = new ICarConnectListener() {
        @Override
        public void onPinCode(String pinCode, String carDeviceName) {
            lastPinCode = pinCode;
            log("★ onPinCode pinCode=" + pinCode + " carDeviceName=" + carDeviceName);
            // 新码下发 → 看门狗重新计时，保证用户拿到完整的有效期去确认，不会刚出码就被重播顶掉。
            scheduleAutoRefresh();
            main.post(() -> listener.onPinCode(pinCode, carDeviceName));
        }

        @Override
        public void onConnectStateChanged(String deviceID, int state, int parameter) {
            // SDK 回调是 (设备, 状态, 附加参数)，不是 (旧状态, 新状态)：
            // 1 断开 / 2 已连接 / 3 连接失败(参数为错误码) / 4 投屏通道已连 / 5 投屏通道断开 / 6 手机回桌面 / 7 回前台。
            log("onConnectStateChanged " + stateName(state) + " parameter=" + parameter);
            switch (state) {
                case STATE_CAST_DISCONNECTED:
                case STATE_DISCONNECT:
                case STATE_CONNECT_FAILED:
                    // 会话结束：清掉过期配对码，延时重新广播，手机端会重新发现车机并走一次全新配对。
                    sessionActive = false;
                    lastPinCode = null;
                    connectedDeviceId = null;
                    castStarted = false;
                    castChannelReady = false;
                    scheduleReAdvertise();
                    scheduleAutoRefresh();
                    break;
                case STATE_CONNECTED:
                    // 已连上：撤销待执行的重新广播，免得刚连上就被打断。
                    sessionActive = true;
                    connectedDeviceId = deviceID;
                    main.removeCallbacks(reAdvertiseRunnable);
                    break;
                case STATE_CAST_CONNECTED:
                    // 投屏通道起来、视频格式已知，这时交 Surface 才建得出解码器；广播时那次 startCast 必然失败。
                    sessionActive = true;
                    connectedDeviceId = deviceID;
                    main.removeCallbacks(reAdvertiseRunnable);
                    main.post(() -> {
                        castChannelReady = true;
                        castStarted = false;
                        castRetry = 0;
                        tryStartCast();
                    });
                    break;
                default:
                    break;
            }
            final int st = state;
            main.post(() -> listener.onConnectionState(st));
        }

        @Override
        public void onConnectingProgress(String phoneId, int progress) {
            log("onConnectingProgress " + progress);
        }

        @Override
        public void onReconfigureWifiInfo(WifiOwnerConfig config) {
            log("onReconfigureWifiInfo ssid=" + (config == null ? "?" : config.getSsid()));
        }

        @Override
        public void onRethinkBluetoothConnect(boolean rethink) {
            log("onRethinkBluetoothConnect=" + rethink);
        }

        @Override
        public UCarCommon.WorkMode onSelectWorkMode(String deviceID, UCarCommon.WorkMode supported) {
            UCarCommon.WorkMode chosen;
            if (supported == null) {
                chosen = UCarCommon.WorkMode.NONE;
            } else if (supported.isSupportAppWindowCast()) {
                chosen = UCarCommon.WorkMode.APP_WINDOW_CAST;
            } else if (supported.isSupportAppFullScreenCast()) {
                chosen = UCarCommon.WorkMode.APP_FULLSCREEN_CAST;
            } else if (supported.isSupportNormalCast()) {
                chosen = UCarCommon.WorkMode.NORMAL_CAST;
            } else if (supported.isSupportDataTransfer()) {
                chosen = UCarCommon.WorkMode.DATA_TRANSFER;
            } else {
                chosen = UCarCommon.WorkMode.NONE;
            }
            log("onSelectWorkMode → " + chosen);
            return chosen;
        }
    };

    private final IPhoneDataListener phoneDataListener = new IPhoneDataListener() {
        @Override
        public void onNavigationInfoReceived(String phoneId, UCarCommon.NavigationInfo info) {
            listener.onNavigation(info);
        }

        @Override
        public void onMusicInfoReceived(String phoneId, UCarCommon.MusicInfo info) {
            main.post(() -> listener.onMusic(info));
        }
        @Override public void onCallInfoReceived(String phoneId, UCarCommon.CallInfo info) { }
        @Override public void onPhoneStateInfoReceived(String phoneId, UCarCommon.PhoneStateInfo info) { }
        @Override public void onPOIReceived(String phoneId, UCarCommon.POIAddress poi) { }
        @Override
        public void onAudioFocusChanged(UCarCommon.AudioType type, int focus) {
            if (type == UCarCommon.AudioType.STREAM_CAST_MUSIC && focus == android.media.AudioManager.AUDIOFOCUS_LOSS) {
                log("手机音乐失去声音焦点");
                main.post(listener::onMusicFocusLost);
            }
        }

        @Override
        @SuppressWarnings("rawtypes")
        public void onAppListStateChanged(String phoneId, List list, UCarCommon.AppListState state) { }

        @Override
        public void onAppStateChanged(String phoneId, int state, boolean flag,
                                      int a, int b, UCarCommon.AppState appState) { }

        @Override
        public UCarCommon.AudioAttributes getAudioAttributesByType(UCarCommon.AudioType type) {
            return buildAudioAttributes(type);
        }
    };

    // ==================================================================
    // 配置构造（SDK 硬校验，越界即抛）
    // ==================================================================


    /**
     * C16 风格的按类型音频属性：导航(TTS)单独走 USAGE_ASSISTANCE_NAVIGATION_GUIDANCE，
     * 音乐保持 USAGE_MEDIA，来电/铃声/通知/系统各自分流。
     * 返回 null 时 SDK 会退回“一律媒体”，导航只能混在媒体里。
     */
    private static UCarCommon.AudioAttributes buildAudioAttributes(UCarCommon.AudioType type) {
        int usage;
        int contentType;
        int focusGain;
        int streamType;

        if (type == UCarCommon.AudioType.STREAM_TTS) {
            usage = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE;
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH;
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
            streamType = AudioManager.STREAM_NOTIFICATION;
        } else if (type == UCarCommon.AudioType.STREAM_AI_ASSISTANT) {
            usage = AudioAttributes.USAGE_ASSISTANT;
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH;
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT;
            streamType = AudioManager.STREAM_ACCESSIBILITY;
        } else if (type == UCarCommon.AudioType.STREAM_IP_CALL
                || type == UCarCommon.AudioType.STREAM_MODEM_CALL) {
            usage = AudioAttributes.USAGE_VOICE_COMMUNICATION;
            contentType = AudioAttributes.CONTENT_TYPE_SPEECH;
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE;
            streamType = AudioManager.STREAM_VOICE_CALL;
        } else if (type == UCarCommon.AudioType.STREAM_RING) {
            usage = AudioAttributes.USAGE_ALARM;
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION;
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT;
            streamType = AudioManager.STREAM_RING;
        } else if (type == UCarCommon.AudioType.STREAM_NOTIFICATION) {
            usage = AudioAttributes.USAGE_NOTIFICATION;
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION;
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
            streamType = AudioManager.STREAM_NOTIFICATION;
        } else if (type == UCarCommon.AudioType.STREAM_SYSTEM) {
            usage = AudioAttributes.USAGE_NOTIFICATION_EVENT;
            contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION;
            focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
            streamType = AudioManager.STREAM_SYSTEM;
        } else {
            usage = AudioAttributes.USAGE_MEDIA;
            contentType = AudioAttributes.CONTENT_TYPE_MUSIC;
            focusGain = AudioManager.AUDIOFOCUS_GAIN;
            streamType = AudioManager.STREAM_MUSIC;
        }

        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .build();
        // 编译期只能看到 stubs 里的无参构造，真正的 SDK dex 里是 (AudioAttributes,int,int)，
        // 所以运行时用反射构造；失败则退回 SDK 默认属性（媒体）。
        try {
            Class<?> cls = Class.forName("com.ucar.vehiclesdk.UCarCommon$AudioAttributes");
            java.lang.reflect.Constructor<?> ctor =
                    cls.getConstructor(AudioAttributes.class, int.class, int.class);
            return (UCarCommon.AudioAttributes) ctor.newInstance(aa, focusGain, streamType);
        } catch (Throwable t) {
            Log.w(TAG, "构造 UCar AudioAttributes 失败，退回 SDK 默认值: " + t);
            try {
                Class<?> cls = Class.forName("com.ucar.vehiclesdk.UCarCommon$AudioAttributes");
                return (UCarCommon.AudioAttributes) cls.getConstructor().newInstance();
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private UCarConfig buildConfig() {
        byte[] carId = generateCarId();
        if (carId == null || carId.length != 6) {
            carId = new byte[6];
            new Random().nextBytes(carId);
            log("! carId 长度异常，强制随机 6 字节");
        }
        android.util.DisplayMetrics dm = appCtx.getResources().getDisplayMetrics();
        int densityDpi = dm.densityDpi;
        int dpi = clamp(320, 120, 640);
        int realDpi = clamp(densityDpi, 120, 640);
        int fps = clamp(this.fps, 15, 60);
        int[] panel = resolvePanelSize();
        int sw = Math.max(1, panel[0]), sh = Math.max(1, panel[1]);
        int vw = sw, vh = sh;
        log("投屏配置: screen=" + sw + "x" + sh + " video=" + vw + "x" + vh
                + " dpi=" + dpi + " realDpi=" + realDpi);

        UCarCommon.WorkMode workMode = new UCarCommon.WorkMode.Builder()
                .setSupportNormalCast(true)
                .setSupportAppFullScreenCast(false)
                .setSupportAppWindowCast(false)
                .build();

        return new UCarConfig.Builder()
                .setCarBrMac(carId)                  // 必须恰好 6 字节
                .setDpi(dpi)                         // 120..640
                .setRealDpi(realDpi)                 // 120..640
                .setFps(fps)                         // 15..60
                .setScreenWidth(sw)
                .setScreenHeight(sh)
                .setVideoDisplayWidth(vw)
                .setVideoDisplayHeight(vh)
                .setSupportP2P(true)
                // 车机开热点要系统权限，跑跑是普通应用开不了；只报 P2P，手机就改用 Wi-Fi 直连。
                .setSupportSoftAP(false)
                .setSupportCamera(false)
                .setSupportHevc(false)
                .setSupportMic(true)
                .setUseCustomAudioRecord(false)
                .setSupportStereoRecord(false)
                .setSupportLowLatencyDecodingMode(false)
                .setSupportPOINav(false)
                .setCcdFilePath("ccd.data")
                .setSupportedWorkModes(workMode)
                .build();
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private byte[] generateCarId() {
        SharedPreferences prefs = appCtx.getSharedPreferences("car_id_prefs", Context.MODE_PRIVATE);
        String saved = prefs.getString("car_id_key", "");
        if (saved != null && !saved.isEmpty()) {
            try {
                byte[] cached = Base64.decode(saved, Base64.NO_WRAP);
                if (cached != null && cached.length == 6) return cached;
                log("carId 缓存长度≠6，作废重生成");
            } catch (Throwable t) {
                log("carId 缓存解码失败: " + t);
            }
        }
        byte[] raw = getBluetoothMac();
        if (raw == null || raw.length != 6) {
            raw = new byte[6];
            new Random().nextBytes(raw);
        }
        prefs.edit().putString("car_id_key", Base64.encodeToString(raw, Base64.NO_WRAP)).apply();
        return raw;
    }

    @android.annotation.SuppressLint("MissingPermission")
    private byte[] getBluetoothMac() {
        byte[] macBytes = new byte[6];
        try {
            android.bluetooth.BluetoothManager bm =
                    (android.bluetooth.BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
            android.bluetooth.BluetoothAdapter a = (bm == null) ? null : bm.getAdapter();
            String mac = (a == null) ? null : a.getAddress();
            if (mac != null) {
                String[] seg = mac.split(":");
                if (seg.length == 6) {
                    for (int i = 0; i < 6; i++) macBytes[i] = (byte) Integer.parseInt(seg[i], 16);
                    return macBytes;
                }
            }
        } catch (Throwable t) {
            log("读蓝牙 MAC 被拒（缺 BLUETOOTH_CONNECT？）: " + t);
        }
        new Random().nextBytes(macBytes);
        return macBytes;
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        try { listener.onLog(msg); } catch (Throwable ignored) { }
    }

    private void safe(String where, Runnable r) {
        try { r.run(); } catch (Throwable t) { log("!!! " + where + " 异常: " + t); }
    }

    private static String stateName(int s) {
        switch (s) {
            case 1: return "DISCONNECT";
            case 2: return "CONNECTED";
            case 3: return "CONNECT_FAILED";
            case 4: return "CAST_CONNECTED";
            case 5: return "CAST_DISCONNECTED";
            case 6: return "GO_TO_HOME";
            case 7: return "BACK_TO_FOREGROUND";
            default: return "STATE_" + s;
        }
    }
}
