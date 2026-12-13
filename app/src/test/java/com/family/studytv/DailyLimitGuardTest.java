package com.family.studytv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.PowerManager;
import android.view.Display;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDisplay;

import java.util.Calendar;

/**
 * v1.10.3：每日轮数上限用满后必须真的不再弹题。
 *
 * <p>真机现象：后台写「今日已弹 23 / 16 轮 · 已用完 · 今日已放行」，电视上却还在弹题。
 * 根因是家长「立即解锁」把 {@code limitLocked()} 变成 false，而所有弹题入口都拿它当
 * 额度闸门；放行语义其实是「只解除整屏锁」，不该顺带恢复额度。同时残留答题页靠
 * pending 被 v1.10.2 的自愈逻辑每 2 秒拉回前台，看起来就像还在继续弹。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class DailyLimitGuardTest {

    private Context ctx;

    @Before
    public void setUp() throws Exception {
        ctx = RuntimeEnvironment.getApplication().getApplicationContext();
        sp().edit().clear().apply();
        Prefs.setFirstRunDone(true);
        Prefs.setEnabled(true);
        Prefs.setAutoQuiz(true);
        QuestionBank.resetForTest();
        QuestionBank.get().ensureSeeded();
        Prefs.setQuizCount(5);
        Prefs.setSubjects("语文,数学,英语");
        screenOn();
        resetFlags();
    }

    @After
    public void tearDown() throws Exception {
        resetFlags();
        Prefs.setPending(false);
        // 「自由练习」用例会把 playMode / 上限开关落盘，必须还原：否则并行执行时
        // 会污染 QuizActivityTest（practice 模式答对 5 题不关弹窗）。
        Rules.save(ctx, Rules.defaults());
        sp().edit().remove("rules_round_date").remove("rules_round_count")
                .remove("rules_limit_pass_date").remove("roundReservedAt").apply();
    }

    private SharedPreferences sp() {
        return ctx.getSharedPreferences("studytv", Context.MODE_PRIVATE);
    }

    private void screenOn() {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        Shadows.shadowOf(pm).setIsInteractive(true);
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        ShadowDisplay sd = Shadows.shadowOf(dm.getDisplay(Display.DEFAULT_DISPLAY));
        sd.setState(Display.STATE_ON);
    }

    private void resetFlags() {
        QuizActivity.running = false;
        QuizActivity.foreground = false;
        QuizActivity.allowBringBack = false;
        LimitActivity.running = false;
        LimitActivity.foreground = false;
        LimitActivity.allowBringBack = false;
        LimitActivity.forceLocked = false;
    }

    private void rules(boolean enabled, int perDay) throws Exception {
        JSONObject cfg = Rules.defaults();
        cfg.put("roundsLimitEnabled", enabled);
        cfg.put("roundsPerDay", perDay);
        Rules.save(ctx, cfg);
    }

    private void rounds(int n) {
        sp().edit().putString("rules_round_date", dayKey(0))
                .putInt("rules_round_count", n).apply();
    }

    private static String dayKey(int offsetDays) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_MONTH, offsetDays);
        return c.get(Calendar.YEAR) + "-" + (c.get(Calendar.MONTH) + 1)
                + "-" + c.get(Calendar.DAY_OF_MONTH);
    }

    private void destroy(ActivityController<?> c) {
        if (c == null) {
            return;
        }
        try {
            c.pause().stop().destroy();
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 额度语义

    @Test
    public void 家长放行不解除额度闸门() throws Exception {
        rules(true, 3);
        rounds(3);
        assertTrue(Rules.quizExhausted(ctx));
        assertTrue(Rules.limitLocked(ctx));

        Rules.grantLimitPass(ctx);
        assertFalse("放行只关掉整屏锁", Rules.limitLocked(ctx));
        assertTrue("额度仍然用满：旧版正是这里被误判成 false，才继续弹了 7 轮",
                Rules.quizExhausted(ctx));
    }

    @Test
    public void 没开上限或没用满都不算额度耗尽() throws Exception {
        rules(false, 3);
        rounds(99);
        assertFalse(Rules.quizExhausted(ctx));

        rules(true, 5);
        rounds(4);
        assertFalse(Rules.quizExhausted(ctx));
    }

    @Test
    public void 跨天与调高上限都能恢复额度() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.grantLimitPass(ctx);
        assertTrue(Rules.quizExhausted(ctx));

        sp().edit().putString("rules_round_date", dayKey(-1))
                .putInt("rules_round_count", 99).apply();
        assertEquals(0, Rules.roundsToday(ctx));
        assertFalse("跨天自动清零", Rules.quizExhausted(ctx));

        rounds(3);
        rules(true, 8);
        assertFalse("调高上限后额度恢复", Rules.quizExhausted(ctx));
    }

    @Test
    public void 上限没启用时家长解锁不写今日已放行() throws Exception {
        rules(false, 16);
        rounds(23);
        Prefs.setPending(true);

        GuardService.applyUnlock(ctx);

        assertFalse("随手点一次解锁不该让状态卡显示「今日已放行」",
                Rules.limitPassedToday(ctx));
        assertFalse(Prefs.isPending());
        assertFalse("没启用上限就不存在额度用满", Rules.quizExhausted(ctx));
    }

    @Test
    public void 用满后家长解锁解除锁屏但不恢复额度() throws Exception {
        rules(true, 16);
        rounds(16);

        GuardService.applyUnlock(ctx);

        assertTrue("用满后解锁必须解除锁屏", Rules.limitPassedToday(ctx));
        assertFalse(Rules.limitLocked(ctx));
        assertTrue("放行不恢复额度", Rules.quizExhausted(ctx));
    }

    // ---------------------------------------------------------------- 弹题入口

    @Test
    public void 额度用满时showQuiz不再出题也不计轮数() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.grantLimitPass(ctx);
        Prefs.setPending(true);

        GuardService svc = Robolectric.setupService(GuardService.class);
        java.lang.reflect.Method showQuiz = GuardService.class.getDeclaredMethod("showQuiz");
        showQuiz.setAccessible(true);
        showQuiz.invoke(svc);

        assertEquals("放行后用满不能再加一轮", 3, Rules.roundsToday(ctx));
        assertFalse("必须清掉 pending，否则 ensureVisible 会把残留答题页拉回来",
                Prefs.isPending());
        assertFalse("不该再拉起答题页", QuizActivity.running);
    }

    @Test
    public void 额度用满时未放行改弹锁屏页() throws Exception {
        rules(true, 3);
        rounds(3);
        Prefs.setPending(true);

        GuardService svc = Robolectric.setupService(GuardService.class);
        java.lang.reflect.Method showQuiz = GuardService.class.getDeclaredMethod("showQuiz");
        showQuiz.setAccessible(true);
        showQuiz.invoke(svc);

        assertEquals(3, Rules.roundsToday(ctx));
        Intent i = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull("用满且未放行时应该改弹锁屏页", i);
        assertEquals(LimitActivity.class.getName(), i.getComponent().getClassName());
    }

    @Test
    public void 自动弹题关闭时手动催题仍弹锁屏页() throws Exception {
        rules(true, 3);
        rounds(3);
        Prefs.setAutoQuiz(false);   // 家长只想手动催题，autoQuiz 关了
        assertFalse("自动弹题关掉后 limitLocked 变 false", Rules.limitLocked(ctx));
        assertTrue("额度本身仍然用满", Rules.quizExhausted(ctx));

        GuardService svc = Robolectric.setupService(GuardService.class);
        Intent show = new Intent(ctx, GuardService.class);
        show.setAction(GuardService.ACTION_SHOW_NOW);
        svc.onStartCommand(show, 0, 0);

        Intent i = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull("快捷操作手动催题不能因为自动弹题关掉就静默无效", i);
        assertEquals(LimitActivity.class.getName(), i.getComponent().getClassName());
        assertEquals("锁屏页不能算作一轮", 3, Rules.roundsToday(ctx));
        assertFalse(QuizActivity.running);
    }

    @Test
    public void 已放行时手动催题仍弹次数已用完页() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.grantLimitPass(ctx);
        assertTrue("放行不等于额度恢复", Rules.quizExhausted(ctx));
        assertFalse("放行后不再自动锁屏", Rules.limitLocked(ctx));

        GuardService svc = Robolectric.setupService(GuardService.class);
        Intent show = new Intent(ctx, GuardService.class);
        show.setAction(GuardService.ACTION_SHOW_NOW);
        svc.onStartCommand(show, 0, 0);

        // v1.10.10：家长从「今天的次数已用完」点立即解锁回到桌面后，再点「立即弹一次题」
        // 想确认按钮生效，电视必须照样把「今天的次数已用完」页显示出来，而不是静默无反应。
        Intent i = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull("已放行也不该静默：手动催题要给出明确反馈", i);
        assertEquals(LimitActivity.class.getName(), i.getComponent().getClassName());
        assertTrue("这一页要带强制标记，按 HOME 逃到桌面后才会被拉回",
                i.getBooleanExtra(LimitActivity.EXTRA_FORCE, false));
        assertFalse("额度用满时不能改弹答题页", QuizActivity.running);
        assertEquals("锁屏页不算一轮", 3, Rules.roundsToday(ctx));
    }

    @Test
    public void 调高一轮后手动催题能真的答题且只吃一轮() throws Exception {
        // 真机报障：上限 26 / 已弹 26 时把轮数调成 27，点「立即弹一次题」屏幕闪一下、
        // 仍回到「今天的次数已用完」，而轮数变成了 27 —— 每调高 1 轮就被吃 1 轮，
        // 家长必须一次 +2 才能看到题。根因是 showQuiz() 先计轮再拉起，计完恰好等于上限，
        // 答题页 onCreate 的额度自查把这一轮当成废弃请求关掉了自己。
        rules(true, 4);
        rounds(3);   // 只差 1 轮

        GuardService svc = Robolectric.setupService(GuardService.class);
        Intent show = new Intent(ctx, GuardService.class);
        show.setAction(GuardService.ACTION_SHOW_NOW);
        svc.onStartCommand(show, 0, 0);

        Intent i = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull("额度还差一轮时必须弹答题页", i);
        assertEquals(QuizActivity.class.getName(), i.getComponent().getClassName());
        assertEquals("恰好用到上限", 4, Rules.roundsToday(ctx));
        assertTrue("这一轮已计入上限，页面得靠预留标记活下来", Rules.quizExhausted(ctx));

        ActivityController<QuizActivity> c =
                Robolectric.buildActivity(QuizActivity.class, i).create();
        assertFalse("当天最后一轮不能被额度自查关掉", c.get().isFinishing());
        assertTrue(QuizActivity.running);
        destroy(c);
    }

    @Test
    public void 最后一轮页面按HOME仍会被拉回() throws Exception {
        // v1.10.11：最后一轮一计完额度就是「用满」，而 ensureVisible 的旧闸门见到用满
        // 就拒绝拉回（怕残留页被顶回来）。结果是孩子按一次主菜单，这一页就再也回不到屏幕，
        // 这一轮白丢。带预留标记时必须在屏的这页照旧拉回。
        rules(true, 3);
        rounds(2);

        GuardService svc = Robolectric.setupService(GuardService.class);
        Intent show = new Intent(ctx, GuardService.class);
        show.setAction(GuardService.ACTION_SHOW_NOW);
        svc.onStartCommand(show, 0, 0);

        Intent launched = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull(launched);
        assertEquals(3, Rules.roundsToday(ctx));

        ActivityController<QuizActivity> c =
                Robolectric.buildActivity(QuizActivity.class, launched).create();
        assertFalse(c.get().isFinishing());
        c.pause();   // 按 HOME：页面退到后台，allowBringBack 置 true

        java.lang.reflect.Method ensure = GuardService.class
                .getDeclaredMethod("ensureVisibleNow", boolean.class);
        ensure.setAccessible(true);
        ensure.invoke(svc, false);

        Intent back = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull("最后一轮页面必须能被拉回前台", back);
        assertEquals(QuizActivity.class.getName(), back.getComponent().getClassName());
        destroy(c);
    }

    @Test
    public void 预留标记过期后迟到的答题页仍作废() throws Exception {
        rules(true, 3);
        rounds(3);   // 已用满
        // 模拟「10 秒前服务端计过一轮」的旧时间戳：窗口过期，迟到的启动请求必须作废
        Prefs.setRoundReservedAt(System.currentTimeMillis() - 60000L);

        ActivityController<QuizActivity> c = Robolectric.buildActivity(QuizActivity.class).create();
        assertTrue("过期预留不能放行排队中的请求", c.get().isFinishing());
        destroy(c);
    }

    @Test
    public void 额度未满时手动催题弹答题页() throws Exception {
        rules(true, 3);
        rounds(2);   // 上限 3 轮，今天只弹了 2 轮
        assertFalse(Rules.quizExhausted(ctx));

        GuardService svc = Robolectric.setupService(GuardService.class);
        Intent show = new Intent(ctx, GuardService.class);
        show.setAction(GuardService.ACTION_SHOW_NOW);
        svc.onStartCommand(show, 0, 0);

        Intent i = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull("额度没用完时手动催题要真的弹题", i);
        assertEquals(QuizActivity.class.getName(), i.getComponent().getClassName());
        assertEquals("真弹出才算一轮", 3, Rules.roundsToday(ctx));
        assertFalse("不该弹锁屏页", LimitActivity.running);
    }

    @Test
    public void 今日计数清零后额度恢复() throws Exception {
        rules(true, 8);
        rounds(8);
        assertTrue("先确认已用满", Rules.quizExhausted(ctx));

        Rules.resetTodayRounds(ctx);

        assertEquals("清零后今天从 0 轮开始", 0, Rules.roundsToday(ctx));
        assertFalse(Rules.quizExhausted(ctx));
        assertFalse("额度恢复后不该再锁屏", Rules.limitLocked(ctx));
    }

    @Test
    public void 总开关关闭时手动催题不锁屏() throws Exception {
        rules(true, 3);
        rounds(3);
        Prefs.setEnabled(false);   // 家长暂停拦截

        GuardService svc = Robolectric.setupService(GuardService.class);
        Intent show = new Intent(ctx, GuardService.class);
        show.setAction(GuardService.ACTION_SHOW_NOW);
        svc.onStartCommand(show, 0, 0);

        Intent i = Shadows.shadowOf(svc).getNextStartedActivity();
        if (i != null && i.getComponent() != null) {
            assertFalse("暂停拦截期间不该被锁屏页挡住",
                    LimitActivity.class.getName().equals(i.getComponent().getClassName()));
        }
    }

    @Test
    public void 强制锁屏页在自动弹题关闭时仍显示() throws Exception {
        rules(true, 3);
        rounds(3);
        Prefs.setAutoQuiz(false);
        assertFalse("自动弹题关掉后 limitLocked 为 false", Rules.limitLocked(ctx));

        Intent i = new Intent(ctx, LimitActivity.class);
        i.putExtra(LimitActivity.EXTRA_FORCE, true);
        ActivityController<LimitActivity> c =
                Robolectric.buildActivity(LimitActivity.class, i).create().resume();

        assertFalse("家长手动催出来的锁屏页不能自己退出", c.get().isFinishing());
        assertTrue(LimitActivity.running);
        assertTrue(LimitActivity.foreground);
        assertTrue("强制标记要供 ensureVisible 使用", LimitActivity.forceLocked);
        destroy(c);
        assertFalse("销毁后强制标记必须清掉", LimitActivity.forceLocked);
    }

    @Test
    public void 普通锁屏页在自动弹题关闭时会自动退出() throws Exception {
        rules(true, 3);
        rounds(3);
        Prefs.setAutoQuiz(false);

        ActivityController<LimitActivity> c =
                Robolectric.buildActivity(LimitActivity.class).create().resume();

        assertTrue("没带强制标记：自动弹题关掉时这一页不该挡人", c.get().isFinishing());
        destroy(c);
    }

    @Test
    public void 延迟送达的答题页启动请求直接作废() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.grantLimitPass(ctx);
        Prefs.setPending(true);

        ActivityController<QuizActivity> c = Robolectric.buildActivity(QuizActivity.class).create();
        assertTrue("用满后不该再创建答题页", c.get().isFinishing());
        assertFalse("onCreate 不能把 pending 又写成 true", Prefs.isPending());
        assertFalse(QuizActivity.running);
        destroy(c);
    }

    @Test
    public void 自由练习不受每日上限约束() throws Exception {
        JSONObject cfg = Rules.defaults();
        cfg.put("roundsLimitEnabled", true);
        cfg.put("roundsPerDay", 3);
        cfg.put("playMode", "practice");
        Rules.save(ctx, cfg);
        rounds(3);

        assertTrue(Rules.quizExhausted(ctx));
        ActivityController<QuizActivity> c = Robolectric.buildActivity(QuizActivity.class).create();
        assertFalse("家长带练的自由练习不该被每日上限挡住", c.get().isFinishing());
        assertTrue(QuizActivity.running);
        destroy(c);
    }

    @Test
    public void 桌面图标用满且已放行时不再跳答题页() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.grantLimitPass(ctx);

        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).create();
        assertTrue(c.get().isFinishing());
        Intent next = Shadows.shadowOf(c.get()).getNextStartedActivity();
        assertNull("放行不等于又能答题", next);
        destroy(c);
    }

    @Test
    public void 桌面图标用满且未放行时跳锁屏页() throws Exception {
        rules(true, 3);
        rounds(3);

        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).create();
        Intent next = Shadows.shadowOf(c.get()).getNextStartedActivity();
        assertNotNull("用满后点图标应该撞上锁屏页", next);
        assertEquals(LimitActivity.class.getName(), next.getComponent().getClassName());
        destroy(c);
    }

    // ---------------------------------------------------------------- v1.10.15 图标入口记账

    @Test
    public void 桌面图标进答题页也计一轮() throws Exception {
        rules(true, 3);
        rounds(0);
        assertFalse(Rules.quizExhausted(ctx));

        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).create();
        Intent next = Shadows.shadowOf(c.get()).getNextStartedActivity();
        assertNotNull(next);
        assertEquals(QuizActivity.class.getName(), next.getComponent().getClassName());
        assertEquals("图标进去的这一轮必须算进今日额度，否则反复点图标就能无限刷",
                1, Rules.roundsToday(ctx));
        assertTrue("要置 pending：按 HOME 出去才会被拉回", Prefs.isPending());
        assertTrue("要留预留时间戳，否则当天最后一轮会被答题页的额度自查吃掉",
                Prefs.roundReservedAt() > 0);
        destroy(c);
    }

    @Test
    public void 桌面图标反复点也刷不出额外轮数() throws Exception {
        rules(true, 1);
        rounds(0);

        ActivityController<MainActivity> first = Robolectric.buildActivity(MainActivity.class).create();
        assertEquals("第一次点图标吃掉唯一一轮", 1, Rules.roundsToday(ctx));
        assertTrue(Rules.quizExhausted(ctx));
        destroy(first);

        // 第二次点图标：额度已满，只能撞锁屏页，计数不能再涨
        ActivityController<MainActivity> second = Robolectric.buildActivity(MainActivity.class).create();
        Intent next = Shadows.shadowOf(second.get()).getNextStartedActivity();
        assertNotNull(next);
        assertEquals(LimitActivity.class.getName(), next.getComponent().getClassName());
        assertEquals("额度用满后再点图标不能计轮", 1, Rules.roundsToday(ctx));
        destroy(second);
    }

    @Test
    public void 拦截暂停时点图标不占额度() throws Exception {
        rules(true, 3);
        rounds(0);
        Prefs.setEnabled(false);

        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).create();
        Intent next = Shadows.shadowOf(c.get()).getNextStartedActivity();
        assertNotNull("家长暂停拦截时照样能进答题页", next);
        assertEquals(QuizActivity.class.getName(), next.getComponent().getClassName());
        assertEquals("暂停拦截期间不占每日额度", 0, Rules.roundsToday(ctx));
        destroy(c);
    }

    // ---------------------------------------------------------------- v1.10.16 快捷操作「今日轮数清零」

    @Test
    public void 清零后残留在屏上的次数用完页会被关掉() throws Exception {
        rules(true, 3);
        rounds(3);

        Intent i = new Intent(ctx, LimitActivity.class);
        i.putExtra(LimitActivity.EXTRA_FORCE, true);
        ActivityController<LimitActivity> c =
                Robolectric.buildActivity(LimitActivity.class, i).create().resume();
        assertFalse("先确认这张页确实挂在屏幕上", c.get().isFinishing());

        Rules.resetTodayRounds(ctx);
        GuardService.closeLimitIfDone(ctx);
        try {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        } catch (Throwable ignored) {
        }
        assertTrue("额度恢复后这张页应当场让开，而不是让孩子对着它等 20 秒看门狗",
                c.get().isFinishing());
        destroy(c);
    }

    @Test
    public void 额度还在用满时不会误关次数用完页() throws Exception {
        rules(true, 3);
        rounds(3);

        Intent i = new Intent(ctx, LimitActivity.class);
        i.putExtra(LimitActivity.EXTRA_FORCE, true);
        ActivityController<LimitActivity> c =
                Robolectric.buildActivity(LimitActivity.class, i).create().resume();

        GuardService.closeLimitIfDone(ctx);   // 没清零，额度照样满
        assertFalse("额度没恢复就不该关这张页", c.get().isFinishing());
        destroy(c);
    }

    // ---------------------------------------------------------------- 额度口径：4 轮到底能看多久

    @Test
    public void 最后一轮答完还留一个间隔再锁屏() throws Exception {
        rules(true, 1);      // 上限 1 轮，第 1 轮就是当天最后一轮
        rounds(0);

        GuardService svc = Robolectric.setupService(GuardService.class);
        Intent show = new Intent(ctx, GuardService.class);
        show.setAction(GuardService.ACTION_SHOW_NOW);
        svc.onStartCommand(show, 0, 1);
        assertEquals("这一轮已计进今日额度", 1, Rules.roundsToday(ctx));
        assertTrue(Rules.quizExhausted(ctx));
        Intent first = Shadows.shadowOf(svc).getNextStartedActivity();   // 先消费掉拉起答题页那条
        assertNotNull(first);
        assertEquals(QuizActivity.class.getName(), first.getComponent().getClassName());

        // 孩子把这 5 题答完（远超 10 秒预留窗口），通关后答题页 finish
        Prefs.setRoundReservedAt(0L);
        QuizActivity.running = false;
        QuizActivity.foreground = false;
        QuizActivity.allowBringBack = false;
        Intent passed = new Intent(ctx, GuardService.class);
        passed.setAction(GuardService.ACTION_QUIZ_PASSED);
        svc.onStartCommand(passed, 0, 2);
        assertFalse("通关后清 pending", Prefs.isPending());
        assertTrue("最后一轮答完要留一个收尾间隔，否则这一轮等于白答",
                Rules.limitGraceActive(ctx));

        // 守护服务下一次 15 秒轮询：收尾间隔内不许锁屏
        Intent tick = new Intent(ctx, GuardService.class);
        tick.setAction(GuardService.ACTION_TICK);
        svc.onStartCommand(tick, 0, 3);
        assertNull("收尾间隔内照常看电视，不该弹锁屏页",
                Shadows.shadowOf(svc).getNextStartedActivity());

        // 间隔走完（把结束时刻挪到过去模拟 15 分钟过去）
        Rules.armLimitGrace(ctx, System.currentTimeMillis() - 1000L);
        assertFalse(Rules.limitGraceActive(ctx));
        svc.onStartCommand(tick, 0, 4);
        Intent lock = Shadows.shadowOf(svc).getNextStartedActivity();
        assertNotNull("间隔到了就该锁屏", lock);
        assertEquals(LimitActivity.class.getName(), lock.getComponent().getClassName());
    }

    @Test
    public void 收尾间隔跨天就作废() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.armLimitGrace(ctx, System.currentTimeMillis() + 600000L);
        assertTrue(Rules.limitGraceActive(ctx));

        sp().edit().putString("rules_limit_grace_day", "2000-1-1").apply();
        assertFalse("跨天必须作废，否则第二天额度满着却整天不锁", Rules.limitGraceActive(ctx));
    }

    @Test
    public void 清零会顺手清掉收尾间隔() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.armLimitGrace(ctx, System.currentTimeMillis() + 600000L);

        Rules.resetTodayRounds(ctx);
        assertFalse("清零后额度已恢复，收尾间隔没有意义了", Rules.limitGraceActive(ctx));
    }

    @Test
    public void 收尾间隔内点图标不跳锁屏页() throws Exception {
        rules(true, 3);
        rounds(3);
        Rules.armLimitGrace(ctx, System.currentTimeMillis() + 600000L);

        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).create();
        assertTrue(c.get().isFinishing());
        assertNull("收尾间隔内电视本来就没锁，点图标不该撞锁屏页",
                Shadows.shadowOf(c.get()).getNextStartedActivity());
        destroy(c);
    }
}
