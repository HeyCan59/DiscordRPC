import javax.swing.*;
import javax.swing.border.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class DiscordRPC {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--self-test")) {
            selfTest();
            return;
        }

        if (args.length > 0 && args[0].equals("--socket-test")) {
            socketTest();
            return;
        }
        SwingUtilities.invokeLater(() -> new Window().setVisible(true));
    }

    // ===== JSON 序列化與解析 =====
    static String json(Object value) {
        if (value == null) {
            return "null";
        }

        if (value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }

        if (value instanceof Map<?, ?> m) {
            StringJoiner out = new StringJoiner(",", "{", "}");
            m.forEach((k, v) -> out.add(json(k.toString()) + ":" + json(v)));
            return out.toString();
        }

        if (value instanceof Collection<?> c) {
            StringJoiner out = new StringJoiner(",", "[", "]");
            c.forEach(v -> out.add(json(v)));
            return out.toString();
        }
        String s = value.toString();
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 32) {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    static final class Json {
        final String s;
        int p;
        Json(String s) {
            this.s = s;
        }

        void ws() {
            while (p < s.length() && Character.isWhitespace(s.charAt(p))) {
                p++;
            }
        }

        boolean take(char c) {
            ws();
            if (p < s.length() && s.charAt(p) == c) {
                p++;
                return true;
            }
            return false;
        }

        void need(char c) {
            if (!take(c)) {
                throw new IllegalArgumentException("JSON: expected " + c);
            }
        }

        String str() {
            need('"');
            StringBuilder b = new StringBuilder();
            while (p < s.length()) {
                char c = s.charAt(p++);
                if (c == '"') {
                    return b.toString();
                }
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = s.charAt(p++);
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        b.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                        p += 4;
                    }
                    default -> throw new IllegalArgumentException("Invalid escape");
                }
            }
            throw new IllegalArgumentException("Unclosed string");
        }

        Object read() {
            ws();
            char c = s.charAt(p);
            if (c == '"') {
                return str();
            }
            if (take('{')) {
                Map<String, Object> m = new LinkedHashMap<>();
                if (!take('}')) {
                    do {
                        String k = str();
                        need(':');
                        m.put(k, read());
                    } while (take(','));
                    need('}');
                }
                return m;
            }
            if (take('[')) {
                java.util.List<Object> a = new ArrayList<>();
                if (!take(']')) {
                    do {
                        a.add(read());
                    } while (take(','));
                    need(']');
                }
                return a;
            }
            if (s.startsWith("null", p)) {
                p += 4;
                return null;
            }
            if (s.startsWith("true", p)) {
                p += 4;
                return true;
            }
            if (s.startsWith("false", p)) {
                p += 5;
                return false;
            }
            int start = p;
            while (p < s.length() && "-+0123456789.eE".indexOf(s.charAt(p)) >= 0) {
                p++;
            }
            if (start == p) {
                throw new IllegalArgumentException("Invalid JSON value");
            }
            return Double.valueOf(s.substring(start, p));
        }
    }

    // ===== IPC 傳輸介面與平台實作 =====
    interface Transport extends Closeable {
        int read(ByteBuffer dst) throws IOException;
        void write(ByteBuffer src) throws IOException;
    }

    static final class Pipe implements Transport {
        final RandomAccessFile file;
        final FileInputStream input;
        Pipe(String name) throws IOException {
            file = new RandomAccessFile(name, "rw");
            input = new FileInputStream(file.getFD());
        }

        public int read(ByteBuffer dst) throws IOException {
            int len = Math.min(dst.remaining(), input.available());
            if (len == 0) {
                return 0;
            }
            byte[] b = new byte[len];
            int r = input.read(b);
            if (r > 0) {
                dst.put(b, 0, r);
            }
            return r;
        }

        public void write(ByteBuffer src) throws IOException {
            byte[] b = new byte[src.remaining()];
            src.get(b);
            file.write(b);
        }

        public void close() throws IOException {
            file.close();
        }
    }

    static final class Unix implements Transport {
        final SocketChannel socket;
        Unix(Path path) throws IOException {
            socket = SocketChannel.open(StandardProtocolFamily.UNIX);
            try {
                socket.connect(UnixDomainSocketAddress.of(path));
                socket.configureBlocking(false);
            } catch (IOException | RuntimeException e) {
                socket.close();
                throw e;
            }
        }

        public int read(ByteBuffer dst) throws IOException {
            return socket.read(dst);
        }

        public void write(ByteBuffer src) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (src.hasRemaining()) {
                if (socket.write(src) == 0) {
                    if (System.nanoTime() > deadline) {
                        throw new IOException("寫入逾時");
                    }
                    pause();
                }
            }
        }

        public void close() throws IOException {
            socket.close();
        }
    }

    static void pause() throws IOException {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("已取消", e);
        }
    }

    // ===== Discord RPC 封包與通訊 =====
    record Frame(int opcode, byte[] body) {
    }

    static final class Rpc implements Closeable {
        final Transport transport;
        final ByteBuffer header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer payload;
        int opcode;
        Rpc(Transport t) {
            transport = t;
        }
        @ FunctionalInterface interface PipeOpener {
            Transport open(String name) throws IOException;
        }

        static java.util.List<String> windowsPipeNames() {
            java.util.List<String> names = new ArrayList<>();
            for (String prefix : java.util.List.of("\\\\.\\pipe\\discord-ipc-", "\\\\?\\pipe\\discord-ipc-")) {
                for (int i = 0; i < 10; i++) {
                    names.add(prefix + i);
                }
            }
            return names;
        }

        static Transport openWindowsPipe(PipeOpener opener) throws IOException {
            Map<String, String> failures = new LinkedHashMap<>();
            for (String name : windowsPipeNames()) {
                try {
                    return opener.open(name);
                } catch (IOException | SecurityException e) {
                    String detail = Objects.toString(e.getMessage(), e.getClass().getSimpleName());
                    String cause = detail.startsWith(name) ? detail.substring(name.length()).trim() : detail;
                    failures.putIfAbsent(cause, name);
                }
            }
            StringBuilder msg = new StringBuilder("無法開啟 Discord IPC（已嘗試 0–9，兩種管道路徑）。\n");
            msg.append("請確認 Discord 與 Java 皆以一般使用者身分執行，並完全重啟 Discord。\n\nWindows 回傳：\n");
            failures.forEach((cause, path) -> msg.append(path).append("\n").append(cause).append("\n"));
            throw new IOException(msg.toString());
        }

        static Rpc connect(String id) throws IOException {
            Transport t = null;
            if (System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows")) {
                t = openWindowsPipe(Pipe::new);
            } else {
                Set<Path> dirs = new LinkedHashSet<>();
                for (String var : new String[] {"XDG_RUNTIME_DIR", "TMPDIR", "TMP", "TEMP"}) {
                    String v = System.getenv(var);
                    if (v != null && !v.isBlank()) {
                        dirs.add(Path.of(v));
                    }
                }
                dirs.add(Path.of("/tmp"));
                for (Path dir : dirs) {
                    for (Path folder : java.util.List.of(dir, dir.resolve("app/com.discordapp.Discord"), dir.resolve("snap.discord"))) {
                        for (int i = 0; i < 10 && t == null; i++) {
                            Path path = folder.resolve("discord-ipc-" + i);
                            if (Files.exists(path)) {
                                try {
                                    t = new Unix(path);
                                } catch (IOException ignored) {
                                }
                            }
                        }
                    }
                    if (t != null) {
                        break;
                    }
                }
            }
            if (t == null) {
                throw new IOException("找不到 Discord IPC。請開啟並登入 Discord 桌面版。");
            }
            Rpc rpc = new Rpc(t);
            try {
                rpc.handshake(id);
                return rpc;
            } catch (IOException | RuntimeException e) {
                rpc.close();
                throw e;
            }
        }

        void send(int op, byte[] bytes) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(8 + bytes.length).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(op).putInt(bytes.length).put(bytes).flip();
            transport.write(b);
        }

        void send(int op, Object obj) throws IOException {
            send(op, json(obj).getBytes(StandardCharsets.UTF_8));
        }

        Frame poll() throws IOException {
            if (payload == null) {
                if (transport.read(header) < 0) {
                    throw new EOFException("Discord 已中斷連線");
                }
                if (header.hasRemaining()) {
                    return null;
                }
                header.flip();
                opcode = header.getInt();
                int n = header.getInt();
                header.clear();
                if (n < 0 || n > 1024 * 1024) {
                    throw new IOException("收到無效 IPC 封包長度");
                }
                payload = ByteBuffer.allocate(n);
            }
            if (payload.hasRemaining() && transport.read(payload) < 0) {
                throw new EOFException("Discord 已中斷連線");
            }
            if (payload.hasRemaining()) {
                return null;
            }
            Frame f = new Frame(opcode, payload.array());
            payload = null;
            return f;
        }

        Map<?, ?> message(Frame f) throws IOException {
            if (f.opcode() == 3) {
                send(4, f.body());
                return null;
            }
            if (f.opcode() == 2) {
                throw new IOException("Discord 已關閉 RPC：" + new String(f.body(), StandardCharsets.UTF_8));
            }
            if (f.opcode() != 1) {
                return null;
            }
            try {
                Object o = new Json(new String(f.body(), StandardCharsets.UTF_8)).read();
                if (o instanceof Map<?, ?> m) {
                    return m;
                }
            } catch (RuntimeException e) {
                throw new IOException("無法解析 Discord 回應", e);
            }
            throw new IOException("無效 Discord 回應");
        }

        Map<?, ?> await(String nonce) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (System.nanoTime() < deadline) {
                Frame f = poll();
                if (f == null) {
                    pause();
                    continue;
                }
                Map<?, ?> m = message(f);
                if (m == null) {
                    continue;
                }
                if (nonce == null || nonce.equals(m.get("nonce"))) {
                    if ("ERROR".equals(m.get("evt"))) {
                        Object data = m.get("data");
                        throw new IOException("Discord 拒絕請求：" + (data instanceof Map<?, ?> d ? d.get("message") : data));
                    }
                    if (nonce != null && "SET_ACTIVITY".equals(m.get("cmd"))) {
                        return m;
                    }
                    if (nonce == null && "READY".equals(m.get("evt"))) {
                        return m;
                    }
                }
            }
            throw new IOException("等待 Discord 回應逾時");
        }

        void handshake(String id) throws IOException {
            send(0, Map.of("v", 1, "client_id", id));
            await(null);
        }

        void activity(Map<String, Object> activity) throws IOException {
            String nonce = UUID.randomUUID().toString();
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("pid", ProcessHandle.current().pid());
            args.put("activity", activity);
            send(1, Map.of("cmd", "SET_ACTIVITY", "args", args, "nonce", nonce));
            await(nonce);
        }

        void pump() throws IOException {
            for (int i = 0; i < 20; i++) {
                Frame f = poll();
                if (f == null) {
                    return;
                }
                message(f);
            }
        }

        public void close() {
            try {
                transport.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ===== 活動設定與欄位驗證 =====
    record ButtonSpec(String label, String url) {
        static final ButtonSpec EMPTY = new ButtonSpec("", "");
        boolean enabled() {
            return !label.isBlank() || !url.isBlank();
        }

        void validate(String name) {
            if (!enabled()) {
                return;
            }
            if (label.isBlank() || url.isBlank()) {
                throw new IllegalArgumentException(name + " 的名稱與網址必須一起填寫，或一起留空。");
            }
            if (label.codePointCount(0, label.length()) > 32) {
                throw new IllegalArgumentException(name + " 名稱最多 32 個字元。");
            }
            if (url.length() > 512) {
                throw new IllegalArgumentException(name + " 網址最多 512 個字元。");
            }
            try {
                URI u = new URI(url);
                if (!("http".equalsIgnoreCase(u.getScheme()) || "https".equalsIgnoreCase(u.getScheme())) ||
                    u.getHost() == null || u.getUserInfo() != null) {
                    throw new URISyntaxException(url, "HTTP(S) URL required");
                }
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(name + " 請使用完整的 http:// 或 https:// 網址。");
            }
        }

        Map<String, Object> payload() {
            return Map.of("label", label, "url", url);
        }
    }

    enum ActivityType {
        PLAYING(0, "Playing — 正在遊玩"),
        LISTENING(2, "Listening — 正在聆聽"),
        WATCHING(3, "Watching — 正在觀看"),
        COMPETING(5, "Competing — 正在競賽");
        final int code;
        final String label;
        ActivityType(int code, String label) {
            this.code = code;
            this.label = label;
        }

        public String toString() {
            return label;
        }
    }

    record Settings(String id, String details, String state, String largeImage, String largeText,
        String smallImage, String smallText, boolean party, int current, int max, ActivityType type, ButtonSpec button1,
        ButtonSpec button2) {
        Map<String, Object> activity() {
            Map<String, Object> a = new LinkedHashMap<>(), assets = new LinkedHashMap<>();
            a.put("type", type.code);
            put(a, "details", details);
            put(a, "state", state);
            put(assets, "large_image", largeImage);
            put(assets, "large_text", largeText);
            put(assets, "small_image", smallImage);
            put(assets, "small_text", smallText);
            if (!assets.isEmpty()) {
                a.put("assets", assets);
            }
            if (party) {
                a.put("party", Map.of("size", java.util.List.of(current, max)));
            }
            java.util.List<Map<String, Object>> buttons = new ArrayList<>(2);
            if (button1.enabled()) {
                buttons.add(button1.payload());
            }
            if (button2.enabled()) {
                buttons.add(button2.payload());
            }
            if (!buttons.isEmpty()) {
                a.put("buttons", buttons);
            }
            return a;
        }

        static void put(Map<String, Object> m, String key, String value) {
            if (!value.isBlank()) {
                m.put(key, value);
            }
        }

        void validate() {
            if (!id.matches("[0-9]{16,20}")) {
                throw new IllegalArgumentException("請填入有效的 Application ID（16–20 位數字）。");
            }
            if (party && current > max) {
                throw new IllegalArgumentException("目前人數不能大於最大人數。");
            }
            for (String value : java.util.List.of(details, state, largeImage, largeText, smallImage, smallText)) {
                if (value.getBytes(StandardCharsets.UTF_8).length > 128) {
                    throw new IllegalArgumentException("每個文字或圖片欄位最多 128 個 UTF-8 位元組。");
                }
            }
            if (!largeText.isBlank() && largeImage.isBlank()) {
                throw new IllegalArgumentException("Large Text 需要 Large Image。");
            }
            if (!smallText.isBlank() && smallImage.isBlank()) {
                throw new IllegalArgumentException("Small Text 需要 Small Image。");
            }
            button1.validate("Button 1");
            button2.validate("Button 2");
        }
    }

    // ===== 設定檔的讀取、儲存及版本檢查 =====
    static final class ConfigStore {
        static final String VERSION = "1";
        static final long MAX_BYTES = 1024L * 1024;
        static Path lastPath() {
            Path home = Path.of(System.getProperty("user.home", "."));
            String appData = System.getenv("APPDATA");
            if (System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows") && appData != null && !appData.isBlank()) {
                return Path.of(appData, "DiscordRPCStudio", "last-config.properties");
            }
            return home.resolve(".discord-rpc-studio").resolve("last-config.properties");
        }

        static Properties encode(Settings s) {
            Properties p = new Properties();
            p.setProperty("format", VERSION);
            p.setProperty("application.id", s.id());
            p.setProperty("activity.type", s.type().name());
            p.setProperty("details", s.details());
            p.setProperty("state", s.state());
            p.setProperty("large.image", s.largeImage());
            p.setProperty("large.text", s.largeText());
            p.setProperty("small.image", s.smallImage());
            p.setProperty("small.text", s.smallText());
            p.setProperty("party.enabled", Boolean.toString(s.party()));
            p.setProperty("party.current", Integer.toString(s.current()));
            p.setProperty("party.max", Integer.toString(s.max()));
            p.setProperty("button1.label", s.button1().label());
            p.setProperty("button1.url", s.button1().url());
            p.setProperty("button2.label", s.button2().label());
            p.setProperty("button2.url", s.button2().url());
            return p;
        }

        static String required(Properties p, String key) throws IOException {
            String value = p.getProperty(key);
            if (value == null) {
                throw new IOException("配置檔缺少欄位：" + key);
            }
            return value;
        }

        static int size(Properties p, String key) throws IOException {
            try {
                int n = Integer.parseInt(required(p, key));
                if (n < 1 || n > 9999) {
                    throw new NumberFormatException();
                }
                return n;
            } catch (NumberFormatException e) {
                throw new IOException("配置檔人數必須介於 1–9999：" + key, e);
            }
        }

        static Settings decode(Properties p) throws IOException {
            if (!VERSION.equals(required(p, "format"))) {
                throw new IOException("不支援的配置檔版本。");
            }
            ActivityType type;
            try {
                type = ActivityType.valueOf(required(p, "activity.type"));
            } catch (IllegalArgumentException e) {
                throw new IOException("無效的活動類型。", e);
            }
            String party = required(p, "party.enabled");
            if (!"true".equals(party) && !"false".equals(party)) {
                throw new IOException("無效的隊伍人數開關。");
            }
            return new Settings(required(p, "application.id"), required(p, "details"), required(p, "state"),
                required(p, "large.image"), required(p, "large.text"), required(p, "small.image"), required(p, "small.text"),
                Boolean.parseBoolean(party), size(p, "party.current"), size(p, "party.max"), type,
                new ButtonSpec(required(p, "button1.label"), required(p, "button1.url")),
                new ButtonSpec(required(p, "button2.label"), required(p, "button2.url")));
        }

        static Settings read(Path file) throws IOException {
            if (!Files.isRegularFile(file)) {
                throw new IOException("找不到配置檔：" + file);
            }
            if (Files.size(file) > MAX_BYTES) {
                throw new IOException("配置檔過大（上限 1 MB）。");
            }
            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            } catch (IllegalArgumentException e) {
                throw new IOException("配置檔格式錯誤。", e);
            }
            return decode(p);
        }

        static void write(Path file, Settings settings) throws IOException {
            Path target = file.toAbsolutePath().normalize(), dir = target.getParent();
            Files.createDirectories(dir);
            Path temp = Files.createTempFile(dir, ".rpc-config-", ".tmp");
            try {
                try (Writer w = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                    encode(settings).store(w, "DiscordRPC Studio configuration");
                }
                if (Files.size(temp) > MAX_BYTES) {
                    throw new IOException("配置檔過大（上限 1 MB）。");
                }
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    // ===== 內嵌社群圖示與連結 =====
    enum BrandLink {
        GITHUB(
                "GitHub",
                "https://github.com/HeyCan59/DiscordRPC",
                "iVBORw0KGgoAAAANSUhEUgAAAGAAAABgCAYAAADimHc4AAAACXBIWXMAACxLAAAsSwGlPZapAAAJtUlEQVR4nO1dDawdRRWe" +
                "Aor/gCL+oUFN/IWqqGj8QfyNmmjEfyXWH5TGpFaNxCIoREmMNVUkGiOoCIWghZDiTxtRsArRKIj4kyhqBayW9vXtzO45e+/b" +
                "c7btG3P23r76Xu99d+/ds3f33u2XTPKS997MzjlnzsycvzHmMA6jH+71/kEu5pUB0tsd0vkO6FsW6RoLvNkB/9wi3SEt+xl4" +
                "s/xO/kb+NvufmE/x3h/dd4DDWAzn5p4UAn/AIm20yP+yQPsdsi/SpI+sL6SrHPD77dzcE5cM22wEkL7IIn/dIm8vSuzcTEH+" +
                "h0W+dDZKX2iaKukO6QKHfPe4iN63Af/VIX2mESvDxnxypl6A9lZOeOypqn4chnyqmTaELX6uA77OAs1XTWg3mBHzwghRjWbS" +
                "MdNqPbYr8bUnvOvFDGFEu32imTR474+wmJ7jkKBqIrrCjSIH9HHv/ZFmEmBjfrYFuqt6wrHyaqA7A6RnmjrDAa9ySK2qieXK" +
                "akBzFvkjpm7Y4f2DHdDllRMIx7YaNu7a5R9q6oCg3X6CA/pz1URx42YC0B/3tFqPq5T4UZQ8dZw3WFezZpHv3QP0tIqIn77A" +
                "Au2pmgiuciZQEED64rESXwZ0SHHVk3e1aYRBlJ42HuIjPcsi2eonzfVbCWUfU2XDtcj3VT1ZV9cG/B8xNJZC/DD0x3YshzWY" +
                "KNa4Af0lCPwj1BlggW+ofHI4IQ34OlXiiy2k8knhpLX0o5rHTR72AyzSFWLA8t4/MLMPIX/YAV/vgJLqicP9vtk6pO/amN8l" +
                "d5yF70f6/dD9ASVhyM8rbGKwyP8cZTJBlLyuN0P9cS5K1ozaryul0e0u4rMkCKDXNzuk80bs++/9+swFC3zxiBOKvPcPWK5v" +
                "7/1RAfLZcpusTOLFagv0pjxH7wLMvWgk4ssV2wLRaBPjX+Qdx3t/tEO6sJ9q6nqo7rHA2yzS1Q55g0VaZ4HOFZ9Dp9G6zK+L" +
                "fIkD+r4FujU7Evb7PqTQYrrae78i5zeukP8ZiQFAiaizoRngkG8qIF0bRmM43+KQ/y2EFsLK/lPE6ihHZwvpSxzQ2s7+w7sd" +
                "0Cbx1A3blwhVAXpsGWowWZaFljfQWjNlsEhXFlR3b8g9mEP6XaHBYn63mTI45C8XEkqk3+QaKIiS1xYbKGPAO8yUwQF/qShd" +
                "wjh51cCBLNAviw4kIYBmymCRv1ZYMIFvyWFmLkj8zkAXmymDRf6RBm2WNVs7oMtqaQupASSeVIc29M2eA8iNbeSz7tIVgHxf" +
                "3jP2JKBznNUJpxRzR8+Qedk4VTjcbYXtIDVCJz9BkTZIbz1kEAnDUxxky8REkuWA2PfVVFBnj9zcK65HxUqZ2XacP8ZMGVzM" +
                "KyUwS4cJ1F6khuR8qsNZmg/j5AwzpbCYrtbTEukrFKyeSxrQD8wUw2dBx3Snkhr6/ELHDunXGtJf++BVBTigNytpi1sPOl2A" +
                "UoVOt5oGwGeroLgzSbyMmbPGtfg5Kuon4veahsACf0FlFcR8ssr53wLtm8aTTz+In0KDAQHS20T/f1aBAXeZBsF7f5SEIxZn" +
                "Ap0vjoZrCjMA6UrTMLiCPpMu3a6SXf02BU5eaBoGh3Stgub4ldj//1SYAVGyxjQMFvgbKqpb6igU7UjCS0zD4IDXF1dBvF1W" +
                "wGzxjtLVpmFwyF8tvgJ4xmgY4QKgT5qGwWVlcQqqbqA5o+NooAtMw2CRNirsAXuNxnlWHNamYXDIP1UQXJDNZLeCLrvRNAxO" +
                "o9QO8C6VU5AcZU2D4L1fobF3Cu1Fl92hwABqUm22WaRnFFc/mQq6XS31SIJgTUMQIJ+twgDg60WXfUWFAUifNg2BRbpCZwXw" +
                "BjnPrlVaTr81DbGEWoXLa9ai5GMmiJPXKHHTj5SIMGGwUfJ6LXqFcfJKI44UtZJiwOvNlMMi/1AtgiT0xx7oVClhjloA/lFm" +
                "ShFImQaFYrJdYf2bqm17gbPIl5gphUPeqkcnunqh4xD4g2odA+2bxoq0NuL3aNGouwJWLS4vqVhaUsITEf2jzZRgFujpWpHj" +
                "XSHdvzuOH7NoEK2Ir4OD8DaJOTITjjiOT5CEa1XplxvwUmS5uqqDdJgwO+sfbiYUQbt9omyW2nTpab4Pw+QktR3+/5tMIOZT" +
                "zIQhjJMzHPBOfaGk/X1rConE6nM743hbTBVS+MJMQjYM8qVZsFkptOCfDSi8mluydw1bRUWSHOTEVUdGOOePkaIcZRcilNPU" +
                "8k+GAN8/SKUcKGgtBTmk3LtIzFAVc2UM4PVSVb3KXDIxoYdx8mqL9D2dSLeB894xUPg6hS+Wk2JyUZQ8pfceMnw9BSsSB7Qp" +
                "S36IeWWZfgU5GjtMT5dN0ALfrJfxkq+FQJ/IlQ+VVQxfnpO7e2XCyIooequ2QPsyLx3QpkK1drqQlzEk/0EEZ5zE7iG4Qe7C" +
                "I1LjJgeh5iVMe6kKySpMFdzMLdB+UQ1Fib8wnyhZUyXxuwxYl/uDd+70D1mu3s7i1UDfWcoERH98oc0M6NtG24crVbEqIz7f" +
                "M/RqdsDvK+INk7prI0t/mDzZKEOjCMmoTfKMR5WaXLljkuIkJ5qlfcjqGJ4BfLMW0ZfM50g1T5ZmgY5BRqjcJwWg23rtB1ml" +
                "qppE2VmFXIgh54KFV7McnYpUShTJy54hzHFPsNntMz3dlATxwY5V+jWClrOswE4ttzyD3tSvH/GUOaTPSeUoMU0cXDks9pat" +
                "wmipTW1KhI35nWNkwBa1S2ZmkgXekUOC5yXrMk9kgTQzZkh2+ngkn7dLfVTVj5dCQ3nKWErRD1PnB+WwbAZQqzTrrxjr8njO" +
                "pOSkaSADLNC+EOnMUieRZyPLNtOIzzI1QxjyqSUSf35sT1xZ4C/m+KC9cv2uU92gsFwGnDvm8Ox8SWry3JNUiKpi0y0rw/1Q" +
                "ya8oLlYGzhtNIQlpWVoP0FoL9EaJpo6i9PlSq6hjtsjuCtdqWED7QcJltHV+APwhUyXkA5SqrXhpMzP+YaV9a5SepscAaoVI" +
                "bzF1gMX0pQM9aTlbUMb7K13IG8Eqki+hnHULNJhttx/fueUWm1x4IGC1BCgVpv2J+iVLNXa+U9t/6CdPXLdFkX9kWd+XlbIv" +
                "Ftkhp7ojTN0hF55Ra1Ag+uPrxgDxdZfhoxjDakjPGdYzFsfxCWV9k8P0ZUMRX7yCwKsmugqwqJRuoFMutTQzwusWeeEwfXm+" +
                "TVYCcem8Mo/E1bw7jLxh0COgUYl7wMB7APB/LdCnJjmeNeeKyGKP7j5U19Ifyhy7G2xwf4/ojm3iA69jxF6psJ0Hdi6TDEt5" +
                "/WgcSX5SVFzG6mS70EUTt7kehlHF/wCgROV88WzdjwAAAABJRU5ErkJggg=="
        ),
        DISCORD(
                "Discord",
                "https://discord.gg/CHtjGwpfak",
                "iVBORw0KGgoAAAANSUhEUgAAAGAAAABgCAYAAADimHc4AAAACXBIWXMAACxLAAAsSwGlPZapAAAH2ElEQVR4nO1dCYwUVRBt" +
                "T8R4Rk08IkExXlHjLeIVNZ6JRkWDUWOI0Xii8YqCx6ocAmG368+iZEGZqRrAsMYjKocnUSIegLdRRAExROOFIiL3M9U7wO4y" +
                "u/R095/uHf5LKtnsbrrqV/2uf71f7XkODg4ODg4ODg4ODg4ODg4OWwfqm9HdZ5xqGANIcHW19BrBtSS4wxTRO5/HTt7WAvMs" +
                "9iHGNcQYR4zPDGONESAQxvKGIvazbUN9AQcYxooNekmwmgSfGEaTdoJRE7G3VytobsZ2hnEWMYYZwRwjWLfR4eXlKds2EePp" +
                "LdiwzjA+JsEQYpxeV4dtva4EANsYQR8S5Ejw8xYaizbCWKU91JZtjZOwv+qoxCZiLCGB7wtO8bKMnOAgI3iSGIsqcrq0a7Bg" +
                "ZLnnj3gGu6oDGybiYCrgGFPACVTEuaaAs/Xnxgk4Wv82Oo99Rzdjl3LPIMbwOLYZxg/EGEyMHl5mensB5xPjlRDpJWyP+8sw" +
                "HjWCscSYRoyvifFPhOf8bQRfkWCqPqv0zKUJ2bjWCF7UDqA+SMX5RnAhCeYl0SDThYUE32ggqup8nSmQ4Ne0G28yIjrW+Xns" +
                "UbUAEGNS2o022RPrM7gAuQIuykBjkUHRMbCP9ZWrESzMQGORUfm8qQk7WAtAaSaRdiORcXnAivNHjceBJPg3Aw1ElkV95OfR" +
                "M/EAGMHEtBtnuoowOFHnByvPhBZaW4OQLtSKODK5ALSsJlNvmOlCQoLnk3E+4/S0G2O6oBBjPRVxUhIBeDvtxpiuK1NiOT9X" +
                "wMkZaAS6suTyOC1yAHTHL+0GmK31LfCLOMzNfJDIWJDL4/CKA6AnWhnoPagRGVOR8/VEKTgYSd9w1IQwljc1Y/fwvZ9xS+pG" +
                "S83JrZWkn9kZMBi1JErDCeV8n3FE2saaWhXGcWHSz7BMGCs1KIwRYTg97sBFrAVhYacsioYijk+9l0iNSxG9O04/giGpGyi1" +
                "LZriOwyAYXyZtoGm9uXzjlnD1TCA8S0x7tXleX0zutc1Y0elNfqMm4jxQRX0zzWC200BvYxBN6WnNzIOzQnuVOdUwwdlqY2+" +
                "4HrLStcS48HOWAMAtqECrivRCpN2/IpcATd3xnZWNrfeGyDBSqtBKOLGcvlfrDlfOfgFXN5h7msHJdsaxm8J2rBMafJeSASk" +
                "X8Zyi/6QzZQawY8We/+9XoXwGRckSPi9pmL9FjOCMsg3583bi/ZHURnExBiXgP6Xo+gu6X+tKuNAjnGFLUV+EZdGdYApoFeJ" +
                "Ch5ZfyPjxKj6g/tr9jpm302RFoy0pGhp3QxsH9UBCmK8H6OR87yYIMYCK75hDG2tZJolJS8l4IDBaTKWDeMZS51zeutG/mRD" +
                "CQnqE3DADdUc/NsjJ3jYim8YSwIFerHAUoRBRQyK6wBfcFlU/TlB/7j6iXGbpQCs13tvLXNuSwHQS3txHZAT9I+snzEgrn4j" +
                "GGjLP7r5qQouyTJJlYoYlGYHMIxGW/7xGf1sn/8uju0AwfQY+mcloN/m/tB9quAJiwpaXrOIeHoi9mxdVqBS0TVEnIvfukmo" +
                "udqafxgNugZ41mYAiDE5qgMM47HY+gV+ZP2CMdZ9Y20NsEnWkeC8ShtfLzgk2ESLH4CVoQ7D20FX0JWWNYjwBsywneM2KPpF" +
                "txXCNt7XqXHLvn1S+r/TEgZh9ev/GsZ8237RKi2agr6v2mXmEAUv/Dx6BqVsku8E85VyE4qWUwXnl2z6weo29GZBaNlYG0OC" +
                "o9o3nBg9SFBn9SKgphTGiHJvY5Dy9G+2007bTvm7V3FJmeSCsYAE7+g0M6i3YHO2Ub7x8wzjDRK8qSkqJR/8o2/AH2kod4Lg" +
                "mNRLYqbhBNF8wFilKeg/50Ck0ol0TNQArHYBQHopiBh/ugAgrTT6h44BjowrqaWgJZ6VRY8ThExB8zUA7zmHIa0x4ENNQa9a" +
                "VLLYOs1PLKYIwb+aJiw+f6q1MjTEmNDUhJ11Y42KuCtuPVFTTcer0xmPNTL2Kt0YnWwpAKKbT/2SXguUiLgXt95rUX6Q/s4w" +
                "notzyGJsCWOFdhqtg6ok3da2mwKutKFPn9uyESY4ysZgrOOLVltpv/FlithNC2VTS/XFRIqpRpSlaoN2QrWpvZ05wTmapy04" +
                "f+5m9YSUK6+7gXGpgB3IFC0xXG77t24Gti9RAAeS4HWbAdHL56XNt4e0wmE51t7GasD6f8k7fo0y4vRORDlfbHjdlKbyqSUH" +
                "fKEXMXRs6NAAz/OC+tCCvoGjGOON4N3SucWyMDuMJTrhTCMoEOMRElylW9CdkYSVo6MXN3Rn1krbBbP9PI7trN1temWOcX+U" +
                "ms226SrGoJse1uvBjQZKRQ/P9XdxPsagNEpLne5vEtzdflwJBf2ggn7YIMmqKZritNK5lzHkCjg54TMJPQuXSo5CO4SW3jKM" +
                "txIybKyXUZjkpuTToxABtohgViCYFcOwZYn0CEvQY9GYU+SZfgFneraRK+IMErwQITUN9DIOEjxeUZtavoPTrDO5qhtbYo4N" +
                "DzN1VAqG1brKCUEHeZ2thXmbiWGsVMmtFFqMyDDu6Wgxp/tB5ZgQWUWJlLXpC09tZY7eKQ6o5VmErvACSmErpoHeD/a6GAxj" +
                "aCv7F+mbHqn2W1rQRY/mRXV+3HtiqaWiIgYlUnzVwcHBwcHBwcHBwcHBwcHBwcsE/gcgNTzlNicdNQAAAABJRU5ErkJggg=="
        );
        final String label;
        final URI uri;
        final BufferedImage image;
        BrandLink(String label, String url, String data) {
            this.label = label;
            this.uri = URI.create(url);
            try {
                ImageIO.setUseCache(false);
                image = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(data)));
                if (image == null) {
                    throw new IOException("Invalid icon");
                }
            } catch (IOException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        Icon icon() {
            return new Icon() {
                public int getIconWidth() {
                    return 19;
                }
                public int getIconHeight() {
                    return 19;
                }
                public void paintIcon(Component c, Graphics g, int x, int y) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                        g2.drawImage(image, x, y, getIconWidth(), getIconHeight(), null);
                    } finally {
                        g2.dispose();
                    }
                }
            };
        }
    }

    // ===== Swing 使用者介面 =====
    static final class Window extends JFrame {
        final Color bg = new Color(23, 28, 41), panel = new Color(34, 42, 59), input = new Color(44, 54, 73),
            fg = new Color(238, 242, 249), muted = new Color(166, 181, 204), blue = new Color(79, 117, 234);
        final Font base = new Font(Font.DIALOG, Font.PLAIN, 14);
        final JTextField id = field(), details = field(), state = field(), li = field(), lt = field(), si = field(),
            st = field();
        final JTextField button1Label = field(11), button1Url = field(20), button2Label = field(11), button2Url = field(20);
        final JButton minimizeControl = new JButton("−"), maximizeControl = new JButton("□"), closeControl = new JButton("×");
        final JCheckBox party = check("顯示隊伍人數");
        final JComboBox<ActivityType> activityType = new JComboBox<>(ActivityType.values());
        final JSpinner current = new JSpinner(new SpinnerNumberModel(1, 1, 9999, 1)), max = new JSpinner(new SpinnerNumberModel(1,
            1, 9999, 1));
        final JButton start = button("啟動 RPC", true), update = button("更新狀態", false), stop = button("停止 RPC", false);
        final JLabel status = new JLabel("● 尚未連線");
        final JButton saveConfig = button("儲存配置", false), loadConfig = button("載入配置", false);
        Path chosenConfig;

        final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Discord IPC");
            t.setDaemon(true);
            return t;
        });
        Rpc rpc;
        long lastUpdateNanos;
        boolean busy, active, closing;
        Window() {
            super("DiscordRPC v1.0");
            setUndecorated(true);
            setResizable(false);
            setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
            JPanel shell = new JPanel(new BorderLayout());
            shell.setBackground(bg);
            shell.setBorder(new LineBorder(new Color(65, 79, 103)));
            setContentPane(shell);
            shell.add(titleBar(), BorderLayout.NORTH);
            JPanel root = new JPanel(new BorderLayout(0, 11));
            root.setBackground(bg);
            root.setBorder(new EmptyBorder(14, 20, 14, 20));
            shell.add(root, BorderLayout.CENTER);
            JPanel top = new JPanel(new BorderLayout());
            top.setOpaque(false);
            JPanel heading = new JPanel();
            heading.setOpaque(false);
            heading.setLayout(new BoxLayout(heading, BoxLayout.Y_AXIS));
            JLabel title = label("Rich Presence 控制台");
            title.setFont(base.deriveFont(Font.BOLD, 22f));
            heading.add(title);
            top.add(heading, BorderLayout.WEST);
            status.setForeground(muted);
            status.setFont(base.deriveFont(Font.BOLD));
            top.add(status, BorderLayout.EAST);
            root.add(top, BorderLayout.NORTH);
            JPanel content = new JPanel(new GridBagLayout());
            content.setBackground(panel);
            content.setBorder(new EmptyBorder(12, 14, 12, 14));
            int row = 0;
            section(content, row++, "應用程式與活動");
            addRow(content, row++, "Application ID", id);
            activityType.setFont(base);
            activityType.setForeground(fg);
            activityType.setBackground(input);
            activityType.setToolTipText("選擇 Discord Rich Presence 活動類型");
            activityType.setSelectedItem(ActivityType.PLAYING);
            addRow(content, row++, "Type", activityType);
            addRow(content, row++, "Details", details);
            addRow(content, row++, "State", state);
            section(content, row++, "圖片資產");
            addRow(content, row++, "Large Image", li);
            addRow(content, row++, "Large Text", lt);
            addRow(content, row++, "Small Image", si);
            addRow(content, row++, "Small Text", st);
            section(content, row++, "RPC 按鈕（名稱 / 網址）");
            addRow(content, row++, "Button 1", buttonFields(button1Label, button1Url));
            addRow(content, row++, "Button 2", buttonFields(button2Label, button2Url));
            section(content, row++, "其他設定");
            JPanel partyPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
            partyPanel.setOpaque(false);
            styleSpinner(current);
            styleSpinner(max);
            partyPanel.add(party);
            partyPanel.add(current);
            partyPanel.add(label("/"));
            partyPanel.add(max);
            current.setEnabled(false);
            max.setEnabled(false);
            party.addActionListener(e -> {
                current.setEnabled(party.isSelected());
                max.setEnabled(party.isSelected());
            });
            addRow(content, row++, "Party Size", partyPanel);
            root.add(content, BorderLayout.CENTER);
            JPanel bottom = new JPanel();
            bottom.setOpaque(false);
            bottom.setLayout(new BoxLayout(bottom, BoxLayout.Y_AXIS));
            JPanel configActions = new JPanel(new GridLayout(1, 2, 10, 0));
            configActions.setOpaque(false);
            configActions.add(saveConfig);
            configActions.add(loadConfig);
            bottom.add(configActions);
            bottom.add(Box.createVerticalStrut(7));
            JPanel actions = new JPanel(new GridLayout(1, 3, 10, 0));
            actions.setOpaque(false);
            actions.add(start);
            actions.add(update);
            actions.add(stop);
            bottom.add(actions);
            JLabel copyright = label("版權所有 © 2021 - 2026 · Red night moon Team");
            copyright.setForeground(new Color(246, 231, 75));
            copyright.setFont(base.deriveFont(12f));
            copyright.setAlignmentX(Component.CENTER_ALIGNMENT);
            bottom.add(Box.createVerticalStrut(9));
            bottom.add(copyright);
            root.add(bottom, BorderLayout.SOUTH);
            id.setToolTipText("Discord Developer Portal → General Information → Application ID");
            li.setToolTipText("Rich Presence Art Asset Key");
            si.setToolTipText("Rich Presence Art Asset Key");
            saveConfig.addActionListener(e -> saveConfiguration());
            loadConfig.addActionListener(e -> loadConfiguration());
            start.addActionListener(e -> submit(true));
            update.addActionListener(e -> submit(false));
            stop.addActionListener(e -> stop(false));
            addWindowListener(new WindowAdapter() {
                public void windowClosing(WindowEvent e) {
                    stop(true);
                }
            });
            worker.scheduleWithFixedDelay(() -> {
                if (rpc == null) {
                    return;
                }
                try {
                    rpc.pump();
                } catch (Exception e) {
                    disconnect();
                    SwingUtilities.invokeLater(() -> finish(false, "已中斷：" + e.getMessage(), true));
                }
            }, 200, 200, TimeUnit.MILLISECONDS);
            restoreLastConfiguration();
            refresh();
            pack();
            Dimension fixed = getSize();
            setMinimumSize(fixed);
            setMaximumSize(fixed);
            setLocationRelativeTo(null);
        }

        // 視窗標題列與社群連結
        JPanel titleBar() {
            JPanel bar = new JPanel(new BorderLayout());
            bar.setBackground(new Color(29, 36, 52));
            bar.setBorder(new MatteBorder(0, 0, 1, 0, new Color(65, 79, 103)));
            JLabel name = label("DiscordRPC v1.0");
            name.setFont(base.deriveFont(Font.BOLD, 13f));
            name.setBorder(new EmptyBorder(0, 12, 0, 0));
            bar.add(name, BorderLayout.CENTER);
            JPanel controls = new JPanel(new GridLayout(1, 3));
            controls.setOpaque(false);
            for (JButton b : java.util.List.of(minimizeControl, maximizeControl, closeControl)) {
                b.setPreferredSize(new Dimension(44, 32));
                b.setFont(base.deriveFont(Font.BOLD, 17f));
                b.setBorder(BorderFactory.createEmptyBorder());
                b.setFocusPainted(false);
                b.setForeground(fg);
                b.setBackground(new Color(29, 36, 52));
                b.setOpaque(true);
                controls.add(b);
            }
            minimizeControl.setToolTipText("最小化已停用");
            maximizeControl.setToolTipText("最大化已停用");
            closeControl.setToolTipText("關閉");
            minimizeControl.setEnabled(false);
            maximizeControl.setEnabled(false);
            minimizeControl.getAccessibleContext().setAccessibleName("最小化（停用）");
            maximizeControl.getAccessibleContext().setAccessibleName("最大化（停用）");
            closeControl.getAccessibleContext().setAccessibleName("關閉");
            closeControl.addActionListener(e -> stop(true));
            JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
            right.setOpaque(false);
            right.add(linkButton(BrandLink.GITHUB));
            right.add(linkButton(BrandLink.DISCORD));
            right.add(Box.createHorizontalStrut(5));
            right.add(controls);
            bar.add(right, BorderLayout.EAST);
            MouseAdapter drag = new MouseAdapter() {
                Point offset;
                public void mousePressed(MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) {
                        Point p = e.getLocationOnScreen();
                        offset = new Point(p.x - getX(), p.y - getY());
                    }
                }
                public void mouseDragged(MouseEvent e) {
                    if (offset != null) {
                        Point p = e.getLocationOnScreen();
                        setLocation(p.x - offset.x, p.y - offset.y);
                    }
                }
                public void mouseReleased(MouseEvent e) {
                    offset = null;
                }
            };
            bar.addMouseListener(drag);
            bar.addMouseMotionListener(drag);
            name.addMouseListener(drag);
            name.addMouseMotionListener(drag);
            return bar;
        }

        JButton linkButton(BrandLink link) {
            JButton b = new JButton(link.icon());
            Color normal = new Color(29, 36, 52), hover = new Color(48, 61, 85);
            b.setPreferredSize(new Dimension(34, 32));
            b.setMaximumSize(b.getPreferredSize());
            b.setBorder(BorderFactory.createEmptyBorder());
            b.setFocusPainted(true);
            b.setBackground(normal);
            b.setForeground(fg);
            b.setOpaque(true);
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            b.setToolTipText(link.label + " — " + link.uri);
            b.getAccessibleContext().setAccessibleName("開啟 " + link.label);
            b.addMouseListener(new MouseAdapter() {
                public void mouseEntered(MouseEvent e) {
                    b.setBackground(hover);
                }
                public void mouseExited(MouseEvent e) {
                    b.setBackground(normal);
                }
            });
            b.addActionListener(e -> openLink(link));
            return b;
        }

        void openLink(BrandLink link) {
            CompletableFuture.runAsync(() -> {
                try {
                    if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                        throw new IOException("此系統不支援預設瀏覽器操作");
                    }
                    Desktop.getDesktop().browse(link.uri);
                } catch (Exception e) {
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, "無法開啟瀏覽器，請手動開啟：\n" + link.uri + "\n" + e.getMessage(), "開啟 " + link.label,
                        JOptionPane.WARNING_MESSAGE));
                }
            });
        }

        // 表單元件與樣式
        JPanel buttonFields(JTextField buttonLabel, JTextField url) {
            JPanel fields = new JPanel(new GridBagLayout());
            fields.setOpaque(false);
            GridBagConstraints g = new GridBagConstraints();
            g.gridx = 0;
            g.weightx = 0.33;
            g.fill = GridBagConstraints.HORIZONTAL;
            g.insets = new Insets(0, 0, 0, 7);
            fields.add(buttonLabel, g);
            g.gridx = 1;
            g.weightx = 0.67;
            g.insets = new Insets(0, 0, 0, 0);
            fields.add(url, g);
            buttonLabel.setToolTipText("按鈕名稱（最多 32 個字元）");
            url.setToolTipText("完整 http:// 或 https:// 網址（最多 512 個字元）");
            return fields;
        }

        JTextField field() {
            return field(29);
        }

        JTextField field(int columns) {
            JTextField f = new JTextField(columns);
            f.setBackground(input);
            f.setForeground(fg);
            f.setCaretColor(fg);
            f.setFont(base);
            f.setBorder(new CompoundBorder(new LineBorder(new Color(65, 79, 103)), new EmptyBorder(5, 8, 5, 8)));
            return f;
        }

        JLabel label(String s) {
            JLabel l = new JLabel(s);
            l.setFont(base);
            l.setForeground(fg);
            return l;
        }

        JCheckBox check(String s) {
            JCheckBox c = new JCheckBox(s);
            c.setOpaque(false);
            c.setForeground(fg);
            c.setFont(base);
            c.setFocusPainted(false);
            return c;
        }

        JButton button(String s, boolean primary) {
            JButton b = new JButton(s);
            b.setFont(base.deriveFont(Font.BOLD));
            b.setForeground(Color.WHITE);
            b.setBackground(primary ? blue : input);
            b.setOpaque(true);
            b.setBorder(new EmptyBorder(9, 12, 9, 12));
            b.setFocusPainted(false);
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return b;
        }

        void styleSpinner(JSpinner s) {
            s.setPreferredSize(new Dimension(70, 29));
            JFormattedTextField t = ((JSpinner.DefaultEditor) s.getEditor()).getTextField();
            t.setBackground(input);
            t.setForeground(fg);
            t.setCaretColor(fg);
        }

        void section(JPanel p, int row, String text) {
            GridBagConstraints c = new GridBagConstraints();
            c.gridx = 0;
            c.gridy = row;
            c.gridwidth = 2;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.insets = new Insets(row == 0 ? 0 : 8, 0, 4, 0);
            JLabel l = label(text);
            l.setFont(base.deriveFont(Font.BOLD));
            l.setForeground(new Color(146, 171, 255));
            p.add(l, c);
        }

        void addRow(JPanel p, int row, String text, JComponent component) {
            GridBagConstraints c = new GridBagConstraints();
            c.gridx = 0;
            c.gridy = row;
            c.anchor = GridBagConstraints.WEST;
            c.insets = new Insets(2, 0, 2, 14);
            p.add(label(text), c);
            c.gridx = 1;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.insets = new Insets(2, 0, 2, 0);
            p.add(component, c);
        }

        // 介面狀態與活動資料
        void refresh() {
            start.setEnabled(!busy && !active && !closing);
            update.setEnabled(!busy && active && !closing);
            stop.setEnabled(!busy && active && !closing);
            id.setEnabled(!busy && !active && !closing);
            saveConfig.setEnabled(!busy && !closing);
            loadConfig.setEnabled(!busy && !active && !closing);
            loadConfig.setToolTipText(active ? "請先停止 RPC，再載入另一份配置" : "載入已儲存的配置檔");
        }

        static String text(JTextField f, boolean trim) {
            return trim ? f.getText().trim() : f.getText();
        }

        Settings capture(boolean trim) throws Exception {
            current.commitEdit();
            max.commitEdit();
            return new Settings(text(id, trim), text(details, trim), text(state, trim), text(li, trim), text(lt, trim),
                text(si, trim), text(st, trim),
                party.isSelected(), (int) current.getValue(), (int) max.getValue(), (ActivityType) activityType.getSelectedItem(),
                new ButtonSpec(text(button1Label, trim), text(button1Url, trim)), new ButtonSpec(text(button2Label,
                trim), text(button2Url, trim)));
        }

        Settings settings() throws Exception {
            Settings s = capture(true);
            s.validate();
            return s;
        }

        void applyConfiguration(Settings s) {
            id.setText(s.id());
            activityType.setSelectedItem(s.type());
            details.setText(s.details());
            state.setText(s.state());
            li.setText(s.largeImage());
            lt.setText(s.largeText());
            si.setText(s.smallImage());
            st.setText(s.smallText());
            party.setSelected(s.party());
            current.setValue(s.current());
            max.setValue(s.max());
            current.setEnabled(s.party());
            max.setEnabled(s.party());
            button1Label.setText(s.button1().label());
            button1Url.setText(s.button1().url());
            button2Label.setText(s.button2().label());
            button2Url.setText(s.button2().url());
        }

        // 設定檔操作
        void restoreLastConfiguration() {
            try {
                Path last = ConfigStore.lastPath();
                if (Files.exists(last)) {
                    applyConfiguration(ConfigStore.read(last));
                }
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, "無法自動載入上次配置：" + e.getMessage(), "配置檔",
                    JOptionPane.WARNING_MESSAGE));
            }
        }

        Path chooseConfigurationFile(boolean saving) {
            FileDialog dialog = new FileDialog(this, saving ? "另存新檔 — RPC 配置 (*.properties)" : "開啟 — RPC 配置 (*.properties)",
                saving ? FileDialog.SAVE : FileDialog.LOAD);
            try {
                dialog.setMultipleMode(false);
                dialog.setFilenameFilter((dir, name) -> name.toLowerCase(Locale.ROOT).endsWith(".properties") || new File(dir,
                    name).isDirectory());
                if (chosenConfig != null) {
                    Path parent = chosenConfig.getParent();
                    if (parent != null && Files.isDirectory(parent)) {
                        dialog.setDirectory(parent.toString());
                    }
                    dialog.setFile(chosenConfig.getFileName().toString());
                } else {
                    Path desktop = Path.of(System.getProperty("user.home", "."), "Desktop");
                    if (Files.isDirectory(desktop)) {
                        dialog.setDirectory(desktop.toString());
                    }
                    if (saving) {
                        dialog.setFile("discord-rpc.properties");
                    }
                }
                dialog.setVisible(true);
                File[] files = dialog.getFiles();
                return files.length == 0 ? null : files[0].toPath().toAbsolutePath().normalize();
            } finally {
                dialog.dispose();
            }
        }

        static boolean isWindows() {
            return System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        }

        static Path propertyFile(Path path) {
            String name = path.getFileName().toString();
            return name.toLowerCase(Locale.ROOT).endsWith(".properties") ? path : path.resolveSibling(name + ".properties");
        }

        void saveConfiguration() {
            if (busy || closing) {
                return;
            }
            Settings draft;
            try {
                draft = capture(false);
            } catch (Exception e) {
                configError(e);
                return;
            }
            try {
                Path requested = chooseConfigurationFile(true);
                if (requested == null || closing) {
                    return;
                }
                Path selected = propertyFile(requested);
                if (Files.exists(selected) && (!isWindows() || !selected.equals(requested)) &&
                    JOptionPane.showConfirmDialog(this, "配置檔已存在，是否覆蓋？\n" + selected, "儲存配置", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
                    return;
                }
                ConfigStore.write(selected, draft);
                chosenConfig = selected;
                try {
                    rememberConfiguration(selected, draft);
                } catch (Exception e) {
                    JOptionPane.showMessageDialog(this, "配置檔已儲存，但無法記住下次開啟時的配置：" + e.getMessage(), "儲存配置", JOptionPane.WARNING_MESSAGE);
                    return;
                }
                JOptionPane.showMessageDialog(this, "配置已儲存，下次開啟會自動載入。", "儲存配置", JOptionPane.INFORMATION_MESSAGE);
            } catch (Exception e) {
                configError(e);
            }
        }

        void rememberConfiguration(Path source, Settings draft) throws IOException {
            Path last = ConfigStore.lastPath().toAbsolutePath().normalize();
            if (!last.equals(source.toAbsolutePath().normalize())) {
                ConfigStore.write(last, draft);
            }
        }

        void loadConfiguration() {
            if (busy || active || closing) {
                return;
            }
            try {
                Path selected = chooseConfigurationFile(false);
                if (selected == null || closing || active || busy) {
                    return;
                }
                if (!selected.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".properties")) {
                    throw new IOException("請選擇 .properties 配置檔。");
                }
                Settings draft = ConfigStore.read(selected);
                applyConfiguration(draft);
                chosenConfig = selected;
                try {
                    rememberConfiguration(selected, draft);
                } catch (Exception e) {
                    JOptionPane.showMessageDialog(this, "配置已載入，但無法記住下次開啟時的配置：" + e.getMessage(), "載入配置", JOptionPane.WARNING_MESSAGE);
                    return;
                }
                JOptionPane.showMessageDialog(this, "配置已載入。請按「啟動 RPC」發布活動。", "載入配置", JOptionPane.INFORMATION_MESSAGE);
            } catch (Exception e) {
                configError(e);
            }
        }

        void configError(Exception e) {
            JOptionPane.showMessageDialog(this, "配置操作失敗：" + e.getMessage(), "配置檔", JOptionPane.WARNING_MESSAGE);
        }

        // 背景執行緒與 RPC 生命週期
        void submit(boolean launch) {
            if (busy || closing) {
                return;
            }
            Settings s;
            try {
                s = settings();
            } catch (Exception e) {
                JOptionPane.showMessageDialog(this, e.getMessage(), "欄位檢查", JOptionPane.WARNING_MESSAGE);
                return;
            }
            busy = true;
            refresh();
            status.setText(launch ? "● 連線中…" : "● 更新中…");
            status.setForeground(muted);
            worker.execute(() -> {
                try {
                    if (launch) {
                        disconnect();
                        rpc = Rpc.connect(s.id());
                    }
                    if (rpc == null) {
                        throw new IOException("請先啟動 RPC");
                    }
                    if (!launch && System.nanoTime() - lastUpdateNanos < TimeUnit.SECONDS.toNanos(5)) {
                        SwingUtilities.invokeLater(() -> finish(true, "請間隔 5 秒再更新", true));
                        return;
                    }
                    rpc.activity(s.activity());
                    lastUpdateNanos = System.nanoTime();
                    SwingUtilities.invokeLater(() -> finish(true, "已連線", false));
                } catch (Exception e) {
                    disconnect();
                    SwingUtilities.invokeLater(() -> finish(false, e.getMessage(), true));
                }
            });
        }

        void stop(boolean exit) {
            if (closing) {
                return;
            }
            if (exit) {
                closing = true;
                refresh();
            } else if (busy) {
                return;
            }
            busy = true;
            refresh();
            status.setText("● 停止中…");
            worker.execute(() -> {
                String error = null;
                try {
                    if (rpc != null) {
                        rpc.activity(null);
                    }
                } catch (Exception e) {
                    error = e.getMessage();
                } finally {
                    disconnect();
                }
                final String msg = error;
                SwingUtilities.invokeLater(() -> {
                    if (exit) {
                        worker.shutdownNow();
                        dispose();
                    } else {
                        finish(false, msg == null ? "已停止" : msg, msg != null);
                    }
                });
            });
        }

        void disconnect() {
            if (rpc != null) {
                rpc.close();
            }
            rpc = null;
            lastUpdateNanos = 0;
        }

        void finish(boolean connected, String text, boolean error) {
            if (closing) {
                return;
            }
            active = connected;
            busy = false;
            status.setText("● " + (connected ? "已連線" : "未連線"));
            status.setForeground(connected ? new Color(79, 214, 161) : muted);
            refresh();
            if (error) {
                JOptionPane.showMessageDialog(this, text, "DiscordRPC", JOptionPane.WARNING_MESSAGE);
            } else {
                status.setText("● " + text);
            }
        }
    }

    // ===== 內建測試 =====
    static void configTest() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "rpc-config-test-");
        Path file = dir.resolve("設定.properties");
        try {
            Settings first = new Settings("123456789012345678", "繁體中文 🎮", "  路徑 \\ & =  ", "large", "大圖", "small", "小圖",
                true, 2, 4, ActivityType.COMPETING, new ButtonSpec("官方網站", "https://example.com/?a=b&c=d"), new ButtonSpec("加入 Discord", "https://discord.com/"));
            ConfigStore.write(file, first);
            if (!first.equals(ConfigStore.read(file))) {
                throw new AssertionError("configuration Unicode round trip");
            }
            Settings draft = new Settings("", "未完成", "", "", "", "", "", false, 9, 3, ActivityType.LISTENING,
                new ButtonSpec("尚未填網址", ""), ButtonSpec.EMPTY);
            ConfigStore.write(file, draft);
            if (!draft.equals(ConfigStore.read(file))) {
                throw new AssertionError("configuration overwrite / draft");
            }
            Properties invalid = ConfigStore.encode(first);
            for (String[] change : new String[][] {{ "format", "999"}, { "activity.type", "STREAMING"}, { "party.enabled", "maybe"}, { "party.current", "0"}, { "party.max", "10000"}}) {
                invalid = ConfigStore.encode(first);
                invalid.setProperty(change[0], change[1]);
                try {
                    ConfigStore.decode(invalid);
                    throw new AssertionError("bad configuration accepted: " + change[0]);
                } catch (IOException expected) {
                }
            }
            invalid = ConfigStore.encode(first);
            invalid.remove("button2.url");
            try {
                ConfigStore.decode(invalid);
                throw new AssertionError("missing config key");
            } catch (IOException expected) {
            }
            Files.writeString(file, "not-a-config=true", StandardCharsets.UTF_8);
            try {
                ConfigStore.read(file);
                throw new AssertionError("invalid config file accepted");
            } catch (IOException expected) {
            }
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    // 模擬 IPC 與資料驗證測試
    static void selfTest() throws Exception {
        if (!Window.propertyFile(Path.of("我的配置")).equals(Path.of("我的配置.properties")) ||
            !Window.propertyFile(Path.of("Music.PROPERTIES")).equals(Path.of("Music.PROPERTIES")) ||
            !Window.propertyFile(Path.of("開發 模式.txt")).equals(Path.of("開發 模式.txt.properties"))) {
            throw new AssertionError("configuration filename extension");
        }
        if (!BrandLink.GITHUB.uri.toString().equals("https://github.com/HeyCan59/DiscordRPC") ||
            !BrandLink.DISCORD.uri.toString().equals("https://discord.gg/CHtjGwpfak")) {
            throw new AssertionError("social link targets");
        }

        for (BrandLink link : BrandLink.values()) {
            Icon icon = link.icon();
            BufferedImage painted = new BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = painted.createGraphics();
            try {
                icon.paintIcon(null, g, 2, 2);
            } finally {
                g.dispose();
            }
            int count = 0;
            for (int y = 0; y < 24; y++) {
                for (int x = 0; x < 24; x++) {
                    if ((painted.getRGB(x, y) >>> 24) != 0) {
                        count++;
                    }
                }
            }
            if (count < 30) {
                throw new AssertionError("blank " + link.label + " icon");
            }
        }
        configTest();
        java.util.List<String> names = Rpc.windowsPipeNames();
        if (names.size() != 20 || !names.get(0).equals("\\\\.\\pipe\\discord-ipc-0") ||
            !names.get(19).equals("\\\\?\\pipe\\discord-ipc-9")) {
            throw new AssertionError("Windows pipe paths");
        }
        java.util.List<String> attempted = new ArrayList<>();
        Transport found = Rpc.openWindowsPipe(name -> {
            attempted.add(name);
            if (!name.equals(names.get(12))) {
                throw new FileNotFoundException(name + " (mock not found)");
            }
            return new Transport() {
                public int read(ByteBuffer b) {
                    return 0;
                }
                public void write(ByteBuffer b) {
                }
                public void close() {
                }
            };
        });
        found.close();
        if (attempted.size() != 13) {
            throw new AssertionError("Windows fallback");
        }
        try {
            Rpc.openWindowsPipe(name -> {
                throw new FileNotFoundException(name + " (mock not found)");
            });
            throw new AssertionError("Windows error reporting");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("mock not found")) {
                throw new AssertionError("Windows error detail");
            }
        }
        String sample = "測試 \"quote\" \\ line\n";
        if (!sample.equals(new Json(json(sample)).read())) {
            throw new AssertionError("JSON escape");
        }
        Settings s = new Settings("123456789012345678", "編寫 Java", "測試", "large", "大圖", "small", "小圖", true, 2, 4,
            ActivityType.WATCHING, new ButtonSpec("官方網站", "https://example.com/"), new ButtonSpec("Discord", "https://discord.com/"));
        s.validate();
        Map<String, Object> a = s.activity();
        if (!json(a).contains("\"size\":[2,4]") || a.containsKey("timestamps") || !Objects.equals(a.get("type"), 3)) {
            throw new AssertionError("activity");
        }
        if (!json(new Settings(s.id(), "", "", "", "", "", "", false, 1, 1, ActivityType.PLAYING, ButtonSpec.EMPTY,
            ButtonSpec.EMPTY).activity()).equals("{\"type\":0}")) {
            throw new AssertionError("optional fields");
        }
        java.util.List<?> buttons = (java.util.List<?>) a.get("buttons");
        if (buttons.size() != 2 || !buttons.get(0).equals(Map.of("label", "官方網站", "url", "https://example.com/"))) {
            throw new AssertionError("two buttons");
        }
        Settings one = new Settings(s.id(), "", "", "", "", "", "", false, 1, 1, ActivityType.PLAYING, ButtonSpec.EMPTY,
            s.button2());
        one.validate();
        if (((java.util.List<?>) one.activity().get("buttons")).size() != 1) {
            throw new AssertionError("one button");
        }
        for (ButtonSpec invalid : java.util.List.of(new ButtonSpec("name", ""), new ButtonSpec("", "https://example.com"),
            new ButtonSpec("name", "javascript:alert(1)"), new ButtonSpec("x".repeat(33), "https://example.com"),
            new ButtonSpec("name", "https://example.com/" + "x".repeat(512)))) {
            try {
                invalid.validate("test");
                throw new AssertionError("invalid button accepted");
            } catch (IllegalArgumentException expected) {
            }
        }
        Map<ActivityType, Integer> actualCodes = Map.of(ActivityType.PLAYING, 0, ActivityType.LISTENING, 2, ActivityType.WATCHING,
            3, ActivityType.COMPETING, 5);
        for (var pair : actualCodes.entrySet()) {
            Settings test = new Settings(s.id(), "", "", "", "", "", "", false, 1, 1, pair.getKey(), ButtonSpec.EMPTY,
                ButtonSpec.EMPTY);
            test.validate();
            if (!Objects.equals(test.activity().get("type"), pair.getValue()) || test.activity().containsKey("timestamps")) {
                throw new AssertionError("activity type/no timestamps");
            }
        }
        Settings updated = new Settings(s.id(), "updated", "", "", "", "", "", false, 1, 1, ActivityType.LISTENING,
            ButtonSpec.EMPTY, ButtonSpec.EMPTY);
        final class Mock implements Transport {
            final ArrayDeque<ByteBuffer> replies = new ArrayDeque<>();
            int requests;
            boolean pong;
            void reply(int op, byte[] bytes) {
                ByteBuffer f = ByteBuffer.allocate(8 + bytes.length).order(ByteOrder.LITTLE_ENDIAN);
                f.putInt(op).putInt(bytes.length).put(bytes).flip();
                replies.add(f);
            }
            void reply(Map<String, Object> message) {
                reply(1, json(message).getBytes(StandardCharsets.UTF_8));
            }
            public int read(ByteBuffer b) {
                if (replies.isEmpty()) {
                    return 0;
                }
                ByteBuffer f = replies.peek();
                int n = Math.min(3, Math.min(f.remaining(), b.remaining()));
                for (int i = 0; i < n; i++) {
                    b.put(f.get());
                }
                if (!f.hasRemaining()) {
                    replies.remove();
                }
                return n;
            }
            public void write(ByteBuffer f) {
                int op = f.order(ByteOrder.LITTLE_ENDIAN).getInt();
                int n = f.getInt();
                if (n != f.remaining()) {
                    throw new AssertionError("frame length");
                }
                byte[] body = new byte[n];
                f.get(body);
                if (op == 4) {
                    if (!Arrays.equals(body, new byte[] {1, 2, 3})) {
                        throw new AssertionError("pong body");
                    }
                    pong = true;
                    return;
                }
                Map<?, ?> m = (Map<?, ?>) new Json(new String(body, StandardCharsets.UTF_8)).read();
                if (op == 0) {
                    if (!s.id().equals(m.get("client_id"))) {
                        throw new AssertionError("client_id");
                    }
                    reply(3, new byte[] {1, 2, 3});
                    reply(Map.of("cmd", "DISPATCH", "evt", "READY"));
                    return;
                }
                if (op != 1 || !"SET_ACTIVITY".equals(m.get("cmd"))) {
                    throw new AssertionError("command");
                }
                Map<?, ?> args = (Map<?, ?>) m.get("args");
                if ((requests == 2) != (args.get("activity") == null)) {
                    throw new AssertionError("clear");
                }
                if (requests == 0) {
                    Map<?, ?> sent = (Map<?, ?>) args.get("activity");
                    if (!Objects.equals(((Number) sent.get("type")).intValue(), 3) || sent.containsKey("timestamps")) {
                        throw new AssertionError("start type/no timestamp");
                    }
                    if (!sent.containsKey("assets")) {
                        throw new AssertionError("assets");
                    }
                    if (((java.util.List<?>) sent.get("buttons")).size() != 2) {
                        throw new AssertionError("IPC buttons");
                    }
                }
                if (requests == 1) {
                    Map<?, ?> sent = (Map<?, ?>) args.get("activity");
                    if (((Number) sent.get("type")).intValue() != 2 || sent.containsKey("timestamps")) {
                        throw new AssertionError("update type/no timestamp");
                    }
                }
                requests++;
                reply(Map.of("cmd", "SET_ACTIVITY", "nonce", m.get("nonce")));
            }
            public void close() {
            }
        }
        Mock mock = new Mock();
        try (Rpc client = new Rpc(mock)) {
            client.handshake(s.id());
            client.activity(a);
            client.activity(updated.activity());
            client.activity(null);
        }

        if (!mock.pong || mock.requests != 3) {
            throw new AssertionError("exchange");
        }
        System.out.println(
                "PASS: embedded brand icons and URLs, configuration filename extension, "
                + "configuration file round trip, Unicode, overwrites, malformed-file rejection; "
                + "Windows path fallback and errors, JSON, all 4 activity types, no timestamps, "
                + "optional fields, button validation and IPC buttons, fragmented IPC frames, "
                + "handshake, ping/pong, start/update/clear"
        );
    }

    // Unix Socket 整合測試
    static void socketTest() throws Exception {
        Settings s = new Settings("123456789012345678", "編寫 Java", "測試", "large", "大圖", "small", "小圖", true, 2, 4,
            ActivityType.WATCHING, new ButtonSpec("官方網站", "https://example.com/"), new ButtonSpec("Discord", "https://discord.com/"));
        Map<String, Object> a = s.activity();
        Path dir = Files.createTempDirectory(Path.of("."), "rpc-test-"), path = dir.resolve("sock").toAbsolutePath();
        ExecutorService serverThread = Executors.newSingleThreadExecutor();
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
            Future<?> mock = serverThread.submit(() -> {
                try (SocketChannel socket = server.accept()) {
                    socket.configureBlocking(false);
                    try (Rpc peer = new Rpc(new Transport() {
                        public int read(ByteBuffer b) throws IOException {
                            return socket.read(b);
                        }
                        public void write(ByteBuffer b) throws IOException {
                            while (b.hasRemaining()) {
                                if (socket.write(b) == 0) {
                                    pause();
                                }
                            }
                        }
                        public void close() throws IOException {
                            socket.close();
                        }
                    })) {
                        Frame handshake = waitFrame(peer);
                        if (handshake.opcode() != 0) {
                            throw new AssertionError("handshake opcode");
                        }
                        Map<?, ?> h = (Map<?, ?>) new Json(new String(handshake.body(), StandardCharsets.UTF_8)).read();
                        if (!s.id().equals(h.get("client_id"))) {
                            throw new AssertionError("client id");
                        }
                        peer.send(3, "probe".getBytes(StandardCharsets.UTF_8));
                        Frame pong = waitFrame(peer);
                        if (pong.opcode() != 4 || !Arrays.equals(pong.body(), "probe".getBytes(StandardCharsets.UTF_8))) {
                            throw new AssertionError("pong");
                        }
                        peer.send(1, Map.of("cmd", "DISPATCH", "evt", "READY"));
                        for (int round = 0; round < 3; round++) {
                            Frame command = waitFrame(peer);
                            Map<?, ?> m = (Map<?, ?>) new Json(new String(command.body(), StandardCharsets.UTF_8)).read();
                            if (command.opcode() != 1 || !"SET_ACTIVITY".equals(m.get("cmd"))) {
                                throw new AssertionError("activity command");
                            }
                            Map<?, ?> args = (Map<?, ?>) m.get("args");
                            if ((round == 2) != (args.get("activity") == null)) {
                                throw new AssertionError("clear");
                            }
                            if (round == 0 && !((Map<?, ?>) args.get("activity")).containsKey("assets")) {
                                throw new AssertionError("assets");
                            }
                            peer.send(1, Map.of("cmd", "SET_ACTIVITY", "nonce", m.get("nonce")));
                        }
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            try (Rpc client = new Rpc(new Unix(path))) {
                client.handshake(s.id());
                client.activity(a);
                client.activity(Map.of("type", 0, "details", "updated"));
                client.activity(null);
            }
            mock.get(10, TimeUnit.SECONDS);
        } finally {
            serverThread.shutdownNow();
            Files.deleteIfExists(path);
            Files.deleteIfExists(dir);
        }
        System.out.println("PASS: JSON, optional fields, local IPC handshake, ping/pong, start/update/clear");
    }

    static Frame waitFrame(Rpc rpc) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            Frame f = rpc.poll();
            if (f != null) {
                return f;
            }
            pause();
        }
        throw new IOException("Mock timeout");
    }
}