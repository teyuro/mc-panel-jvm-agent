package mcpanel.agent;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import javax.management.MBeanServer;
import javax.management.ObjectName;

/**
 * Minecraft 官方的 tick 時間：server.properties 的 enable-jmx-monitoring=true 時（1.16 起），伺服器在 JVM 內部登記
 * net.minecraft.server:type=Server（不開連接埠），屬性 tickTimes 是最近 100 個 tick 各花了多少奈秒。
 *
 * 第一次碰 JMX 刻意等到伺服器開好之後（看到主執行緒、JVM 跑了 60 秒以上）：取得 JMX 的伺服器會順便初始化
 * java.util.logging，太早做的話伺服器自己後來設定的日誌管理會被蓋掉（Java agent 常見的坑）。
 * 讀不到（舊版、Folia 的 tick 不在這裡、玩家關掉了設定）就回 null，不丟例外。
 */
final class TickReader {
    private static final String BEAN = "net.minecraft.server:type=Server";
    private static final long READY_UPTIME_MS = 60_000L;

    private final boolean enabled;
    private MBeanServer server;
    private ObjectName name;
    private int failures;

    TickReader(boolean enabled) {
        this.enabled = enabled;
    }

    /** {樣本數, 平均, 中位數, 第 95 百分位, 最長}，單位毫秒；讀不到回 null。 */
    double[] read(boolean serverThreadSeen, long uptimeMs) {
        if (!enabled || failures >= 20) {
            return null;
        }
        if (server == null) {
            if (!serverThreadSeen || uptimeMs < READY_UPTIME_MS) {
                return null;
            }
            try {
                server = ManagementFactory.getPlatformMBeanServer();
                name = new ObjectName(BEAN);
            } catch (Throwable t) {
                failures = 20;
                return null;
            }
        }
        try {
            if (!server.isRegistered(name)) {
                return null;
            }
            Object v = server.getAttribute(name, "tickTimes");
            if (!(v instanceof long[])) {
                failures++;
                return null;
            }
            long[] raw = (long[]) v;
            long[] ns = new long[raw.length];
            int n = 0;
            for (long x : raw) {
                if (x > 0) {
                    ns[n++] = x;
                }
            }
            if (n == 0) {
                return null;
            }
            ns = Arrays.copyOf(ns, n);
            Arrays.sort(ns);
            double sum = 0;
            for (long x : ns) {
                sum += x;
            }
            failures = 0;
            return new double[] {n, sum / n / 1e6, ns[(n - 1) / 2] / 1e6, ns[(int) Math.ceil(n * 0.95) - 1] / 1e6, ns[n - 1] / 1e6};
        } catch (Throwable t) {
            failures++;
            return null;
        }
    }
}
