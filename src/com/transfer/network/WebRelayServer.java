/* VanillaWarp signaling server. File contents travel over WebRTC, never this server. */
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

public class WebRelayServer {
    private static final String HOST = System.getenv().getOrDefault("HOST", "0.0.0.0").trim();
    private static final int PORT = parsePort(System.getenv().getOrDefault("PORT", "8080"));
    private static final String PAGES_ORIGIN = System.getenv().getOrDefault("VANILLAWARP_PAGES_ORIGIN", "").trim();
    private static final String TURN_URL = System.getenv().getOrDefault("VANILLAWARP_TURN_API_URL", "").trim();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, RoomState> rooms = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> roomRequests = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> signalRequests = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> failedLookups = new ConcurrentHashMap<>();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
    private static volatile String tunnelUrl;
    private static volatile Process tunnelProcess;
    private static final Object PUBLISH_LOCK = new Object();
    private static volatile boolean published;
    private static final int MAX_BODY = 262144;
    private static final int MAX_ROOMS = 128;
    private static final int MAX_TRACKED_IPS = 4096;
    private static final int FAILED_LOOKUP_LIMIT = 30;
    private static final long ROOM_LIFETIME = 10 * 60 * 1000L;
    private static final Pattern METERED_HOST = Pattern.compile("^[a-z0-9-]+(\\.[a-z0-9-]+)*\\.metered\\.live$", Pattern.CASE_INSENSITIVE);
    private static final String STATIC_CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob: data:; connect-src 'self'; base-uri 'none'; object-src 'none'; form-action 'none'; frame-ancestors 'none'";
    private static final String PERMISSIONS_POLICY = "camera=(), microphone=(), geolocation=(), payment=(), usb=()";
    private static final String STUN = "{\"iceServers\":[{\"urls\":\"stun:stun.cloudflare.com:3478\"}],\"relay\":false}";

    private static final class RoomState {
        final String ownerToken;
        final long createdAt = System.currentTimeMillis();
        String offer, answer, joinToken;
        int ownerIce, joinIce;
        RoomState(String token) { ownerToken = token; }
    }

    private static int parsePort(String raw) {
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 0 && p <= 65535) ? p : 8080;
        } catch (NumberFormatException ignored) {
            return 8080;
        }
    }

    public static void main(String[] args) throws IOException {
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) System.setProperty("sun.net.httpserver.maxReqTime", "30");
        if (System.getProperty("sun.net.httpserver.maxRspTime") == null) System.setProperty("sun.net.httpserver.maxRspTime", "30");
        if (System.getProperty("sun.net.httpserver.nodelay") == null) System.setProperty("sun.net.httpserver.nodelay", "true");

        InetAddress bindAddress = HOST.isEmpty() || "0.0.0.0".equals(HOST) ? null : InetAddress.getByName(HOST);
        HttpServer server = HttpServer.create(bindAddress == null ? new InetSocketAddress(PORT) : new InetSocketAddress(bindAddress, PORT), 0);
        server.createContext("/", WebRelayServer::staticFile);
        server.createContext("/api/status", api(exchange -> {
            if (!method(exchange, "GET")) return;
            json(exchange, 200, "{\"online\":true,\"relayConfigured\":" + !TURN_URL.isBlank() + ",\"published\":" + published + "}");
        }));
        server.createContext("/api/room/create", api(WebRelayServer::createRoom));
        server.createContext("/api/room/join", api(WebRelayServer::joinRoom));
        server.createContext("/api/room/cancel", api(WebRelayServer::cancelRoom));
        server.createContext("/api/offer", api(exchange -> signaling(exchange, true)));
        server.createContext("/api/answer", api(exchange -> signaling(exchange, false)));
        server.createContext("/api/ice", api(WebRelayServer::iceServers));
        ExecutorService executor = Executors.newFixedThreadPool(32);
        server.setExecutor(executor);
        server.start();
        String displayHost = bindAddress == null ? "localhost" : HOST;
        System.out.println("VanillaWarp listening on http://" + displayHost + ":" + PORT);
        if (TURN_URL.isBlank()) System.out.println("Free relay not configured: direct connections only. See README.");
        ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "room-janitor");
            t.setDaemon(true);
            return t;
        });
        janitor.scheduleAtFixedRate(() -> {
            long now = System.currentTimeMillis();
            rooms.entrySet().removeIf(e -> now - e.getValue().createdAt > ROOM_LIFETIME);
            roomRequests.clear();
            signalRequests.clear();
            failedLookups.clear();
        }, 1, 1, TimeUnit.MINUTES);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            executor.shutdownNow();
            janitor.shutdownNow();
            Process p = tunnelProcess;
            if (p != null) p.destroyForcibly();
        }, "vanillawarp-shutdown"));
        if ("1".equals(System.getenv("VANILLAWARP_TUNNEL"))) startTunnel();
        if ("1".equals(System.getenv("VANILLAWARP_OPEN_BROWSER"))) {
            try {
                if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE))
                    java.awt.Desktop.getDesktop().browse(URI.create("http://localhost:" + PORT + "/"));
            } catch (Exception ignored) { System.out.println("Open http://localhost:" + PORT + "/ in your browser."); }
        }
    }

    private static boolean isAllowedOrigin(String origin, HttpExchange exchange) {
        if (origin == null || origin.isBlank()) return true;
        if (!PAGES_ORIGIN.isBlank() && PAGES_ORIGIN.equals(origin)) return true;
        String currentTunnel = tunnelUrl;
        if (currentTunnel != null && currentTunnel.equals(origin)) return true;
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host != null && !host.isBlank()) {
            if (("http://" + host).equalsIgnoreCase(origin) || ("https://" + host).equalsIgnoreCase(origin)) return true;
        }
        return false;
    }

    private static HttpHandler api(HttpHandler next) {
        return exchange -> {
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Cross-Origin-Opener-Policy", "same-origin");
            exchange.getResponseHeaders().add("Vary", "Origin");
            if (!exchange.getRequestURI().getPath().equals(exchange.getHttpContext().getPath())) {
                exchange.getResponseHeaders().set("Cross-Origin-Resource-Policy", "same-origin");
                json(exchange, 404, "{\"error\":\"Not found\"}");
                return;
            }
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            boolean pagesMatch = !PAGES_ORIGIN.isBlank() && PAGES_ORIGIN.equals(origin);
            exchange.getResponseHeaders().set("Cross-Origin-Resource-Policy", pagesMatch ? "cross-origin" : "same-origin");
            if (pagesMatch) {
                exchange.getResponseHeaders().set("Access-Control-Allow-Origin", PAGES_ORIGIN);
                exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
                exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, X-Owner-Token, X-Join-Token");
                exchange.getResponseHeaders().set("Access-Control-Max-Age", "600");
            }
            if ("OPTIONS".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(pagesMatch ? 204 : 403, -1);
                exchange.close();
                return;
            }
            if (origin != null && !isAllowedOrigin(origin, exchange)) {
                json(exchange, 403, "{\"error\":\"Forbidden origin\"}");
                return;
            }
            next.handle(exchange);
        };
    }

    private static void staticFile(HttpExchange e) throws IOException {
        if (!method(e, "GET")) return;
        String path = e.getRequestURI().getPath();
        String name = switch (path) {
            case "/", "/index.html" -> "index.html";
            case "/app.js" -> "app.js";
            case "/hash.js" -> "hash.js";
            case "/styles.css" -> "styles.css";
            default -> null;
        };
        if (name == null) { text(e, 404, "Not found"); return; }
        Path file = Paths.get("resources", name);
        if (!Files.isRegularFile(file)) { text(e, 404, "App files not found; start from the project root"); return; }
        byte[] bytes = Files.readAllBytes(file);
        var headers = e.getResponseHeaders();
        headers.set("Content-Type", name.endsWith(".js") ? "application/javascript; charset=UTF-8" : name.endsWith(".css") ? "text/css; charset=UTF-8" : "text/html; charset=UTF-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Cross-Origin-Opener-Policy", "same-origin");
        headers.set("Cross-Origin-Resource-Policy", "same-origin");
        headers.set("Permissions-Policy", PERMISSIONS_POLICY);
        headers.set("Content-Security-Policy", STATIC_CSP);
        headers.add("Vary", "Accept-Encoding");
        String acceptEncoding = e.getRequestHeaders().getFirst("Accept-Encoding");
        if (acceptEncoding != null && acceptEncoding.toLowerCase(Locale.ROOT).contains("gzip") && bytes.length >= 256) {
            ByteArrayOutputStream compressed = new ByteArrayOutputStream(bytes.length / 2);
            try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
                gzip.write(bytes);
            }
            bytes = compressed.toByteArray();
            headers.set("Content-Encoding", "gzip");
        }
        e.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = e.getResponseBody()) { out.write(bytes); }
    }

    private static void createRoom(HttpExchange e) throws IOException {
        if (!method(e, "POST")) return;
        if (!allow(roomRequests, e, 10)) { json(e, 429, "{\"error\":\"Too many rooms; retry later\"}"); return; }
        String code = null, owner = token(); RoomState room = new RoomState(owner);
        synchronized (rooms) {
            long now = System.currentTimeMillis();
            rooms.entrySet().removeIf(entry -> now - entry.getValue().createdAt > ROOM_LIFETIME);
            if (rooms.size() < MAX_ROOMS) {
                do { code = randomCode(); } while (rooms.putIfAbsent(code, room) != null);
            }
        }
        if (code == null) { json(e, 503, "{\"error\":\"Server is busy; retry later\"}"); return; }
        json(e, 200, "{\"code\":\"" + code + "\",\"ownerToken\":\"" + owner + "\"}");
    }

    private static void joinRoom(HttpExchange e) throws IOException {
        if (!method(e, "POST")) return;
        if (!allow(signalRequests, e, 600)) { json(e, 429, "{\"error\":\"Too many requests\"}"); return; }
        RoomState room = room(e);
        if (room == null) {
            if (!allow(failedLookups, e, FAILED_LOOKUP_LIMIT)) { json(e, 429, "{\"error\":\"Too many failed lookups; retry later\"}"); return; }
            json(e, 404, "{\"error\":\"Room not found or expired\"}");
            return;
        }
        synchronized (room) {
            if (room.offer == null) { json(e, 404, "{\"error\":\"Room not ready\"}"); return; }
            if (room.joinToken != null) { json(e, 409, "{\"error\":\"Room already has a request\"}"); return; }
            room.joinToken = token();
            json(e, 200, "{\"joinToken\":\"" + room.joinToken + "\"}");
        }
    }

    private static void cancelRoom(HttpExchange e) throws IOException {
        if (!method(e, "POST")) return;
        if (!allow(signalRequests, e, 600)) { json(e, 429, "{\"error\":\"Too many requests\"}"); return; }
        String code = getCode(e.getRequestURI().getRawQuery()); RoomState room = code == null ? null : rooms.get(code);
        if (room == null) { json(e, 404, "{\"error\":\"Room not found\"}"); return; }
        String owner = e.getRequestHeaders().getFirst("X-Owner-Token"), joiner = e.getRequestHeaders().getFirst("X-Join-Token");
        synchronized (room) {
            if (!equalToken(room.ownerToken, owner) && !equalToken(room.joinToken, joiner)) { json(e, 403, "{\"error\":\"Invalid token\"}"); return; }
            rooms.remove(code, room);
        }
        json(e, 200, "{\"status\":\"closed\"}");
    }

    private static void signaling(HttpExchange e, boolean offer) throws IOException {
        if (!allow(signalRequests, e, 600)) { json(e, 429, "{\"error\":\"Too many requests\"}"); return; }
        RoomState room = room(e);
        if (room == null) {
            if (offer && "GET".equals(e.getRequestMethod()) && !allow(failedLookups, e, FAILED_LOOKUP_LIMIT)) {
                json(e, 429, "{\"error\":\"Too many failed lookups; retry later\"}");
                return;
            }
            json(e, 410, "{\"error\":\"Room not found or expired\"}");
            return;
        }
        if ("GET".equals(e.getRequestMethod())) {
            if (!offer && !equalToken(room.ownerToken, e.getRequestHeaders().getFirst("X-Owner-Token"))) { json(e, 403, "{\"error\":\"Invalid token\"}"); return; }
            String payload; synchronized (room) { payload = offer ? room.offer : room.answer; }
            if (payload == null) json(e, 404, "{\"error\":\"Not ready\"}"); else json(e, 200, payload);
        } else if ("POST".equals(e.getRequestMethod())) {
            String supplied = e.getRequestHeaders().getFirst(offer ? "X-Owner-Token" : "X-Join-Token");
            // Authenticate before accepting an attacker-controlled request body.
            synchronized (room) {
                if (!equalToken(offer ? room.ownerToken : room.joinToken, supplied)) { json(e, 403, "{\"error\":\"Invalid token\"}"); return; }
                if ((offer ? room.offer : room.answer) != null) { json(e, 409, "{\"error\":\"Already set\"}"); return; }
            }
            String contentLength = e.getRequestHeaders().getFirst("Content-Length");
            if (contentLength != null) {
                try { if (Long.parseLong(contentLength) > MAX_BODY) { json(e, 413, "{\"error\":\"Request too large\"}"); return; } }
                catch (NumberFormatException ex) { json(e, 400, "{\"error\":\"Invalid content length\"}"); return; }
            }
            String body;
            try { body = readBody(e); } catch (IOException ex) { json(e, 413, "{\"error\":\"Request too large\"}"); return; }
            if (!isValidJsonObject(body)) { json(e, 400, "{\"error\":\"Invalid JSON payload\"}"); return; }
            synchronized (room) {
                if (room(e) != room) { json(e, 410, "{\"error\":\"Room not found or expired\"}"); return; }
                if (!equalToken(offer ? room.ownerToken : room.joinToken, supplied)) { json(e, 403, "{\"error\":\"Invalid token\"}"); return; }
                if ((offer ? room.offer : room.answer) != null) { json(e, 409, "{\"error\":\"Already set\"}"); return; }
                if (offer) room.offer = body; else room.answer = body;
            }
            json(e, 200, "{\"status\":\"saved\"}");
        } else { e.sendResponseHeaders(405, -1); e.close(); }
    }

    private static boolean isValidJsonObject(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.length() < 2 || s.charAt(0) != '{' || s.charAt(s.length() - 1) != '}') return false;
        boolean inString = false;
        boolean escaped = false;
        int braces = 0;
        int brackets = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\r' && c != '\n') return false;
            if (inString) {
                if (escaped) { escaped = false; continue; }
                if (c == '\\') { escaped = true; continue; }
                if (c == '"') inString = false;
            } else {
                if (c == '"') inString = true;
                else if (c == '{') braces++;
                else if (c == '}') { if (--braces < 0) return false; if (braces == 0 && i != s.length() - 1) return false; }
                else if (c == '[') brackets++;
                else if (c == ']') { if (--brackets < 0) return false; }
            }
        }
        return !inString && !escaped && braces == 0 && brackets == 0;
    }

    private static void iceServers(HttpExchange e) throws IOException {
        if (!method(e, "GET")) return;
        if (!allow(signalRequests, e, 600)) { json(e, 429, "{\"error\":\"Too many requests\"}"); return; }
        RoomState room = room(e);
        if (room == null) { json(e, 404, "{\"error\":\"Room not found or expired\"}"); return; }
        boolean owner = equalToken(room.ownerToken, e.getRequestHeaders().getFirst("X-Owner-Token"));
        boolean joiner; synchronized (room) { joiner = equalToken(room.joinToken, e.getRequestHeaders().getFirst("X-Join-Token")); }
        if (!owner && !joiner) { json(e, 403, "{\"error\":\"Invalid token\"}"); return; }
        synchronized (room) {
            if (owner ? ++room.ownerIce > 2 : ++room.joinIce > 2) { json(e, 429, "{\"error\":\"Credential request limit reached\"}"); return; }
        }
        if (TURN_URL.isBlank()) { json(e, 200, STUN); return; }
        try {
            URI uri = URI.create(TURN_URL);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || !METERED_HOST.matcher(host).matches() || uri.getUserInfo() != null || uri.getPort() != -1 || !"/api/v1/turn/credentials".equals(uri.getPath())) throw new IllegalArgumentException();
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).GET().build();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            if (!contentType.isBlank() && !contentType.toLowerCase(Locale.ROOT).contains("json")) throw new IOException();
            String body = response.body().trim();
            if (response.statusCode() != 200 || body.length() > 32000 || !body.startsWith("[") || !body.endsWith("]")) throw new IOException();
            json(e, 200, "{\"iceServers\":" + body + ",\"relay\":true}");
        } catch (Exception ex) {
            System.err.println("Free relay unavailable; using direct connections only.");
            json(e, 200, STUN);
        }
    }

    private static RoomState room(HttpExchange e) {
        String code = getCode(e.getRequestURI().getRawQuery()); RoomState r = code == null ? null : rooms.get(code);
        return r == null || System.currentTimeMillis() - r.createdAt > ROOM_LIFETIME ? null : r;
    }

    private static boolean equalToken(String expected, String actual) {
        return expected != null && actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean allow(Map<String, AtomicInteger> counts, HttpExchange e, int limit) {
        String ip = e.getRemoteAddress().getAddress().getHostAddress();
        AtomicInteger count = counts.get(ip);
        if (count == null) {
            if (counts.size() >= MAX_TRACKED_IPS) return false;
            count = counts.computeIfAbsent(ip, k -> new AtomicInteger());
        }
        return count.incrementAndGet() <= limit;
    }

    private static String token() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String randomCode() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder out = new StringBuilder(8);
        for (int i = 0; i < 8; i++) out.append(chars.charAt(RANDOM.nextInt(chars.length())));
        return out.toString();
    }

    private static String getCode(String query) {
        if (query == null) return null;
        for (String part : query.split("&")) if (part.matches("code=[A-Z2-9]{8}")) return part.substring(5);
        return null;
    }

    private static boolean method(HttpExchange e, String expected) throws IOException {
        if (expected.equals(e.getRequestMethod())) return true;
        e.sendResponseHeaders(405, -1);
        e.close();
        return false;
    }

    private static String readBody(HttpExchange e) throws IOException {
        try (InputStream in = e.getRequestBody(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] b = new byte[4096]; int n, total = 0;
            while ((n = in.read(b)) != -1) {
                total += n;
                if (total > MAX_BODY) throw new IOException("too large");
                out.write(b, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static void json(HttpExchange e, int status, String body) throws IOException {
        e.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        e.getResponseHeaders().set("Cache-Control", "no-store");
        send(e, status, body);
    }

    private static void text(HttpExchange e, int status, String body) throws IOException {
        e.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
        send(e, status, body);
    }

    private static void send(HttpExchange e, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        e.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = e.getResponseBody()) { out.write(bytes); }
    }

    private static void startTunnel() {
        Thread thread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Process p = new ProcessBuilder("ssh", "-R", "80:localhost:" + PORT, "-o", "ServerAliveInterval=60", "-o", "ServerAliveCountMax=3", "-o", "StrictHostKeyChecking=accept-new", "nokey@localhost.run").redirectErrorStream(true).start();
                    tunnelProcess = p;
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String line; while ((line = r.readLine()) != null) {
                            System.out.println(line);
                            java.util.regex.Matcher m = java.util.regex.Pattern.compile("https://[A-Za-z0-9.-]+\\.(?:lhr\\.life|localhost\\.run)").matcher(line);
                            if (m.find() && !m.group().equals(tunnelUrl)) {
                                tunnelUrl = m.group(); published = false;
                                System.out.println("Tunnel connected: " + tunnelUrl);
                                if ("1".equals(System.getenv("VANILLAWARP_PUBLISH_PAGES"))) publishPages(tunnelUrl);
                            }
                        }
                    }
                    p.waitFor(); tunnelProcess = null; tunnelUrl = null; published = false; System.out.println("Tunnel disconnected. Reconnecting..."); Thread.sleep(3000);
                } catch (Exception ex) { tunnelUrl = null; published = false; System.err.println("Tunnel unavailable. Check SSH and your network."); try { Thread.sleep(5000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); } }
            }
        }, "tunnel"); thread.setDaemon(true); thread.start();
    }

    private static void publishPages(String url) {
        Thread thread = new Thread(() -> {
            String repo = System.getenv("VANILLAWARP_GH_REPO"), ref = System.getenv("VANILLAWARP_GH_REF"), pages = System.getenv("VANILLAWARP_PAGES_URL");
            if (repo == null || ref == null || pages == null) { System.err.println("Pages settings missing. Run through run.bat."); return; }
            try {
                System.out.println("Publishing the tunnel address to GitHub Pages...");
                synchronized (PUBLISH_LOCK) {
                    if (!url.equals(tunnelUrl)) return;
                    Process process = new ProcessBuilder("gh", "workflow", "run", "pages.yml", "--repo", repo, "--ref", ref, "-f", "tunnel_url=" + url).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                    boolean finished = process.waitFor(60, TimeUnit.SECONDS);
                    if (!finished) process.destroyForcibly();
                    if (!finished || process.exitValue() != 0) { System.err.println("Pages publish failed. Check GitHub CLI sign-in, Pages settings and workflow on the default branch."); return; }
                }
                for (int i = 0; i < 60 && url.equals(tunnelUrl); i++) {
                    try {
                        URI config = URI.create(pages.replaceAll("/+$", "") + "/server-config.json?check=" + System.currentTimeMillis());
                        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(config).timeout(Duration.ofSeconds(8)).GET().build(), HttpResponse.BodyHandlers.ofString());
                        if (url.equals(tunnelUrl) && response.statusCode() == 200 && response.body().contains("\"serverUrl\":\"" + url + "\"")) { published = true; System.out.println("Ready: " + pages); return; }
                    } catch (Exception ignored) {}
                    Thread.sleep(5000);
                }
                if (url.equals(tunnelUrl)) System.err.println("Pages is not ready yet. Check the Pages workflow run in GitHub.");
            } catch (Exception ex) { System.err.println("Could not start the Pages workflow. Check GitHub CLI and repository setup."); }
        }, "pages-publish"); thread.setDaemon(true); thread.start();
    }
}
