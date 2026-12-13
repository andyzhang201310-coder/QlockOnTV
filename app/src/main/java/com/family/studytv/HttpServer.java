package com.family.studytv;

import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 极简局域网 HTTP 服务：手机/电脑连同一个 WiFi 打开 http://电视IP:端口 即可管理。
 * 微信「扫一扫」直接打开同一地址，无需装 App。
 */
public class HttpServer {

    private static final int MAX_BODY = 8 * 1024 * 1024;

    /** 登录后下发的会话 Cookie 名 */
    private static final String COOKIE_NAME = "st_session";
    /** 会话有效期（自登录起算，12 小时） */
    private static final long SESSION_TTL_MS = 12 * 60 * 60 * 1000L;
    /** 连续输错几次后锁定 */
    private static final int LOGIN_MAX_FAILS = 5;
    /** 锁定时长 */
    private static final long LOGIN_LOCK_MS = 30 * 1000L;

    private final Context ctx;
    private final int port;

    /** token → 过期时间戳。登录态只存在内存，重启电视后需重新登录 */
    private final Map<String, Long> sessions = new HashMap<String, Long>();
    private final java.security.SecureRandom random = new java.security.SecureRandom();

    private final Object loginLock = new Object();
    private int loginFails = 0;
    private long loginLockUntil = 0;

    private volatile boolean running = false;
    private volatile String error = "";
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public HttpServer(Context ctx, int port) {
        this.ctx = ctx.getApplicationContext();
        this.port = port;
    }

    public String error() {
        return error;
    }

    public void start() {
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "studytv-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Throwable ignored) {
        }
        serverSocket = null;
    }

    // ------------------------------------------------------------------ 主循环

    private void loop() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port));
            serverSocket = ss;
            error = "";
        } catch (Throwable e) {
            error = "端口 " + port + " 启动失败：" + e.getMessage();
            running = false;
            return;
        }
        while (running) {
            try {
                final Socket socket = serverSocket.accept();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(socket);
                    }
                }, "studytv-req");
                t.setDaemon(true);
                t.start();
            } catch (Throwable e) {
                if (running) {
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(20000);
            InputStream in = socket.getInputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.trim().length() == 0) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String target = parts[1];

            Map<String, String> headers = new HashMap<String, String>();
            String line;
            int guard = 0;
            while ((line = readLine(in)) != null && line.length() > 0 && guard++ < 120) {
                int c = line.indexOf(':');
                if (c > 0) {
                    headers.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
                }
            }

            int len = 0;
            try {
                len = Integer.parseInt(headers.get("content-length"));
            } catch (Throwable ignored) {
            }
            byte[] body = new byte[0];
            if (len > 0) {
                int n = Math.min(len, MAX_BODY);
                body = new byte[n];
                int off = 0;
                while (off < n) {
                    int r = in.read(body, off, n - off);
                    if (r < 0) {
                        break;
                    }
                    off += r;
                }
            }

            String path = target;
            String query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                query = target.substring(qi + 1);
            }
            path = decode(path);
            Map<String, String> params = parseQuery(query);

            route(socket, method, path, params, headers, new String(body, "UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ 路由

    private void route(Socket socket, String method, String path, Map<String, String> params,
                       Map<String, String> headers, String body) throws Exception {

        if (method.equals("OPTIONS")) {
            respond(socket, 204, "text/plain; charset=utf-8", new byte[0]);
            return;
        }

        // ---- 登录 / 登出（唯一不需要登录态的两个接口）
        if (path.equals("/api/login") && method.equals("POST")) {
            long lockLeft = loginLockRemainMs();
            if (lockLeft > 0) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "密码错误次数过多，请 " + ((lockLeft + 999) / 1000) + " 秒后再试");
                respondJson(socket, 429, err.toString());
                return;
            }
            String pin = "";
            try {
                pin = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body)
                        .optString("pin", "").trim();
            } catch (Throwable ignored) {
            }
            if (!pin.equals(Prefs.pin())) {
                noteLoginFail();
                // 放慢失败响应，降低脚本爆破速度
                try {
                    Thread.sleep(400);
                } catch (InterruptedException ignored) {
                }
                unauthorized(socket);
                return;
            }
            noteLoginOk();
            String token = newSession();
            respond(socket, 200, "application/json; charset=utf-8",
                    "{\"ok\":true}".getBytes("UTF-8"),
                    COOKIE_NAME + "=" + token + "; Path=/; Max-Age=" + (SESSION_TTL_MS / 1000)
                            + "; HttpOnly; SameSite=Lax");
            return;
        }

        if (path.equals("/api/logout") && method.equals("POST")) {
            dropSession(headers);
            respond(socket, 200, "application/json; charset=utf-8",
                    "{\"ok\":true}".getBytes("UTF-8"),
                    COOKIE_NAME + "=; Path=/; Max-Age=0");
            return;
        }

        // 品牌图属于公开资源：登录页也要显示，所以放在鉴权判断之前。
        // favicon.ico 复用同一张 PNG，浏览器标签页也能看到新 logo。
        if (path.equals("/logo.png") || path.equals("/favicon.ico")) {
            byte[] img = readAssetBytes("logo.png");
            if (img == null) {
                respond(socket, 404, "text/plain; charset=utf-8", new byte[0]);
                return;
            }
            respond(socket, 200, "image/png", img);
            return;
        }

        boolean logged = hasSession(headers);
        boolean pinOk = auth(params, headers, body);
        boolean authed = logged || pinOk;

        if (path.equals("/") || path.equals("/index.html") || path.equals("/admin")) {
            // 没登录只能看到登录页；?pin= 是为了兼容禁用 Cookie 的内嵌浏览器
            String asset = authed ? "admin.html" : "login.html";
            respond(socket, 200, "text/html; charset=utf-8", readAsset(asset).getBytes("UTF-8"));
            return;
        }

        if (path.equals("/rules.html") || path.equals("/rules")) {
            // v1.7.16：管理规则不再是独立页面，统一进 admin.html 的「规则管理」分区。
            // 旧书签 / 旧二维码仍指向这里，直接回同一份单页，老 hash（#time 等）由页面自己映射。
            String asset = authed ? "admin.html" : "login.html";
            respond(socket, 200, "text/html; charset=utf-8", readAsset(asset).getBytes("UTF-8"));
            return;
        }

        if (path.equals("/api/state")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            respondJson(socket, 200, stateJson().toString());
            return;
        }

        // ---- 管理规则（参考 StudyOnTV 的 /api/config：GET 读整份、POST 存整份）
        if (path.equals("/api/rules")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            if (method.equals("GET")) {
                JSONObject o = new JSONObject();
                JSONObject ruleCfg = Rules.get(ctx);
                o.put("ok", true);
                o.put("version", Rules.version(ctx));
                o.put("config", maskedConfig(ruleCfg));
                o.put("roundsToday", Rules.roundsToday(ctx));
                o.put("roundsPerDay", Rules.roundsPerDay(ruleCfg));
                o.put("limitLocked", Rules.limitLocked(ctx));
                o.put("limitPassedToday", Rules.limitPassedToday(ctx));
                o.put("wrongToday", Rules.wrongToday(ctx));
                int gap = Rules.reviewGap(ruleCfg);
                o.put("reviewDue", Rules.wrongIds(ctx).size());
                o.put("reviewReady", Rules.dueWrongIds(ctx, gap).size());
                o.put("reviewGapRounds", gap);
                o.put("roundSeq", Rules.roundSeq(ctx));
                // AI 讲解状态：后台据此显示「已就绪 / 未配置」与解析缓存条数
                o.put("aiReady", AiExplain.ready(ruleCfg));
                o.put("aiCached", AiExplain.cacheSize(ctx));
                respondJson(socket, 200, o.toString());
                return;
            }
            if (method.equals("POST") || method.equals("PUT")) {
                try {
                    JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                    if (in.has("config")) {
                        in = in.getJSONObject("config");
                    }
                    JSONObject cfg = Rules.save(ctx, in);
                    long now = System.currentTimeMillis();
                    // v1.8.1：改了「轮数上限 / 每日轮数」就等于重新定了规矩，
                    // 之前的「今天已放行」作废，否则家长调高上限后电视还是不进锁屏。
                    if (in.has("roundsPerDay") || in.has("roundsLimitEnabled")) {
                        Rules.clearLimitPass(ctx);
                    }
                    // 时段规则变了：保留原有计时起点，只把落在禁用时段的那一轮顺延到新的允许时刻
                    long due = Prefs.dueAt();
                    long base = due > now ? due : now;
                    Prefs.setDueAtAlignedTo(base, Rules.alignDue(ctx, base));
                    GuardService.start(ctx, new Intent(ctx, GuardService.class)
                            .setAction(GuardService.ACTION_RULE_CHANGED));
                    JSONObject ok = new JSONObject();
                    ok.put("ok", true);
                    ok.put("version", Rules.version(ctx));
                    ok.put("config", maskedConfig(cfg));
                    respondJson(socket, 200, ok.toString());
                } catch (Throwable e) {
                    JSONObject err = new JSONObject();
                    err.put("ok", false);
                    err.put("error", String.valueOf(e.getMessage()));
                    respondJson(socket, 400, err.toString());
                }
                return;
            }
        }

        if (path.equals("/api/rules/reset") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            Rules.clearWrongPool(ctx);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            respondJson(socket, 200, ok.toString());
            return;
        }

        // ---- 日历计划（v1.7.31）：日类型诊断 / 网络同步 / 手动标记日期
        if (path.equals("/api/calendar") && method.equals("GET")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            JSONObject o = new JSONObject();
            JSONObject cfg = Rules.get(ctx);
            long calNow = System.currentTimeMillis();
            String type = CalendarPlan.dayType(cfg, calNow);
            o.put("ok", true);
            o.put("url", cfg.optString("calendarUrl", CalendarPlan.DEFAULT_URL));
            o.put("syncAt", Prefs.calendarSyncAt());
            o.put("syncStatus", Prefs.calendarSyncStatus());
            o.put("days", cfg.optJSONArray("calendarDays"));
            o.put("builtinCount", CalendarPlan.builtinDays().length());
            o.put("overrides", cfg.optJSONObject("calendarOverrides"));
            o.put("todayDate", CalendarPlan.dateKey(calNow));
            o.put("todayType", type);
            o.put("todayTypeName", CalendarPlan.typeName(type));
            o.put("dayPlansEnabled", cfg.optBoolean("dayPlansEnabled", false));
            o.put("allowedNow", Rules.quizAllowedAt(cfg, calNow, Prefs.quietEnabled(),
                    Prefs.quietStartMin(), Prefs.quietEndMin()));
            o.put("reason", Rules.explainNow(ctx, calNow));
            o.put("nextQuizAt", Rules.alignDue(ctx, calNow));
            respondJson(socket, 200, o.toString());
            return;
        }

        if (path.equals("/api/calendar/clear") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            Prefs.setCalendarDays("");
            Prefs.setCalendarSyncAt(0L);
            Prefs.setCalendarSyncStatus("已恢复内置日历（2027 年官方安排）");
            GuardService.start(ctx, new Intent(ctx, GuardService.class)
                    .setAction(GuardService.ACTION_RULE_CHANGED));
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            respondJson(socket, 200, ok.toString());
            return;
        }

        if (path.equals("/api/calendar/sync") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                String url = in.optString("url",
                        Rules.get(ctx).optString("calendarUrl", CalendarPlan.DEFAULT_URL));
                String status = CalendarPlan.sync(ctx, url);
                // 日历数据可能改变今天的允许时段，立刻重排闹钟
                GuardService.start(ctx, new Intent(ctx, GuardService.class)
                        .setAction(GuardService.ACTION_RULE_CHANGED));
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("syncStatus", status);
                ok.put("syncAt", Prefs.calendarSyncAt());
                respondJson(socket, 200, ok.toString());
            } catch (Throwable e) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", String.valueOf(e.getMessage()));
                respondJson(socket, 400, err.toString());
            }
            return;
        }

        if (path.equals("/api/calendar/override") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                String date = in.optString("date", "").trim();
                String type = in.optString("type", "").trim();
                JSONObject cfg = Rules.get(ctx);
                JSONObject ov = cfg.optJSONObject("calendarOverrides");
                if (ov == null) {
                    ov = new JSONObject();
                }
                if (type.length() == 0 || "auto".equals(type) || "null".equals(type)) {
                    ov.remove(date);
                } else {
                    ov.put(date, type);
                }
                cfg.put("calendarOverrides", ov);
                JSONObject saved = Rules.save(ctx, cfg);
                GuardService.start(ctx, new Intent(ctx, GuardService.class)
                        .setAction(GuardService.ACTION_RULE_CHANGED));
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("overrides", saved.optJSONObject("calendarOverrides"));
                respondJson(socket, 200, ok.toString());
            } catch (Throwable e) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", String.valueOf(e.getMessage()));
                respondJson(socket, 400, err.toString());
            }
            return;
        }

        // ---- 学习统计：按题型累计答题 / 错题，后台出柱状图与雷达图
        if (path.equals("/api/stats")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            respondJson(socket, 200, StudyStats.snapshot(ctx).toString());
            return;
        }

        if (path.equals("/api/stats/reset") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            StudyStats.reset(ctx);
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            respondJson(socket, 200, ok.toString());
            return;
        }

        // ---- 成长记录：当前错题集（错了多少次 / 首次与最近时间）+ 累计答错 + 已掌握
        if (path.equals("/api/growth") && method.equals("GET")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            JSONObject o = Rules.growth(ctx);
            JSONArray raw = o.optJSONArray("items");
            List<JSONObject> list = new ArrayList<JSONObject>();
            java.util.Set<String> wanted = new java.util.HashSet<String>();
            for (int i = 0; raw != null && i < raw.length(); i++) {
                JSONObject it = raw.optJSONObject(i);
                if (it != null) {
                    list.add(it);
                    wanted.add(it.optString("id", ""));
                }
            }
            // 一次遍历题库把需要的题都捞出来，避免按 id 逐个线性扫（24704 题 × 300 条会很慢）
            Map<String, QuestionBank.Question> found = new HashMap<String, QuestionBank.Question>();
            if (!wanted.isEmpty()) {
                for (QuestionBank.Question q : QuestionBank.get().all()) {
                    if (wanted.contains(q.id)) {
                        found.put(q.id, q);
                    }
                }
            }
            JSONArray items = new JSONArray();
            for (JSONObject it : list) {
                QuestionBank.Question q = found.get(it.optString("id", ""));
                try {
                    if (q != null) {
                        it.put("subject", q.subject);
                        it.put("grade", q.grade);
                        it.put("q", q.q);
                        it.put("label", q.label());
                        it.put("stars", q.stars());
                        it.put("difficulty", q.difficulty);
                        it.put("answer", q.answer);
                        it.put("answerText", q.answer >= 0 && q.answer < q.options.size()
                                ? q.options.get(q.answer) : "");
                        it.put("options", new JSONArray(q.options));
                        it.put("missing", false);
                    } else {
                        it.put("label", "题库里已没有这道题");
                        it.put("q", "（这道题已被删除或替换，可以在成长记录里移除）");
                        it.put("missing", true);
                    }
                } catch (Throwable ignored) {
                }
                items.put(it);
            }
            try {
                o.put("items", items);
                o.put("active", items.length());
                o.put("wrongToday", Rules.wrongToday(ctx));
                o.put("ok", true);
            } catch (Throwable ignored) {
            }
            respondJson(socket, 200, o.toString());
            return;
        }

        if (path.equals("/api/growth/remove") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                Rules.dropWrong(ctx, in.optString("id", ""));
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                respondJson(socket, 200, ok.toString());
            } catch (Throwable e) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", String.valueOf(e.getMessage()));
                respondJson(socket, 400, err.toString());
            }
            return;
        }

        if (path.equals("/api/questions")) {
            if (method.equals("GET")) {
                // 题库里有正确答案，未登录不给看
                if (!authed) {
                    unauthorized(socket);
                    return;
                }
                respondJson(socket, 200, bankJson().toString(2));
                return;
            }
            if (method.equals("POST")) {
                if (!authed) {
                    unauthorized(socket);
                    return;
                }
                String json = body == null ? "" : body.trim();
                try {
                    if (json.startsWith("{")) {
                        JSONObject o = new JSONObject(json);
                        if (o.has("json")) {
                            json = o.getString("json");
                        } else if (o.has("questions")) {
                            json = new JSONObject().put("questions", o.get("questions")).toString();
                        }
                    }
                    QuestionBank.get().save(json);
                    JSONObject ok = new JSONObject();
                    ok.put("ok", true);
                    ok.put("count", QuestionBank.get().count());
                    respondJson(socket, 200, ok.toString());
                } catch (Throwable e) {
                    JSONObject err = new JSONObject();
                    err.put("ok", false);
                    err.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
                    respondJson(socket, 400, err.toString());
                }
                return;
            }
        }

        // ---- 题库：分页浏览 / 单题增删改 / 备份（v1.7.20）
        // 后台不再一次拉整份 5 MB JSON 进页面，改成按页取 20 条；改动只提交单题。
        if (path.equals("/api/bank/list") && method.equals("GET")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                String sub = params.get("subject") == null ? "" : params.get("subject").trim();
                int grade = intOf(params.get("grade"), -1);
                int star = intOf(params.get("star"), -1);
                String kw = params.get("q") == null ? "" : params.get("q").trim();
                int offset = Math.max(0, intOf(params.get("offset"), 0));
                int limit = intOf(params.get("limit"), 20);
                if (limit <= 0 || limit > 200) {
                    limit = 20;
                }
                List<QuestionBank.Question> items =
                        QuestionBank.get().query(sub, grade, star, kw, offset, limit);
                int total = QuestionBank.get().queryCount(sub, grade, star, kw);

                JSONArray arr = new JSONArray();
                for (QuestionBank.Question q : items) {
                    arr.put(questionJson(q));
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("total", total);
                o.put("offset", offset);
                o.put("limit", limit);
                o.put("allCount", QuestionBank.get().count());
                o.put("items", arr);
                respondJson(socket, 200, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/save") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                JSONArray oa = in.optJSONArray("options");
                List<String> opts = new ArrayList<String>();
                if (oa != null) {
                    for (int i = 0; i < oa.length(); i++) {
                        opts.add(oa.optString(i, ""));
                    }
                }
                QuestionBank.Question q = QuestionBank.get().saveOne(
                        in.optString("id", ""),
                        in.optString("subject", ""),
                        in.optInt("grade", 0),
                        in.optString("q", ""),
                        opts,
                        in.optInt("answer", -1),
                        in.optInt("difficulty", 0),
                        intOf(in.optString("index", "-1"), -1));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("question", questionJson(q));
                o.put("count", QuestionBank.get().count());
                respondJson(socket, 200, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/delete") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                boolean ok = QuestionBank.get().deleteOne(
                        in.optString("id", ""), intOf(in.optString("index", "-1"), -1));
                JSONObject o = new JSONObject();
                o.put("ok", ok);
                o.put("count", QuestionBank.get().count());
                if (!ok) {
                    o.put("error", "没找到这道题，可能已被删除");
                }
                respondJson(socket, ok ? 200 : 400, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/backup") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject item = QuestionBank.get().backupNow();
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("backup", item);
                o.put("items", QuestionBank.get().backups());
                respondJson(socket, 200, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/backups") && method.equals("GET")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("items", QuestionBank.get().backups());
                o.put("size", QuestionBank.get().size());
                o.put("modified", QuestionBank.get().modifiedAt());
                o.put("count", QuestionBank.get().count());
                respondJson(socket, 200, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/restore-file") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                QuestionBank.get().restoreBackupFile(in.optString("name", ""));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("count", QuestionBank.get().count());
                respondJson(socket, 200, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/delete-backup") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                boolean ok = QuestionBank.get().deleteBackupFile(in.optString("name", ""));
                JSONObject o = new JSONObject();
                o.put("ok", ok);
                o.put("items", QuestionBank.get().backups());
                respondJson(socket, ok ? 200 : 400, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/restore-builtin") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                int n = QuestionBank.get().restoreBuiltin();
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("count", n);
                o.put("items", QuestionBank.get().backups());
                respondJson(socket, 200, o.toString());
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/bank/export") && method.equals("GET")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                String json = QuestionBank.get().exportJson();
                byte[] bytes = (json == null ? "{\"questions\":[]}" : json).getBytes("UTF-8");
                respondDownload(socket, "questions-" + new java.text.SimpleDateFormat(
                        "yyyyMMdd-HHmm", java.util.Locale.US).format(new java.util.Date()) + ".json",
                        bytes);
            } catch (Throwable e) {
                respondError(socket, e);
            }
            return;
        }

        if (path.equals("/api/settings") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            try {
                JSONObject in = new JSONObject(body == null || body.trim().length() == 0 ? "{}" : body);
                String reissueCookie = null;
                if (in.has("enabled")) {
                    Prefs.setEnabled(in.optBoolean("enabled", true));
                }
                if (in.has("intervalMinutes")) {
                    Prefs.setIntervalMinutes(in.optInt("intervalMinutes", Prefs.intervalMinutes()));
                }
                if (in.has("quizCount")) {
                    Prefs.setQuizCount(in.optInt("quizCount", Prefs.quizCount()));
                }
                if (in.has("bootQuiz")) {
                    Prefs.setBootQuiz(in.optBoolean("bootQuiz", true));
                }
                // 自动弹窗总开关 + 免打扰时段
                if (in.has("autoQuiz")) {
                    Prefs.setAutoQuiz(in.optBoolean("autoQuiz", true));
                }
                // 护眼配色：Theme.normalize 会把非法值回落到默认；Prefs.setTheme 里广播给答题页
                if (in.has("theme")) {
                    Prefs.setTheme(in.optString("theme", Theme.DEFAULT));
                }
                if (in.has("quietEnabled")) {
                    Prefs.setQuietEnabled(in.optBoolean("quietEnabled", false));
                }
                if (in.has("quietStart") || in.has("quietEnd")) {
                    int qs = in.has("quietStart")
                            ? QuietHours.parse(in.optString("quietStart", ""))
                            : Prefs.quietStartMin();
                    int qe = in.has("quietEnd")
                            ? QuietHours.parse(in.optString("quietEnd", ""))
                            : Prefs.quietEndMin();
                    if (qs >= 0 && qe >= 0) {
                        Prefs.setQuietRange(qs, qe);
                    }
                }
                if (in.has("subjects")) {
                    Prefs.setSubjects(in.optString("subjects", Prefs.subjects()));
                }
                if (in.has("grades")) {
                    Object gv = in.opt("grades");
                    if (gv instanceof JSONArray) {
                        StringBuilder sb = new StringBuilder();
                        JSONArray arr = (JSONArray) gv;
                        for (int k = 0; k < arr.length(); k++) {
                            if (sb.length() > 0) {
                                sb.append(',');
                            }
                            sb.append(arr.optInt(k, 0));
                        }
                        Prefs.setGrades(sb.toString());
                    } else {
                        Prefs.setGrades(in.optString("grades", Prefs.grades()));
                    }
                }
                if (in.has("pin")) {
                    String p = in.optString("pin", "").trim();
                    if (p.length() >= 4 && !p.equals(Prefs.pin())) {
                        Prefs.setPin(p);
                        // 密码变了：踢掉所有已登录设备，只给当前这台重发会话
                        dropAllSessions();
                        reissueCookie = COOKIE_NAME + "=" + newSession()
                                + "; Path=/; Max-Age=" + (SESSION_TTL_MS / 1000)
                                + "; HttpOnly; SameSite=Lax";
                    }
                }
                // 防卸载：开关 / 禁止恢复出厂 / 改卸载码（改码必须校验原码）
                if (in.has("uninstallGuard")) {
                    Prefs.setUninstallGuard(in.optBoolean("uninstallGuard", Prefs.uninstallGuard()));
                }
                if (in.has("blockFactoryReset")) {
                    Prefs.setBlockFactoryReset(in.optBoolean("blockFactoryReset", Prefs.blockFactoryReset()));
                }
                if (in.has("uninstallPin")) {
                    String np = in.optString("uninstallPin", "").trim();
                    String old = in.optString("oldUninstallPin", "").trim();
                    if (np.length() > 0) {
                        if (!UninstallCode.isAcceptable(np)) {
                            JSONObject err = new JSONObject();
                            err.put("ok", false);
                            err.put("error", "卸载码需 4~12 位数字或字母");
                            respondJson(socket, 400, err.toString());
                            return;
                        }
                        if (!Prefs.verifyUninstallPin(old)) {
                            long left = Prefs.uninstallLockRemainMs();
                            JSONObject err = new JSONObject();
                            err.put("ok", false);
                            err.put("error", left > 0
                                    ? "原卸载码错误，已临时锁定 " + UninstallCode.describeLock(left)
                                    : "原卸载码不正确（出厂默认 246810）");
                            respondJson(socket, 403, err.toString());
                            return;
                        }
                        Prefs.setUninstallPin(np);
                    }
                }
                boolean portChanged = false;
                if (in.has("port")) {
                    int np = in.optInt("port", Prefs.port());
                    if (np >= 1024 && np <= 65500 && np != Prefs.port()) {
                        Prefs.setPort(np);
                        portChanged = true;
                    }
                }
                // 首页改的题量 / 间隔 / 科目 / 年级要同步回规则页，
                // 否则答题页按 Rules.questionCount() 出题时会用回规则里的旧值
                if (in.has("intervalMinutes") || in.has("quizCount")
                        || in.has("subjects") || in.has("grades")) {
                    Rules.syncFromPrefs(ctx);
                }
                // 管理台改成「改一项就自动保存」后，每次落盘都重置倒计时会让孩子刚放行就重新计时。
                // keepDue=true 表示只更新参数、保留原有计时起点，仅把落在禁用时段的那一轮顺延。
                boolean keepDue = in.optBoolean("keepDue", false);
                if (keepDue) {
                    long due = Prefs.dueAt();
                    if (due > 0) {
                        long aligned = Rules.alignDue(ctx, due);
                        if (aligned != due) {
                            Prefs.setDueAtAlignedTo(due, aligned);
                        }
                    }
                } else {
                    // 参数变更后从当前时间重新计时（落在免打扰时段则顺延到时段结束）
                    Prefs.setDueAtAligned(System.currentTimeMillis() + Prefs.intervalMinutes() * 60000L);
                }
                Intent i = new Intent(ctx, GuardService.class);
                i.setAction(portChanged ? GuardService.ACTION_RELOAD
                        : (keepDue ? GuardService.ACTION_RULE_CHANGED : GuardService.ACTION_RESCHEDULE));
                GuardService.start(ctx, i);
                boolean locked = DeviceGuard.sync(ctx);

                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("port", Prefs.port());
                ok.put("uninstallBlocked", locked);
                ok.put("isDeviceOwner", DeviceGuard.isDeviceOwner(ctx));
                respondJson(socket, 200, ok.toString(), reissueCookie);
            } catch (Throwable e) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", String.valueOf(e.getMessage()));
                respondJson(socket, 400, err.toString());
            }
            return;
        }

        if (path.equals("/api/import") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            String url = "";
            try {
                JSONObject in = new JSONObject(body == null ? "{}" : body);
                url = in.optString("url", "").trim();
            } catch (Throwable ignored) {
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "请填写完整的 http(s) 地址");
                respondJson(socket, 400, err.toString());
                return;
            }
            try {
                String remote = fetch(url);
                QuestionBank.get().save(remote);
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("count", QuestionBank.get().count());
                respondJson(socket, 200, ok.toString());
            } catch (Throwable e) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", String.valueOf(e.getMessage()));
                respondJson(socket, 400, err.toString());
            }
            return;
        }

        if (path.equals("/api/ai/test") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            // 同步测连通：只发一句「只回答两个字：收到」，正常 1-2 秒就回，
            // 前端在这期间显示「测试中」，比异步排队等结果更直观。
            try {
                JSONObject in = new JSONObject(
                        body == null || body.trim().length() == 0 ? "{}" : body);
                if (in.has("config")) {
                    in = in.getJSONObject("config");
                }
                JSONObject base = Rules.get(ctx);
                JSONObject testCfg = new JSONObject(base.toString());
                String[] keys = {"aiEnabled", "aiBaseUrl", "aiModel", "aiApiKey", "aiTimeoutSeconds"};
                for (String k : keys) {
                    if (in.has(k)) {
                        testCfg.put(k, in.get(k));
                    }
                }
                // 页面上的 Key 是打码串 → 用设备里保存的真 Key 测
                if (AiExplain.isMasked(testCfg.optString("aiApiKey", ""))) {
                    testCfg.put("aiApiKey", base.optString("aiApiKey", ""));
                }
                testCfg.put("aiTimeoutSeconds",
                        Math.min(15, Math.max(5, testCfg.optInt("aiTimeoutSeconds", 20))));
                long t0 = System.currentTimeMillis();
                AiExplain.Res r = AiExplain.ping(testCfg);
                JSONObject o = new JSONObject();
                o.put("ok", r.ok());
                o.put("ms", System.currentTimeMillis() - t0);
                if (r.ok()) {
                    o.put("reply", AiExplain.clip(r.text));
                } else {
                    o.put("error", r.error == null ? "未知错误" : r.error);
                }
                respondJson(socket, 200, o.toString());
            } catch (Throwable e) {
                respondJson(socket, 200, "{\"ok\":false,\"error\":\"测试失败：" + e.getClass().getSimpleName() + "\"}");
            }
            return;
        }

        if (path.equals("/api/ai/clear") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            AiExplain.clearCache(ctx);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("cached", AiExplain.cacheSize(ctx));
            respondJson(socket, 200, o.toString());
            return;
        }

        if (path.equals("/api/test") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            // 电视待机时不弹：弹了就会把屏幕点亮，家长手动催题也不该叫醒电视。
            // 直接回原因给后台，页面上提示「已延后到下次唤醒」。
            if (!DeviceAwake.isAwake(ctx)) {
                JSONObject defer = new JSONObject();
                defer.put("ok", false);
                defer.put("reason", "asleep");
                defer.put("asleepDeferAt", Prefs.asleepDeferAt());
                respondJson(socket, 200, defer.toString());
                return;
            }
            Intent i = new Intent(ctx, GuardService.class);
            i.setAction(GuardService.ACTION_SHOW_NOW);
            GuardService.start(ctx, i);
            // v1.10.10：手动催题只看额度，不看家长是否放行。
            //   额度用满 → 电视上一定显示「今天的次数已用完」页面（放行过也一样，
            //              让家长一眼确认按钮生效了；且这一页带强制标记，被 HOME 压后台会被拉回）
            //   额度未满 → 正常答题页
            boolean exhausted = Rules.quizExhausted(ctx);
            boolean passed = Rules.limitPassedToday(ctx);
            // v1.10.9 起告诉后台电视上实际弹的是哪一张页面
            //   limit = 「今天的次数已用完」锁屏页
            //   quiz  = 正常答题页
            // v1.10.10 去掉了「none」：已放行也不再静默，一律给 limit 页。
            boolean limitPage = Prefs.isEnabled() && exhausted;
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("action", limitPage ? "limit" : "quiz");
            ok.put("limit", Rules.limitLocked(ctx));
            ok.put("limitReached", exhausted);
            ok.put("limitPassed", passed);
            respondJson(socket, 200, ok.toString());
            return;
        }

        if (path.equals("/api/reschedule") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            Prefs.setDueAtAligned(System.currentTimeMillis() + Prefs.intervalMinutes() * 60000L);
            Intent i = new Intent(ctx, GuardService.class);
            i.setAction(GuardService.ACTION_RESCHEDULE);
            GuardService.start(ctx, i);
            respondJson(socket, 200, "{\"ok\":true}");
            return;
        }

        // v1.10.14：家长把「今天已弹的轮数」清零，今天从头开始
        if (path.equals("/api/rounds/reset") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            Rules.resetTodayRounds(ctx);
            // v1.10.16：清零后电视上那张「今天的次数已用完」页应当场让开，
            // 而不是让孩子对着它等 20 秒看门狗复核。
            GuardService.closeLimitIfDone(ctx);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("roundsToday", Rules.roundsToday(ctx));
            o.put("roundsPerDay", Rules.roundsPerDay(Rules.get(ctx)));
            o.put("limitReached", Rules.quizExhausted(ctx));
            respondJson(socket, 200, o.toString());
            return;
        }

        if (path.equals("/api/unlock") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            // 家长远程放行：退出答题弹窗 / 锁屏页 + 从现在重排下一轮，避免 15 秒后又被拉回来
            GuardService.applyUnlock(ctx);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("dueAt", Prefs.dueAt());
            // v1.8.1：这次放行同时解除「今天的次数已用完」锁屏，今天不再锁
            o.put("limitPassed", Rules.limitPassedToday(ctx));
            respondJson(socket, 200, o.toString());
            return;
        }

        // v1.7.28：远程激活防卸载。电视上没有「设备管理员」设置页时，
        // 靠 adb 命令在部分机型（Sony 等裁掉 device_admin 特性的电视）会被系统静默忽略，
        // 只有应用以自身身份调 setActiveAdmin 才可能生效，这里给后台一个触发入口。
        if (path.equals("/api/admin/activate") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            int code = DeviceGuard.activate(ctx);
            boolean active = DeviceGuard.isAdminActive(ctx);
            boolean locked = DeviceGuard.sync(ctx);
            JSONObject o = new JSONObject();
            o.put("ok", active);
            o.put("code", code);
            o.put("isAdminActive", active);
            o.put("isDeviceOwner", DeviceGuard.isDeviceOwner(ctx));
            o.put("uninstallBlocked", locked);
            if (!active) {
                o.put("error", "系统拒绝激活设备管理员（该机型可能裁掉了 DevicePolicyManager 能力）");
                o.put("activeAdminCmd", DeviceGuard.adbActiveAdminCommand(ctx));
            }
            respondJson(socket, active ? 200 : 409, o.toString());
            return;
        }

        // v1.7.30：隐藏桌面图标。只禁用 launcher alias，MainActivity 与后台服务都保持可用，
        // 也不需要无障碍，因此不会破坏电视桌面「选中应用点确认直接打开」的行为。
        if (path.equals("/api/admin/icon") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            boolean hidden = !LauncherIcon.isHidden(ctx);
            try {
                JSONObject in = new JSONObject(
                        body == null || body.trim().length() == 0 ? "{}" : body);
                if (in.has("hidden")) {
                    hidden = in.optBoolean("hidden");
                }
            } catch (Throwable ignored) {
            }
            boolean ok = LauncherIcon.setHidden(ctx, hidden);
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("launcherHidden", LauncherIcon.isHidden(ctx));
            o.put("adbOpenCmd", LauncherIcon.adbOpenCommand());
            if (!ok) {
                o.put("error", "系统拒绝修改启动入口状态");
            }
            respondJson(socket, ok ? 200 : 409, o.toString());
            return;
        }

        // v1.7.29：界面拦截（无障碍）。远程只能拉起电视上的无障碍设置页，
        // 真正的勾选必须在电视上完成——普通应用没有 WRITE_SECURE_SETTINGS，
        // 无法自己改 accessibility_enabled。返回 adb 命令作为兜底。
        if (path.equals("/api/admin/a11y") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            boolean on = DeviceGuard.isA11yEnabled(ctx);
            boolean opened = false;
            if (!on) {
                Prefs.setUninstallGuard(true);
                opened = DeviceGuard.openA11ySettings(ctx);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("a11yGuard", on);
            o.put("openedSettings", opened);
            o.put("a11yCmd", DeviceGuard.adbA11yCommand(ctx));
            o.put("a11yHint", DeviceGuard.a11yRebootHint());
            if (!on && !opened) {
                o.put("error", "电视上没有无障碍设置页，请用 adb 命令启用");
            }
            respondJson(socket, 200, o.toString());
            return;
        }

        if (path.equals("/api/restore") && method.equals("POST")) {
            if (!authed) {
                unauthorized(socket);
                return;
            }
            boolean ok = QuestionBank.get().restoreBackup();
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            if (!ok) {
                o.put("error", "没有可用的备份");
            }
            respondJson(socket, ok ? 200 : 400, o.toString());
            return;
        }

        respondJson(socket, 404, "{\"ok\":false,\"error\":\"not found\"}");
    }

    private boolean auth(Map<String, String> params, Map<String, String> headers, String body) {
        String pin = params.get("pin");
        if (pin == null) {
            pin = headers.get("x-pin");
        }
        if (pin == null && body != null && body.startsWith("{")) {
            try {
                pin = new JSONObject(body).optString("pin", null);
            } catch (Throwable ignored) {
            }
        }
        return pin != null && pin.trim().equals(Prefs.pin());
    }

    private void unauthorized(Socket socket) throws Exception {
        respondJson(socket, 401, "{\"ok\":false,\"error\":\"管理密码错误\"}");
    }

    // ------------------------------------------------------------------ 登录态

    private String newSession() {
        byte[] buf = new byte[16];
        random.nextBytes(buf);
        StringBuilder sb = new StringBuilder(buf.length * 2);
        for (int i = 0; i < buf.length; i++) {
            String h = Integer.toHexString(buf[i] & 0xFF);
            if (h.length() < 2) {
                sb.append('0');
            }
            sb.append(h);
        }
        String token = sb.toString();
        long expireAt = System.currentTimeMillis() + SESSION_TTL_MS;
        synchronized (sessions) {
            long now = System.currentTimeMillis();
            java.util.Iterator<Map.Entry<String, Long>> it = sessions.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue() < now) {
                    it.remove();
                }
            }
            sessions.put(token, expireAt);
        }
        return token;
    }

    private static String cookieToken(Map<String, String> headers) {
        String raw = headers.get("cookie");
        if (raw == null) {
            return null;
        }
        for (String part : raw.split(";")) {
            String s = part.trim();
            if (s.startsWith(COOKIE_NAME + "=")) {
                String v = s.substring(COOKIE_NAME.length() + 1).trim();
                return v.length() == 0 ? null : v;
            }
        }
        return null;
    }

    private boolean hasSession(Map<String, String> headers) {
        String token = cookieToken(headers);
        if (token == null) {
            return false;
        }
        synchronized (sessions) {
            Long expireAt = sessions.get(token);
            if (expireAt == null) {
                return false;
            }
            if (expireAt < System.currentTimeMillis()) {
                sessions.remove(token);
                return false;
            }
            return true;
        }
    }

    private void dropSession(Map<String, String> headers) {
        String token = cookieToken(headers);
        if (token == null) {
            return;
        }
        synchronized (sessions) {
            sessions.remove(token);
        }
    }

    /** 改管理密码后，旧登录态统统失效，防止密码泄露后被长期复用 */
    private void dropAllSessions() {
        synchronized (sessions) {
            sessions.clear();
        }
    }

    private long loginLockRemainMs() {
        synchronized (loginLock) {
            long left = loginLockUntil - System.currentTimeMillis();
            return left > 0 ? left : 0;
        }
    }

    private void noteLoginFail() {
        synchronized (loginLock) {
            loginFails++;
            if (loginFails >= LOGIN_MAX_FAILS) {
                loginFails = 0;
                loginLockUntil = System.currentTimeMillis() + LOGIN_LOCK_MS;
            }
        }
    }

    private void noteLoginOk() {
        synchronized (loginLock) {
            loginFails = 0;
            loginLockUntil = 0;
        }
    }

    // ------------------------------------------------------------------ 数据

    /**
     * 发到浏览器之前把 API Key 换成打码串：后台页永远拿不到明文，
     * 家长不碰这个输入框就一直沿用设备上保存的真 Key（POST 回来时再还原）。
     */
    static JSONObject maskedConfig(JSONObject cfg) {
        try {
            JSONObject shown = new JSONObject(cfg.toString());
            String key = cfg.optString("aiApiKey", "");
            shown.put("aiApiKey", AiExplain.mask(key));
            shown.put("aiKeySet", key.trim().length() > 0);
            return shown;
        } catch (Throwable e) {
            return cfg;
        }
    }

    private JSONObject stateJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("appVersion", BuildConfig.VERSION_NAME);
            o.put("enabled", Prefs.isEnabled());
            o.put("intervalMinutes", Prefs.intervalMinutes());
            o.put("quizCount", Prefs.quizCount());
            o.put("bootQuiz", Prefs.bootQuiz());
            o.put("autoQuiz", Prefs.autoQuiz());
            o.put("theme", Prefs.theme());
            o.put("themes", Theme.catalog());
            o.put("quietEnabled", Prefs.quietEnabled());
            o.put("quietStart", QuietHours.format(Prefs.quietStartMin()));
            o.put("quietEnd", QuietHours.format(Prefs.quietEndMin()));
            o.put("inQuiet", Prefs.inQuietNow());
            o.put("subjects", Prefs.subjects());
            o.put("port", Prefs.port());
            o.put("ip", LanUtils.ip());
            o.put("url", LanUtils.url());
            o.put("pending", Prefs.isPending());
            o.put("quizRunning", QuizActivity.running);
            // running 只表示 Activity 实例还在；按 HOME 被压到后台时它仍是 true。
            // 后台状态卡改用 foreground 判断「电视上是否真的有弹窗」。
            o.put("quizForeground", QuizActivity.foreground);
            o.put("limitRunning", LimitActivity.running);
            o.put("limitForeground", LimitActivity.foreground);
            o.put("dueAt", Prefs.dueAt());
            o.put("lastPassAt", Prefs.lastPassAt());
            // v1.7.33：电视醒着才弹题，待机时暂缓到下次唤醒
            o.put("awake", DeviceAwake.isAwake(ctx));
            o.put("deviceStatus", DeviceAwake.statusName(ctx));
            o.put("asleepDeferAt", Prefs.asleepDeferAt());
            o.put("serverError", error);
            o.put("now", System.currentTimeMillis());

            // ---- 管理规则摘要（规则页有独立接口，这里只给首页状态卡用）
            JSONObject rules = Rules.get(ctx);
            long stateNow = System.currentTimeMillis();
            String dayType = CalendarPlan.dayType(rules, stateNow);
            o.put("ruleVersion", Rules.version(ctx));
            o.put("playMode", rules.optString("playMode", "round"));
            // AI 讲解：首页状态卡用它显示「已就绪 / 未配置」，不做缓存文件读取（轮询频繁）
            o.put("aiReady", AiExplain.ready(rules));
            o.put("scheduleMode", rules.optString("scheduleMode", "control"));
            o.put("ruleAllowedNow", Rules.quizAllowedAt(rules, stateNow,
                    Prefs.quietEnabled(), Prefs.quietStartMin(), Prefs.quietEndMin()));
            o.put("ruleReason", Rules.explainNow(ctx, stateNow));
            o.put("dayType", dayType);
            o.put("dayTypeName", CalendarPlan.typeName(dayType));
            o.put("dayPlansEnabled", rules.optBoolean("dayPlansEnabled", false));
            o.put("calendarSyncAt", Prefs.calendarSyncAt());
            o.put("calendarSyncStatus", Prefs.calendarSyncStatus());
            o.put("roundsToday", Rules.roundsToday(ctx));
            o.put("roundsPerDay", Rules.roundsPerDay(rules));
            // v1.10.3：后台状态卡不能再自己拿 roundsToday >= roundsPerDay 猜「已用完」：
            // 上限开关没开时 roundsToday 照样累加，会误报「已用完 · 今日已放行」。
            // 由后端给出权威判定，前端只负责显示。
            o.put("roundsLimitEnabled", rules.optBoolean("roundsLimitEnabled", false));
            o.put("limitReached", Rules.quizExhausted(ctx));
            o.put("limitLocked", Rules.limitLocked(ctx));
            o.put("limitPassedToday", Rules.limitPassedToday(ctx));
            // v1.10.17：最后一轮答完后的收尾间隔（0 = 不在收尾）。后台据此显示
            // 「已用完 · 收尾中」，否则家长会以为额度满了电视却没锁是又漏了。
            o.put("limitGraceUntil", Rules.limitGraceUntil(ctx));
            int reviewGap = Rules.reviewGap(rules);
            o.put("reviewDue", Rules.wrongIds(ctx).size());
            o.put("reviewReady", Rules.dueWrongIds(ctx, reviewGap).size());
            o.put("reviewGapRounds", reviewGap);

            Map<String, Integer> bySubject = QuestionBank.get().countBySubject();
            JSONObject sub = new JSONObject();
            for (Map.Entry<String, Integer> e : bySubject.entrySet()) {
                sub.put(e.getKey(), e.getValue());
            }
            o.put("countBySubject", sub);
            // 科目 · 年级 的题量（后台题库页、运行状态都按这个显示，例：语文 · 3年级）
            JSONObject subGrade = new JSONObject();
            for (Map.Entry<String, Integer> e : QuestionBank.get().countBySubjectGrade().entrySet()) {
                subGrade.put(e.getKey(), e.getValue());
            }
            o.put("countBySubjectGrade", subGrade);
            o.put("bankSize", QuestionBank.get().size());
            o.put("questionCount", QuestionBank.get().count());
            o.put("bankVersion", QuestionBank.get().version());
            o.put("bankCustom", Prefs.bankCustom());
            // 难度星级分布（1–5 星），后台题库页按星筛题/看分布用
            JSONObject byStar = new JSONObject();
            for (Map.Entry<Integer, Integer> e : QuestionBank.get().countByDifficulty().entrySet()) {
                byStar.put(String.valueOf(e.getKey()), e.getValue());
            }
            o.put("countByDifficulty", byStar);

            // ---- 年级：当前选择 + 各年级题量（0 = 未标年级的通用题）
            o.put("grades", Prefs.grades());
            o.put("allGrades", Prefs.allGrades());
            JSONObject byGrade = new JSONObject();
            for (Map.Entry<Integer, Integer> e : QuestionBank.get().countByGrade().entrySet()) {
                byGrade.put(String.valueOf(e.getKey()), e.getValue());
            }
            o.put("countByGrade", byGrade);
            JSONArray gradeOptions = new JSONArray();
            for (int g = Prefs.GRADE_MIN; g <= Prefs.GRADE_MAX; g++) {
                gradeOptions.put(g);
            }
            o.put("gradeOptions", gradeOptions);

            // ---- 防卸载状态
            o.put("uninstallGuard", Prefs.uninstallGuard());
            o.put("blockFactoryReset", Prefs.blockFactoryReset());
            o.put("isAdminActive", DeviceGuard.isAdminActive(ctx));
            o.put("isDeviceOwner", DeviceGuard.isDeviceOwner(ctx));
            o.put("uninstallBlocked", DeviceGuard.isUninstallBlocked(ctx));
            o.put("uninstallPinCustom", Prefs.hasCustomUninstallPin());
            o.put("pinDefault", "1234".equals(Prefs.pin()));
            o.put("uninstallLockMs", Prefs.uninstallLockRemainMs());
            o.put("deviceOwnerCmd", DeviceGuard.adbCommand(ctx));
            o.put("activeAdminCmd", DeviceGuard.adbActiveAdminCommand(ctx));
            // v1.7.29 界面拦截：设备管理员不可用（Sony 等裁掉 DPM 的电视）时唯一能挡住卸载的手段
            o.put("a11yGuard", DeviceGuard.isA11yEnabled(ctx));
            o.put("a11yBlockCount", Prefs.a11yBlockCount());
            o.put("a11yBlockAt", Prefs.a11yBlockAt());
            o.put("uninstallAllowMs", Math.max(0L, Prefs.uninstallAllowUntil() - System.currentTimeMillis()));
            o.put("a11yCmd", DeviceGuard.adbA11yCommand(ctx));
            // v1.7.30 隐藏桌面图标：孩子找不到应用，也就找不到卸载入口
            o.put("launcherHidden", LauncherIcon.isHidden(ctx));
            o.put("adbOpenCmd", LauncherIcon.adbOpenCommand());
        } catch (Throwable ignored) {
        }
        return o;
    }

    /**
     * 整份题库 JSON（后台「高级编辑」与备份下载用）。
     *
     * <p>直接回文件原文，不再从 Question 对象重建：v1.7.19 之前重建时漏了 grade，
     * 家长在后台「载入当前题库 → 保存题库」一次就把全库年级抹平了。
     */
    private JSONObject bankJson() throws Exception {
        String raw = QuestionBank.get().exportJson();
        String t = raw == null ? "" : raw.trim();
        if (t.length() == 0) {
            JSONObject empty = new JSONObject();
            empty.put("version", 1);
            empty.put("questions", new JSONArray());
            return empty;
        }
        if (t.charAt(0) == '[') {
            JSONObject o = new JSONObject();
            o.put("version", 1);
            o.put("questions", new JSONArray(t));
            return o;
        }
        return new JSONObject(t);
    }

    private static JSONObject questionJson(QuestionBank.Question q) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", q.id);
        o.put("subject", q.subject);
        o.put("grade", q.grade);
        o.put("label", q.label());
        o.put("q", q.q);
        JSONArray opts = new JSONArray();
        for (String s : q.options) {
            opts.put(s);
        }
        o.put("options", opts);
        o.put("answer", q.answer);
        o.put("difficulty", q.difficulty);
        o.put("stars", q.stars());
        return o;
    }

    private void respondError(Socket socket, Throwable e) throws Exception {
        JSONObject err = new JSONObject();
        err.put("ok", false);
        err.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
        respondJson(socket, 400, err.toString());
    }

    private static int intOf(String s, int def) {
        try {
            return Integer.parseInt(String.valueOf(s).trim());
        } catch (Throwable e) {
            return def;
        }
    }

    /** 让浏览器直接下载（备份题库用） */
    private void respondDownload(Socket socket, String filename, byte[] body) throws Exception {
        OutputStream os = socket.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 200 OK\r\n");
        sb.append("Content-Type: application/json; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Content-Disposition: attachment; filename=\"").append(filename).append("\"\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n\r\n");
        os.write(sb.toString().getBytes("UTF-8"));
        if (body.length > 0) {
            os.write(body);
        }
        os.flush();
    }

    // ------------------------------------------------------------------ 工具

    /** 读二进制 assets（品牌图等），失败返回 null */
    private byte[] readAssetBytes(String name) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable e) {
            return null;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private String readAsset(String name) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable e) {
            return "<html><body style='font-family:sans-serif;padding:24px'>管理页面缺失：" + name + "</body></html>";
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String fetch(String url) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestProperty("Accept", "application/json,*/*");
            c.connect();
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new Exception("远端返回 HTTP " + code);
            }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private void respondJson(Socket socket, int code, String json) throws Exception {
        respondJson(socket, code, json, null);
    }

    private void respondJson(Socket socket, int code, String json, String setCookie) throws Exception {
        respond(socket, code, "application/json; charset=utf-8", json.getBytes("UTF-8"), setCookie);
    }

    private void respond(Socket socket, int code, String type, byte[] body) throws Exception {
        respond(socket, code, type, body, null);
    }

    private void respond(Socket socket, int code, String type, byte[] body, String setCookie) throws Exception {
        OutputStream os = socket.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        if (setCookie != null && setCookie.length() > 0) {
            sb.append("Set-Cookie: ").append(setCookie).append("\r\n");
        }
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Headers: Content-Type, X-PIN\r\n");
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        sb.append("Cache-Control: no-store, no-cache, must-revalidate\r\n");
        sb.append("Connection: close\r\n\r\n");
        os.write(sb.toString().getBytes("UTF-8"));
        if (body.length > 0) {
            os.write(body);
        }
        os.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 404:
                return "Not Found";
            case 429:
                return "Too Many Requests";
            case 500:
                return "Internal Server Error";
            default:
                return "OK";
        }
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                bos.write(c);
            }
            if (bos.size() > 8192) {
                break;
            }
        }
        if (c == -1 && bos.size() == 0) {
            return null;
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (query == null || query.length() == 0) {
            return map;
        }
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) {
                map.put(decode(kv.substring(0, i)), decode(kv.substring(i + 1)));
            } else if (kv.length() > 0) {
                map.put(decode(kv), "");
            }
        }
        return map;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Throwable e) {
            return s;
        }
    }
}
