package com.family.studytv;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「管理规则」：家长在局域网后台设置的整套学习规则，参考 StudyOnTV 的 Rules 数据模型。
 *
 * <p>配置以一份 JSON 存在 studytv 偏好里，字段名尽量与参考项目一致，方便对照。
 * 这里分两类方法：
 * <ul>
 *   <li>纯计算（{@link #quizAllowedAt} / {@link #nextQuizAt} / {@link #inWindow} 等）：
 *       不碰 SharedPreferences，可直接单测；</li>
 *   <li>读写（{@link #get(Context)} / {@link #save(Context, JSONObject)} / 错题与轮数）：需要 Context。</li>
 * </ul>
 *
 * <p>本项目是「到点弹出全屏答题页 → 通关后退回电视继续计时」的模型，
 * 没有整机使用时长统计与系统设置拦截层，因此参考项目里依赖 UsageStats / 无障碍 /
 * 播放器的规则（免费时长、每日上限、强制休息、视频学习、星级奖励）不在本类里伪装实现。
 */
public final class Rules {

    /** 规则保存后广播：答题页收到即刻重读字号，不必等下一次重新创建 Activity */
    public static final String ACTION_CONFIG_CHANGED = "com.family.studytv.action.CONFIG_CHANGED";

    private static final String FILE = "studytv";
    private static final String KEY_CONFIG = "rules_json";
    private static final String KEY_VERSION = "rules_version";
    private static final String KEY_ROUND_DATE = "rules_round_date";
    private static final String KEY_ROUND_COUNT = "rules_round_count";
    private static final String KEY_WRONG_TOTAL = "rules_wrong_total";
    private static final String KEY_WRONG_DATE = "rules_wrong_date";
    private static final String KEY_WRONG_IDS = "rules_wrong_ids";
    /** 错题 → 答错时的轮次序号：{"q123": 47}，用于「至少隔 N 轮再出现」 */
    private static final String KEY_WRONG_MAP = "rules_wrong_map";
    /** 全局轮次序号，每抽一组题 +1（跨重启保留） */
    private static final String KEY_ROUND_SEQ = "rules_round_seq";
    /** 成长记录：错题 id → {"n":累计答错次数,"f":首次答错时间,"l":最近答错时间} */
    private static final String KEY_GROW_MAP = "rules_grow_map";
    /** 成长记录：累计答错次数（不清零，作为成长总量） */
    private static final String KEY_GROW_TOTAL = "rules_grow_total";
    /** 成长记录：答对后从错题集移出的题数（「已掌握」） */
    private static final String KEY_GROW_MASTERED = "rules_grow_mastered";
    /** 轮数用完锁屏：家长当天放行的日期（YYYY-M-D），跨天自动失效 */
    private static final String KEY_LIMIT_PASS_DATE = "rules_limit_pass_date";
    private static final String KEY_LIMIT_GRACE_UNTIL = "rules_limit_grace_until";
    private static final String KEY_LIMIT_GRACE_DAY = "rules_limit_grace_day";

    private static final int SLOTS_PER_DAY = 48;
    private static final int SLOT_MINUTES = 30;
    private static final int MAX_WRONG_IDS = 300;
    /** 老版本错题库迁移时用的「很久以前」轮次，保证升级后立刻可复习 */
    private static final int LEGACY_ROUND = -1000;

    private Rules() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------------ 默认值 / 存取

    /** 与参考项目 schema.ts 的 defaults 对齐；不适用的字段不写入。 */
    public static JSONObject defaults() {
        JSONObject o = new JSONObject();
        try {
            o.put("playMode", "round");              // round / streak / count / practice
            o.put("questionsPerRound", 5);
            o.put("passRatio", 1.0);                 // 1.0 = 全对才通关（保留题锁原有行为）
            o.put("shuffleOptions", true);
            o.put("wrongReviewSeconds", 5);
            o.put("fontScale", 100);
            o.put("roundsLimitEnabled", false);
            o.put("roundsPerDay", 8);
            o.put("sessionMinutes", 30);             // 通关后放行分钟，与「弹题间隔」同一个值
            o.put("scheduleMode", "control");        // control=只在可用时段弹题 / allow=可用时段免弹题
            o.put("allDay", true);
            o.put("windowStart", "18:30");
            o.put("windowEnd", "20:00");
            JSONArray week = new JSONArray();
            for (int d = 0; d < 7; d++) {
                week.put(repeat('1', SLOTS_PER_DAY));
            }
            o.put("weekSlots", week);
            o.put("quizSubjects", new JSONArray());  // 空 = 全部科目
            o.put("quizLevels", new JSONArray());    // 空 = 1-6 年级全部
            o.put("childSelectLevel", false);
            o.put("extraEnabled", false);
            o.put("wrongThreshold", 3);
            o.put("extraQuestions", 2);
            o.put("reviewEnabled", false);
            o.put("reviewGapRounds", 3);             // 错题至少隔 3 轮才再出现
            o.put("timePoints", new JSONArray());    // 网课时段：期间不弹题
            o.put("exemptWindows", new JSONArray());// 大人豁免：期间不弹题
            // v1.7.31 日历计划：按上学日 / 周末 / 法定假期分别套用弹题时段
            o.put("dayPlansEnabled", true);
            o.put("dayPlans", CalendarPlan.defaultPlans());
            o.put("calendarUrl", CalendarPlan.DEFAULT_URL);
            o.put("calendarOverrides", new JSONObject());
            // v1.9.0 AI 错题讲解：默认关闭——题目会发到云端，必须家长主动填 Key 并打开
            o.put("aiEnabled", false);
            o.put("aiBaseUrl", "https://api.deepseek.com/v1");
            o.put("aiApiKey", "");
            o.put("aiModel", "deepseek-chat");
            o.put("aiTimeoutSeconds", 20);
            o.put("aiDetail", 2);   // AI 讲解详细程度：1 简明 / 2 标准 / 3 详细
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 读配置；任何字段缺失都用默认值补齐，老版本升级不会崩。 */
    public static JSONObject get(Context c) {
        JSONObject o = defaults();
        try {
            String raw = sp(c).getString(KEY_CONFIG, "");
            if (raw != null && raw.length() > 0) {
                JSONObject saved = new JSONObject(raw);
                for (java.util.Iterator<String> it = saved.keys(); it.hasNext(); ) {
                    String k = it.next();
                    o.put(k, saved.get(k));
                }
            }
        } catch (Throwable ignored) {
        }
        // 日历数据不写进规则 JSON：内置表 + Prefs 里的同步缓存合并后注入，判定永远用最新一份。
        // 后台 POST 回来的 cfg 不带这个字段，sanitize 也不会把它落盘。
        try {
            o.put("calendarDays", CalendarPlan.mergedDays(Prefs.calendarDays()));
        } catch (Throwable ignored) {
        }
        return o;
    }

    public static int version(Context c) {
        return sp(c).getInt(KEY_VERSION, 1);
    }

    /**
     * 首页「参数设置」直接写 Prefs，而答题页的题量与出题范围读的是规则配置。
     * 把两边共享的四个字段从 Prefs 回写进规则 JSON，避免首页改完被规则页的旧值覆盖。
     */
    public static synchronized void syncFromPrefs(Context c) {
        try {
            JSONObject o = get(c);
            o.put("questionsPerRound", Math.max(1, Math.min(100, Prefs.quizCount())));
            o.put("sessionMinutes", Math.max(1, Math.min(720, Prefs.intervalMinutes())));
            JSONArray subs = new JSONArray();
            String s = Prefs.subjects();
            if (s != null) {
                for (String v : s.split(",")) {
                    if (v.trim().length() > 0) {
                        subs.put(v.trim());
                    }
                }
            }
            o.put("quizSubjects", subs);
            JSONArray lv = new JSONArray();
            String g = Prefs.grades();
            if (g != null) {
                for (String v : g.split(",")) {
                    if (v.trim().length() > 0) {
                        lv.put(v.trim());
                    }
                }
            }
            o.put("quizLevels", lv);
            SharedPreferences.Editor e = sp(c).edit();
            e.putString(KEY_CONFIG, o.toString());
            e.putInt(KEY_VERSION, version(c) + 1);
            e.apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 保存整份规则：白名单字段 + 逐项夹取范围，防止网页端传进畸形值把服务弄崩。
     * 范围（科目/年级）同时写回 Prefs，保证旧「参数设置」页与规则页看到的是同一份数据。
     */
    public static synchronized JSONObject save(Context c, JSONObject in) {
        JSONObject prev = get(c);
        JSONObject o = sanitize(in == null ? new JSONObject() : in);
        // API Key 是打码回写的（后台只拿到 sk-****abcd）：说明家长没动这个输入框，
        // 沿用设备上原来的 Key，不能把打码串当成真 Key 存进去。
        try {
            String k = o.optString("aiApiKey", "");
            if (AiExplain.isMasked(k)) {
                o.put("aiApiKey", prev.optString("aiApiKey", ""));
            }
        } catch (Throwable ignored) {
        }
        SharedPreferences.Editor e = sp(c).edit();
        e.putString(KEY_CONFIG, o.toString());
        e.putInt(KEY_VERSION, version(c) + 1);
        e.apply();
        try {
            Prefs.setQuizCount(o.getInt("questionsPerRound"));
            Prefs.setIntervalMinutes(o.getInt("sessionMinutes"));
            // 空数组表示「全部」，必须一并写回空串，否则规则页清空筛选后旧的科目/年级仍在生效
            JSONArray subs = o.optJSONArray("quizSubjects");
            if (subs != null) {
                Prefs.setSubjects(join(strList(subs), ","));
            }
            JSONArray lv = o.optJSONArray("quizLevels");
            if (lv != null) {
                Prefs.setGrades(join(strList(lv), ","));
            }
        } catch (Throwable ignored) {
        }
        // 显式广播（限定本应用包）：答题页是 singleInstance，保存规则后不会自己重建，
        // 必须由这里主动通知它刷新字号，否则家长改「学习页字号」要等到下次冷启动才看得见。
        try {
            c.sendBroadcast(new Intent(ACTION_CONFIG_CHANGED).setPackage(c.getPackageName()));
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 只校验 / 补默认值，不落盘（给单测和 API 回显用）。 */
    public static JSONObject sanitize(JSONObject in) {
        JSONObject o = defaults();
        try {
            if (in == null) {
                return o;
            }
            str(o, in, "playMode", "round", "streak", "count", "practice");
            num(o, in, "questionsPerRound", 1, 100);
            ratio(o, in);
            bool(o, in, "shuffleOptions");
            num(o, in, "wrongReviewSeconds", 0, 300);
            num(o, in, "fontScale", 75, 200);
            bool(o, in, "roundsLimitEnabled");
            num(o, in, "roundsPerDay", 1, 100);
            num(o, in, "sessionMinutes", 1, 720);
            str(o, in, "scheduleMode", "control", "allow");
            bool(o, in, "allDay");
            time(o, in, "windowStart");
            time(o, in, "windowEnd");
            week(o, in);
            arr(o, in, "quizSubjects");
            arr(o, in, "quizLevels");
            bool(o, in, "childSelectLevel");
            bool(o, in, "extraEnabled");
            num(o, in, "wrongThreshold", 1, 100);
            num(o, in, "extraQuestions", 1, 100);
            bool(o, in, "reviewEnabled");
            num(o, in, "reviewGapRounds", 1, 20);
            windows(o, in, "timePoints");
            windows(o, in, "exemptWindows");
            // v1.7.31 日历计划：日计划走时间白名单，手动覆盖走日期白名单
            bool(o, in, "dayPlansEnabled");
            o.put("dayPlans", CalendarPlan.sanitizePlans(in.optJSONObject("dayPlans")));
            o.put("calendarOverrides",
                    CalendarPlan.sanitizeOverrides(in.optJSONObject("calendarOverrides")));
            strUrl(o, in);
            // AI 讲解配置：URL / 模型 / Key 都只接受合理长度的文本，避免畸形值打进网络请求
            bool(o, in, "aiEnabled");
            aiText(o, in, "aiBaseUrl", 300);
            aiText(o, in, "aiModel", 80);
            aiText(o, in, "aiApiKey", 300);
            num(o, in, "aiTimeoutSeconds", 5, 60);
            num(o, in, "aiDetail", 1, 3);
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 网络日历地址模板：只接受 http/https，且限制长度，避免畸形 URL 打进网络请求 */
    private static void strUrl(JSONObject o, JSONObject in) {
        try {
            if (!in.has("calendarUrl")) {
                return;
            }
            String v = in.optString("calendarUrl", "").trim();
            if (v.length() <= 300 && (v.length() == 0
                    || v.startsWith("http://") || v.startsWith("https://"))) {
                o.put("calendarUrl", v);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * AI 配置文本字段：裁空白 + 限长；Base URL 只认 http(s) 并去掉末尾斜杠。
     *
     * <p>超长或协议不对时保留原值而不是截断 —— 截断出来的半截 Key 比「没改」更难排查。
     */
    private static void aiText(JSONObject o, JSONObject in, String k, int max) {
        try {
            if (!in.has(k)) {
                return;
            }
            String v = in.optString(k, "").trim();
            if (v.length() > max) {
                return;
            }
            if ("aiBaseUrl".equals(k)) {
                if (v.length() == 0
                        || (!v.startsWith("http://") && !v.startsWith("https://"))) {
                    return;   // 留空 / 协议不对都不覆盖原值
                }
                while (v.endsWith("/")) {
                    v = v.substring(0, v.length() - 1);
                }
            }
            o.put(k, v);
        } catch (Throwable ignored) {
        }
    }

    private static void str(JSONObject o, JSONObject in, String k, String... allowed) {
        try {
            String v = in.optString(k, "");
            for (String a : allowed) {
                if (a.equals(v)) {
                    o.put(k, a);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void num(JSONObject o, JSONObject in, String k, int min, int max) {
        try {
            if (!in.has(k)) {
                return;
            }
            int v = in.optInt(k, o.optInt(k));
            o.put(k, Math.max(min, Math.min(max, v)));
        } catch (Throwable ignored) {
        }
    }

    private static void ratio(JSONObject o, JSONObject in) {
        try {
            if (!in.has("passRatio")) {
                return;
            }
            double v = in.optDouble("passRatio", o.optDouble("passRatio", 1.0));
            if (Double.isNaN(v)) {
                return;
            }
            o.put("passRatio", Math.max(0.1d, Math.min(1.0d, v)));
        } catch (Throwable ignored) {
        }
    }

    private static void bool(JSONObject o, JSONObject in, String k) {
        try {
            if (in.has(k)) {
                o.put(k, in.optBoolean(k, o.optBoolean(k)));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void time(JSONObject o, JSONObject in, String k) {
        try {
            if (!in.has(k)) {
                return;
            }
            String v = in.optString(k, "");
            if (QuietHours.parse(v) >= 0) {
                o.put(k, v);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void arr(JSONObject o, JSONObject in, String k) {
        try {
            if (!in.has(k)) {
                return;
            }
            JSONArray a = in.optJSONArray(k);
            if (a == null) {
                return;
            }
            JSONArray clean = new JSONArray();
            for (int i = 0; i < a.length() && clean.length() < 40; i++) {
                Object v = a.opt(i);
                if (v instanceof String && ((String) v).length() <= 24) {
                    clean.put(v);
                } else if (v instanceof Integer || v instanceof Long) {
                    clean.put(String.valueOf(v));
                }
            }
            o.put(k, clean);
        } catch (Throwable ignored) {
        }
    }

    private static void week(JSONObject o, JSONObject in) {
        try {
            JSONArray a = in.optJSONArray("weekSlots");
            if (a == null || a.length() != 7) {
                return;
            }
            JSONArray clean = new JSONArray();
            for (int d = 0; d < 7; d++) {
                String s = a.optString(d, "");
                if (s.length() != SLOTS_PER_DAY || !s.matches("[01]{48}")) {
                    s = repeat('0', SLOTS_PER_DAY);
                }
                clean.put(s);
            }
            o.put("weekSlots", clean);
        } catch (Throwable ignored) {
        }
    }

    /** 网课时段 / 大人豁免：{id,name,days:[0..6],start:"HH:mm",end:"HH:mm"} */
    private static void windows(JSONObject o, JSONObject in, String k) {
        try {
            JSONArray a = in.optJSONArray(k);
            if (a == null) {
                return;
            }
            JSONArray clean = new JSONArray();
            for (int i = 0; i < a.length() && clean.length() < 50; i++) {
                Object raw = a.opt(i);
                if (!(raw instanceof JSONObject)) {
                    continue;
                }
                JSONObject w = (JSONObject) raw;
                String s = w.optString("start", "");
                String e = w.optString("end", "");
                if (QuietHours.parse(s) < 0 || QuietHours.parse(e) < 0 || s.equals(e)) {
                    continue;
                }
                JSONArray days = w.optJSONArray("days");
                if (days == null || days.length() == 0) {
                    continue;
                }
                JSONArray ds = new JSONArray();
                for (int d = 0; d < days.length(); d++) {
                    int v = days.optInt(d, -1);
                    if (v >= 0 && v <= 6) {
                        ds.put(v);
                    }
                }
                if (ds.length() == 0) {
                    continue;
                }
                JSONObject item = new JSONObject();
                item.put("id", w.optString("id", ""));
                item.put("name", w.optString("name", "未命名").substring(0,
                        Math.min(20, w.optString("name", "未命名").length())));
                item.put("days", ds);
                item.put("start", s);
                item.put("end", e);
                clean.put(item);
            }
            o.put(k, clean);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 纯计算：时段

    /** Calendar 的周日=1 … 周六=7，这里转成 0=周一 … 6=周日 */
    public static int weekIndex(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ts);
        int d = c.get(Calendar.DAY_OF_WEEK) - Calendar.MONDAY;
        return d < 0 ? d + 7 : d;
    }

    /** 当天第几分钟（0-1439） */
    public static int minuteOfDay(long ts) {
        return QuietHours.minuteOfDay(ts);
    }

    /** 单个时段时间窗口，支持跨午夜；start==end 视为无效 */
    public static boolean inWindow(long ts, int startMin, int endMin) {
        return QuietHours.inWindow(minuteOfDay(ts), startMin, endMin);
    }

    /** 一周 48 格（30 分钟一格）的可用时段是否命中此刻 */
    public static boolean weekSlotOn(JSONArray slots, long ts) {
        if (slots == null || slots.length() != 7) {
            return true;
        }
        String day = slots.optString(weekIndex(ts), "");
        if (day.length() != SLOTS_PER_DAY) {
            return true;
        }
        int slot = minuteOfDay(ts) / SLOT_MINUTES;
        return day.charAt(slot) == '1';
    }

    /**
     * 具名窗口（网课时段 / 大人豁免）是否命中。
     * 跨午夜时 days 表示「窗口开始那天」；例如周六 22:00–周日 07:00 只勾选周六。
     * 为了让家长按直觉勾选「周六、周日」也能覆盖，额外接受「结束日的星期」命中前一天窗口。
     */
    public static boolean inNamedWindow(JSONArray windows, long ts) {
        if (windows == null) {
            return false;
        }
        int today = weekIndex(ts);
        int yesterday = (today + 6) % 7;
        int now = minuteOfDay(ts);
        for (int i = 0; i < windows.length(); i++) {
            JSONObject w = windows.optJSONObject(i);
            if (w == null) {
                continue;
            }
            int s = QuietHours.parse(w.optString("start", ""));
            int e = QuietHours.parse(w.optString("end", ""));
            if (s < 0 || e < 0 || s == e) {
                continue;
            }
            JSONArray days = w.optJSONArray("days");
            if (days == null) {
                continue;
            }
            boolean dayHit = false;
            for (int d = 0; d < days.length(); d++) {
                if (days.optInt(d, -1) == today) {
                    dayHit = true;
                    break;
                }
            }
            // 同一天的窗口（不跨午夜）
            if (dayHit && QuietHours.inWindow(now, s, e)) {
                return true;
            }
            // 跨午夜窗口的后半段落在今天：要求昨天被勾选，且今天是结束日
            if (s > e) {
                boolean prevHit = false;
                for (int d = 0; d < days.length(); d++) {
                    if (days.optInt(d, -1) == yesterday) {
                        prevHit = true;
                        break;
                    }
                }
                if (prevHit && now < e) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 生效的「可用时段」：allDay 时全天；否则按起止时间或周计划。 */
    public static boolean inActiveWindow(JSONObject cfg, long ts) {
        if (cfg == null) {
            return true;
        }
        if (cfg.optBoolean("allDay", true)) {
            return true;
        }
        // 起止时间是每天的基础范围，周计划表（7×48 格）再按 30 分钟细化，两者取交集。
        // 默认周计划表全亮，等价于「只按起止时间」；点「清空」后整周都不弹题。
        int s = QuietHours.parse(cfg.optString("windowStart", ""));
        int e = QuietHours.parse(cfg.optString("windowEnd", ""));
        boolean inRange = s < 0 || e < 0 || s == e || inWindow(ts, s, e);
        return inRange && weekSlotOn(cfg.optJSONArray("weekSlots"), ts);
    }

    /**
     * 此刻是否允许自动弹题。
     * 优先级（由高到低）：免打扰 / 大人豁免 / 网课时段 → 一律不弹；其后看可用时段与「时段用途」。
     * 总开关 enabled / autoQuiz 由调用方先判断。
     */
    public static boolean quizAllowedAt(JSONObject cfg, long ts,
                                        boolean quietEnabled, int quietStart, int quietEnd) {
        if (cfg == null) {
            cfg = defaults();
        }
        if (quietEnabled && QuietHours.inQuiet(ts, quietStart, quietEnd)) {
            return false;
        }
        if (inNamedWindow(cfg.optJSONArray("exemptWindows"), ts)) {
            return false;
        }
        if (inNamedWindow(cfg.optJSONArray("timePoints"), ts)) {
            return false;
        }
        // v1.7.31：日历计划开启时接管「可用时段」，按上学日 / 周末 / 法定假期分别判定；
        // 关掉则完全回到旧的 allDay + 起止时间 + 周计划表逻辑，老配置不受影响。
        if (cfg.optBoolean("dayPlansEnabled", false)) {
            return CalendarPlan.quizAllowedAt(cfg, ts);
        }
        boolean active = inActiveWindow(cfg, ts);
        // control = 只在可用时段内需要先答题；allow = 可用时段是自由观看时间，其余时间才弹题
        boolean control = !"allow".equals(cfg.optString("scheduleMode", "control"));
        return control ? active : !active;
    }

    /**
     * 把时刻顺延到下一次允许弹题的整分钟，最多找 8 天。
     * 用于 dueAt 对齐和非唤醒闹钟，保证待机中的电视不会在禁止时段被点亮。
     */
    public static long nextQuizAt(JSONObject cfg, long ts,
                                  boolean quietEnabled, int quietStart, int quietEnd) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ts);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        c.add(Calendar.MINUTE, 1);
        for (int i = 0; i < 8 * 24 * 60; i++) {
            long t = c.getTimeInMillis();
            if (quizAllowedAt(cfg, t, quietEnabled, quietStart, quietEnd)) {
                return t;
            }
            c.add(Calendar.MINUTE, 1);
        }
        return ts + 24L * 3600 * 1000;
    }

    /** 常用封装：把「下一次弹题时刻」对齐到规则允许的最近时刻。 */
    public static long alignDue(Context c, long raw) {
        JSONObject cfg = get(c);
        boolean q = Prefs.quietEnabled();
        int qs = Prefs.quietStartMin();
        int qe = Prefs.quietEndMin();
        return quizAllowedAt(cfg, raw, q, qs, qe) ? raw : nextQuizAt(cfg, raw, q, qs, qe);
    }

    /**
     * 给后台诊断卡片用：此刻到底会不会弹题、为什么。
     * 顺序与 quizAllowedAt 完全一致，家长不用再猜「时间计划有没有生效」。
     */
    public static String explainNow(Context c, long ts) {
        JSONObject cfg = get(c);
        boolean q = Prefs.quietEnabled();
        int qs = Prefs.quietStartMin();
        int qe = Prefs.quietEndMin();
        if (q && QuietHours.inQuiet(ts, qs, qe)) {
            return "免打扰时段，不弹题";
        }
        if (inNamedWindow(cfg.optJSONArray("exemptWindows"), ts)) {
            return "命中按星期的「大人豁免」，不弹题";
        }
        if (inNamedWindow(cfg.optJSONArray("timePoints"), ts)) {
            return "命中网课时段，不弹题";
        }
        if (cfg.optBoolean("dayPlansEnabled", false)) {
            return CalendarPlan.explain(cfg, ts);
        }
        return quizAllowedAt(cfg, ts, q, qs, qe)
                ? "旧版时间计划：此刻允许弹题"
                : "旧版时间计划：此刻在可用时段之外，不弹题";
    }

    // ------------------------------------------------------------------ 每日轮数 / 加练 / 错题库

    /** 今天的日期键（{@code Y-M-D}），供答题页做跨天自查 */
    public static String todayKey() {
        return today(System.currentTimeMillis());
    }

    private static String today(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ts);
        return c.get(Calendar.YEAR) + "-" + (c.get(Calendar.MONTH) + 1) + "-" + c.get(Calendar.DAY_OF_MONTH);
    }

    public static int roundsToday(Context c) {
        SharedPreferences p = sp(c);
        return today(System.currentTimeMillis()).equals(p.getString(KEY_ROUND_DATE, ""))
                ? p.getInt(KEY_ROUND_COUNT, 0) : 0;
    }

    /**
     * 把「今天已弹多少轮」清零（v1.10.14）。
     *
     * <p>家长临时想让孩子今天从头开始、或者自己测试时用。
     * 只动今天的计数，不碰「今日已放行」标记 —— 次数归零之后额度本来就恢复了，
     * 锁屏与否由 {@link #limitLocked(Context)} 自己算。
     */
    public static void resetTodayRounds(Context c) {
        sp(c).edit().putString(KEY_ROUND_DATE, today(System.currentTimeMillis()))
                .putInt(KEY_ROUND_COUNT, 0)
                .remove(KEY_LIMIT_GRACE_UNTIL).remove(KEY_LIMIT_GRACE_DAY).apply();
    }

    public static void noteRound(Context c) {
        SharedPreferences p = sp(c);
        String d = today(System.currentTimeMillis());
        int n = d.equals(p.getString(KEY_ROUND_DATE, "")) ? p.getInt(KEY_ROUND_COUNT, 0) : 0;
        p.edit().putString(KEY_ROUND_DATE, d).putInt(KEY_ROUND_COUNT, n + 1).apply();
    }

    public static boolean roundsLeft(Context c, JSONObject cfg) {
        if (!cfg.optBoolean("roundsLimitEnabled", false)) {
            return true;
        }
        return roundsToday(c) < Math.max(1, cfg.optInt("roundsPerDay", 8));
    }

    /** 每日上限轮数（已做范围钳制，1–100） */
    public static int roundsPerDay(JSONObject cfg) {
        return Math.max(1, Math.min(100, cfg == null ? 8 : cfg.optInt("roundsPerDay", 8)));
    }

    // ------------------------------------------------------------------ 轮数用完锁屏（v1.8.1）
    //
    // 「每日轮数上限」原来只是「今天不再弹题」，电视照看。打开总开关后语义升级为
    // 用满即锁屏：电视一唤醒就显示「今天的次数已用完」整屏，到次日 0 点自动恢复。
    // 家长当天要放行，可以在手机后台点「立即解锁」，或在锁屏页连按 5 次上键输管理密码。

    /** 今天是否已经用满（不看家长放行，纯计数） */
    public static boolean limitReached(Context c, JSONObject cfg) {
        return !roundsLeft(c, cfg);
    }

    /** 家长今天是否已经手动解除过锁屏 */
    public static boolean limitPassedToday(Context c) {
        return today(System.currentTimeMillis()).equals(sp(c).getString(KEY_LIMIT_PASS_DATE, ""));
    }

    /** 此刻是否该显示锁屏页：开了上限 + 今天已用满 + 家长今天没放行 */
    public static boolean limitLocked(Context c) {
        // 总开关 / 自动弹题关掉时什么都不做：家长暂停拦截期间不该被锁屏页挡住
        if (!Prefs.isEnabled() || !Prefs.autoQuiz()) {
            return false;
        }
        JSONObject cfg = get(c);
        return cfg.optBoolean("roundsLimitEnabled", false)
                && limitReached(c, cfg)
                && !limitPassedToday(c);
    }

    /**
     * 今日弹题额度是否已用满（只看开关与计数，<b>不看家长是否放行</b>）。
     *
     * <p>v1.10.3：家长「立即解锁」只解除「次数用完」的整屏锁，不解除额度本身。
     * 旧代码把所有弹题入口的闸门都写成 {@link #limitLocked(Context)}，而它包含
     * 「家长今天没放行」这个条件；家长一解锁它就变 false，于是补弹 / 开机补题 /
     * 后台「立即弹一次」/ 桌面图标又继续出题并计轮数（真机上限 16 却弹到 23 轮）。
     * 所有「今天还能不能出题」的判断一律走这里，锁屏与否只由 limitLocked 决定。
     */
    public static boolean quizExhausted(Context c) {
        JSONObject cfg = get(c);
        return cfg.optBoolean("roundsLimitEnabled", false) && limitReached(c, cfg);
    }

    /** 家长手动放行：今天余下时间不再锁屏，也不再弹题；跨天自动恢复 */
    public static void grantLimitPass(Context c) {
        sp(c).edit().putString(KEY_LIMIT_PASS_DATE, today(System.currentTimeMillis())).apply();
    }

    // ------------------------------------------------------------------ 最后一轮的收尾间隔（v1.10.17）
    //
    // 额度是在「这一轮弹出」时就已经计满的（先计轮再拉页面）。于是 4 轮 × 15 分钟
    // 以前只有 45 分钟能看：第 4 轮一答完，下一次 15 秒轮询就撞额度闸门整屏锁掉，
    // 最后一轮等于白答。现在通关那一刻留一个「收尾间隔」，间隔内不锁屏，
    // 到了才锁 —— 4 轮真正换满 4 段观看时间。

    /**
     * 记下「最后一轮已答完，收到某个时刻为止不锁屏」。
     *
     * @param untilMs 收尾间隔结束的绝对时刻（建议 {@code now + interval}，
     *                不要用对齐后的 dueAt —— 那可能被顺延到第二天的可用时段）
     */
    public static void armLimitGrace(Context c, long untilMs) {
        sp(c).edit().putLong(KEY_LIMIT_GRACE_UNTIL, untilMs)
                .putString(KEY_LIMIT_GRACE_DAY, todayKey()).apply();
    }

    /** 收尾间隔是否有效：只认今天记下的那条，跨过 0 点自动作废 */
    public static boolean limitGraceActive(Context c) {
        long until = sp(c).getLong(KEY_LIMIT_GRACE_UNTIL, 0L);
        if (until <= 0L) {
            return false;
        }
        return todayKey().equals(sp(c).getString(KEY_LIMIT_GRACE_DAY, ""))
                && System.currentTimeMillis() < until;
    }

    /** 收尾间隔结束时刻（没记过返回 0），供锁屏页/后台说明剩余时间 */
    public static long limitGraceUntil(Context c) {
        return limitGraceActive(c) ? sp(c).getLong(KEY_LIMIT_GRACE_UNTIL, 0L) : 0L;
    }

    public static void clearLimitGrace(Context c) {
        sp(c).edit().remove(KEY_LIMIT_GRACE_UNTIL).remove(KEY_LIMIT_GRACE_DAY).apply();
    }

    /** 改规则（比如调高每日轮数）时清掉放行标记，让新上限立刻生效 */
    public static void clearLimitPass(Context c) {
        sp(c).edit().remove(KEY_LIMIT_PASS_DATE).apply();
    }

    /** 锁屏页底部小字：「每日 8 轮 · 今天已弹 8 轮」 */
    public static String limitFootnote(Context c, JSONObject cfg) {
        return "每日 " + roundsPerDay(cfg) + " 轮 · 今天已弹 " + roundsToday(c) + " 轮";
    }

    /** 锁屏页副标题：跨天清零，所以固定是明天 0 点 */
    public static String limitResetText() {
        return "明天 00:00 恢复";
    }

    // ------------------------------------------------------------------ 轮次 / 间隔重复
    //
    // 一轮 = 屏幕上抽好的一组题。全局轮次序号每抽一组 +1，跨重启保留。
    // 答错的题记下「答错时是第几轮」，之后必须等满 N 轮（默认 3 轮）才允许再出现，
    // 避免刚错完就原题重现、孩子靠记答案通过。

    /** 当前轮次序号（最近一次抽组的序号；还没抽过题时为 0） */
    public static int roundSeq(Context c) {
        return sp(c).getInt(KEY_ROUND_SEQ, 0);
    }

    /** 开始新的一轮：序号 +1 并返回，供抽题与错题记账共用同一个轮次 */
    public static synchronized int nextRoundSeq(Context c) {
        int n = roundSeq(c) + 1;
        sp(c).edit().putInt(KEY_ROUND_SEQ, n).apply();
        return n;
    }

    /** 规则里的「错题冷却轮数」：至少隔几轮才再出现，默认 3，范围 1–20 */
    public static int reviewGap(JSONObject cfg) {
        int g = cfg == null ? 3 : cfg.optInt("reviewGapRounds", 3);
        return Math.max(1, Math.min(20, g));
    }

    /** 错题 → 答错轮次。老版本只存了 id 列表，迁移成轮次 0（立刻可复习，不改变老用户体感） */
    private static org.json.JSONObject wrongMap(Context c) {
        SharedPreferences p = sp(c);
        String raw = p.getString(KEY_WRONG_MAP, "");
        org.json.JSONObject map = new org.json.JSONObject();
        try {
            if (raw != null && raw.trim().length() > 0) {
                map = new org.json.JSONObject(raw);
            }
        } catch (Throwable ignored) {
        }
        if (map.length() == 0) {
            // 迁移老格式：rules_wrong_ids 是纯 id 的逗号串
            String legacy = p.getString(KEY_WRONG_IDS, "");
            if (legacy != null && legacy.length() > 0) {
                for (String id : legacy.split(",")) {
                    if (id != null && id.trim().length() > 0) {
                        try {
                            // 老数据没有轮次，写成很早以前（立刻可复习），不改变升级前的体感
                            map.put(id.trim(), LEGACY_ROUND);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (map.length() > 0) {
                    p.edit().putString(KEY_WRONG_MAP, map.toString())
                            .putString(KEY_WRONG_IDS, "").apply();
                }
            }
        }
        return map;
    }

    private static void writeWrongMap(Context c, org.json.JSONObject map) {
        sp(c).edit().putString(KEY_WRONG_MAP, map.toString())
                .putString(KEY_WRONG_IDS, "").apply();
    }

    public static void noteWrong(Context c, String id) {
        if (id == null || id.length() == 0) {
            return;
        }
        SharedPreferences p = sp(c);
        String d = today(System.currentTimeMillis());
        int n = d.equals(p.getString(KEY_WRONG_DATE, "")) ? p.getInt(KEY_WRONG_TOTAL, 0) : 0;
        org.json.JSONObject map = wrongMap(c);
        try {
            map.put(id, roundSeq(c));
        } catch (Throwable ignored) {
        }
        if (map.length() > MAX_WRONG_IDS) {
            // 超量时丢最早答错的那几道（轮次最小）
            java.util.List<String> keys = new ArrayList<String>();
            for (java.util.Iterator<String> it = map.keys(); it.hasNext(); ) {
                keys.add(it.next());
            }
            while (keys.size() > MAX_WRONG_IDS) {
                String oldest = keys.get(0);
                int oldestRound = Integer.MAX_VALUE;
                for (String k : keys) {
                    int r = map.optInt(k, 0);
                    if (r < oldestRound) {
                        oldestRound = r;
                        oldest = k;
                    }
                }
                map.remove(oldest);
                keys.remove(oldest);
            }
        }
        writeWrongMap(c, map);
        p.edit().putString(KEY_WRONG_DATE, d)
                .putInt(KEY_WRONG_TOTAL, n + 1)
                .apply();
        // 成长记录：累计这道题错了几次、首次与最近答错时间
        noteGrow(c, id);
    }

    public static void clearWrong(Context c, String id) {
        if (id == null || id.length() == 0) {
            return;
        }
        org.json.JSONObject map = wrongMap(c);
        if (map.has(id)) {
            map.remove(id);
            writeWrongMap(c, map);
            // 答对了：移出错题集，计入「已掌握」
            dropGrow(c, id);
            sp(c).edit().putInt(KEY_GROW_MASTERED, growMastered(c) + 1).apply();
        }
    }

    /** 家长在「成长记录」里手动移除一道错题：只移出错题集，不算孩子已掌握 */
    public static void dropWrong(Context c, String id) {
        if (id == null || id.length() == 0) {
            return;
        }
        org.json.JSONObject map = wrongMap(c);
        if (map.has(id)) {
            map.remove(id);
            writeWrongMap(c, map);
        }
        dropGrow(c, id);
    }

    /** 家长手动清空错题库（间隔重复重新开始） */
    public static void clearWrongPool(Context c) {
        sp(c).edit().putString(KEY_WRONG_IDS, "")
                .putString(KEY_WRONG_MAP, "")
                .putString(KEY_GROW_MAP, "")
                .putInt(KEY_WRONG_TOTAL, 0)
                .putString(KEY_WRONG_DATE, "")
                .apply();
    }

    // ------------------------------------------------------------------ 成长记录
    // 错题集本身仍然用 KEY_WRONG_MAP 存（它管「隔 N 轮再出现」），这里单独记
    // 「这道题错了几次 / 首次、最近什么时候错」。分开存的好处是不动冷却的读取口径，
    // 老设备升级上来也不需要迁移：没有计数的历史错题一律按「错过 1 次」显示。

    private static org.json.JSONObject growMap(Context c) {
        try {
            String raw = sp(c).getString(KEY_GROW_MAP, "");
            if (raw != null && raw.trim().length() > 0) {
                return new org.json.JSONObject(raw);
            }
        } catch (Throwable ignored) {
        }
        return new org.json.JSONObject();
    }

    private static void writeGrowMap(Context c, org.json.JSONObject map) {
        sp(c).edit().putString(KEY_GROW_MAP, map.toString()).apply();
    }

    private static int growMastered(Context c) {
        return Math.max(0, sp(c).getInt(KEY_GROW_MASTERED, 0));
    }

    private static int growWrongTotal(Context c) {
        return Math.max(0, sp(c).getInt(KEY_GROW_TOTAL, 0));
    }

    /** 记一次答错：次数 +1，最近时间刷新，首次时间只在第一次写入 */
    private static void noteGrow(Context c, String id) {
        long now = System.currentTimeMillis();
        org.json.JSONObject map = growMap(c);
        try {
            org.json.JSONObject e = map.optJSONObject(id);
            if (e == null) {
                e = new org.json.JSONObject();
                e.put("f", now);
            }
            e.put("n", e.optInt("n", 0) + 1);
            e.put("l", now);
            map.put(id, e);
        } catch (Throwable ignored) {
            return;
        }
        writeGrowMap(c, map);
        sp(c).edit().putInt(KEY_GROW_TOTAL, growWrongTotal(c) + 1).apply();
    }

    private static void dropGrow(Context c, String id) {
        org.json.JSONObject map = growMap(c);
        if (map.has(id)) {
            map.remove(id);
            writeGrowMap(c, map);
        }
    }

    /**
     * 成长记录快照：当前错题集（按最近答错时间倒序）+ 累计答错次数 + 已掌握题数。
     * 题目详情（题干 / 选项 / 正确答案）由调用方用题库补，这里只管计数与时间。
     */
    public static org.json.JSONObject growth(Context c) {
        org.json.JSONObject pool = wrongMap(c);
        org.json.JSONObject grow = growMap(c);
        final org.json.JSONObject items = new org.json.JSONObject();
        for (java.util.Iterator<String> it = pool.keys(); it.hasNext(); ) {
            String id = it.next();
            org.json.JSONObject e = grow.optJSONObject(id);
            org.json.JSONObject o = new org.json.JSONObject();
            try {
                o.put("id", id);
                o.put("n", e == null ? 1 : Math.max(1, e.optInt("n", 1)));
                o.put("first", e == null ? 0L : e.optLong("f", 0L));
                o.put("last", e == null ? 0L : e.optLong("l", 0L));
                o.put("round", pool.optInt(id, 0));
                items.put(id, o);
            } catch (Throwable ignored) {
            }
        }
        java.util.List<org.json.JSONObject> list =
                new ArrayList<org.json.JSONObject>();
        for (java.util.Iterator<String> it = items.keys(); it.hasNext(); ) {
            list.add(items.optJSONObject(it.next()));
        }
        java.util.Collections.sort(list, new java.util.Comparator<org.json.JSONObject>() {
            @Override
            public int compare(org.json.JSONObject a, org.json.JSONObject b) {
                long la = a == null ? 0L : a.optLong("last", 0L);
                long lb = b == null ? 0L : b.optLong("last", 0L);
                if (la == lb) {
                    int na = a == null ? 0 : a.optInt("n", 0);
                    int nb = b == null ? 0 : b.optInt("n", 0);
                    return nb - na;
                }
                return lb > la ? 1 : (lb < la ? -1 : 0);
            }
        });
        org.json.JSONArray arr = new org.json.JSONArray();
        for (org.json.JSONObject o : list) {
            arr.put(o);
        }
        org.json.JSONObject out = new org.json.JSONObject();
        try {
            out.put("items", arr);
            out.put("active", arr.length());
            out.put("wrongTotal", growWrongTotal(c));
            out.put("mastered", growMastered(c));
            out.put("reviewGapRounds", reviewGap(get(c)));
            out.put("roundSeq", roundSeq(c));
        } catch (Throwable ignored) {
        }
        return out;
    }


    /** 全部错题 id（含还在冷却期的），用于后台显示错题总量 */
    public static Set<String> wrongIds(Context c) {
        LinkedHashSet<String> out = new LinkedHashSet<String>();
        for (java.util.Iterator<String> it = wrongMap(c).keys(); it.hasNext(); ) {
            out.add(it.next());
        }
        return out;
    }

    /** 到期的错题：距上次答错已满 gap 轮，可以重新出现 */
    public static Set<String> dueWrongIds(Context c, int gap) {
        int now = roundSeq(c);
        int g = Math.max(1, Math.min(20, gap));
        LinkedHashSet<String> out = new LinkedHashSet<String>();
        org.json.JSONObject map = wrongMap(c);
        for (java.util.Iterator<String> it = map.keys(); it.hasNext(); ) {
            String id = it.next();
            int r = map.optInt(id, 0);
            if (now - r >= g) {
                out.add(id);
            }
        }
        return out;
    }

    /** 还在冷却期（未满 gap 轮）的错题：本轮抽题必须避开 */
    public static Set<String> coolingIds(Context c, int gap) {
        Set<String> all = wrongIds(c);
        all.removeAll(dueWrongIds(c, gap));
        return all;
    }

    /** 单题是否已过冷却期 */
    public static boolean wrongDue(Context c, String id, int gap) {
        if (id == null) {
            return false;
        }
        org.json.JSONObject map = wrongMap(c);
        if (!map.has(id)) {
            return true;   // 不在错题库里 = 不在冷却
        }
        return roundSeq(c) - map.optInt(id, 0) >= Math.max(1, Math.min(20, gap));
    }

    /** 今天累计答错的题数（用于「答错累计加练」） */
    public static int wrongToday(Context c) {
        SharedPreferences p = sp(c);
        return today(System.currentTimeMillis()).equals(p.getString(KEY_WRONG_DATE, ""))
                ? p.getInt(KEY_WRONG_TOTAL, 0) : 0;
    }

    /** 累计答错到阈值后，每组额外加练几题 */
    public static int extraQuestions(Context c, JSONObject cfg) {
        if (!cfg.optBoolean("extraEnabled", false)) {
            return 0;
        }
        int threshold = Math.max(1, cfg.optInt("wrongThreshold", 3));
        int each = Math.max(1, cfg.optInt("extraQuestions", 2));
        int groups = wrongToday(c) / threshold;
        return Math.min(20, groups * each);
    }

    public static int questionCount(Context c, JSONObject cfg) {
        return Math.max(1, Math.min(100,
                cfg.optInt("questionsPerRound", 5) + extraQuestions(c, cfg)));
    }

    // ------------------------------------------------------------------ 小工具

    public static List<String> strList(JSONArray a) {
        List<String> out = new ArrayList<String>();
        if (a == null) {
            return out;
        }
        for (int i = 0; i < a.length(); i++) {
            String s = a.optString(i, "");
            if (s.length() > 0) {
                out.add(s);
            }
        }
        return out;
    }

    public static String join(List<String> v, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : v) {
            if (sb.length() > 0) {
                sb.append(sep);
            }
            sb.append(s);
        }
        return sb.toString();
    }

    private static String repeat(char ch, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(ch);
        }
        return sb.toString();
    }
}
