package com.lineblock.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 悬浮窗服务 —— 本应用的核心
 *
 * 职责：
 *   1. 以前台服务方式运行（保证切到后台后悬浮窗不被系统回收）
 *   2. 添加 TYPE_APPLICATION_OVERLAY 类型的悬浮窗（一条横线）
 *   3. 悬浮窗 View 背景完全透明（调试模式下显示灰色横线）
 *   4. 拦截悬浮窗区域内的所有触摸事件
 *   5. 识别长按 1 秒 → 进入拖动模式
 *   6. 识别单击 → 弹出控制菜单
 *   7. 响应 Activity 端发来的更新指令（厚度/透明度/锁定/边框）
 *
 * 【为什么菜单不用 PopupWindow】
 *   PopupWindow.showAtLocation() 需要一个"带 Activity token 的锚点 View"。
 *   本服务的锚点是通过 WindowManager.addView() 加上去的 overlay 窗口，
 *   拿不到 Activity token，弹窗窗口也拿不到输入焦点，表现就是"点了没反应"。
 *   因此菜单改为一个独立的 overlay 窗口（和横线同级、层级更高），稳定可靠。
 */
public class FloatWindowService extends Service {

    private static final String TAG = "FloatWindowService";

    /* ============== Intent action & extras ============== */
    public static final String ACTION_UPDATE   = "com.lineblock.app.action.UPDATE";
    public static final String EXTRA_TYPE      = "type";
    public static final String EXTRA_VALUE     = "value";

    public static final String TYPE_THICKNESS  = "thickness";
    public static final String TYPE_ALPHA      = "alpha";
    public static final String TYPE_LOCKED     = "locked";
    public static final String TYPE_BORDER     = "border";

    /* ============== 通知相关 ============== */
    private static final String CHANNEL_ID  = "line_block_channel";
    private static final int    NOTIF_ID    = 1;

    /* ============== 触摸相关常量 ============== */
    private static final long LONG_PRESS_MS = 1000L;        // 长按 1 秒进入拖动
    private static final int  SLOP          = 20;            // 移动超过 20px 视为滑动（非长按）
    private static final int  VIBRATE_MS    = 50;            // 长按反馈震动时长

    /* ============== 其它常量 ============== */
    /** 打开"显示边框"时，如果透明度还是 0，就用这个值，否则线还是全透明看不见 */
    private static final int  DEFAULT_BORDER_ALPHA = 60;

    private WindowManager mWindowManager;
    private View mLineView;                  // 悬浮横线（第一个 overlay 窗口）
    private View mMenuView;                  // 控制菜单（第二个 overlay 窗口，层级更高）
    private WindowManager.LayoutParams mLp;  // 横线窗口布局参数
    private WindowManager.LayoutParams mMenuLp;// 菜单窗口布局参数
    private SettingsManager mSettings;
    private int mScreenHeight;               // 屏幕高度（像素）
    private int mScreenWidth;                // 屏幕宽度
    private Vibrator mVibrator;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    @Override
    public IBinder onBind(Intent intent) {
        return null; // 不需要绑定
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "服务 onCreate");
        mSettings   = SettingsManager.getInstance(this);
        mVibrator   = (Vibrator) getSystemService(VIBRATOR_SERVICE);

        // 前台服务：Android 10 要求 manifest 声明 foregroundServiceType，
        // 且 startForegroundService() 启动后必须在 5 秒内调用 startForeground()，否则系统 ANR 闪退。
        // 这里做 try/catch 兜底：万一失败也不会把 APP 搞崩。
        startInForegroundSafely();

        // 屏幕尺寸
        DisplayMetrics dm = getResources().getDisplayMetrics();
        mScreenWidth  = dm.widthPixels;
        mScreenHeight = dm.heightPixels;

        mWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);

        // 构建并显示悬浮窗
        mLineView = createLineView();
        mLp       = createLayoutParams();
        try {
            mWindowManager.addView(mLineView, mLp);
            Log.d(TAG, "悬浮窗已添加: y=" + mLp.y + " thickness=" + mLp.height);
        } catch (Exception e) {
            Log.e(TAG, "添加悬浮窗失败（可能是权限未授予）", e);
            Toast.makeText(this, "添加悬浮窗失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            stopSelf();
        }
    }

    /**
     * 进入前台服务 —— 通知用户本应用正在运行（Android 8+ 系统强制要求）
     * 任何异常都被吞掉并降级为普通服务，保证不闪退。
     */
    private void startInForegroundSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "悬浮窗服务",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("用于保持悬浮窗运行");
                ch.setShowBadge(false);
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) nm.createNotificationChannel(ch);
            }

            Intent openApp = new Intent(this, MainActivity.class);
            openApp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 0, openApp,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            Notification n = b.setContentTitle("LineBlock 运行中")
                    .setContentText("点击打开主界面")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();

            // Android 10（API 29）要求指定 foregroundServiceType，且必须与 manifest 声明一致
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, n);
            }
            Log.d(TAG, "已进入前台服务");
        } catch (Throwable t) {
            // 兜底：绝不让前台服务的问题导致 APP 闪退
            Log.e(TAG, "进入前台服务失败，降级为普通服务", t);
        }
    }

    /**
     * 构造悬浮窗 LayoutParams
     */
    private WindowManager.LayoutParams createLayoutParams() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;  // Android 8+ 悬浮窗专用类型
        lp.format = PixelFormat.TRANSLUCENT;                            // 透明像素格式
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE        // 不获取输入焦点（避免拦截返回键）
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL       // 触摸只命中我们自己的 View
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN      // 延伸到屏幕区域
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;     // 允许在屏幕外
        lp.gravity = Gravity.TOP | Gravity.START;                      // 锚点为左上角
        lp.width  = WindowManager.LayoutParams.MATCH_PARENT;            // 宽度=屏幕宽
        lp.height = mSettings.getThickness();                           // 高度=设置厚度
        // 根据保存的比例计算 Y 坐标（以线条中心为基准）
        lp.y = (int) (mScreenHeight * mSettings.getYRatio()) - lp.height / 2;
        if (lp.y < 0) lp.y = 0;
        return lp;
    }

    /**
     * 构造悬浮窗 View（极简：自己 new 一个 View，自管 onTouchEvent）
     *   - 背景完全透明（或调试时显示灰线）
     *   - 触摸事件完全消费
     */
    private View createLineView() {
        // 不在这里设 LayoutParams，最终生效的是外部 mLp
        return new LineView(this);
    }

    /**
     * 悬浮窗 View 实现 —— 负责绘制 + 触摸识别
     *
     * 触摸状态机：
     *   DOWN  → 启动 1 秒长按定时器，记录初始位置
     *   MOVE  → 移动超过 slop → 取消长按；处于拖动模式 → 实时更新 Y
     *   UP    → 触发长按：保存位置；未触发长按且未明显移动：单击 → 弹菜单
     */
    private class LineView extends View {

        private float mDownRawX, mDownRawY;
        private int   mDownY;             // 触摸按下时 LayoutParams.y
        private boolean mMoved;           // 是否明显移动过
        private boolean mDragging;        // 是否处于拖动模式

        // 长按 1 秒 → 进入拖动模式
        private final Runnable mLongPressTrigger = new Runnable() {
            @Override public void run() {
                mDragging = true;
                doVibrate();
                Log.d(TAG, "进入拖动模式");
            }
        };

        LineView(Context ctx) {
            super(ctx);
            // 初始化背景：调试边框/透明
            applyBackground();
        }

        /** 根据"是否显示边框"设置背景：显示=灰线（受透明度控制），隐藏=完全透明 */
        private void applyBackground() {
            if (mSettings.isShowBorder()) {
                // 调试模式：显示一条灰线，方便定位；透明度滑块控制它的浓度
                int a = (int) (255 * mSettings.getAlpha() / 100f);
                setBackgroundColor(Color.argb(a, 200, 200, 200));
            } else {
                // 正常使用：完全透明
                setBackgroundColor(Color.TRANSPARENT);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            // 如果锁定了，则只允许"单击弹菜单"，不允许拖动
            boolean locked = mSettings.isLocked();

            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    mDownRawX = event.getRawX();
                    mDownRawY = event.getRawY();
                    mDownY    = mLp.y;
                    mMoved    = false;
                    mDragging = false;

                    // 安排 1 秒长按定时器（仅在非锁定模式下才安排）
                    mHandler.removeCallbacks(mLongPressTrigger);
                    if (!locked) {
                        mHandler.postDelayed(mLongPressTrigger, LONG_PRESS_MS);
                    }
                    return true; // 消费
                }

                case MotionEvent.ACTION_MOVE: {
                    float dx = Math.abs(event.getRawX() - mDownRawX);
                    float dy = Math.abs(event.getRawY() - mDownRawY);
                    if (dx > SLOP || dy > SLOP) {
                        mMoved = true;
                        // 明显在滑动 → 取消长按定时器
                        mHandler.removeCallbacks(mLongPressTrigger);
                    }
                    if (mDragging && !locked) {
                        int newY = (int) (mDownY + (event.getRawY() - mDownRawY));
                        // 限制在屏幕内
                        if (newY < 0) newY = 0;
                        if (newY > mScreenHeight - getHeight())
                            newY = mScreenHeight - getHeight();
                        mLp.y = newY;
                        mWindowManager.updateViewLayout(this, mLp);
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    mHandler.removeCallbacks(mLongPressTrigger);

                    if (mDragging) {
                        // 拖动结束 → 保存位置（按线条中心比例保存，跨分辨率保持一致）
                        mDragging = false;
                        float ratio = (mLp.y + mLp.height / 2f) / (float) mScreenHeight;
                        mSettings.setYRatio(ratio);
                        Log.d(TAG, "保存位置 ratio=" + ratio);
                    } else if (!mMoved) {
                        // 单击（非长按且未滑动） → 弹菜单
                        showMenu();
                    }
                    return true;
                }
            }
            return true;
        }
    }

    /**
     * 刷新横线外观（横线可能已经被移除，做个空判断）
     */
    private void refreshLineBackground() {
        if (mLineView instanceof LineView) {
            ((LineView) mLineView).applyBackground();
        }
    }

    /**
     * 震动反馈
     */
    private void doVibrate() {
        if (mVibrator == null || !mVibrator.hasVibrator()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mVibrator.vibrate(VibrationEffect.createOneShot(VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            //noinspection deprecation
            mVibrator.vibrate(VIBRATE_MS);
        }
    }

    /* ====================== 控制菜单 ====================== */

    /**
     * 弹出 / 收起控制菜单
     *
     * 菜单是一个独立的 overlay 窗口（TYPE_APPLICATION_OVERLAY），
     * 层级在横线之上，因此一定能显示出来并且能正常接收触摸。
     */
    private void showMenu() {
        // 已经开着 → 收起（相当于开关）
        if (mMenuView != null) {
            dismissMenu();
            return;
        }

        try {
            View root = buildMenuView();

            // 测量菜单尺寸
            int menuW = dp(300);
            root.measure(
                    View.MeasureSpec.makeMeasureSpec(menuW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int menuH = root.getMeasuredHeight();
            if (menuH <= 0) menuH = ViewGroup.LayoutParams.WRAP_CONTENT;

            mMenuLp = new WindowManager.LayoutParams(
                    menuW,
                    menuH,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    // 不加 FLAG_NOT_FOCUSABLE：菜单需要焦点才能正常处理 SeekBar / Switch / 返回键
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            mMenuLp.gravity = Gravity.TOP | Gravity.START;
            mMenuLp.x = 0;
            mMenuLp.y = computeMenuY(menuH);

            mWindowManager.addView(root, mMenuLp);
            mMenuView = root;
            Log.d(TAG, "控制菜单已显示: y=" + mMenuLp.y + " h=" + menuH);
        } catch (Throwable t) {
            Log.e(TAG, "显示控制菜单失败", t);
            mMenuView = null;
            Toast.makeText(this, "菜单显示失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 收起控制菜单 */
    private void dismissMenu() {
        if (mMenuView == null) return;
        try {
            mWindowManager.removeView(mMenuView);
        } catch (Throwable ignored) {
            // 已经不在窗口里了，忽略
        }
        mMenuView = null;
        mMenuLp = null;
    }

    /** 计算菜单的 Y 坐标：优先放在横线上方，放不下就放下方 */
    private int computeMenuY(int menuH) {
        int gap = dp(24);
        int above = mLp.y - gap - menuH;
        if (above >= 0) return above;

        int below = mLp.y + mLp.height + gap;
        if (below + menuH <= mScreenHeight) return below;

        return Math.max(0, mScreenHeight - menuH);
    }

    /**
     * 构建菜单内容（纯代码创建，不依赖布局文件）
     *   - 透明度 SeekBar (0~100)
     *   - 线条粗细 SeekBar (3~20)
     *   - 锁定位置 Switch
     *   - 显示边框 Switch（调试用）
     *   - 关闭菜单 / 打开主界面 / 关闭悬浮窗 按钮
     */
    private View buildMenuView() {
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(roundBackground(Color.WHITE, Color.parseColor("#DDDDDD"), dp(12)));
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);

        // 标题
        TextView tvTitle = new TextView(this);
        tvTitle.setText("控制菜单");
        tvTitle.setTextSize(18f);
        tvTitle.setTextColor(Color.BLACK);
        tvTitle.setPadding(0, 0, 0, dp(8));
        root.addView(tvTitle);

        // —— 透明度 ——
        final TextView tvAlpha = new TextView(this);
        tvAlpha.setText("透明度：" + mSettings.getAlpha() + "%");
        tvAlpha.setTextColor(Color.BLACK);
        root.addView(tvAlpha);

        SeekBar sbAlpha = new SeekBar(this);
        sbAlpha.setMax(100);
        sbAlpha.setProgress(mSettings.getAlpha());
        sbAlpha.setOnSeekBarChangeListener(new SimpleSeekBar() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean u) {
                tvAlpha.setText("透明度：" + p + "%");
                mSettings.setAlpha(p);
                // 透明度滑块仅在"显示边框"模式下生效：p 越大边框越明显
                // 主体悬浮窗始终完全透明（Color.TRANSPARENT），不显示任何颜色
                refreshLineBackground();
            }
        });
        root.addView(sbAlpha);

        // —— 线条粗细（3~20 像素）——
        final TextView tvThick = new TextView(this);
        tvThick.setText("线条粗细：" + mSettings.getThickness() + " px");
        tvThick.setTextColor(Color.BLACK);
        root.addView(tvThick);

        SeekBar sbThick = new SeekBar(this);
        sbThick.setMax(SettingsManager.MAX_THICKNESS - SettingsManager.MIN_THICKNESS);
        sbThick.setProgress(mSettings.getThickness() - SettingsManager.MIN_THICKNESS);
        sbThick.setOnSeekBarChangeListener(new SimpleSeekBar() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean u) {
                int thickness = p + SettingsManager.MIN_THICKNESS;
                tvThick.setText("线条粗细：" + thickness + " px");
                mSettings.setThickness(thickness);
                applyThickness(thickness);
            }
        });
        root.addView(sbThick);

        // —— 锁定位置 ——
        Switch swLocked = new Switch(this);
        swLocked.setText("锁定位置");
        swLocked.setChecked(mSettings.isLocked());
        swLocked.setOnCheckedChangeListener((b, checked) -> mSettings.setLocked(checked));
        root.addView(swLocked);

        // —— 显示边框（调试用）——
        Switch swBorder = new Switch(this);
        swBorder.setText("显示边框（调试）");
        swBorder.setChecked(mSettings.isShowBorder());
        swBorder.setOnCheckedChangeListener((b, checked) -> {
            mSettings.setShowBorder(checked);
            if (checked && mSettings.getAlpha() <= 0) {
                // 透明度为 0 时边框等于没开，这里给一个看得见的默认值
                mSettings.setAlpha(DEFAULT_BORDER_ALPHA);
                sbAlpha.setProgress(DEFAULT_BORDER_ALPHA);
                tvAlpha.setText("透明度：" + DEFAULT_BORDER_ALPHA + "%");
            }
            refreshLineBackground();
        });
        root.addView(swBorder);

        // —— 按钮区 ——
        Button btnClose = new Button(this);
        btnClose.setText("关闭菜单");
        btnClose.setOnClickListener(v -> dismissMenu());
        root.addView(btnClose);

        Button btnOpen = new Button(this);
        btnOpen.setText("打开主界面");
        btnOpen.setOnClickListener(v -> {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        });
        root.addView(btnOpen);

        Button btnExit = new Button(this);
        btnExit.setText("关闭悬浮窗并退出");
        btnExit.setOnClickListener(v -> stopFloat());
        root.addView(btnExit);

        // 返回键 → 收起菜单（菜单窗口是可获焦的）
        root.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                dismissMenu();
                return true;
            }
            return false;
        });

        return root;
    }

    /** 圆角边框背景 */
    private GradientDrawable roundBackground(int fill, int stroke, int radius) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(radius);
        gd.setStroke(dp(1), stroke);
        return gd;
    }

    /**
     * 修改线条粗细，并保持线条中心位置不漂移
     */
    private void applyThickness(int thickness) {
        if (mLp == null || mLineView == null) return;
        int old = mLp.height;
        mLp.height = thickness;
        mLp.y = mLp.y + (old - thickness) / 2;   // 中心不变
        if (mLp.y < 0) mLp.y = 0;
        if (mLp.y > mScreenHeight - thickness) mLp.y = mScreenHeight - thickness;
        try {
            mWindowManager.updateViewLayout(mLineView, mLp);
        } catch (Throwable t) {
            Log.e(TAG, "更新线条粗细失败", t);
        }
    }

    /**
     * 关闭悬浮窗：先移除所有窗口，再停服务，彻底避免"关不掉 / 有残留"
     */
    private void stopFloat() {
        dismissMenu();
        removeLineView();
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        stopSelf();
        Toast.makeText(this, "悬浮窗已关闭", Toast.LENGTH_SHORT).show();
    }

    /** 移除横线窗口 */
    private void removeLineView() {
        if (mLineView == null) return;
        try {
            mWindowManager.removeView(mLineView);
        } catch (Throwable ignored) {
        }
        mLineView = null;
    }

    /** 简化 SeekBar 监听器（只需重写 onProgressChanged） */
    private static abstract class SimpleSeekBar implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar sb) {}
        @Override public void onStopTrackingTouch(SeekBar sb) {}
    }

    /* ========================================================
     * onStartCommand —— 接收 Activity 端发来的更新指令
     * ======================================================== */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_STICKY;
        String action = intent.getAction();
        if (!ACTION_UPDATE.equals(action)) return START_STICKY;

        String type  = intent.getStringExtra(EXTRA_TYPE);
        int    value = intent.getIntExtra(EXTRA_VALUE, 0);

        if (mLineView == null || mLp == null) return START_STICKY;

        switch (type == null ? "" : type) {
            case TYPE_THICKNESS: {
                applyThickness(value);
                break;
            }
            case TYPE_ALPHA: {
                mSettings.setAlpha(value);
                refreshLineBackground();
                break;
            }
            case TYPE_LOCKED: {
                mSettings.setLocked(value != 0);
                break;
            }
            case TYPE_BORDER: {
                mSettings.setShowBorder(value != 0);
                if (value != 0 && mSettings.getAlpha() <= 0) {
                    // 透明度为 0 时边框等于没开，给一个看得见的默认值
                    mSettings.setAlpha(DEFAULT_BORDER_ALPHA);
                }
                refreshLineBackground();
                break;
            }
        }
        return START_STICKY;
    }

    /**
     * 对外便捷方法：发送"更新指令"到 Service
     * 用 startForegroundService：即使服务没在跑，也能被正确拉起为前台服务
     */
    public static void sendUpdate(Context ctx, String type, int value) {
        Intent i = new Intent(ctx, FloatWindowService.class);
        i.setAction(ACTION_UPDATE);
        i.putExtra(EXTRA_TYPE, type);
        i.putExtra(EXTRA_VALUE, value);
        try {
            ctx.startForegroundService(i);
        } catch (Throwable t) {
            // 兜底：个别 ROM 上 startForegroundService 会被限制，退回普通启动
            Log.w(TAG, "startForegroundService 失败，改用 startService", t);
            try { ctx.startService(i); } catch (Throwable ignored) { }
        }
    }

    /** dp 转 px */
    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "服务 onDestroy");
        mHandler.removeCallbacksAndMessages(null);
        dismissMenu();
        removeLineView();
        try {
            // 撤掉前台通知，避免通知栏残留
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }
}
