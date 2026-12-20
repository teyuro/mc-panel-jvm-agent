package mcpanel.agent;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

/**
 * 每一次 GC：掛在 JVM 自己的 GC 通知上（Java 7 起都有，不在伺服器的執行緒上跑）。
 * 通知的內容用 javax.management 的 CompositeData 讀，不依賴 com.sun.management 的類別。
 *
 * 種類只用固定分類（GC 的名稱是 JVM 給的，但還是不直接寫出去）：
 * minor（新生代）、old（整個 heap 的回收，玩家感覺得到的長停頓多半是這個）、
 * concurrent（不停住世界的回收週期，例如 G1 Concurrent GC：時間不算停頓）、other（ZGC／Shenandoah 的停頓…）。
 */
final class GcTracker implements NotificationListener {
    static final int YOUNG = 0;
    static final int OLD = 1;
    static final int CONCURRENT = 2;
    static final int OTHER = 3;
    static final String[] KINDS = {"minor", "old", "concurrent", "other"};

    /** 停頓的分布（毫秒）：≤10、≤50、≤100、≤200、≤500、≤1000、≤2000、更長。只算 minor、old、other。 */
    static final long[] BUCKET_MS = {10, 50, 100, 200, 500, 1000, 2000};
    static final int RECENT = 16;
    private static final String GC_NOTIFICATION = "com.sun.management.gc.notification";
    private static final long MINUTE_MS = 60_000L;
    private static final long STARTUP_IGNORE_MS = 180_000L;
    private static final int MIN_WINDOW = 15;

    private final Set<String> heapPools = new HashSet<String>();
    private final long jvmStartEpochMs;

    final long[] count = new long[4];
    final double[] totalMs = new double[4];
    final double[] maxMs = new double[4];
    final long[] hist = new long[BUCKET_MS.length + 1];
    long explicit;

    long afterLast = -1;
    long afterLastAt;
    long afterOld = -1;
    long afterOldAt;

    // 最近 15 分鐘每分鐘的「回收後最少剩多少」：玩家的伺服器實際留著的量（heap 的 used 在兩次回收之間會一路長到上限）
    private final long[] minuteMin = new long[MIN_WINDOW];
    private final long[] minuteIdx = new long[MIN_WINDOW];

    // 最近幾次停頓：{結束時間（epoch 毫秒）, 停了幾毫秒, 種類}
    private final long[][] recent = new long[RECENT][3];
    private int recentNext;
    private int recentSize;

    GcTracker(long jvmStartEpochMs) {
        this.jvmStartEpochMs = jvmStartEpochMs;
        for (int i = 0; i < MIN_WINDOW; i++) {
            minuteIdx[i] = -1;
        }
    }

    /** 掛上通知。回傳掛上了幾個 GC（0＝這個 JVM 沒有 GC 通知）。 */
    int install() {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                heapPools.add(pool.getName());
            }
        }
        int n = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc instanceof NotificationEmitter) {
                try {
                    ((NotificationEmitter) gc).addNotificationListener(this, null, null);
                    n++;
                } catch (RuntimeException e) {
                    // 這個 GC 不支援通知：略過
                }
            }
        }
        return n;
    }

    static int kindOf(String name, String action) {
        String n = name == null ? "" : name;
        if (n.contains("Concurrent") || n.contains("Cycles")) {
            return CONCURRENT;
        }
        if (n.contains("Young") || n.equals("Copy") || n.equals("PS Scavenge") || n.equals("ParNew")) {
            return YOUNG;
        }
        if (n.contains("Old") || n.equals("MarkSweepCompact") || n.equals("PS MarkSweep")) {
            return OLD;
        }
        if (n.contains("Pauses")) {
            return OTHER;
        }
        if ("end of minor GC".equals(action)) {
            return YOUNG;
        }
        if ("end of major GC".equals(action)) {
            return OLD;
        }
        return OTHER;
    }

    @Override
    public void handleNotification(Notification notification, Object handback) {
        try {
            if (!GC_NOTIFICATION.equals(notification.getType())) {
                return;
            }
            Object ud = notification.getUserData();
            if (!(ud instanceof CompositeData)) {
                return;
            }
            CompositeData info = (CompositeData) ud;
            String name = str(info, "gcName");
            String action = str(info, "gcAction");
            String cause = str(info, "gcCause");
            Object gi = info.containsKey("gcInfo") ? info.get("gcInfo") : null;
            if (!(gi instanceof CompositeData)) {
                return;
            }
            CompositeData gcInfo = (CompositeData) gi;
            long duration = num(gcInfo, "duration");
            long endUptime = num(gcInfo, "endTime");
            long after = heapAfter(gcInfo);
            record(kindOf(name, action), duration < 0 ? 0 : duration, "System.gc()".equals(cause),
                    jvmStartEpochMs + Math.max(0, endUptime), endUptime, after);
        } catch (RuntimeException e) {
            // 讀不懂這一則通知：略過，不能讓 JVM 的通知執行緒丟例外
        }
    }

    synchronized void record(int kind, long durationMs, boolean isExplicit, long endEpochMs, long endUptimeMs, long afterBytes) {
        count[kind]++;
        totalMs[kind] += durationMs;
        if (durationMs > maxMs[kind]) {
            maxMs[kind] = durationMs;
        }
        if (isExplicit) {
            explicit++;
        }
        if (kind != CONCURRENT) {
            int b = 0;
            while (b < BUCKET_MS.length && durationMs > BUCKET_MS[b]) {
                b++;
            }
            hist[b]++;
            long[] r = recent[recentNext];
            r[0] = endEpochMs;
            r[1] = durationMs;
            r[2] = kind;
            recentNext = (recentNext + 1) % RECENT;
            if (recentSize < RECENT) {
                recentSize++;
            }
        }
        if (afterBytes >= 0 && kind != CONCURRENT) {
            afterLast = afterBytes;
            afterLastAt = endEpochMs;
            if (kind == OLD) {
                afterOld = afterBytes;
                afterOldAt = endEpochMs;
            }
            // 開機前 3 分鐘的不算進「最近 15 分鐘最少」：Paper 系一開機先在同一個 JVM 裡跑解包與修補（paperclip），
            // 那時 heap 只有幾 MB，會被當成最低點（2026-11-16 版本測試，Paper／Purpur／Folia／Leaf 都顯示 5～12MB）
            if (endUptimeMs < STARTUP_IGNORE_MS) {
                return;
            }
            long minute = endEpochMs / MINUTE_MS;
            int slot = (int) (minute % MIN_WINDOW);
            if (minuteIdx[slot] != minute) {
                minuteIdx[slot] = minute;
                minuteMin[slot] = afterBytes;
            } else if (afterBytes < minuteMin[slot]) {
                minuteMin[slot] = afterBytes;
            }
        }
    }

    /** 最近 15 分鐘回收後最少剩多少（-1＝這段時間沒有回收）。 */
    synchronized long afterMin15m(long nowEpochMs) {
        long nowMinute = nowEpochMs / MINUTE_MS;
        long min = -1;
        for (int i = 0; i < MIN_WINDOW; i++) {
            if (minuteIdx[i] >= 0 && nowMinute - minuteIdx[i] < MIN_WINDOW) {
                if (min < 0 || minuteMin[i] < min) {
                    min = minuteMin[i];
                }
            }
        }
        return min;
    }

    /** 最近的停頓，舊的在前。 */
    synchronized List<long[]> recentPauses() {
        List<long[]> out = new ArrayList<long[]>(recentSize);
        int start = (recentNext - recentSize + RECENT) % RECENT;
        for (int i = 0; i < recentSize; i++) {
            long[] r = recent[(start + i) % RECENT];
            out.add(new long[] {r[0], r[1], r[2]});
        }
        return out;
    }

    private long heapAfter(CompositeData gcInfo) {
        Object m = gcInfo.containsKey("memoryUsageAfterGc") ? gcInfo.get("memoryUsageAfterGc") : null;
        if (!(m instanceof TabularData)) {
            return -1;
        }
        long sum = 0;
        boolean any = false;
        for (Object row : ((TabularData) m).values()) {
            if (!(row instanceof CompositeData)) {
                continue;
            }
            CompositeData r = (CompositeData) row;
            Object key = r.containsKey("key") ? r.get("key") : null;
            Object value = r.containsKey("value") ? r.get("value") : null;
            if (!(key instanceof String) || !heapPools.contains(key) || !(value instanceof CompositeData)) {
                continue;
            }
            long used = num((CompositeData) value, "used");
            if (used >= 0) {
                sum += used;
                any = true;
            }
        }
        return any ? sum : -1;
    }

    private static String str(CompositeData d, String key) {
        Object v = d.containsKey(key) ? d.get(key) : null;
        return v instanceof String ? (String) v : null;
    }

    private static long num(CompositeData d, String key) {
        Object v = d.containsKey(key) ? d.get(key) : null;
        return v instanceof Number ? ((Number) v).longValue() : -1;
    }
}
