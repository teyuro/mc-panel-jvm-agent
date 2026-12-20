package mcpanel.agent;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 伺服器的執行緒各用了多少 CPU、配置了多少記憶體，歸成固定五類（名稱是插件與模組自己取的，只拿來分類、不寫出去）：
 * main（主執行緒：實體、方塊實體、紅石，接近 1 核＝tick 跑不完）、chunk（區塊的載入、生成、儲存）、
 * network、async（插件的排程與執行緒池）、other。
 *
 * 每次取樣讀一次全部執行緒的名稱（getThreadInfo 的 maxDepth=0：不抓堆疊，HotSpot 不用停住整個 JVM）與累計 CPU。
 * GC 與 JIT 的執行緒不是 Java 執行緒，不在這裡。數字是 agent 啟動以來的累計（面板用兩次的差算速度）；
 * 兩次取樣之間就結束的執行緒，它最後那一段會漏掉，量很小。
 */
final class ThreadSampler {
    static final int MAIN = 0;
    static final int CHUNK = 1;
    static final int NETWORK = 2;
    static final int ASYNC = 3;
    static final int OTHER = 4;
    static final String[] GROUPS = {"main", "chunk", "network", "async", "other"};

    private final ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
    // com.sun.management.ThreadMXBean 的批次方法（HotSpot 有）；從公開的介面取方法，Java 9 以後的模組限制才不會擋
    private final Method batchCpu;
    private final Method batchAlloc;
    private final boolean cpuOk;
    private final boolean allocOk;

    private Map<Long, long[]> prev = new HashMap<Long, long[]>();
    final long[] cpuNs = new long[GROUPS.length];
    final long[] allocBytes = new long[GROUPS.length];
    final int[] threads = new int[GROUPS.length];
    int total;
    boolean sawServerThread;

    ThreadSampler() {
        Method cpu = null;
        Method alloc = null;
        boolean allocSupported = false;
        try {
            Class<?> ext = Class.forName("com.sun.management.ThreadMXBean");
            if (ext.isInstance(tmx)) {
                cpu = ext.getMethod("getThreadCpuTime", long[].class);
                alloc = ext.getMethod("getThreadAllocatedBytes", long[].class);
                Method supported = ext.getMethod("isThreadAllocatedMemorySupported");
                Method enabled = ext.getMethod("isThreadAllocatedMemoryEnabled");
                allocSupported = Boolean.TRUE.equals(supported.invoke(tmx)) && Boolean.TRUE.equals(enabled.invoke(tmx));
            }
        } catch (Throwable t) {
            cpu = null;
            alloc = null;
            allocSupported = false;
        }
        boolean cpuSupported;
        try {
            cpuSupported = tmx.isThreadCpuTimeSupported() && tmx.isThreadCpuTimeEnabled();
        } catch (RuntimeException e) {
            cpuSupported = false;
        }
        this.batchCpu = cpu;
        this.batchAlloc = alloc;
        this.cpuOk = cpuSupported;
        this.allocOk = allocSupported && alloc != null;
    }

    boolean cpuAvailable() {
        return cpuOk;
    }

    boolean allocAvailable() {
        return allocOk;
    }

    static int groupOf(String raw) {
        if (raw == null) {
            return OTHER;
        }
        String n = raw.toLowerCase(Locale.ROOT);
        if (n.equals("server thread") || n.startsWith("region scheduler thread")) {
            return MAIN;
        }
        if (n.startsWith("worker-main") || n.startsWith("server-worker") || n.startsWith("io-worker")
                || n.contains("chunk") || n.startsWith("paper common worker") || n.startsWith("paper i/o worker")
                || n.startsWith("dimension-data") || n.contains("moonrise") || n.startsWith("c2me")
                || n.equals("file io thread") || n.contains("worldgen") || n.contains("regionfile")
                || n.endsWith(" - light")) {
            // 2026-11-16 版本測試看到的：RegionFile I/O Thread（舊版 Paper）、Paper RegionFile IO Thread、
            // 「world - Light」這種各世界的光照執行緒（Paper 1.12～1.16）
            return CHUNK;
        }
        if (n.contains("netty") || n.contains("epoll") || n.contains("rcon") || n.contains("query listener")
                || n.startsWith("geyser") || n.contains("listen thread") || n.contains("read thread")
                || n.contains("write thread") || n.contains("reader thread") || n.contains("writer thread")
                || n.startsWith("user authenticator") || n.startsWith("server connection")
                || n.startsWith("httpclient-")) {
            return NETWORK;
        }
        if (n.contains("scheduler") || n.contains("async") || n.startsWith("pool-") || n.startsWith("forkjoinpool")
                || n.contains("timer") || n.contains("executor")) {
            return ASYNC;
        }
        return OTHER;
    }

    void sample() {
        long[] ids = tmx.getAllThreadIds();
        ThreadInfo[] infos = tmx.getThreadInfo(ids, 0);
        long[] cpu = cpuOk ? cpuTimes(ids) : null;
        long[] alloc = allocOk ? allocated(ids) : null;
        java.util.Arrays.fill(threads, 0);
        @SuppressWarnings("deprecation") // getId() 在 Java 19 起不建議用，但 Java 8 只有它
        long self = Thread.currentThread().getId();
        int n = 0;
        boolean serverThread = false;
        Map<Long, long[]> next = new HashMap<Long, long[]>(ids.length * 2);
        for (int i = 0; i < ids.length; i++) {
            ThreadInfo info = i < infos.length ? infos[i] : null;
            if (info == null) {
                continue; // 已經結束
            }
            if (ids[i] == self) {
                continue; // agent 自己（比對 ID 不比對名稱：玩家的執行緒可以取同一個名字）
            }
            int g = groupOf(info.getThreadName());
            if (g == MAIN) {
                serverThread = true;
            }
            threads[g]++;
            n++;
            long c = cpu != null && i < cpu.length ? cpu[i] : -1;
            long a = alloc != null && i < alloc.length ? alloc[i] : -1;
            long[] p = prev.get(ids[i]);
            long pc = p == null ? 0 : p[0];
            long pa = p == null ? 0 : p[1];
            if (c >= 0 && c >= pc) {
                cpuNs[g] += c - pc;
            }
            if (a >= 0 && a >= pa) {
                allocBytes[g] += a - pa;
            }
            next.put(ids[i], new long[] {c < 0 ? pc : c, a < 0 ? pa : a});
        }
        prev = next;
        total = n;
        if (serverThread) {
            sawServerThread = true;
        }
    }

    private long[] cpuTimes(long[] ids) {
        if (batchCpu != null) {
            try {
                Object r = batchCpu.invoke(tmx, (Object) ids);
                if (r instanceof long[]) {
                    return (long[]) r;
                }
            } catch (Throwable t) {
                // 退回一個一個讀
            }
        }
        long[] out = new long[ids.length];
        for (int i = 0; i < ids.length; i++) {
            try {
                out[i] = tmx.getThreadCpuTime(ids[i]);
            } catch (RuntimeException e) {
                out[i] = -1;
            }
        }
        return out;
    }

    private long[] allocated(long[] ids) {
        try {
            Object r = batchAlloc.invoke(tmx, (Object) ids);
            if (r instanceof long[]) {
                return (long[]) r;
            }
        } catch (Throwable t) {
            // 讀不到就不給
        }
        return null;
    }
}
