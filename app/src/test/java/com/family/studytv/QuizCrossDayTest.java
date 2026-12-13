package com.family.studytv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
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
 * v1.10.14：答题页跨天自查。
 *
 * <p>真机推演出来的漏洞：电视待机过夜，昨天的答题页还留在任务栈里。
 * 它那一轮已经算进昨天，今天唤醒后如果孩子继续答完，今天的计数仍是 0 ——
 * 等于每天白送一轮，而且页面上的题目、进度、时钟全是昨天的。
 *
 * <p>现在 showQuiz() 计轮时写下「这一轮归属哪天」，答题页在创建、回到前台、
 * 作答三个时刻各查一次；跨天就作废退出，交回守护服务按今天的额度重新出题。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class QuizCrossDayTest {

    private Context ctx;
    private ActivityController<QuizActivity> controller;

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
        Prefs.setSubjects("语文,英语");
        Rules.save(ctx, Rules.defaults());
        screenOn();
        resetFlags();
    }

    @After
    public void tearDown() {
        if (controller != null) {
            try {
                controller.pause().stop().destroy();
            } catch (Throwable ignored) {
            }
        }
        resetFlags();
        Prefs.setPending(false);
        Prefs.clearRoundDay();
        Rules.save(ctx, Rules.defaults());
    }

    @Test
    public void 跨天送达的答题页一创建就作废() {
        // 昨天那一轮：计过数、pending 还在（孩子关机逃避），页面跨天之后才被拉起
        Prefs.setRoundDay(dayKey(-1));
        Prefs.setPending(true);

        controller = Robolectric.buildActivity(QuizActivity.class).setup();

        assertTrue("昨天那一轮不该在今天还弹出来", controller.get().isFinishing());
        assertFalse("作废后不能让 pending 继续指着它", Prefs.isPending());
        assertEquals("归属日期要清掉，今天新弹的一轮重新记", "", Prefs.roundDay());
    }

    @Test
    public void 页面留在屏幕上跨过零点后唤醒会作废() {
        Prefs.setRoundDay(dayKey(0));
        controller = Robolectric.buildActivity(QuizActivity.class).setup();
        assertFalse("同一天的页面必须正常显示", controller.get().isFinishing());

        // 电视待机过夜：页面还在栈里，醒来时已经换了一天
        Prefs.setRoundDay(dayKey(-1));
        controller.pause().resume();

        assertTrue("昨天的题不该继续占着今天", controller.get().isFinishing());
        assertFalse(Prefs.isPending());
    }

    @Test
    public void 同一天的答题页不会被误杀() {
        Prefs.setRoundDay(dayKey(0));
        Prefs.setPending(true);

        controller = Robolectric.buildActivity(QuizActivity.class).setup();

        assertFalse("当天的答题页必须照常出现", controller.get().isFinishing());
        assertEquals(dayKey(0), Prefs.roundDay());
    }

    @Test
    public void 归属日期缺失时保守放行() {
        // 从旧版本升上来没有这条记录：不能因为「没记过」就把正常的一轮关掉
        Prefs.clearRoundDay();
        Prefs.setPending(true);

        controller = Robolectric.buildActivity(QuizActivity.class).setup();

        assertFalse(controller.get().isFinishing());
    }

    @Test
    public void 自由练习跨天照旧能练() throws Exception {
        JSONObject cfg = Rules.defaults();
        cfg.put("playMode", "practice");
        Rules.save(ctx, cfg);
        Prefs.setRoundDay(dayKey(-1));

        controller = Robolectric.buildActivity(QuizActivity.class).setup();

        assertFalse("自由练习不计轮数、不占额度，跨天也该能练",
                controller.get().isFinishing());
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
    }

    /** 与 Rules.todayKey() 同一格式（Y-M-D，不补零） */
    private static String dayKey(int offsetDays) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_MONTH, offsetDays);
        return c.get(Calendar.YEAR) + "-" + (c.get(Calendar.MONTH) + 1)
                + "-" + c.get(Calendar.DAY_OF_MONTH);
    }
}
