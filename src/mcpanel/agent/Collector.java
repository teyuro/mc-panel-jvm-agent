package mcpanel.agent;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.CompilationMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.RuntimeMXBean;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;

/**
 * 每 10 秒收一次數字，寫到 /tmp/mcpanel-jvm.json（先寫暫存檔再改名，面板不會讀到寫一半的）。
 *
 * 輸出只有數字與固定的欄位名稱、種類名稱，沒有任何從伺服器或玩家來的字串。格式（v=1）：
 * {"v":1,"ts":現在,"up":JVM 跑了多久,"pid":…,
 *  "heap":{"used","committed","max"},"nonHeap":{"metaspace","codeCache","direct","mapped"},
 *  "gc":{"minor"|"old"|"concurrent"|"other":{"n","ms","max"},"explicit","hist":[8 格],
 *        "afterLast","afterLastAt","afterMin15m","afterOld","afterOldAt","recent":[[結束時間,毫秒,種類],…]},
 *  "threads":{"total","cpu":是否有,"alloc":是否有,"main"|"chunk"|"network"|"async"|"other":{"n","cpuMs","allocBytes"}},
 *  "tick":{"n","avg","p50","p95","max"} 或 null,"procCpuMs","classes","jitMs"}
 * 時間都是毫秒（epoch 或 JVM 啟動以來），記憶體都是 byte；讀不到的是 -1。面板照欄位白名單解析（panel/backend 的 jvmAgent.ts）。
 */
final class Collector implements Runnable {
    static final String OUT = "/tmp/mcpanel-jvm.json";
    static final String TMP = "/tmp/.mcpanel-jvm.json.tmp";
    private static final long FIRST_DELAY_MS = 5_000L;
    private static final long INTERVAL_MS = 10_000L;
    private static final int MAX_FAILURES = 30;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final boolean jmx;

    Collector(boolean jmx) {
        this.jmx = jmx;
    }

    @Override
    public void run() {
        try {
            Thread.sleep(FIRST_DELAY_MS);
            RuntimeMXBean rt = ManagementFactory.getRuntimeMXBean();
            GcTracker gc = new GcTracker(rt.getStartTime());
            gc.install();
            ThreadSampler threads = new ThreadSampler();
            TickReader tick = new TickReader(jmx);
            long pid = pidOf(rt.getName());
            int failures = 0;
            while (true) {
                try {
                    threads.sample();
                    long up = rt.getUptime();
                    double[] t = tick.read(threads.sawServerThread, up);
                    write(json(pid, up, gc, threads, t).getBytes(UTF8));
                    failures = 0;
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    // 例如 /tmp 寫不進去：一直失敗就停下來，不要每 10 秒白做一次
                    if (++failures >= MAX_FAILURES) {
                        return;
                    }
                }
                Thread.sleep(INTERVAL_MS);
            }
        } catch (InterruptedException e) {
            // 結束
        } catch (Throwable e) {
            // 初始化失敗：這個 JVM 不給數字，伺服器照常
        }
    }

    static long pidOf(String runtimeName) {
        if (runtimeName == null) {
            return -1;
        }
        int at = runtimeName.indexOf('@');
        String digits = at > 0 ? runtimeName.substring(0, at) : runtimeName;
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 先寫暫存檔再改名。暫存檔先刪再用 CREATE_NEW 開：那裡如果被放了符號連結，刪掉的是連結本身，不會寫到它指的地方。 */
    static void write(byte[] data) throws IOException, InterruptedException {
        Path tmp = Paths.get(TMP);
        Files.deleteIfExists(tmp);
        OutputStream os = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            os.write(data);
        } finally {
            os.close();
        }
        Files.move(tmp, Paths.get(OUT), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static String json(long pid, long uptime, GcTracker gc, ThreadSampler threads, double[] tick) {
        long now = System.currentTimeMillis();
        StringBuilder b = new StringBuilder(2048);
        b.append("{\"v\":1,\"ts\":").append(now).append(",\"up\":").append(uptime).append(",\"pid\":").append(pid);

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        b.append(",\"heap\":{\"used\":").append(heap.getUsed()).append(",\"committed\":").append(heap.getCommitted())
                .append(",\"max\":").append(heap.getMax()).append('}');

        long metaspace = -1;
        long codeCache = 0;
        boolean anyCode = false;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() != MemoryType.NON_HEAP) {
                continue;
            }
            String name = pool.getName();
            MemoryUsage u = pool.getUsage();
            if (u == null) {
                continue;
            }
            if ("Metaspace".equals(name)) {
                metaspace = u.getUsed();
            } else if (name.startsWith("CodeHeap") || "Code Cache".equals(name)) {
                codeCache += u.getUsed();
                anyCode = true;
            }
        }
        long direct = -1;
        long mapped = -1;
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName())) {
                direct = pool.getMemoryUsed();
            } else if ("mapped".equals(pool.getName())) {
                mapped = pool.getMemoryUsed();
            }
        }
        b.append(",\"nonHeap\":{\"metaspace\":").append(metaspace).append(",\"codeCache\":").append(anyCode ? codeCache : -1)
                .append(",\"direct\":").append(direct).append(",\"mapped\":").append(mapped).append('}');

        synchronized (gc) {
            b.append(",\"gc\":{");
            for (int k = 0; k < GcTracker.KINDS.length; k++) {
                b.append('"').append(GcTracker.KINDS[k]).append("\":{\"n\":").append(gc.count[k]).append(",\"ms\":");
                num(b, gc.totalMs[k]);
                b.append(",\"max\":");
                num(b, gc.maxMs[k]);
                b.append("},");
            }
            b.append("\"explicit\":").append(gc.explicit).append(",\"hist\":[");
            for (int i = 0; i < gc.hist.length; i++) {
                if (i > 0) {
                    b.append(',');
                }
                b.append(gc.hist[i]);
            }
            b.append("],\"afterLast\":").append(gc.afterLast).append(",\"afterLastAt\":").append(gc.afterLastAt)
                    .append(",\"afterMin15m\":").append(gc.afterMin15m(now)).append(",\"afterOld\":").append(gc.afterOld)
                    .append(",\"afterOldAt\":").append(gc.afterOldAt).append(",\"recent\":[");
            List<long[]> recent = gc.recentPauses();
            for (int i = 0; i < recent.size(); i++) {
                long[] r = recent.get(i);
                if (i > 0) {
                    b.append(',');
                }
                b.append('[').append(r[0]).append(',').append(r[1]).append(',').append(r[2]).append(']');
            }
            b.append("]}");
        }

        b.append(",\"threads\":{\"total\":").append(threads.total).append(",\"cpu\":").append(threads.cpuAvailable())
                .append(",\"alloc\":").append(threads.allocAvailable());
        for (int g = 0; g < ThreadSampler.GROUPS.length; g++) {
            b.append(",\"").append(ThreadSampler.GROUPS[g]).append("\":{\"n\":").append(threads.threads[g])
                    .append(",\"cpuMs\":").append(threads.cpuNs[g] / 1_000_000L).append(",\"allocBytes\":")
                    .append(threads.allocBytes[g]).append('}');
        }
        b.append('}');

        if (tick == null) {
            b.append(",\"tick\":null");
        } else {
            b.append(",\"tick\":{\"n\":").append((long) tick[0]).append(",\"avg\":");
            num(b, tick[1]);
            b.append(",\"p50\":");
            num(b, tick[2]);
            b.append(",\"p95\":");
            num(b, tick[3]);
            b.append(",\"max\":");
            num(b, tick[4]);
            b.append('}');
        }

        b.append(",\"procCpuMs\":").append(processCpuMs());
        ClassLoadingMXBean cl = ManagementFactory.getClassLoadingMXBean();
        b.append(",\"classes\":").append(cl.getLoadedClassCount());
        CompilationMXBean jit = ManagementFactory.getCompilationMXBean();
        long jitMs = -1;
        if (jit != null && jit.isCompilationTimeMonitoringSupported()) {
            jitMs = jit.getTotalCompilationTime();
        }
        b.append(",\"jitMs\":").append(jitMs).append('}');
        return b.toString();
    }

    private static long processCpuMs() {
        try {
            OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
            Class<?> ext = Class.forName("com.sun.management.OperatingSystemMXBean");
            if (!ext.isInstance(os)) {
                return -1;
            }
            Method m = ext.getMethod("getProcessCpuTime");
            Object v = m.invoke(os);
            return v instanceof Number && ((Number) v).longValue() >= 0 ? ((Number) v).longValue() / 1_000_000L : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 小數兩位、不會出現 NaN／Infinity（JSON 不接受）。 */
    private static void num(StringBuilder b, double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            b.append(-1);
            return;
        }
        b.append(String.format(Locale.ROOT, "%.2f", v));
    }
}
