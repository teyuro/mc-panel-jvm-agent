package mcpanel.agent;

import java.lang.instrument.Instrumentation;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 面板的 JVM agent（待辦 W095，2026-11-16）。
 *
 * 只讀 Java 標準的管理介面（java.lang.management）與 Minecraft 官方的 JMX（1.16 起，enable-jmx-monitoring），
 * 每 10 秒把固定欄位的數字寫到容器的 /tmp/mcpanel-jvm.json，面板讀它顯示 GC 的停頓、各類執行緒的 CPU 與配置量、tick 時間。
 *
 * 刻意不做的事（濫用與相容性的考量，見 docker/CLAUDE.md 的 S180）：
 * - 不改任何類別：Instrumentation 不保留，manifest 也不宣告 Can-Redefine／Can-Retransform。
 * - 不開連接埠、不執行指令、不讀別的檔案，不收聊天、玩家、座標、背包。
 * - 玩家控制得到的字串（執行緒名稱）只拿來分類，不寫出去。
 * - premain 包住所有例外：agent 出任何錯，伺服器都照常開機。
 *
 * 參數（-javaagent:…jar=參數，由 detect-jvm-heap.sh 依版本決定，玩家改不到）：
 * - jmx：讀 Minecraft 的 tick 時間（只對 1.16 起的版本給，舊版沒有這個 MBean）。
 *
 * 要能在 Java 8 跑（1.2.5～1.16 的伺服器用 Java 8），編譯用 --release 8，不能用 Java 9 以後的 API。
 */
public final class Agent {
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    private Agent() {
    }

    public static void premain(String args, Instrumentation inst) {
        // inst 刻意不留：這個 agent 不需要、也不應該改類別
        try {
            start(args);
        } catch (Throwable t) {
            // 什麼都不做：agent 出錯不能讓伺服器開不了機
        }
    }

    public static void premain(String args) {
        premain(args, null);
    }

    static void start(String args) {
        // 同一個 JVM 帶了兩次（例如玩家在參數檔又加了一次）只跑一份
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        boolean jmx = false;
        if (args != null) {
            for (String part : args.split(",")) {
                if ("jmx".equals(part.trim())) {
                    jmx = true;
                }
            }
        }
        Thread t = new Thread(new Collector(jmx), "mcpanel-jvm-agent");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }
}
