package com.family.studytv;

import android.app.ActivityOptions;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 守护服务：前台常驻，负责计时、到点拉起答题界面、维护局域网后台。
 * 采用「AlarmManager 精确闹钟 + 15 秒轮询」双保险，盒子休眠/被限制后台也能按时弹。
 */
public class GuardService extends Service {

    public static final String ACTION_TICK = "com.family.studytv.action.TICK";
    public static final String ACTION_QUIZ_PASSED = "com.family.studytv.action.QUIZ_PASSED";
    public static final String ACTION_SHOW_NOW = "com.family.studytv.action.SHOW_NOW";
    public static final String ACTION_RELOAD = "com.family.studytv.action.RELOAD";
    public static final String ACTION_RESCHEDULE = "com.family.studytv.action.RESCHEDULE";
    /** 规则保存后只重排闹钟，不把计时起点重置为「现在」 */
    public static final String ACTION_RULE_CHANGED = "com.family.studytv.action.RULE_CHANGED";
    public static final String EXTRA_BOOT = "boot";

    private static final String CHANNEL_ID = "guard";
    private static final int NOTI_ID = 1001;
    private static final long TICK_MS = 15000L;
    private static final int REQ_ALARM = 100;
    private static final int REQ_SHOW = 101;
    private static final int REQ_LIMIT = 103;
    private static final int REQ_FRONT_QUIZ = 104;
    private static final int REQ_FRONT_LIMIT = 105;

    /** 同一次「被压后台」里两次拉回尝试的最小间隔，避免 Activity 重试与 15 秒轮询撞车 */
    private static final long ENSURE_MIN_MS = 1200L;
    /** 连续这么多次仍回不到前台，就发全屏通知（由 systemui 拉起，不受 app-switch 保护限制） */
    private static final int ENSURE_NOTIFY_AFTER = 3;

    private static GuardService alive;

    private Handler handler;
    private HttpServer server;
    private volatile boolean quizShowing = false;
    private long lastShowAt = 0L;
    /** 拉回前台的限频与失败计数；界面回到前台时清零 */
    private long lastEnsureAt = 0L;
    private int ensureFails = 0;
    /** 每日轮数用完的锁屏页是否刚拉起过，避免 15 秒轮询反复重排界面 */
    private volatile boolean limitShowing = false;
    private long lastLimitAt = 0L;
    /** 家长最近一次「立即解锁」的时间，用于避免启动自检把主动放行误判成 BAL 拦截 */
    private long unlockedAt = 0L;
    private boolean wakeReceiverRegistered = false;

    /**
     * 电视被唤醒（屏幕亮起）时立刻补一次到点检查（v1.7.33）。
     * 只靠 15 秒轮询的话，孩子开电视后有最多 15 秒的空窗能正常看；既然待机期间不弹，
     * 醒来的第一时间就要把欠下的那一轮补上。
     */
    private final BroadcastReceiver wakeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (handler == null) {
                return;
            }
            handler.removeCallbacks(wakeTick);
            handler.postDelayed(wakeTick, 1200);   // 等系统界面稳定，别刚亮屏就被盖住
        }
    };

    private final Runnable wakeTick = new Runnable() {
        @Override
        public void run() {
            checkDue();
        }
    };

    public static GuardService get() {
        return alive;
    }

    /**
     * 是否拿到了「显示在其他应用上层」权限。
     *
     * <p>Android 10 起后台启动 Activity 受限制，Android 14/15 收紧到连 targetSdk&lt;29 也拦；
     * 实测 Android 15 上连 PendingIntent opt-in 都还是 BAL_BLOCK，唯一稳定放行条件就是
     * 拥有非应用可见窗口（即本权限）。老系统（&lt;23）没有这个权限概念，直接视为可用。
     */
    public static boolean canDrawOverlays(Context c) {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        try {
            return Settings.canDrawOverlays(c);
        } catch (Throwable e) {
            return false;
        }
    }

    public static void start(Context c) {
        start(c, null);
    }

    public static void start(Context c, Intent intent) {
        try {
            Intent i = intent != null ? new Intent(intent) : new Intent(c, GuardService.class);
            i.setClass(c, GuardService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        alive = this;
        handler = new Handler(Looper.getMainLooper());
        createChannels();
        try {
            startForeground(NOTI_ID, buildNotification());
        } catch (Throwable ignored) {
        }
        try {
            QuestionBank.get().ensureSeeded();
        } catch (Throwable ignored) {
        }
        try {
            // 每次服务启动（开机 / 更新后）都把系统卸载锁重新对一遍
            DeviceGuard.sync(this);
        } catch (Throwable ignored) {
        }
        // 日历计划：每天最多一次异步同步网络节假日，断网时静默退回内置表。
        // 必须放子线程：HTTP 请求不能落在主线程，且不能拖慢前台服务启动。
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String url = Rules.get(GuardService.this)
                            .optString("calendarUrl", CalendarPlan.DEFAULT_URL);
                    if (CalendarPlan.syncIfDue(GuardService.this, url)) {
                        scheduleAlarm(GuardService.this);
                        updateNotification();
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "calendar-sync").start();
        startHttpServer();
        registerWakeReceiver();
        handler.post(ticker);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        boolean boot = intent != null && intent.getBooleanExtra(EXTRA_BOOT, false);

        if (ACTION_QUIZ_PASSED.equals(action)) {
            onQuizPassed();
        } else if (ACTION_SHOW_NOW.equals(action)) {
            quizShowing = false;
            // 家长在「快捷操作」手动点「立即弹一次题」时的专属语义（v1.10.10 收口为两条）：
            //   ① 今日额度已用满 → 一律给「今天的次数已用完」整屏页
            //   ② 额度没用完     → 正常弹答题页
            // 这里刻意不看 limitPassedToday()：v1.10.9 曾把「已放行」当成「什么都不弹」，
            // 家长解锁后再点这一下会毫无反应，看不出按钮到底有没有生效。放行只解除锁屏与
            // 自动弹题，不解除额度本身，「今天已经弹满了」这个事实该在电视上照样说出来。
            // 也不走 limitLocked()：它要求「启用拦截 + 自动弹题」同时开着，家长把自动弹题
            // 关掉（只想手动催题）时手动催题会静默失效。总开关关掉（家长暂停拦截）仍尊重，不锁屏。
            if (Prefs.isEnabled() && Rules.quizExhausted(this)) {
                showLimit(true);
            } else {
                showQuiz();
            }
        } else if (ACTION_RELOAD.equals(action)) {
            startHttpServer();
            updateNotification();
        } else if (ACTION_RESCHEDULE.equals(action)) {
            Prefs.setDueAtAligned(System.currentTimeMillis() + intervalMs());
            scheduleAlarm(this);
            updateNotification();
        } else if (ACTION_RULE_CHANGED.equals(action)) {
            scheduleAlarm(this);
            updateNotification();
        } else if (ACTION_TICK.equals(action)) {
            checkDue();
        } else {
            bootstrap(boot);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        alive = null;
        unregisterWakeReceiver();
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        stopHttpServer();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ 屏幕状态

    private void registerWakeReceiver() {
        if (wakeReceiverRegistered) {
            return;
        }
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(wakeReceiver, f);
            wakeReceiverRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    private void unregisterWakeReceiver() {
        if (!wakeReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(wakeReceiver);
        } catch (Throwable ignored) {
        }
        wakeReceiverRegistered = false;
    }

    /** 电视待机时不能弹题；这条判定排在所有规则之前 */
    private static boolean awake(Context c) {
        return DeviceAwake.isAwake(c);
    }

    // ------------------------------------------------------------------ 规则时段

    /** 此刻是否落在规则允许的弹题时间：免打扰 / 周计划 / 网课 / 大人豁免统一判定 */
    private static boolean timeAllowed(Context c, long ts) {
        return Rules.quizAllowedAt(Rules.get(c), ts, Prefs.quietEnabled(),
                Prefs.quietStartMin(), Prefs.quietEndMin());
    }

    /** 把时刻顺延到规则允许的最近时刻；本来就允许则原样返回 */
    private static long alignedDue(Context c, long raw) {
        return Rules.alignDue(c, raw);
    }

    // ------------------------------------------------------------------ 启动逻辑

    private void bootstrap(boolean fromBoot) {
        long now = System.currentTimeMillis();

        // 总开关关掉：一个闹钟都不留，彻底不唤醒待机中的电视
        if (!Prefs.isEnabled() || !Prefs.autoQuiz()) {
            scheduleAlarm(this);
            updateNotification();
            return;
        }

        // 规则里的「可用时段 / 网课 / 大人豁免」与旧的免打扰一起判，语义统一为一句话：
        // 此刻不允许弹题 → 一律顺延，绝不点亮待机中的电视。
        boolean quiet = !timeAllowed(this, now);

        // 0) 今天次数已用完（每日轮数上限）：不管在不在时段内，开电视就是锁屏页
        // v1.10.17：但最后一轮刚答完的「收尾间隔」内不锁屏 —— 直接落到 0.5) 收尾，
        // 间隔结束后由 15 秒轮询接管锁屏。
        if (Rules.limitLocked(this) && !Rules.limitGraceActive(this)) {
            showSoon(1500);
            return;
        }

        // 0.5) 额度已用满但家长今天已放行：今天既不锁屏、也不再弹题（v1.10.3）。
        // 必须排在下面三条之前 —— pending 补弹 / 开机补题 / 到点欠账走的都是
        // showSoon() → showQuiz()，不经过 checkDue() 的额度闸门；以前放行后就是
        // 从这里漏出去继续出题并 noteRound()，把 16 轮上限弹成了 23 轮。
        if (Rules.quizExhausted(this)) {
            Prefs.setPending(false);
            Prefs.clearRoundDay();
            scheduleAlarm(this);
            updateNotification();
            return;
        }

        // 1) 上次弹窗没答完（含直接关机逃避）→ 立刻补上；免打扰期间顺延到时段结束
        if (Prefs.isPending()) {
            if (quiet) {
                Prefs.setDueAtAlignedTo(now, alignedDue(this, now));
                scheduleAlarm(this);
                updateNotification();
                return;
            }
            showSoon(2000);
            return;
        }

        // 2) 首次运行：从当前时间起算
        if (Prefs.dueAt() <= 0) {
            long raw = now + intervalMs();
            Prefs.setDueAtAlignedTo(raw, alignedDue(this, raw));
            scheduleAlarm(this);
            updateNotification();
            return;
        }

        // 3) 开机后立即答题（防止靠关机逃避）
        if (fromBoot && Prefs.bootQuiz()) {
            if (quiet) {
                Prefs.setDueAtAlignedTo(now, alignedDue(this, now));
                scheduleAlarm(this);
                updateNotification();
                return;
            }
            showSoon(3000);
            return;
        }

        // 4) 已经到点（关机期间欠下的）
        if (Prefs.dueAt() <= now) {
            if (quiet) {
                Prefs.setDueAtAlignedTo(now, alignedDue(this, now));
                scheduleAlarm(this);
                updateNotification();
                return;
            }
            showSoon(1500);
            return;
        }

        scheduleAlarm(this);
        updateNotification();
    }

    private void showSoon(final long delay) {
        if (handler == null) {
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!QuizActivity.running) {
                    showQuiz();
                }
            }
        }, delay);
    }

    // ------------------------------------------------------------------ 计时

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            try {
                checkDue();
            } catch (Throwable ignored) {
            }
            if (handler != null) {
                handler.postDelayed(this, TICK_MS);
            }
        }
    };

    private long intervalMs() {
        return Prefs.intervalMinutes() * 60000L;
    }

    private void checkDue() {
        // ---- 最高优先级：电视待机 / 休眠时一律不弹（v1.7.33）----
        // 答题页带 FLAG_TURN_SCREEN_ON，一拉起就会点亮面板，晚上到点等于自己把电视叫醒。
        // 这里不弹、不计轮数、不动 dueAt、也不重排闹钟：欠下的那一轮留着，
        // 电视一唤醒（wakeReceiver）立刻补上，孩子不能靠关电视逃避。
        if (!awake(this)) {
            long asleepNow = System.currentTimeMillis();
            long asleepDue = Prefs.dueAt();
            // 到点却被待机挡下：记一笔给后台看，5 分钟内只记一次，别每 15 秒写盘
            if (asleepDue > 0 && asleepDue <= asleepNow
                    && asleepNow - Prefs.asleepDeferAt() > 300000L) {
                Prefs.setAsleepDeferAt(asleepNow);
            }
            return;
        }
        if (!Prefs.isEnabled() || !Prefs.autoQuiz()) {
            return;
        }
        // 家长已经输对卸载码、正在走系统卸载流程：这段时间绝不弹答题页，
        // 否则答题页会把系统卸载界面盖掉，家长根本点不到「确定」。
        if (Prefs.uninstallAllowUntil() > System.currentTimeMillis()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (QuizActivity.foreground || LimitActivity.foreground) {
            // 界面真的在屏幕上：本轮无需任何动作，拉回计数也归零
            ensureFails = 0;
            return;
        }
        // v1.10.3：今日额度用满。家长放行只解除锁屏页、不解除额度，所以这里不能
        // 用 limitLocked()（放行后为 false）。必须排在「把答题页拉回前台」之前：
        // 残留的答题页实例靠 pending 每 2 秒被 ensureVisible 顶回来，看起来就是还在弹题。
        if (Rules.quizExhausted(this)) {
            // v1.10.17：当天最后一轮刚答完，还在「收尾间隔」里 —— 这段时间照样看电视，
            // 到点再锁（间隔由 onQuizPassed() 记账）。旧逻辑这里直接锁屏，最后一轮白答。
            if (Rules.limitGraceActive(this)) {
                if (Prefs.isPending()) {
                    Prefs.setPending(false);
                    Prefs.clearRoundDay();
                }
                quizShowing = false;
                return;
            }
            // v1.10.11：当天最后一轮刚计完、答题页正在拉起的那一两秒，别抢在它前面弹锁屏页。
            // 否则真机上就是「屏幕闪一下又回到今天的次数已用完」，而这一轮已被吃掉。
            // 页面还活着时同样放它一马：这一轮是它认领的，按 HOME 出去也该被拉回来，
            // 而不是被当成残留实例杀掉（否则孩子每按一次主菜单就白丢当天最后一轮）。
            boolean boundaryOwner = QuizActivity.running && Prefs.roundReservedAt() > 0;
            if (Prefs.roundReservedFresh(QuizActivity.RESERVE_WINDOW_MS) || boundaryOwner) {
                if (QuizActivity.running && QuizActivity.allowBringBack && !QuizActivity.foreground) {
                    ensureVisible(this, false);
                }
                return;
            }
            if (Prefs.isPending()) {
                Prefs.setPending(false);   // 让 ensureVisible / bootstrap 都失去拉回依据
                Prefs.clearRoundDay();
            }
            quizShowing = false;            // 别让「上一轮弹窗」的 60 秒闸门挡住锁屏页
            QuizActivity.forceUnlock();     // 撤掉残留实例的 relaunch 重试并关掉它
            if (!Rules.limitLocked(this) && !LimitActivity.forceLocked) {
                return;                     // 家长已放行：今天彻底不弹题、不锁屏
            }
            // 未放行：继续往下走 showLimit() / 拉回被 HOME 压后台的锁屏页
        }
        // v1.10.2：实例还在但已被 HOME 压到后台（连按主菜单时系统 app-switch 保护把
        // 拉回请求静默丢弃）。旧逻辑只看 running 就 return，于是后台一直显示
        // 「答题弹窗显示中」、电视上却是桌面，再也不会有人把界面拉回来。
        // v1.10.13：强制锁屏页只在「今天额度确实用满」期间才算有效，否则跨天之后
        // 轮询还会把昨天那一页一遍遍拉回孩子面前（早上开机就是「今天的次数已用完」）。
        boolean forceLimitAlive = LimitActivity.forceLocked && Rules.quizExhausted(this);
        boolean limitHidden = LimitActivity.running && LimitActivity.allowBringBack
                && (Rules.limitLocked(this) || forceLimitAlive);
        if ((QuizActivity.running && QuizActivity.allowBringBack) || limitHidden) {
            ensureVisible(this, limitHidden);
            return;
        }
        if (QuizActivity.running || LimitActivity.running) {
            return;   // 家长管理页 / 自由练习 / 已通关：允许暂时离开
        }
        // quizShowing 卡住（界面没成功拉起）时，60 秒后重试
        if (quizShowing && now - lastShowAt < 60000L) {
            return;
        }
        if (limitShowing && now - lastLimitAt < 60000L) {
            return;
        }
        // 每日轮数用完（v1.8.1）：不再是「今天悄悄不弹」，而是整屏锁住。
        // 放在时段判断之前 —— 次数用完了就不该再挑时段，开电视一律撞锁屏页。
        if (Rules.limitLocked(this)) {
            showLimit();
            return;
        }
        // 规则禁用时段：绝不弹窗（也就不会点亮待机中的电视），到点欠着的留到允许时刻再补
        if (!timeAllowed(this, now)) {
            long due = Prefs.dueAt();
            if (due > 0 && due <= now) {
                long aligned = alignedDue(this, now);
                if (aligned > due) {
                    Prefs.setDueAtAlignedTo(due, aligned);
                    scheduleAlarm(this);
                    updateNotification();
                }
            }
            return;
        }
        // 今日额度用满的硬闸门已在本函数开头统一处理（不改动 dueAt，跨天自动恢复）
        long due = Prefs.dueAt();
        if (due <= 0) {
            long raw = now + intervalMs();
            Prefs.setDueAtAlignedTo(raw, alignedDue(this, raw));
            scheduleAlarm(this);
            updateNotification();
            return;
        }
        if (now >= due) {
            showQuiz();
        }
    }

    /**
     * 记下「今天又开了一轮」，并把这一轮的凭据备齐（v1.10.15 从 {@code showQuiz()} 抽出来）。
     *
     * <p>两个入口共用：守护服务弹题（定时 / 手动催题 / 开机补题 / 补弹）与
     * <b>桌面图标</b>（{@code MainActivity.gotoQuiz()}）。图标那条路以前直接把
     * QuizActivity 拉起来，不计轮、不置 pending、不留预留时间戳 —— 孩子把答题页关掉后
     * 反复点桌面图标就能无限刷题，后台「今日已弹」永远停在 0，每日轮数上限形同虚设；
     * 而且这一页按 HOME 出去也不会被拉回（没有 pending 做依据）。
     *
     * @return 本轮开始的时间戳（同时写进 roundReservedAt，供答题页额度自查放行）
     */
    public static long beginRound(Context c) {
        // v1.10.11：「今天的次数已用完」页还在屏幕上时（家长往往正是从这一页切到手机上调轮数），
        // 它在 onPause 里按 allowBringBack 把自己拉回来，会把刚弹出的答题页顶掉 ——
        // 真机表现就是「屏幕闪一下又回到次数已用完」。拉起答题页之前先把它关掉。
        if (LimitActivity.running) {
            LimitActivity.forceUnlock();
        }
        Prefs.setPending(true);
        Rules.noteRound(c);   // 每日轮数上限按「实际弹出」计数
        // v1.10.14：记下这一轮归属哪一天，答题页跨 0 点还挂在屏幕上时据此作废
        Prefs.setRoundDay(Rules.todayKey());
        // v1.10.11：先计轮再拉起，所以当天最后一轮弹出时额度已显示「用满」。留一条时间戳，
        // 让答题页的额度自查认出「这一轮是刚放行的」，否则它会把自己当成废弃请求关掉
        // （真机：调高 1 轮 → 闪一下 → 仍显示次数已用完，而这一轮已被吃掉）。
        long now = System.currentTimeMillis();
        Prefs.setRoundReservedAt(now);
        // 给服务实例补上「本轮弹窗显示中」的账，别让 60 秒重试闸门把刚开的一轮挡住
        GuardService s = alive;
        if (s != null) {
            s.lastShowAt = now;
            s.quizShowing = true;
        }
        return now;
    }

    /**
     * 额度重新可用（家长一键清零 / 调高上限 / 关掉上限）之后，把屏幕上那张
     * 「今天的次数已用完」页立刻收掉（v1.10.15）。
     *
     * <p>那张页自己有 20 秒看门狗复核，放着不管也会自行退出，但家长刚在手机上按完
     * 「今日轮数清零」，电视上却还要再挂十几秒，看着就像没生效。
     */
    public static void closeLimitIfDone(Context c) {
        if (LimitActivity.running && !Rules.quizExhausted(c)) {
            LimitActivity.forceUnlock();
        }
    }

    private void showQuiz() {
        if (QuizActivity.running) {
            // 后台「立即弹一次」撞上被 HOME 压后台的界面：不用重新出题，带回来即可
            if (!QuizActivity.foreground && QuizActivity.allowBringBack) {
                ensureVisible(this, false);
            }
            return;
        }
        // 兜底闸门：showSoon / 开机补题 / 后台「立即弹一次」都会走到这里，
        // 待机时一律不拉起答题页，避免把睡着的电视点亮。
        if (!awake(this)) {
            long t = System.currentTimeMillis();
            if (t - Prefs.asleepDeferAt() > 300000L) {
                Prefs.setAsleepDeferAt(t);
            }
            return;
        }
        // v1.10.3：额度用满是硬闸门，所有调用 showQuiz() 的入口（定时、补弹、开机补题、
        // 后台「立即弹一次」）都收口在这里。家长放行只解除锁屏页，不解除额度；
        // 旧代码只判 limitLocked()，放行后为 false，于是额度用满还继续出题并 noteRound()。
        if (Rules.quizExhausted(this)) {
            quizShowing = false;
            Prefs.setPending(false);
            Prefs.clearRoundDay();
            if (Rules.limitLocked(this)) {
                showLimit();     // 未放行 → 整屏锁住
            }
            return;              // 已放行 → 今天既不弹题也不锁屏
        }
        // v1.10.15：计轮 / 记归属 / 预留窗口 / 关掉残留锁屏页收进 beginRound()，
        // 让「桌面图标」那条入口也走同一本账（以前图标进去的那一轮完全不计，可无限刷）。
        lastShowAt = beginRound(this);
        Intent i = new Intent(this, QuizActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        if (!launchViaPendingIntent(i, REQ_SHOW)) {
            try {
                startActivity(i);
            } catch (Throwable e) {
                // 极少数盒子拦截后台启动，用全屏通知兜底
                postFullScreenFallback(false);
            }
        }
        verifyLaunched();
        updateNotification();
    }

    /**
     * 拉起「今天的次数已用完」锁屏页（v1.8.1）。
     * 与答题页共用同一套闸门：待机不拉、走 PendingIntent 的 BAL 放行通道、失败用全屏通知兜底。
     */
    private void showLimit() {
        showLimit(false);
    }

    /**
     * @param force v1.10.9 家长在「快捷操作」手动点「立即弹一次题」时为 true：
     *              锁屏页不再用 {@code limitLocked()} 自查自身（那个条件要求自动弹题开着），
     *              并允许在按 HOME 逃到桌面后被拉回来。
     */
    private void showLimit(boolean force) {
        // v1.10.17：最后一轮刚答完的「收尾间隔」内不锁屏（家长手动催出来的强制页不受此限）
        if (!force && Rules.limitGraceActive(this)) {
            return;
        }
        if (LimitActivity.running) {
            if (!LimitActivity.foreground && LimitActivity.allowBringBack) {
                ensureVisible(this, true);
            }
            return;
        }
        if (!awake(this)) {
            long t = System.currentTimeMillis();
            if (t - Prefs.asleepDeferAt() > 300000L) {
                Prefs.setAsleepDeferAt(t);
            }
            return;
        }
        limitShowing = true;
        lastLimitAt = System.currentTimeMillis();
        Intent i = new Intent(this, LimitActivity.class);
        if (force) {
            i.putExtra(LimitActivity.EXTRA_FORCE, true);
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        if (!launchViaPendingIntent(i, REQ_LIMIT)) {
            try {
                startActivity(i);
            } catch (Throwable e) {
                postFullScreenFallback(true);
            }
        }
        updateNotification();
    }

    // ------------------------------------------------------------------ 被 HOME 压后台后的自愈

    /**
     * 把被遥控器主菜单（HOME）压到后台、但实例还活着的答题页 / 锁屏页重新带回前台。
     *
     * <p>v1.10.2 修复「后台显示答题弹窗显示中、电视上却没有弹窗」：连按 HOME 会不断刷新
     * 系统 5 秒的 app-switch 保护窗口，应用从后台发起的 startActivity 被静默丢弃
     * （logcat: "Activity start request from ... stopped"），不抛异常也不会自动重试。
     * 答题页自己的 relaunch 每 2 秒重试，服务轮询再兜一次底；连续多次仍回不来时发全屏通知，
     * 它由 systemui 拉起，不受该保护限制。
     *
     * <p>这里只把已有界面「带回来」：不重新出题、不重复计每日轮数、不改动 pending。
     */
    public static void ensureVisible(Context c, boolean limit) {
        GuardService s = alive;
        if (s != null) {
            s.ensureVisibleNow(limit);
        } else {
            // 服务刚被系统回收的极小概率窗口：至少把启动请求发出去
            launchBringFront(c, limit);
        }
    }

    private void ensureVisibleNow(boolean limit) {
        // 待机时绝不点亮电视；唤醒后由 wakeTick / relaunch 继续补
        if (!awake(this)) {
            return;
        }
        long now = System.currentTimeMillis();
        // 家长刚点了「立即解锁」、或本轮已答完 / 已放行：别把已经关掉的界面又拉回来
        if (now - unlockedAt < 5000L) {
            return;
        }
        // v1.10.3：额度用满后残留的答题页不该再被拉回（未放行时应由锁屏页接管）；
        // 家长放行只关掉锁屏页，不恢复弹题额度。
        // v1.10.9：家长手动催出来的强制锁屏页不受 limitLocked()（自动弹题开关）约束。
        // v1.10.11：但「当天最后一轮」计完就已是用满状态，这一页是它认领的，必须能拉回，
        // 否则孩子按一次 HOME 就白丢这一轮（页面还活着却永远回不到屏幕）。
        // v1.10.13：强制页只在「今天额度用满」时有效 —— 否则跨天之后昨天那张页会被
        // 每 15 秒拉回来一次，孩子早上开机就撞上「今天的次数已用完」。
        boolean forceLimitAlive = LimitActivity.forceLocked && Rules.quizExhausted(this);
        boolean boundaryOwner = !limit && QuizActivity.running && Prefs.roundReservedAt() > 0;
        if (limit ? (!Rules.limitLocked(this) && !forceLimitAlive)
                : (!Prefs.isPending() || (Rules.quizExhausted(this) && !boundaryOwner))) {
            return;
        }
        if (now - lastEnsureAt < ENSURE_MIN_MS) {
            return;
        }
        lastEnsureAt = now;
        launchBringFront(this, limit);
        ensureFails++;
        if (ensureFails >= ENSURE_NOTIFY_AFTER) {
            postFullScreenFallback(limit);
            ensureFails = 0;
        }
    }

    /** 供测试校验：拉回用的 Intent 必须能把已有 task 提到前台且不新建实例 */
    static Intent frontIntent(Context c, boolean limit) {
        Intent i = new Intent(c, limit ? LimitActivity.class : QuizActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        return i;
    }

    private static void launchBringFront(Context c, boolean limit) {
        Intent i = frontIntent(c, limit);
        if (!sendAllowBackgroundStart(c, i,
                limit ? REQ_FRONT_LIMIT : REQ_FRONT_QUIZ)) {
            try {
                c.startActivity(i);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Android 10 起后台启动 Activity 受 BAL 限制，Android 14/15 收紧到连 targetSdk&lt;29 也拦
     * （实测 Android 15 上 startActivity 被静默 abort，不抛异常）。
     * API 34+ 用 PendingIntent + ActivityOptions 显式 opt-in 是官方给的合法通道；
     * 低版本没有这个限制，继续走 startActivity。
     */
    private static boolean sendAllowBackgroundStart(Context c, Intent i, int requestCode) {
        if (Build.VERSION.SDK_INT < 34) {
            return false;
        }
        try {
            PendingIntent pi = PendingIntent.getActivity(c, requestCode, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            pi.send(c, 0, null, null, null, null, opts.toBundle());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private boolean launchViaPendingIntent(Intent i, int requestCode) {
        return sendAllowBackgroundStart(this, i, requestCode);
    }

    /**
     * 启动后自检：答题页 2.5 秒还没 onCreate，说明被系统拦了。
     * 记下时间给信息页提示家长，同时发全屏通知兜底（锁屏时能直接拉起）。
     */
    private void verifyLaunched() {
        if (handler == null) {
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                // 家长刚点了「立即解锁」，界面消失是预期行为，不要写成 BAL_BLOCK 或补发全屏通知
                if (System.currentTimeMillis() - unlockedAt < 5000L) {
                    return;
                }
                // 电视在这 2.5 秒里睡着了（或本来就待机）：不算启动失败，别污染诊断
                if (!awake(GuardService.this)) {
                    return;
                }
                if (QuizActivity.running || LimitActivity.running) {
                    Prefs.setBalBlockedAt(0L);
                    return;
                }
                Prefs.setBalBlockedAt(System.currentTimeMillis());
                postFullScreenFallback(false);
            }
        }, 2500);
    }

    private void onQuizPassed() {
        quizShowing = false;
        ensureFails = 0;
        Prefs.setPending(false);
        Prefs.clearRoundDay();
        long now = System.currentTimeMillis();
        Prefs.setLastPassAt(now);
        long raw = now + intervalMs();
        Prefs.setDueAtAlignedTo(raw, alignedDue(this, raw));
        // v1.10.17：刚答完的是当天最后一轮 → 留一个「收尾间隔」再锁屏。
        // 额度在弹出那一刻就计满了，旧逻辑下一次 15 秒轮询就把电视整屏锁掉，
        // 第 4 轮等于白答（4 轮 × 15 分钟只剩 45 分钟能看）。
        // 间隔长度取原始 interval，不用对齐后的 dueAt —— 那可能被顺延到第二天的可用时段。
        if (Rules.quizExhausted(this)) {
            Rules.armLimitGrace(this, raw);
        } else {
            Rules.clearLimitGrace(this);   // 不是最后一轮：别留着上一轮的旧间隔
        }
        scheduleAlarm(this);
        updateNotification();
    }

    /**
     * 家长在手机后台点「立即解锁」：退出电视上正在显示的答题弹窗，让孩子能正常看电视。
     *
     * <p>只把 Activity finish 掉是不够的：到点后 checkDue() 会在下一个 15 秒轮询里
     * 再把答题页拉回来。所以必须同时清掉「本轮未完成」标记，并从现在重排下一轮闹钟，
     * 语义上等价于「本轮由家长放行，下一轮重新计时」。不写 lastPassAt，因为这不算答对通关。
     *
     * <p>写成静态方法而不是只发 Service Action，是为了后台线程能同步生效：
     * 即使服务刚被系统回收，SharedPreferences 和闹钟也已经落盘/重排。
     */
    public static void applyUnlock(Context c) {
        long now = System.currentTimeMillis();
        Prefs.setPending(false);
        Prefs.clearRoundDay();      // v1.10.14：这一轮被家长放行掉，跨天自查不再指向它
        // v1.10.3：只有「真启用了上限且今天已用满」才记「今日已放行」，避免 15 秒后
        // 轮询又把锁屏页拉回来。旧版无条件写入：家长平时随手点一次解锁，后台就显示
        // 「已用完 · 今日已放行」，可额度其实没启用、电视照常弹题（本次报障的直接诱因）。
        if (Rules.quizExhausted(c)) {
            Rules.grantLimitPass(c);
        }
        long raw = now + Prefs.intervalMinutes() * 60000L;
        Prefs.setDueAtAlignedTo(raw, Rules.alignDue(c, raw));
        scheduleAlarm(c.getApplicationContext());

        GuardService s = alive;
        if (s != null) {
            s.quizShowing = false;
            s.limitShowing = false;
            s.lastShowAt = now;
            s.unlockedAt = now;
            s.ensureFails = 0;
            try {
                s.updateNotification();
            } catch (Throwable ignored) {
            }
        }
        QuizActivity.forceUnlock();
        LimitActivity.forceUnlock();
    }

    private static void scheduleAlarm(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        PendingIntent pi = PendingIntent.getBroadcast(c, REQ_ALARM,
                new Intent(c, AlarmReceiver.class), PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            am.cancel(pi);
        } catch (Throwable ignored) {
        }

        // 自动弹窗关掉 / 整体暂停：一个闹钟都不留，别把待机中的电视叫醒
        if (!Prefs.isEnabled() || !Prefs.autoQuiz()) {
            return;
        }

        long raw = Prefs.dueAt();
        if (raw <= 0) {
            return;
        }
        // 规则（免打扰 / 周计划 / 网课 / 豁免）统一顺延到最近的允许时刻
        long fireAt = alignedDue(c, raw);
        // dueAt 已经顺延过（等于禁用时段结束时刻）时也算：那一刻同样不能唤醒待机设备
        boolean quietPushed = Prefs.duePushed() || fireAt != raw;

        try {
            if (quietPushed) {
                // 免打扰顺延后的这次触发不能用 WAKEUP：清晨待机的电视照样会被点亮。
                // 用非唤醒闹钟，设备醒着就正常触发，睡着就等下次开机由轮询补上。
                am.setExact(AlarmManager.RTC, fireAt, pi);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAt, pi);
            } else if (Build.VERSION.SDK_INT >= 19) {
                am.setExact(AlarmManager.RTC_WAKEUP, fireAt, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, fireAt, pi);
            }
        } catch (Throwable e) {
            try {
                am.set(AlarmManager.RTC, fireAt, pi);
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ 通知

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel guard = new NotificationChannel(CHANNEL_ID, "题锁运行状态",
                    NotificationManager.IMPORTANCE_LOW);
            guard.setShowBadge(false);
            nm.createNotificationChannel(guard);

            NotificationChannel quiz = new NotificationChannel("quiz", "答题提醒",
                    NotificationManager.IMPORTANCE_HIGH);
            quiz.setShowBadge(true);
            nm.createNotificationChannel(quiz);
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification() {
        String text;
        if (!Prefs.isEnabled()) {
            text = "已暂停拦截";
        } else if (!Prefs.autoQuiz()) {
            text = "自动弹题已关闭（可手动催一次）";
        } else if (Rules.limitLocked(this)) {
            // 次数用完：通知栏也保持一致，家长一眼看出为什么电视停在这一页
            text = "今天的次数已用完，明天 0 点恢复";
        } else {
            long due = Prefs.dueAt();
            String when = due > 0 ? new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(due)) : "--:--";
            text = "下次答题 " + when + " · 每 " + Prefs.intervalMinutes() + " 分钟";
            if (!timeAllowed(this, System.currentTimeMillis())) {
                text = "规则停用中，下次 " + when;
            }
        }
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("题锁运行中")
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .setPriority(Notification.PRIORITY_LOW);
        if (Build.VERSION.SDK_INT >= 21) {
            b.setCategory(Notification.CATEGORY_SERVICE);
        }
        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTI_ID, buildNotification());
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void postFullScreenFallback(boolean limit) {
        // 全屏通知在部分机型上会把屏幕点亮，待机时干脆不发，靠唤醒后的补弹兜住
        if (!awake(this)) {
            return;
        }
        try {
            Intent i = limit ? new Intent(this, LimitActivity.class)
                    : new Intent(this, QuizActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, limit ? 10 : 9, i,
                    PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(this, "quiz");
            } else {
                b = new Notification.Builder(this);
            }
            b.setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(limit ? "今天的次数已用完" : "该答题啦")
                    .setContentText(limit ? "明天 0 点恢复" : "答对题目后继续看电视")
                    .setFullScreenIntent(pi, true)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setPriority(Notification.PRIORITY_HIGH);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(limit ? 1003 : 1002, b.build());
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 局域网后台

    private void startHttpServer() {
        stopHttpServer();
        try {
            server = new HttpServer(this, Prefs.port());
            server.start();
        } catch (Throwable e) {
            server = null;
        }
    }

    private void stopHttpServer() {
        if (server != null) {
            try {
                server.stop();
            } catch (Throwable ignored) {
            }
            server = null;
        }
    }

    public String serverError() {
        return server == null ? "未启动" : server.error();
    }
}
