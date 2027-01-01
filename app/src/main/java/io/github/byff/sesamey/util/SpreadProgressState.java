package io.github.byff.sesamey.util;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 施肥进度（跨进程共享文件，UI 只读当天）。
 * <p>每个场景存：stageText（阶段文案）、totalValue（当前进度）、level（等级）、
 * currentLevelProgressPercentage（当前等级进度百分比）、seedCode（作物身份）。
 * <p>今日增长 = (当前等级×100 + 当前进度) − (起始等级×100 + 起始进度)，
 * 起点在首次记录或换种时锁定；换种回炉重长不计入今日增长。
 */
public final class SpreadProgressState {

    private static final String TAG = SpreadProgressState.class.getSimpleName();
    private static final String FILE_NAME = "spread_progress.json";

    /** uid@date → (场景 → {stageText, totalValue, startValue}) */
    private static final Map<String, Map<String, JSONObject>> PROGRESS = new LinkedHashMap<>();

    private SpreadProgressState() {
    }

    private static File file() {
        return new File(FileUtil.MAIN_DIRECTORY_FILE, FILE_NAME);
    }

    private static String today() {
        return Log.DATE_FORMAT_THREAD_LOCAL.get().format(new Date());
    }

    private static void load() {
        File f = file();
        if (!f.exists()) {
            PROGRESS.clear();
            return;
        }
        try {
            String json = FileUtil.readFromFile(f);
            if (json.isEmpty()) {
                PROGRESS.clear();
                return;
            }
            PROGRESS.clear();
            // 兼容两种格式：新版 JSONObject（uid@date → scenes），旧版 JSONArray（[{uid,date,scenes}]）
            if (json.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject entry = arr.optJSONObject(i);
                    if (entry == null) continue;
                    String uid = entry.optString("uid", "");
                    String date = entry.optString("date", "");
                    JSONObject scenes = entry.optJSONObject("scenes");
                    if (uid.isEmpty() || scenes == null) continue;
                    String key = uid + "@" + date;
                    Map<String, JSONObject> map = new LinkedHashMap<>();
                    Iterator<String> sit = scenes.keys();
                    while (sit.hasNext()) {
                        String scene = sit.next();
                        Object val = scenes.get(scene);
                        JSONObject data = new JSONObject();
                        if (val instanceof Integer) {
                            // 旧格式：纯整数 totalValue，迁移到新格式
                            data.put("totalValue", (Integer) val);
                            data.put("startValue", (Integer) val);
                            data.put("stageText", "");
                            data.put("level", -1);
                            data.put("currentLevelProgressPercentage", -1.0);
                            data.put("currentProgress", -1);
                            data.put("happyPoint", -1);
                        } else if (val instanceof JSONObject) {
                            map.put(scene, (JSONObject) val);
                            continue;
                        }
                        map.put(scene, data);
                    }
                    PROGRESS.put(key, map);
                }
            } else {
                JSONObject root = new JSONObject(json);
                Iterator<String> it = root.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    JSONObject scenes = root.optJSONObject(key);
                    if (scenes != null) {
                        Map<String, JSONObject> map = new LinkedHashMap<>();
                        Iterator<String> sit = scenes.keys();
                        while (sit.hasNext()) {
                            String scene = sit.next();
                            JSONObject data = scenes.optJSONObject(scene);
                            if (data != null) {
                                map.put(scene, data);
                            }
                        }
                        PROGRESS.put(key, map);
                    }
                }
            }
        } catch (Throwable t) {
            Log.err(TAG, "load err:", t);
        }
    }

    private static void save() {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, Map<String, JSONObject>> e : PROGRESS.entrySet()) {
                JSONObject scenes = new JSONObject();
                for (Map.Entry<String, JSONObject> s : e.getValue().entrySet()) {
                    scenes.put(s.getKey(), s.getValue());
                }
                root.put(e.getKey(), scenes);
            }
            FileUtil.write2File(root.toString(), file());
        } catch (Throwable t) {
            Log.err(TAG, "save err:", t);
        }
    }

    /**
     * 记录某账号某场景的进度。
     * <p>存：stageText（阶段文案）、totalValue（服务端全局累计点数）、level（当前等级）、
     * currentLevelProgressPercentage（当前等级内进度百分比）、currentProgress（当前等级内进度值）、
     * happyPoint（肥料余额）、seedCode（作物身份，检测换种）、
     * startValue（今日起点点数）、startLevel/startPct（今日起点等级与等级内进度）、
     * growthPercent（今日增长百分比，读的时候直接用，不必再算）。
     * <p>今日增长口径：totalValue 是跨等级不清零的全局累计点数，1 点 = 0.01%，
     * 所以 (当前点数 − 起点点数) / 100 就是今日增长百分比；
     * 跨级时该差值天然等于「旧等级剩余 + 新等级已走」，各账号之间也可直接横向比较。
     */
    public static synchronized void put(String uid, String scene, String stageText, int totalValue,
                                        int level, double currentLevelProgressPercentage, int currentProgress,
                                        int happyPoint, String seedCode) {
        if (uid == null || scene == null) {
            return;
        }
        load();
        // 旧日期条目随本次保存一起清掉（末尾 save 会落盘）
        pruneOldDays();
        String key = uid + "@" + today();
        Map<String, JSONObject> scenes = PROGRESS.computeIfAbsent(key, k -> new LinkedHashMap<>());
        JSONObject existing = scenes.get(scene);
        JSONObject data = new JSONObject();
        try {
            double pct = normalizePercent(currentLevelProgressPercentage);
            String oldSeed = existing == null ? "" : existing.optString("seedCode", "");
            boolean seedChanged = existing != null && !oldSeed.isEmpty()
                    && !oldSeed.equals(seedCode == null ? "" : seedCode);
            int startValue;
            int startLevel;
            double startPct;
            if (existing == null || seedChanged) {
                // 当日首次记录（或换种回炉）：锁定今日起点
                startValue = totalValue;
                startLevel = level;
                startPct = pct;
            } else {
                startValue = existing.optInt("startValue", totalValue);
                startLevel = existing.optInt("startLevel", level);
                startPct = normalizePercent(existing.optDouble("startPct", pct));
            }
            data.put("stageText", stageText == null ? "" : stageText);
            data.put("totalValue", totalValue);
            data.put("level", level);
            data.put("currentLevelProgressPercentage", currentLevelProgressPercentage);
            data.put("currentProgress", currentProgress);
            data.put("happyPoint", happyPoint >= 0 ? happyPoint
                    : (existing != null ? existing.optInt("happyPoint", -1) : -1));
            data.put("seedCode", seedCode == null ? "" : seedCode);
            data.put("startValue", startValue);
            data.put("startLevel", startLevel);
            data.put("startPct", startPct);
            data.put("growthPercent", growthPercent(totalValue, startValue, level, startLevel, pct, startPct, seedChanged));
        } catch (Throwable t) {
            Log.err(TAG, "put err:", t);
            return;
        }
        scenes.put(scene, data);
        save();
    }

    /**
     * 今日增长百分比。
     * <p>主口径：totalValue 是跨等级不清零的全局累计点数（上游 OrchardChangeSeed 以
     * totalValue % POINTS_PER_LEVEL 取等级内点数，可证其为全局计数），
     * 因此 (当前 − 起点) / 100 即今日增长；跨级时该差值自然等于「旧等级剩余 + 新等级已走」。
     * <p>兜底：若 totalValue 每级归零（差值为负），按等级与等级内百分比折算。
     */
    private static double growthPercent(int totalValue, int startValue, int level, int startLevel,
                                        double pct, double startPct, boolean seedChanged) {
        if (seedChanged) {
            // 换种回炉重长：旧进度作废，今日增长从 0 起算
            return 0.0;
        }
        int delta = totalValue - startValue;
        if (delta >= 0) {
            return delta / 100.0d;
        }
        double growth;
        if (level > startLevel && startLevel >= 0) {
            // 跨级：(旧等级剩余) + 中间整级 + (新等级已走)
            growth = (100.0d - startPct) + (level - startLevel - 1) * 100.0d + pct;
        } else if (level == startLevel) {
            growth = pct - startPct;
        } else {
            growth = 0.0d;
        }
        return growth < 0 ? 0.0d : growth;
    }

    /** 百分比归一：兼容服务端 0-1 小数与 0-100 两种口径，负值与超界钳制。 */
    private static double normalizePercent(double p) {        if (p < 0) {
            return 0.0;
        }
        if (p <= 1.0) {
            return p * 100.0;
        }
        if (p > 100.0) {
            return 100.0;
        }
        return p;
    }

    /** 今日进度原始表：uid → (场景 → {stageText, totalValue, startValue, growthPercent})，供 UI 侧做账号名映射与进度计算。 */
    public static synchronized Map<String, Map<String, JSONObject>> entriesOfToday() {
        load();
        // 只读路径：不落盘。UI 进程内存里的快照可能比 Hook 进程刚写入的基线旧，
        // 一旦在这里 save() 就会把 Hook 刚写的今日起点覆盖成旧值，
        // 表现为部分账号的「今日增长」按几天前的基线算、数值成倍偏大。
        pruneOldDays();
        Map<String, Map<String, JSONObject>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, JSONObject>> e : PROGRESS.entrySet()) {
            String key = e.getKey();
            int at = key.indexOf('@');
            String uid = at > 0 ? key.substring(0, at) : key;
            result.put(uid, new LinkedHashMap<>(e.getValue()));
        }
        return result;
    }

    /** 跨天重置：只保留今天，删除更早的。 */
    public static synchronized void resetIfNewDay() {
        if (pruneOldDays()) {
            save();
        }
    }

    /**
     * 删除非今天的条目。
     *
     * @return 是否真的删掉了东西（调用方据此决定要不要落盘）
     */
    private static boolean pruneOldDays() {
        String today = today();
        boolean changed = false;
        // 必须用迭代器 remove：边遍历边 map.remove 会抛 ConcurrentModificationException
        Iterator<Map.Entry<String, Map<String, JSONObject>>> it = PROGRESS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Map<String, JSONObject>> e = it.next();
            if (!e.getKey().endsWith("@" + today)) {
                changed = true;
                it.remove();
            }
        }
        return changed;
    }
}
