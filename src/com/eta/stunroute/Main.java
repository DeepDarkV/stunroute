package com.eta.stunroute;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * stunroute: 把 DNS TXT 里发布的 STUN 映射端点 (ip:port) 自动落到本机。
 *
 * 原理（v1.0.0 honk 方案）：
 *   1) 给每个服务分配一个回环地址 VIP（127.0.0.x），把“域名 → VIP”写成 honk 的
 *      hosts 规则文件，并在 honk 的 config.dae 的 dns { } 里挂上 use_host，
 *      由 honk DNS 模块直接应答 A 记录。
 *   2) iptables nat OUTPUT 里把 VIP:port DNAT 到 TXT 里发布的最新 ip:port，
 *      并在 POSTROUTING 做 MASQUERADE。
 *   3) 定时查询 TXT，端点变化时就地替换规则（不需要任何常驻中继进程）。
 */
public final class Main {

    static final String VERSION = "1.0.0";
    static final String DEFAULT_HONK_CONFIG = "/data/adb/honk/config.dae";
    static Path base;
    static Path logFile;
    static Path stateFile;
    static final Object LOG_LOCK = new Object();

    static String dnsServer = "223.5.5.5";
    static int dnsPort = 53;
    static int interval = 60;
    static boolean dnsAlias = true;
    static String honkConfig = DEFAULT_HONK_CONFIG;
    /** honk hosts 规则文件；留空 = <base>/honk-hosts.txt */
    static String honkHosts = "";
    static int webPort = 8767;
    static String modDir = "/data/adb/modules/stunroute";
    static volatile boolean kick = false;
    static volatile long lastWebRetry = 0;
    static final LinkedHashMap<String, Service> services = new LinkedHashMap<>();

    static String honkHostsPath() {
        if (honkHosts != null && !honkHosts.trim().isEmpty()) return honkHosts.trim();
        return base.resolve("honk-hosts.txt").toString();
    }

    static long cfgStamp = -1;

    public static void main(String[] args) throws Exception {
        base = Paths.get(args.length > 0 ? args[0] : "/data/adb/stunroute");
        if (args.length > 1 && !args[1].isEmpty()) modDir = args[1];
        Path logDir = base.resolve("logs");
        Files.createDirectories(logDir);
        logFile = logDir.resolve("stunroute.log");
        stateFile = base.resolve("state.properties");

        log("==== stunroute " + VERSION + " start, base=" + base + ", mod=" + modDir);
        refreshConfig(true);
        Web.restart(webPort, modDir + "/webroot");

        long next = 0;
        while (true) {
            try {
                refreshConfig(false);
                long now = System.currentTimeMillis();
                if (kick || now >= next) {
                    kick = false;
                    doCycle();
                    next = System.currentTimeMillis() + Math.max(10, interval) * 1000L;
                }
            } catch (Throwable t) {
                log("循环异常: " + t);
            }
            Thread.sleep(500);
        }
    }

    static void doCycle() {
        // Web 服务自愈：在旧进程还没释放端口时启动会 BindException，这里定期重试
        if (Web.server == null && System.currentTimeMillis() - lastWebRetry > 20_000L) {
            lastWebRetry = System.currentTimeMillis();
            Web.restart(webPort, modDir + "/webroot");
        }
        // 先解析 TXT 更新端点（vip 留空时要先有 IP，别名与 iptables 才有值可用）
        synchronized (services) {
            for (Service s : services.values()) refreshEndpoint(s);
        }
        // 同步 honk 的 DNS 别名（hosts 规则 + config.dae 的 use_host + SIGHUP 重载）
        try {
            HonkDns.ensure(dnsAlias);
        } catch (Throwable t) {
            log("honk DNS 别名同步失败: " + t);
        }
        Iptables.sync(services);
        saveState();
    }

    // ---------------- 配置 ----------------

    static void refreshConfig(boolean force) {
        Path f = base.resolve("services.conf");
        if (!Files.exists(f)) {
            log("缺少 " + f + "，使用空配置");
            return;
        }
        try {
            long stamp = Files.getLastModifiedTime(f).toMillis();
            if (!force && stamp == cfgStamp) return;
            cfgStamp = stamp;

            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            LinkedHashMap<String, Service> next = new LinkedHashMap<>();
            String dns = dnsServer;
            int dnsP = dnsPort;
            int itv = interval;
            boolean alias = dnsAlias;
            String hc = honkConfig;
            String hh = honkHosts;
            int wp = webPort;

            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#")) {
                    String c = line.substring(1).trim();
                    if (c.startsWith("dns_server=")) {
                        String v = c.substring(11).trim();
                        int c1 = v.indexOf(':');
                        if (c1 > 0 && v.indexOf(':', c1 + 1) < 0) {
                            dns = v.substring(0, c1);
                            dnsP = parseIntSafe(v.substring(c1 + 1), 53);
                        } else {
                            dns = v;
                            dnsP = 53;
                        }
                    }
                    else if (c.startsWith("interval=")) itv = parseIntSafe(c.substring(9).trim(), itv);
                    else if (c.startsWith("dns_alias=")) alias = "1".equals(c.substring(10).trim()) || "true".equalsIgnoreCase(c.substring(10).trim());
                    else if (c.startsWith("honk_config=")) hc = c.substring("honk_config=".length()).trim();
                    else if (c.startsWith("honk_hosts=")) hh = c.substring("honk_hosts=".length()).trim();
                    else if (c.startsWith("web_port=")) wp = parseIntSafe(c.substring(9).trim(), wp);
                    // 旧版 netproxyctl= / lan_dns* 键已废弃（v1.0.0 起改用 honk），忽略
                    continue;
                }
                Service s = Service.parse(line);
                if (s != null) next.put(s.name, s);
            }
            dnsServer = dns;
            dnsPort = dnsP;
            interval = itv;
            dnsAlias = alias;
            boolean honkChanged = !hc.equals(honkConfig) || !hh.equals(honkHosts);
            honkConfig = hc;
            honkHosts = hh;
            webPort = wp;
            if (honkChanged) HonkDns.reset();
            synchronized (services) {
                LinkedHashMap<String, Service> merged = new LinkedHashMap<>();
                for (Service s : next.values()) {
                    Service old = services.get(s.name);
                    if (old != null && old.vip.equals(s.vip) && old.port == s.port) {
                        s.curIp = old.curIp;
                        s.curPort = old.curPort;
                        s.updatedAt = old.updatedAt;
                    }
                    merged.put(s.name, s);
                }
                services.clear();
                services.putAll(merged);
            }
            log("配置已载入: " + next.size() + " 个服务, dns=" + dnsServer + ":" + dnsPort + ", interval=" + interval + "s, alias=" + dnsAlias + ", honk=" + honkConfig + ", web=" + webPort);
        } catch (Throwable t) {
            log("读取配置失败: " + t);
        }
    }

    // ---------------- 端点刷新 ----------------

    static void refreshEndpoint(Service s) {
        if (s.txt == null || s.txt.isEmpty()) return;
        try {
            List<String> records = Dns.queryTxt(s.txt, dnsServer, dnsPort, 4000);
            if (records.isEmpty()) {
                log("[" + s.name + "] TXT 无记录: " + s.txt);
                return;
            }
            String payload = records.get(0);
            String[] ep = parseEndpoint(payload, s.key);
            if (ep == null) {
                log("[" + s.name + "] 无法解析 TXT: " + payload);
                return;
            }
            String ip = ep[0];
            int port = Integer.parseInt(ep[1]);
            boolean changed = !ip.equals(s.curIp) || port != s.curPort;
            s.curIp = ip;
            s.curPort = port;
            if (changed) {
                log("[" + s.name + "] 端点更新: " + ip + ":" + port);
                s.updatedAt = System.currentTimeMillis();
            }
            // vip 留空/auto 时跟随端点 IP：公网 IP 变了，拦截规则也要跟着换
            if (s.vipAuto && !ip.equals(s.vip)) {
                String old = s.vip;
                s.vip = ip;
                log("[" + s.name + "] 拦截地址跟随端点: " + (old == null || old.isEmpty() ? "(空)" : old) + " → " + ip);
            }
        } catch (Throwable t) {
            log("[" + s.name + "] 查询 TXT 失败: " + t);
        }
    }

    /**
     * 支持:
     *   ip=1.2.3.4 port=1567
     *   ssh=1.2.3.4:2222        (按 key 取)
     *   {"ssh":"1.2.3.4:2222"}  (按 key 取)
     *   1.2.3.4:1567
     *   [240e::1]:1567
     */
    static String[] parseEndpoint(String raw, String key) {
        if (raw == null) return null;
        String p = raw.trim();
        if (p.isEmpty()) return null;

        // JSON 形态
        if (p.startsWith("{")) {
            String v = jsonPick(p, key);
            if (v == null) return null;
            return parseHostPort(v);
        }
        // key=host:port 形态
        if (key != null && !key.isEmpty()) {
            for (String tok : p.split("[\\s;,]+")) {
                int eq = tok.indexOf('=');
                if (eq > 0 && tok.substring(0, eq).equalsIgnoreCase(key)) {
                    String[] r = parseHostPort(tok.substring(eq + 1));
                    if (r != null) return r;
                }
            }
        }
        // ip=... port=...
        String ip = field(p, "ip");
        String port = field(p, "port");
        if (ip != null && port != null) return new String[]{ip, port};
        // 裸 host:port
        return parseHostPort(p);
    }

    static String jsonPick(String json, String key) {
        if (key == null || key.isEmpty()) return null;
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return null;
        int c = json.indexOf(':', i + needle.length());
        if (c < 0) return null;
        int q1 = json.indexOf('"', c + 1);
        if (q1 < 0) return null;
        int q2 = json.indexOf('"', q1 + 1);
        if (q2 < 0) return null;
        return json.substring(q1 + 1, q2);
    }

    static String field(String s, String name) {
        String[] toks = s.split("[\\s;,]+");
        for (String t : toks) {
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).equalsIgnoreCase(name)) return t.substring(eq + 1);
        }
        return null;
    }

    static String[] parseHostPort(String v) {
        String x = v.trim();
        if (x.startsWith("[")) {
            int rb = x.indexOf(']');
            if (rb < 0) return null;
            String host = x.substring(1, rb);
            int c = x.indexOf(':', rb);
            if (c < 0) return new String[]{host, "0"};
            return new String[]{host, x.substring(c + 1).trim()};
        }
        // 纯 IPv6 无端口
        if (x.indexOf(':') != x.lastIndexOf(':')) return new String[]{x, "0"};
        int c = x.lastIndexOf(':');
        if (c < 0) return null;
        String host = x.substring(0, c).trim();
        String port = x.substring(c + 1).trim();
        if (host.isEmpty() || !port.matches("\\d{1,5}")) return null;
        return new String[]{host, port};
    }

    // ---------------- 配置导出 / 导入 ----------------

    static String exportJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("app", "stunroute");
        m.put("version", VERSION);
        m.put("exportedAt", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").format(new Date()));
        m.put("globals", globalsMap());
        List<Object> list = new ArrayList<>();
        synchronized (services) {
            for (Service s : services.values()) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("name", s.name);
                o.put("domain", nz(s.domain));
                o.put("vip", s.vipAuto ? "" : nz(s.vip));
                o.put("port", s.port);
                o.put("proto", nz(s.proto));
                o.put("txt", nz(s.txt));
                o.put("key", nz(s.key));
                list.add(o);
            }
        }
        m.put("services", list);
        return Json.stringify(m);
    }

    /** 把当前配置写成文件保存到 /sdcard/Download，返回路径。 */
    static String exportToFile() {
        try {
            String json = exportJson();
            String name = "stunroute-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".json";
            Path dir = Paths.get("/sdcard/Download");
            Files.createDirectories(dir);
            Path f = dir.resolve(name);
            Files.write(f, json.getBytes(StandardCharsets.UTF_8));
            log("配置已导出到 " + f);
            return "{\"ok\":true,\"path\":" + Json.stringify(f.toString())
                    + ",\"name\":" + Json.stringify(name) + "}";
        } catch (Throwable t) {
            log("导出文件失败: " + t);
            return "{\"ok\":false,\"error\":" + Json.stringify(String.valueOf(t)) + "}";
        }
    }

    static String importJson(String body) {
        try {
            Object o = Json.parse(body);
            if (!(o instanceof Map)) return "{\"ok\":false,\"error\":\"配置不是 JSON 对象\"}";
            Map<?, ?> m = (Map<?, ?>) o;
            String app = Json.s(m.get("app"));
            if (app != null && !"stunroute".equals(app)) {
                return "{\"ok\":false,\"error\":\"不是 stunroute 的配置\"}";
            }
            applyFromWeb(m);
            int n;
            synchronized (services) { n = services.size(); }
            return "{\"ok\":true,\"services\":" + n + "}";
        } catch (Throwable t) {
            log("导入配置失败: " + t);
            return "{\"ok\":false,\"error\":" + Json.stringify(String.valueOf(t)) + "}";
        }
    }

    // ---------------- 每条映射在 honk 侧的配置 ----------------

    /** 该映射对应的 honk hosts 规则（没有域名或拦截地址则返回空串）。 */
    static String describeHonkRule(Service s) {
        String r = HonkDns.ruleFor(s);
        return r == null ? "" : r;
    }

    static String buildHonkScript(Service s, String rule) {
        if (rule == null || rule.isEmpty()) {
            return "# 该映射未配置域名或拦截地址为空，不需要 honk DNS 别名\n"
                    + "# 只做 iptables DNAT（拦截 " + nz(s.vip) + ":" + s.port + " → TXT 端点）";
        }
        return "# stunroute 守护进程自动维护，以下为等价说明\n"
                + "# 1) hosts 规则文件 " + honkHostsPath() + ":\n"
                + rule + "\n\n"
                + "# 2) honk 配置 " + honkConfig + " 的 dns { } 块内需包含:\n"
                + "use_host: '" + honkHostsPath() + "'\n\n"
                + "# 3) 重载 honk 使其生效:\n"
                + "/system/bin/sh /data/adb/honk/scripts/honk-ctl reload";
    }

    static String findDnatRule(Service s) {
        if (s.vip == null || s.vip.isEmpty()) return "";
        String out = Iptables.sh("iptables -t nat -S ETA_STUN 2>/dev/null");
        for (String line : out.split("\n")) {
            if (line.contains("-d " + s.vip + "/32") && line.contains("--dport " + s.port + " ")) {
                return line.trim();
            }
        }
        return "";
    }

    static String findMasqRule(Service s) {
        if (s.curIp == null || s.curPort <= 0) return "";
        String out = Iptables.sh("iptables -t nat -S ETA_STUN_POST 2>/dev/null");
        for (String line : out.split("\n")) {
            if (line.contains("-d " + s.curIp + "/32") && line.contains("--dport " + s.curPort + " ")) {
                return line.trim();
            }
        }
        return "";
    }

    static String honkInfoJson(String name) {
        Service s;
        synchronized (services) {
            s = services.get(name);
        }
        if (s == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", s.name);
        m.put("domain", nz(s.domain));
        m.put("vip", s.vipAuto ? "" : nz(s.vip));
        m.put("vipAuto", s.vipAuto);
        m.put("vipResolved", nz(s.vip));
        m.put("port", s.port);
        m.put("proto", nz(s.proto));
        m.put("target", s.curIp == null ? "" : s.curIp + ":" + s.curPort);

        // iptables 侧：这条映射实际落地的两条规则
        Map<String, Object> ip = new LinkedHashMap<>();
        ip.put("dnat", findDnatRule(s));
        ip.put("masq", findMasqRule(s));
        m.put("iptables", ip);

        // honk 侧：DNS 别名规则
        String rule = describeHonkRule(s);
        m.put("rule", rule);
        m.put("script", buildHonkScript(s, rule));
        boolean present = false;
        if (!rule.isEmpty()) {
            for (String line : HonkDns.hostsContent().split("\n")) {
                if (line.trim().equals(rule)) {
                    present = true;
                    break;
                }
            }
        }
        m.put("present", present);
        m.put("useHost", HonkDns.useHostPresent());
        m.put("honkRunning", HonkDns.honkPid() > 0);
        m.put("hostsFile", honkHostsPath());
        m.put("honkConfig", honkConfig);
        return Json.stringify(m);
    }

    /** 模块对系统 / honk 的全局改动汇总。 */
    static String globalInfoJson() {
        Map<String, Object> m = new LinkedHashMap<>();

        int pid = HonkDns.honkPid();
        Map<String, Object> honk = new LinkedHashMap<>();
        honk.put("running", pid > 0);
        honk.put("pid", pid);
        honk.put("config", honkConfig);
        honk.put("configExists", Files.exists(Paths.get(honkConfig)));
        honk.put("useHost", HonkDns.useHostPresent());
        honk.put("hostsFile", honkHostsPath());
        honk.put("hostsContent", HonkDns.hostsContent());
        m.put("honk", honk);

        // iptables 链
        m.put("dnatChain", Iptables.sh("iptables -t nat -S ETA_STUN 2>/dev/null").trim());
        m.put("postChain", Iptables.sh("iptables -t nat -S ETA_STUN_POST 2>/dev/null").trim());
        m.put("hookOutput", Iptables.shOk("iptables -t nat -C OUTPUT -j ETA_STUN"));
        m.put("hookPost", Iptables.shOk("iptables -t nat -C POSTROUTING -j ETA_STUN_POST"));

        // 其他
        m.put("serviceCount", services.size());
        m.put("watchdog", new File("/data/adb/modules/stunroute/watchdog.sh").exists());
        return Json.stringify(m);
    }

    // ---------------- Web 配置接口 ----------------

    static Map<String, Object> globalsMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dns_server", dnsPort == 53 ? dnsServer : dnsServer + ":" + dnsPort);
        m.put("interval", interval);
        m.put("dns_alias", dnsAlias);
        m.put("web_port", webPort);
        m.put("honk_config", honkConfig);
        m.put("honk_hosts", honkHostsPath());
        return m;
    }

    static synchronized void applyFromWeb(Object body) throws IOException {
        Map<?, ?> m = body instanceof Map ? (Map<?, ?>) body : Collections.emptyMap();
        Object g = m.get("globals");
        if (g instanceof Map) {
            Map<?, ?> gm = (Map<?, ?>) g;
            String d = Json.s(gm.get("dns_server"));
            if (d != null && !d.trim().isEmpty()) {
                String v = d.trim();
                int c1 = v.indexOf(':');
                if (c1 > 0 && v.indexOf(':', c1 + 1) < 0) {
                    dnsServer = v.substring(0, c1);
                    dnsPort = parseIntSafe(v.substring(c1 + 1), 53);
                } else {
                    dnsServer = v;
                    dnsPort = 53;
                }
            }
            interval = Math.max(10, Json.i(gm.get("interval"), interval));
            dnsAlias = Json.b(gm.get("dns_alias"), dnsAlias);
            String hc = Json.s(gm.get("honk_config"));
            if (hc != null && !hc.trim().isEmpty()) honkConfig = hc.trim();
            String hh = Json.s(gm.get("honk_hosts"));
            if (hh != null) honkHosts = hh.trim();
            int wp = Json.i(gm.get("web_port"), webPort);
            if (wp >= 1024 && wp <= 65535) webPort = wp;
        }

        List<Service> svcs = new ArrayList<>();
        Object ls = m.get("services");
        if (ls instanceof List) {
            for (Object o : (List<?>) ls) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> sm = (Map<?, ?>) o;
                Service s = new Service();
                s.name = nz(Json.s(sm.get("name")));
                s.domain = nz(Json.s(sm.get("domain")));
                s.vip = nz(Json.s(sm.get("vip")));
                s.port = Json.i(sm.get("port"), 0);
                s.proto = nz(Json.s(sm.get("proto")));
                if (s.proto.isEmpty()) s.proto = "tcp";
                s.txt = nz(Json.s(sm.get("txt")));
                s.key = nz(Json.s(sm.get("key")));
                s.vipAuto = s.vip.isEmpty() || s.vip.equalsIgnoreCase("auto") || s.vip.equals("@");
                if (s.name.isEmpty() || s.port <= 0) continue;
                if (!s.vipAuto && s.vip.isEmpty()) continue;
                Service old = services.get(s.name);
                if (old != null) {
                    s.curIp = old.curIp;
                    s.curPort = old.curPort;
                    s.updatedAt = old.updatedAt;
                }
                svcs.add(s);
            }
        }

        writeConfigFile(svcs);
        LinkedHashMap<String, Service> next = new LinkedHashMap<>();
        for (Service s : svcs) next.put(s.name, s);
        synchronized (services) {
            services.clear();
            services.putAll(next);
        }
        try {
            cfgStamp = Files.getLastModifiedTime(base.resolve("services.conf")).toMillis();
        } catch (Throwable ignore) {
        }
        HonkDns.reset();
        if (Web.port != webPort) {
            Web.restart(webPort, modDir + "/webroot");
        }
        kick = true;
        log("Web: 保存配置，共 " + svcs.size() + " 个服务, dns=" + dnsServer + ":" + dnsPort + ", interval=" + interval + "s, honk=" + honkConfig);
    }

    static void writeConfigFile(List<Service> svcs) throws IOException {
        StringBuilder b = new StringBuilder();
        b.append("# ============ stunroute 配置（Web 界面生成，可直接编辑） ============\n");
        b.append("#dns_server=").append(dnsPort == 53 ? dnsServer : dnsServer + ":" + dnsPort).append('\n');
        b.append("#interval=").append(interval).append('\n');
        b.append("#dns_alias=").append(dnsAlias ? 1 : 0).append('\n');
        b.append("#honk_config=").append(honkConfig).append('\n');
        b.append("#honk_hosts=").append(honkHostsPath()).append('\n');
        b.append("#web_port=").append(webPort).append('\n');
        b.append("#\n# 格式: 名称|域名|回环地址|端口|协议|TXT记录名|键\n");
        for (Service s : svcs) {
            b.append(nz(s.name)).append('|')
                    .append(nz(s.domain)).append('|')
                    .append(s.vipAuto ? "" : nz(s.vip)).append('|')
                    .append(s.port).append('|')
                    .append(nz(s.proto)).append('|')
                    .append(nz(s.txt)).append('|')
                    .append(nz(s.key)).append('\n');
        }
        Path f = base.resolve("services.conf");
        Files.write(f, b.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }

    static List<String> tailLog(int n) {
        List<String> out = new ArrayList<>();
        try {
            if (!Files.exists(logFile)) return out;
            List<String> all = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            int start = Math.max(0, all.size() - n);
            out.addAll(all.subList(start, all.size()));
        } catch (Throwable ignore) {
        }
        return out;
    }

    // ---------------- 状态与日志 ----------------

    static void saveState() {
        StringBuilder sb = new StringBuilder();
        sb.append("# updated=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())).append('\n');
        synchronized (services) {
            for (Service s : services.values()) {
                sb.append(s.name).append(".target=").append(s.curIp == null ? "" : s.curIp + ":" + s.curPort).append('\n');
                sb.append(s.name).append(".domain=").append(s.domain == null ? "" : s.domain).append('\n');
                sb.append(s.name).append(".vip=").append(s.vip == null ? "" : s.vip + ":" + s.port).append('\n');
            }
        }
        try {
            Files.write(stateFile, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignore) {
        }
    }

    static void log(String msg) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + " " + msg;
        synchronized (LOG_LOCK) {
            try {
                if (Files.exists(logFile) && Files.size(logFile) > 512 * 1024) {
                    List<String> all = Files.readAllLines(logFile, StandardCharsets.UTF_8);
                    int keep = Math.min(all.size(), 2000);
                    Files.write(logFile, all.subList(all.size() - keep, all.size()), StandardCharsets.UTF_8);
                }
                try (BufferedWriter w = Files.newBufferedWriter(logFile,
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                    w.write(line);
                    w.newLine();
                }
            } catch (Throwable ignore) {
            }
        }
    }

    static int parseIntSafe(String s, int d) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return d; }
    }

    // ---------------- 服务模型 ----------------

    static final class Service {
        String name;
        String domain;   // 可选：应用访问用的域名
        String vip;      // 拦截目标：固定 IP，或留空/auto 表示跟随 TXT 里的 IP
        boolean vipAuto; // vip 是否跟随端点 IP
        int port;        // 应用访问的端口（保持原端口，便于客户端无感）
        String proto = "tcp";
        String txt;      // TXT 记录名
        String key;      // TXT 整表中的键

        String curIp;
        int curPort;
        long updatedAt;

        /** name|domain|vip|port|proto|txt|key */
        static Service parse(String line) {
            String[] f = line.split("\\|", -1);
            if (f.length < 4) return null;
            Service s = new Service();
            s.name = f[0].trim();
            s.domain = f[1].trim();
            s.vip = f[2].trim();
            try { s.port = Integer.parseInt(f[3].trim()); } catch (Throwable t) { return null; }
            if (f.length > 4 && !f[4].trim().isEmpty()) s.proto = f[4].trim();
            if (f.length > 5) s.txt = f[5].trim();
            if (f.length > 6) s.key = f[6].trim();
            s.vipAuto = s.vip.isEmpty() || s.vip.equalsIgnoreCase("auto") || s.vip.equals("@");
            if (s.name.isEmpty()) return null;
            if (!s.vipAuto && s.vip.isEmpty()) return null;
            return s;
        }
    }

    // ---------------- DNS TXT 查询 ----------------

    static final class Dns {
        static List<String> queryTxt(String name, String server, int port, int timeoutMs) throws IOException {
            byte[] q = buildQuery(name);
            try (DatagramSocket ds = new DatagramSocket()) {
                ds.setSoTimeout(timeoutMs);
                ds.send(new DatagramPacket(q, q.length, InetAddress.getByName(server), port));
                byte[] buf = new byte[4096];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                ds.receive(resp);
                return parse(resp.getData(), resp.getLength());
            }
        }

        static byte[] buildQuery(String name) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int id = (int) (Math.random() * 65535);
            write16(b, id);
            write16(b, 0x0100); // RD
            write16(b, 1);
            write16(b, 0);
            write16(b, 0);
            write16(b, 0);
            for (String part : name.split("\\.")) {
                byte[] pb = part.getBytes(StandardCharsets.US_ASCII);
                b.write(pb.length);
                b.write(pb);
            }
            b.write(0);
            write16(b, 16); // TXT
            write16(b, 1);  // IN
            return b.toByteArray();
        }

        static void write16(ByteArrayOutputStream b, int v) {
            b.write((v >> 8) & 0xFF);
            b.write(v & 0xFF);
        }

        static int u16(byte[] d, int o) {
            return ((d[o] & 0xFF) << 8) | (d[o + 1] & 0xFF);
        }

        static long u32(byte[] d, int o) {
            return ((long) (d[o] & 0xFF) << 24) | ((long) (d[o + 1] & 0xFF) << 16)
                    | ((long) (d[o + 2] & 0xFF) << 8) | (d[o + 3] & 0xFF);
        }

        static int skipName(byte[] d, int off) {
            while (off < d.length) {
                int len = d[off] & 0xFF;
                if (len == 0) return off + 1;
                if ((len & 0xC0) == 0xC0) return off + 2;
                off += 1 + len;
            }
            return off;
        }

        static List<String> parse(byte[] d, int len) {
            List<String> out = new ArrayList<>();
            try {
                int qd = u16(d, 4);
                int an = u16(d, 6);
                int off = 12;
                for (int i = 0; i < qd; i++) {
                    off = skipName(d, off) + 4;
                }
                for (int i = 0; i < an && off < len; i++) {
                    off = skipName(d, off);
                    int type = u16(d, off);
                    int rdlen = u16(d, off + 8);
                    off += 10;
                    int end = off + rdlen;
                    if (type == 16) {
                        StringBuilder sb = new StringBuilder();
                        int p = off;
                        while (p < end) {
                            int sl = d[p++] & 0xFF;
                            int take = Math.min(sl, end - p);
                            if (take <= 0) break;
                            sb.append(new String(d, p, take, StandardCharsets.UTF_8));
                            p += take;
                        }
                        out.add(sb.toString());
                    }
                    off = end;
                }
            } catch (Throwable ignore) {
            }
            return out;
        }
    }

    // ---------------- iptables 规则 ----------------

    static final class Iptables {
        static final String DNAT_CHAIN = "ETA_STUN";
        static final String POST_CHAIN = "ETA_STUN_POST";
        static String lastSig = "";

        static void sync(Map<String, Service> svcs) {
            List<Service> ready = new ArrayList<>();
            synchronized (svcs) {
                for (Service s : svcs.values()) {
                    if (s.curIp != null && s.curPort > 0) ready.add(s);
                }
            }
            StringBuilder sig = new StringBuilder();
            for (Service s : ready) {
                sig.append(s.name).append('=').append(s.vip).append(':').append(s.port)
                        .append('>').append(s.curIp).append(':').append(s.curPort).append(';');
            }
            if (sig.toString().equals(lastSig)) {
                // 规则可能被系统或其他模块刷掉，做一次轻量校验
                if (healthy(ready.size())) return;
                log("检测到 iptables 规则缺失，重新下发");
            }
            try {
                ensureChains();
                sh("iptables -t nat -F " + DNAT_CHAIN);
                sh("iptables -t nat -F " + POST_CHAIN);
                Set<String> seenSnat = new HashSet<>();
                for (Service s : ready) {
                    String p = s.proto.isEmpty() ? "tcp" : s.proto;
                    sh("iptables -t nat -A " + DNAT_CHAIN + " -p " + p
                            + " -d " + s.vip + "/32 --dport " + s.port
                            + " -j DNAT --to-destination " + dest(s.curIp, s.curPort));
                    String snat = "-p " + p + " -d " + s.curIp + " --dport " + s.curPort;
                    if (seenSnat.add(snat)) {
                        sh("iptables -t nat -A " + POST_CHAIN + " " + snat + " -j MASQUERADE");
                    }
                }
                sh("sysctl -w net.ipv4.conf.all.route_localnet=1");
                lastSig = sig.toString();
                log("iptables 规则已更新 (" + ready.size() + " 条映射)");
            } catch (Throwable t) {
                log("iptables 更新失败: " + t);
            }
        }

        static String dest(String ip, int port) {
            return ip.contains(":") ? "[" + ip + "]:" + port : ip + ":" + port;
        }

        static boolean healthy(int expected) {
            try {
                if (!shOk("iptables -t nat -C OUTPUT -j " + DNAT_CHAIN)) return false;
                if (!shOk("iptables -t nat -C POSTROUTING -j " + POST_CHAIN)) return false;
                String dump = sh("iptables -t nat -S " + DNAT_CHAIN);
                int n = 0;
                for (String line : dump.split("\n")) {
                    if (line.startsWith("-A " + DNAT_CHAIN + " ")) n++;
                }
                return n == expected;
            } catch (Throwable t) {
                return false;
            }
        }

        static void ensureChains() {
            sh("iptables -t nat -N " + DNAT_CHAIN + " 2>/dev/null");
            sh("iptables -t nat -N " + POST_CHAIN + " 2>/dev/null");
            if (!shOk("iptables -t nat -C OUTPUT -j " + DNAT_CHAIN)) {
                sh("iptables -t nat -I OUTPUT 1 -j " + DNAT_CHAIN);
            }
            if (!shOk("iptables -t nat -C POSTROUTING -j " + POST_CHAIN)) {
                sh("iptables -t nat -A POSTROUTING -j " + POST_CHAIN);
            }
        }

        static void cleanup() {
            sh("iptables -t nat -D OUTPUT -j " + DNAT_CHAIN + " 2>/dev/null");
            sh("iptables -t nat -D POSTROUTING -j " + POST_CHAIN + " 2>/dev/null");
            sh("iptables -t nat -F " + DNAT_CHAIN + " 2>/dev/null");
            sh("iptables -t nat -X " + DNAT_CHAIN + " 2>/dev/null");
            sh("iptables -t nat -F " + POST_CHAIN + " 2>/dev/null");
            sh("iptables -t nat -X " + POST_CHAIN + " 2>/dev/null");
            lastSig = "";
        }

        static String sh(String cmd) {
            try {
                ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String out = readAll(p.getInputStream());
                p.waitFor();
                return out;
            } catch (Throwable t) {
                return "";
            }
        }

        static boolean shOk(String cmd) {
            try {
                ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                p.getInputStream().close();
                return p.waitFor() == 0;
            } catch (Throwable t) {
                return false;
            }
        }

        static String readAll(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    // ---------------- honk DNS 别名同步 ----------------

    static final class HonkDns {
        static String lastSig = null;
        static boolean firstRun = true;
        static boolean loggedStopped = false;
        static boolean missingConfigLogged = false;

        static void reset() {
            lastSig = null;
            firstRun = true;
        }

        /** 把所有服务的 域名→回环地址 同步到 honk；enabled=false 时清空 hosts 规则。 */
        static synchronized void ensure(boolean enabled) {
            List<String> rules = new ArrayList<>();
            if (enabled) {
                synchronized (services) {
                    for (Service s : services.values()) {
                        String r = ruleFor(s);
                        if (r != null && !r.isEmpty()) rules.add(r);
                    }
                }
            }
            String path = honkHostsPath();
            String content = renderHosts(rules);
            String old = "";
            try {
                Path hp = Paths.get(path);
                if (Files.exists(hp)) old = new String(Files.readAllBytes(hp), StandardCharsets.UTF_8);
            } catch (Throwable ignore) {
            }
            boolean hostsChanged = !content.equals(old);
            if (hostsChanged) {
                try {
                    Path hp = Paths.get(path);
                    if (hp.getParent() != null) Files.createDirectories(hp.getParent());
                    Files.write(hp, content.getBytes(StandardCharsets.UTF_8));
                    log("honk hosts 规则已更新: " + rules.size() + " 条 → " + path);
                } catch (Throwable t) {
                    log("写入 honk hosts 失败: " + t);
                }
            }
            boolean configChanged = ensureUseHost(path);
            boolean needReload = firstRun || hostsChanged || configChanged;
            lastSig = content;
            if (!needReload) return;

            int pid = honkPid();
            firstRun = false;
            if (pid <= 0) {
                if (!loggedStopped) {
                    log("honk-core 未运行，跳过重载（配置已就绪，honk 启动时会读取）");
                    loggedStopped = true;
                }
                return;
            }
            loggedStopped = false;
            boolean ok = Iptables.shOk("kill -HUP " + pid);
            log("honk 重载配置: SIGHUP → pid " + pid + (ok ? " 已发送" : " 发送失败"));
        }

        /** 单条服务对应的 honk hosts 规则；*.example.com 转成 domain: 后缀规则。 */
        static String ruleFor(Service s) {
            if (s == null) return null;
            String d = s.domain == null ? "" : s.domain.trim().toLowerCase(Locale.ROOT);
            String v = s.vip == null ? "" : s.vip.trim();
            if (d.isEmpty() || v.isEmpty()) return null;
            if (d.startsWith("*.")) {
                String suffix = d.substring(2);
                if (suffix.isEmpty() || suffix.contains("*")) return null;
                return "domain:" + suffix + " " + v;
            }
            if (d.contains("*")) return null;
            return "full:" + d + " " + v;
        }

        static String renderHosts(List<String> rules) {
            StringBuilder b = new StringBuilder();
            b.append("# stunroute honk DNS hosts（自动生成，勿手动修改）\n");
            b.append("# 规则格式: full:<域名> <IP> / domain:<后缀> <IP>\n");
            b.append("# 由 ").append(honkConfig).append(" 的 dns.use_host 引用\n");
            for (String r : rules) b.append(r).append('\n');
            return b.toString();
        }

        /** 确保 honk config.dae 的 dns { } 块里有 use_host: '<path>'；改动了返回 true。 */
        static synchronized boolean ensureUseHost(String path) {
            Path cp = Paths.get(honkConfig);
            if (!Files.exists(cp)) {
                if (!missingConfigLogged) {
                    log("honk 配置不存在: " + cp + "（已写入 hosts 规则，等待 honk 配置出现）");
                    missingConfigLogged = true;
                }
                return false;
            }
            missingConfigLogged = false;
            String text;
            try {
                text = new String(Files.readAllBytes(cp), StandardCharsets.UTF_8);
            } catch (Throwable t) {
                log("读取 honk 配置失败: " + t);
                return false;
            }
            if (hasUseHost(text, path)) return false;

            try {
                Path bak = base.resolve("runtime").resolve("honk-config.dae.bak");
                if (!Files.exists(bak)) {
                    Files.createDirectories(bak.getParent());
                    Files.write(bak, text.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignore) {
            }

            String[] lines = text.split("\n", -1);
            int at = -1;
            for (int i = 0; i < lines.length; i++) {
                String t = lines[i].trim();
                if (!t.startsWith("#") && t.matches("dns\\s*\\{.*")) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                log("honk 配置里未找到 dns { } 块，无法挂载 use_host");
                return false;
            }
            String line = lines[at];
            int brace = line.indexOf('{');
            int close = line.lastIndexOf('}');
            if (close > brace) {
                lines[at] = line.substring(0, close) + "    use_host: '" + path + "' " + line.substring(close);
            } else {
                lines[at] = line + "\n    use_host: '" + path + "'";
            }
            String updated = String.join("\n", lines);
            try {
                Files.write(cp, updated.getBytes(StandardCharsets.UTF_8));
                log("已在 " + cp + " 的 dns 块写入 use_host: '" + path + "'");
                return true;
            } catch (Throwable t) {
                log("写入 honk 配置失败: " + t);
                return false;
            }
        }

        static boolean hasUseHost(String text, String path) {
            if (text == null) return false;
            for (String raw : text.split("\n")) {
                String t = raw.trim();
                if (t.startsWith("#")) continue;
                if (!t.startsWith("use_host:")) continue;
                String v = unquote(t.substring("use_host:".length()));
                if (v.equals(path)) return true;
            }
            return false;
        }

        static String unquote(String v) {
            v = v == null ? "" : v.trim();
            if (v.startsWith("'")) {
                int e = v.indexOf('\'', 1);
                if (e > 0) return v.substring(1, e);
            }
            if (v.startsWith("\"")) {
                int e = v.indexOf('"', 1);
                if (e > 0) return v.substring(1, e);
            }
            int h = v.indexOf('#');
            if (h >= 0) v = v.substring(0, h).trim();
            return v;
        }

        static String hostsContent() {
            try {
                Path hp = Paths.get(honkHostsPath());
                if (!Files.exists(hp)) return "";
                return new String(Files.readAllBytes(hp), StandardCharsets.UTF_8);
            } catch (Throwable t) {
                return "";
            }
        }

        static boolean useHostPresent() {
            try {
                String text = new String(Files.readAllBytes(Paths.get(honkConfig)), StandardCharsets.UTF_8);
                return hasUseHost(text, honkHostsPath());
            } catch (Throwable t) {
                return false;
            }
        }

        /** 读取 honk pid 并确认 /proc/<pid>/cmdline 确实是 honk-core；否则返回 -1。 */
        static int honkPid() {
            try {
                Path cfg = Paths.get(honkConfig);
                Path parent = cfg.getParent();
                if (parent == null) return -1;
                Path pidf = parent.resolve("run").resolve("honk.pid");
                if (!Files.exists(pidf)) return -1;
                int pid = parseIntSafe(new String(Files.readAllBytes(pidf), StandardCharsets.UTF_8).trim(), -1);
                if (pid <= 0) return -1;
                byte[] cmd = Files.readAllBytes(Paths.get("/proc/" + pid + "/cmdline"));
                return new String(cmd, StandardCharsets.UTF_8).contains("honk-core") ? pid : -1;
            } catch (Throwable t) {
                return -1;
            }
        }
    }
}
