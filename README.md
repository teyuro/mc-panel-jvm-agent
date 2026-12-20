# mc-panel-jvm-agent

teyuro 的 Minecraft 伺服器面板放在 Java 版伺服器裡的效能監測程式（Java agent）。正式環境用的就是這裡的原始碼，任何人都可以自己編譯，編出跟正式環境一模一樣的檔案（見[自己驗證](#自己驗證)）。

它只讀 Java 本身就有的效能統計（記憶體、GC 停頓、各類執行緒的 CPU、tick 時間），每 10 秒寫成一個數字檔給面板顯示。不連網路、不讀檔案、不執行指令，也不碰聊天、玩家、座標、背包。

## 它在哪裡執行

- 只在面板替玩家開的 **Java 版伺服器** 裡執行，也就是我們機房的機器上。伺服器啟動時由參數帶上：
  `-javaagent:/usr/local/lib/mcpanel/jvm-agent.jar`
- **不會在玩家的電腦上執行。** 連進伺服器玩的人不會下載它，遊戲客戶端也碰不到它。
- 伺服器主控台開機時、當機報告、spark 列出的 JVM 參數都看得到它，面板的常見問題也有一題說明。
- 檔案放在伺服器的系統目錄（root 擁有、唯讀），不在伺服器資料夾裡，所以面板的檔案總管與 SFTP 看不到它，也刪不掉它。

## 哪些伺服器會帶上它

不分版本，Java 版伺服器都會帶（Minecraft 1.2.5～26.x、各種核心共 48 組實測過）。差別只在量得到的項目：

| 伺服器 | 帶不帶 | 量得到的 |
|---|---|---|
| Java 版，Minecraft 1.16 以後 | 帶 | 全部，包括 tick 時間 |
| Java 版，Minecraft 1.16 以前 | 帶 | tick 時間以外的全部（舊版本沒有提供 tick 時間的官方介面） |
| Folia | 帶 | tick 時間以外的全部（Folia 每個區域各自 tick，沒有單一的 tick 時間） |
| Forge 1.6.4 以前 | 不帶 | 這麼舊的 Forge 讀不了 agent 的 class 檔，會印一行錯誤訊息，所以不帶 |
| 基岩版 | 不帶 | 不是 Java 寫的 |

另外，每次開機前會用同一個 Java 先試載一次，試不過就這次不帶，伺服器照常開機。

## 它讀什麼

全部來自 Java 標準的管理介面（`java.lang.management`）：

- **記憶體**：heap 的用量與上限；Metaspace、程式碼快取、direct buffer。
- **GC**：每一次回收停了多久、是哪一種（minor／old／concurrent／other）、回收後還剩多少。
- **執行緒**：依名稱分成五類（主執行緒、區塊、網路、背景、其他），統計每一類累計用了多少 CPU、配置了多少記憶體。**執行緒名稱只拿來分類，不會寫出去。**
- 載入的類別數、JIT 編譯花的時間、整個程序的 CPU 時間。
- **Minecraft 1.16 起**：最近 100 個 tick 各花了多久，來自 Minecraft 官方的 JMX（`net.minecraft.server:type=Server` 的 `tickTimes`）。為了讀這個，面板會把 `server.properties` 的 `enable-jmx-monitoring` 設成 `true`；這只是讓伺服器在 JVM 內部提供 tick 時間，**不會開任何連接埠**。

## 它寫什麼

每 10 秒寫一次伺服器容器裡的 `/tmp/mcpanel-jvm.json`。內容只有數字和固定的欄位名稱，節錄如下（數字是示意）：

```text
{"v":1,"ts":1765000000000,"up":3600000,"pid":42,
 "heap":{"used":1288490188,"committed":2147483648,"max":3221225472},
 "gc":{"minor":{"n":120,"ms":980.00,"max":35.00}, ...},
 "threads":{"total":64,"main":{"n":1,"cpuMs":2400000,"allocBytes":51539607552}, ...},
 "tick":{"n":100,"avg":12.30,"p50":11.80,"p95":21.40,"max":48.10}, ...}
```

完整格式寫在 [`Collector.java`](src/mcpanel/agent/Collector.java) 開頭的註解。

## 面板拿這些數字做什麼

- 伺服器卡片上可以展開的「JVM：…」詳細。
- 伺服器頁「效能」的曲線：回收後的記憶體、每分鐘 GC 停頓、tick 的 P95。
- 認出「回收後的記憶體一路往上」，也就是疑似有模組在漏記憶體。
- 管理員的監控儀表板。

這些數字留在面板自己的機器上，不會送給任何第三方。開關機、自動關機、調整記憶體這些自動處理都不看它們，只拿來顯示與提醒。

## 它不做的事

- **不改任何類別。** manifest 只有 `Premain-Class`，沒有宣告 `Can-Redefine-Classes`、`Can-Retransform-Classes`；`premain` 拿到的 `Instrumentation` 也不保留。
- **不連網路、不開連接埠、不執行指令、不讀任何檔案。** 唯一的檔案操作是寫上面那個輸出檔（先寫暫存檔再改名）。
- **不收聊天、玩家名單、IP、座標、背包。**
- 只開一條低優先權的背景執行緒。任何錯誤都會被吞掉，agent 出問題時伺服器照常開機。

## 自己驗證

### 1. 正式環境那一份

[Releases](../../releases) 附的 `jvm-agent.jar` 是直接從正式環境的伺服器裡取出來的：

- 大小：15,285 位元組
- SHA-256：`24b97a4a68fd3b741866129f6e545090c39b28786cfd299ebde93c29f6ada7f0`

### 2. 從原始碼重新編出同一個檔案

需要 JDK 21 以上，哪一家的都可以：

```sh
sh verify.sh
```

它會用這裡的原始碼重新編譯、打包，算出 SHA-256 再跟上面那個比。用 Oracle JDK 25（Windows）實測，跟正式環境（Red Hat JDK 21.0.13，Linux）編出來的完全一致。

只有一行不是從原始碼來的：jar 工具會在 `MANIFEST.MF` 記下打包用的 JDK 版本（`Created-By`），`verify.sh` 把正式環境那一行原樣寫進去。其他內容（5 個 class 檔、時間戳記）全部是重新編出來的。

### 3. 直接看編譯後的程式

```sh
jar xf jvm-agent.jar
javap -v -p mcpanel/agent/*.class
```

可以列出它用到的每一個類別與方法：裡面沒有 `java.net`（網路）、`Runtime.exec`／`ProcessBuilder`（執行指令），也沒有任何讀檔的 API。

## 檔案

| 檔案 | 說明 |
|---|---|
| `src/mcpanel/agent/Agent.java` | 進入點：開一條背景執行緒 |
| `src/mcpanel/agent/Collector.java` | 每 10 秒收集一次、寫出輸出檔 |
| `src/mcpanel/agent/GcTracker.java` | 記錄每一次 GC |
| `src/mcpanel/agent/ThreadSampler.java` | 執行緒分類與 CPU、配置量 |
| `src/mcpanel/agent/TickReader.java` | 讀 Minecraft 的 tick 時間 |
| `build.sh`、`MANIFEST.MF` | 面板打包伺服器映像檔時實際使用的編譯腳本與 manifest |
| `verify.sh` | 自己驗證用 |

原始碼註解裡的 `W095`、`S180`、`docker/CLAUDE.md` 是面板私有 repo 的內部文件編號。為了讓這裡的檔案跟正式環境編譯時用的一字不差，原樣保留。

## 授權

MIT，見 [LICENSE](LICENSE)。

## English

This is the source of the read-only Java agent that the teyuro Minecraft server panel attaches to the Java Edition servers it hosts. Every 10 seconds it reads standard JVM management data (heap, GC pauses, CPU time and allocation per thread group, and Minecraft's built-in tick times on 1.16+) and writes numbers only to `/tmp/mcpanel-jvm.json` inside the server container. It does not open ports, make network connections, run commands, read files, or touch chat, players, coordinates or inventories. It runs only on our servers, never on players' computers. Run `sh verify.sh` (JDK 21+) to rebuild the exact jar used in production and compare it with the SHA-256 above.
