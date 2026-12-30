package io.github.byff.sesamey.hook;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import io.github.byff.sesamey.util.ClassUtil;
import io.github.byff.sesamey.util.Log;

/**
 * 授权码跨进程文件通道。
 * <p>任务主进程直取 {@code Oauth2AuthCodeServiceImpl} 为 null（自建实例未走宿主依赖注入，
 * 内部 facade 为空），只有 :lite* 容器进程才有 ariver 取码环境。本类通过应用私有目录下的
 * 两个 JSON 文件在进程间传递取码请求与结果：
 * <ul>
 *     <li>主进程：{@link #request(String)} 登记待取 appId、{@link #get(String)} 读结果；</li>
 *     <li>容器进程：轮询 {@link #pending()} 取待办、{@link #put(String, String)} 写结果、
 *         {@link #consume(String)} 消费请求。</li>
 * </ul>
 */
public final class AuthCodeBridge {

    private static final String TAG = "AuthCodeBridge";
    private static final String REQ = "authcode_req.json";
    private static final String RES = "authcode_res.json";
    /**
     * 结果有效期：授权码本身短时有效，且厂商登录会**一次性消费**（重复使用旧码会导致登录一直失败），
     * 因此只保留 5 分钟；厂商上报路径会通过 {@link #invalidate(String)} / {@link #take(String)} 主动丢弃。
     */
    private static final long TTL_MS = 5 * 60 * 1000L;
    /** 同一 appId 的待取请求最小刷新间隔：容器进程刚消费失败时允许重新登记 */
    private static final long REQ_REFRESH_MS = 1500L;
    private static final Object LOCK = new Object();
    private static volatile boolean loggedMissing;
    /**
     * 本进程已消费/作废的授权码时间戳（appId → ts）。
     * <p>主进程只读不删结果文件，避免与容器进程 put 同时改写同一个 JSON 造成丢写；
     * 文件里 ts 不大于该值的条目一律视为旧码，容器进程新写入的码 ts 更大可正常读取。
     */
    private static final java.util.Map<String, Long> INVALIDATED = new java.util.HashMap<>();

    private AuthCodeBridge() {
    }

    private static File dir() {
        try {
            android.content.Context ctx = ApplicationHook.getContext();
            File base = ctx != null
                    ? new File(ctx.getFilesDir(), "sesame-bridge")
                    : new File("/data/data/" + ClassUtil.PACKAGE_NAME + "/files/sesame-bridge");
            if (!base.exists()) {
                //noinspection ResultOfMethodCallIgnored
                base.mkdirs();
            }
            return base;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 主进程：读已取到的码；不存在或已过期返回 null */
    public static String get(String appId) {
        if (appId == null || appId.isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            try {
                File dir = dir();
                if (dir == null) {
                    return null;
                }
                File f = new File(dir, RES);
                if (!f.exists()) {
                    if (!loggedMissing) {
                        loggedMissing = true;
                        Log.record("授权码桥⚠️结果文件不存在:" + f);
                    }
                    return null;
                }
                JSONObject obj = read(f);
                JSONObject item = obj.optJSONObject(appId);
                if (item == null) {
                    return null;
                }
                long ts = item.optLong("ts", 0);
                Long invalidatedTs = INVALIDATED.get(appId);
                if (invalidatedTs != null && ts <= invalidatedTs) {
                    return null;
                }
                if (System.currentTimeMillis() - ts > TTL_MS) {
                    return null;
                }
                String code = item.optString("code", "");
                return code.isEmpty() ? null : code;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * 主进程：一次性取走授权码（读到即从缓存删除）。
     * <p>授权码会被厂商登录一次性消费，不能长期缓存复用；作废后下次调用会重新向容器进程申请。
     */
    public static String take(String appId) {
        if (appId == null || appId.isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            try {
                File dir = dir();
                if (dir == null) {
                    return null;
                }
                File f = new File(dir, RES);
                if (!f.exists()) {
                    return null;
                }
                JSONObject obj = read(f);
                JSONObject item = obj.optJSONObject(appId);
                if (item == null) {
                    return null;
                }
                long ts = item.optLong("ts", 0);
                String code = item.optString("code", "");
                Long invalidatedTs = INVALIDATED.get(appId);
                if (invalidatedTs != null && ts <= invalidatedTs) {
                    return null;
                }
                if (System.currentTimeMillis() - ts > TTL_MS || code.isEmpty()) {
                    return null;
                }
                // 读到即标记为已消费，不再改写结果文件（避免与容器进程写入竞争）
                INVALIDATED.put(appId, ts);
                return code;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /** 主进程：作废某个 appId 已缓存的授权码（授权码被消费或确认失效时调用） */
    public static void invalidate(String appId) {
        if (appId == null || appId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            try {
                // 只在本进程记录作废水位（不读写结果文件，避免与容器进程并发写丢码）；
                // 此前写入的旧码 ts <= now 一律拒绝，容器进程之后新写入的码 ts > now 正常读取
                long now = System.currentTimeMillis();
                Long old = INVALIDATED.get(appId);
                INVALIDATED.put(appId, old == null ? now : Math.max(old, now));
            } catch (Throwable ignored) {
            }
        }
    }

    /** 容器进程：写入取到的码 */
    public static void put(String appId, String code) {
        if (appId == null || appId.isEmpty() || code == null || code.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            try {
                File dir = dir();
                if (dir == null) {
                    return;
                }
                File f = new File(dir, RES);
                JSONObject obj = f.exists() ? read(f) : new JSONObject();
                JSONObject item = new JSONObject();
                item.put("code", code);
                item.put("ts", System.currentTimeMillis());
                obj.put(appId, item);
                write(f, obj);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 主进程：登记一个待取码的 appId */
    public static void request(String appId) {
        if (appId == null || appId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            try {
                File dir = dir();
                if (dir == null) {
                    return;
                }
                File f = new File(dir, REQ);
                JSONObject obj = f.exists() ? read(f) : new JSONObject();
                long now = System.currentTimeMillis();
                if (obj.has(appId) && now - obj.optLong(appId, 0L) < REQ_REFRESH_MS) {
                    return;
                }
                obj.put(appId, now);
                write(f, obj);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 容器进程：取出待取码的 appId 列表（只含尚未消费的请求） */
    public static List<String> pending() {
        List<String> list = new ArrayList<>();
        synchronized (LOCK) {
            try {
                File dir = dir();
                if (dir == null) {
                    return list;
                }
                File f = new File(dir, REQ);
                if (!f.exists()) {
                    return list;
                }
                JSONObject obj = read(f);
                java.util.Iterator<String> it = obj.keys();
                while (it.hasNext()) {
                    list.add(it.next());
                }
            } catch (Throwable t) {
                Log.record(TAG + "⚠️读取待取列表失败:" + t);
            }
        }
        return list;
    }

    /** 容器进程：消费一条待取码请求，保证同一请求只取一次、失败不无限重试 */
    public static void consume(String appId) {
        if (appId == null || appId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            try {
                File dir = dir();
                if (dir == null) {
                    return;
                }
                File f = new File(dir, REQ);
                if (!f.exists()) {
                    return;
                }
                JSONObject obj = read(f);
                if (!obj.has(appId)) {
                    return;
                }
                obj.remove(appId);
                write(f, obj);
            } catch (Throwable ignored) {
            }
        }
    }

    private static JSONObject read(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int n = in.read(buf);
            return new JSONObject(new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8));
        }
    }

    private static void write(File f, JSONObject obj) throws Exception {
        byte[] data = obj.toString().getBytes(StandardCharsets.UTF_8);
        // 先写临时文件再改名：主进程可能在子进程写到一半时来读，直接覆盖会读到半截 JSON
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) {
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(data);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}
