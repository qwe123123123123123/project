package nextplay;

import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.TreeSet;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.xml.sax.SAXException;

final class SteamAccounts {
    private static final String PROVIDER = "https://steamcommunity.com/openid/login";
    private static final String OPENID = "http://specs.openid.net/auth/2.0";
    private static final String SESSION_COOKIE = "nextplay_steam";
    private static final String STATE_COOKIE = "nextplay_steam_state";
    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final Duration SESSION_TTL = Duration.ofHours(12);
    private static final Set<String> SIGNED_FIELDS = Set.of(
        "op_endpoint", "claimed_id", "identity", "return_to", "response_nonce", "assoc_handle"
    );
    private static final SecureRandom RANDOM = new SecureRandom();

    private record Session(String steamId, Instant expires) {}
    private final Map<String, Instant> states = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String origin;
    private final String apiKey;
    private final boolean secure;
    private final SecretKeySpec cookieKey;

    SteamAccounts(String publicUrl, String apiKey, String cookieSecret) {
        URI uri = URI.create(publicUrl);
        secure = "https".equals(uri.getScheme());
        boolean localHttp = "http".equals(uri.getScheme()) && Set.of("localhost", "127.0.0.1").contains(
            uri.getHost() == null ? "" : uri.getHost());
        if ((!secure && !localHttp) || uri.getHost() == null || uri.getUserInfo() != null
            || uri.getQuery() != null || uri.getFragment() != null || !Set.of("", "/").contains(uri.getPath())) {
            throw new IllegalArgumentException("NEXTPLAY_PUBLIC_URL must be an HTTPS origin or a loopback HTTP origin");
        }
        origin = uri.getScheme() + "://" + uri.getAuthority();
        this.apiKey = apiKey;
        if (cookieSecret != null && !cookieSecret.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("NEXTPLAY_STEAM_SESSION_SECRET must be 32 bytes encoded as lowercase hex");
        }
        cookieKey = cookieSecret == null ? null : new SecretKeySpec(java.util.HexFormat.of().parseHex(cookieSecret), "HmacSHA256");
    }

    void handle(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        String path = exchange.getRequestURI().getPath().substring("/api/steam/".length());
        String method = exchange.getRequestMethod();
        if (!Set.of("login", "callback", "session", "library", "logout").contains(path)) {
            NextplayServer.json(exchange, 404, "{\"error\":\"not_found\"}");
            return;
        }
        boolean post = path.equals("logout") || path.equals("library");
        if (!(post ? "POST" : "GET").equals(method)) {
            NextplayServer.methodNotAllowed(exchange, post ? "POST" : "GET");
            return;
        }
        if (post && !origin.equals(exchange.getRequestHeaders().getFirst("Origin"))) {
            NextplayServer.json(exchange, 403, "{\"error\":\"invalid_origin\"}");
            return;
        }
        switch (path) {
            case "login" -> login(exchange);
            case "callback" -> callback(exchange);
            case "session" -> sessionStatus(exchange);
            case "library" -> library(exchange);
            case "logout" -> logout(exchange);
            default -> throw new IllegalStateException("Unknown Steam route");
        }
    }

    private void login(HttpExchange exchange) throws IOException {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host != null && !URI.create(origin).getAuthority().equalsIgnoreCase(host)) {
            redirect(exchange, origin + "/api/steam/login");
            return;
        }
        Instant now = Instant.now();
        String state = token();
        Instant expires = now.plus(STATE_TTL);
        if (cookieKey == null) {
            states.values().removeIf(expiry -> !expiry.isAfter(now));
            if (states.size() >= 4096) {
                NextplayServer.json(exchange, 429, "{\"error\":\"try_later\"}");
                return;
            }
            String previousState = cookieValue(exchange, STATE_COOKIE);
            if (previousState != null) states.remove(previousState);
            states.put(state, expires);
        } else state = signedCookie(STATE_COOKIE, state, expires);
        cookie(exchange, STATE_COOKIE, state, STATE_TTL.toSeconds());
        String selectId = OPENID + "/identifier_select";
        redirect(exchange, PROVIDER + "?" + encode(Map.of(
            "openid.ns", OPENID,
            "openid.mode", "checkid_setup",
            "openid.claimed_id", selectId,
            "openid.identity", selectId,
            "openid.realm", origin + "/",
            "openid.return_to", returnTo(state)
        )));
    }

    private void callback(HttpExchange exchange) throws IOException {
        String result = "error";
        try {
            Map<String, String> response = decode(exchange.getRequestURI().getRawQuery());
            String state = response.get("state");
            if (state == null || !state.equals(cookieValue(exchange, STATE_COOKIE))) {
                redirect(exchange, "/?steam=error#profile");
                return;
            }
            boolean validState = cookieKey == null
                ? validStateExpiry(states.remove(state)) : readSignedCookie(STATE_COOKIE, state) != null;
            cookie(exchange, STATE_COOKIE, "", 0);
            if (validState) {
                if ("cancel".equals(response.get("openid.mode"))) {
                    result = "cancel";
                } else {
                    String steamId = steamId(response, returnTo(state), Instant.now());
                    if (steamId != null && verify(response)) {
                        String sessionToken = issueSession(exchange, steamId);
                        if (sessionToken != null) {
                            cookie(exchange, SESSION_COOKIE, sessionToken, SESSION_TTL.toSeconds());
                            result = "connected";
                        }
                    }
                }
            }
        } catch (IllegalArgumentException | IOException error) {
            // Return a generic status to avoid exposing provider responses or query data.
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        redirect(exchange, "/?steam=" + result + "#profile");
    }

    private static boolean validStateExpiry(Instant expiry) {
        return expiry != null && expiry.isAfter(Instant.now());
    }

    private String issueSession(HttpExchange exchange, String steamId) {
        Instant now = Instant.now();
        Instant expires = now.plus(SESSION_TTL);
        if (cookieKey != null) return signedCookie(SESSION_COOKIE, steamId, expires);
        String previousSession = cookieValue(exchange, SESSION_COOKIE);
        if (previousSession != null) sessions.remove(previousSession);
        sessions.values().removeIf(session -> !session.expires.isAfter(now));
        if (sessions.size() >= 10000) return null;
        String sessionToken = token();
        sessions.put(sessionToken, new Session(steamId, expires));
        return sessionToken;
    }

    static String steamId(Map<String, String> reply, String expectedReturnTo, Instant now) {
        if (!OPENID.equals(reply.get("openid.ns")) || !"id_res".equals(reply.get("openid.mode"))
            || !PROVIDER.equals(reply.get("openid.op_endpoint"))
            || !expectedReturnTo.equals(reply.get("openid.return_to"))) return null;
        String id = reply.getOrDefault("openid.claimed_id", "");
        if (!id.matches("https?://steamcommunity\\.com/openid/id/[0-9]{17}")
            || !id.equals(reply.get("openid.identity"))) return null;
        String signed = reply.getOrDefault("openid.signed", "");
        var fields = java.util.Arrays.asList(signed.split(","));
        if (!fields.containsAll(SIGNED_FIELDS) || fields.stream().anyMatch(field ->
            !reply.containsKey("openid." + field)) || reply.getOrDefault("openid.sig", "").isBlank()
            || reply.getOrDefault("openid.assoc_handle", "").isBlank()) return null;
        String nonce = reply.getOrDefault("openid.response_nonce", "");
        if (nonce.length() <= 20 || nonce.length() > 255) return null;
        try {
            Instant sent = Instant.parse(nonce.substring(0, 20));
            if (sent.isBefore(now.minus(STATE_TTL)) || sent.isAfter(now.plusSeconds(60))) return null;
        } catch (java.time.format.DateTimeParseException error) {
            return null;
        }
        return id.substring(id.lastIndexOf('/') + 1);
    }

    private boolean verify(Map<String, String> reply) throws IOException, InterruptedException {
        Map<String, String> form = new LinkedHashMap<>();
        reply.forEach((key, value) -> {
            if (key.startsWith("openid.")) form.put(key, value);
        });
        form.put("openid.mode", "check_authentication");
        HttpRequest request = HttpRequest.newBuilder(URI.create(PROVIDER)).timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(encode(form))).build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200 && response.body().lines().anyMatch("is_valid:true"::equals);
    }

    private void sessionStatus(HttpExchange exchange) throws IOException {
        Session session = session(exchange);
        String activeId = session == null ? "null" : "\"" + session.steamId + "\"";
        NextplayServer.json(exchange, 200, "{\"steamId\":" + activeId + ",\"libraryAvailable\":" + !apiKey.isBlank() + "}");
    }

    private void library(HttpExchange exchange) throws IOException {
        Session session = session(exchange);
        if (session == null) {
            NextplayServer.json(exchange, 401, "{\"error\":\"steam_login_required\"}");
            return;
        }
        if (apiKey.isBlank()) {
            NextplayServer.json(exchange, 503, "{\"error\":\"steam_key_missing\"}");
            return;
        }
        URI url = URI.create("https://api.steampowered.com/IPlayerService/GetOwnedGames/v1/?" + encode(Map.of(
            "key", apiKey, "format", "xml",
            "input_json", "{\"steamid\":\"" + session.steamId + "\",\"include_played_free_games\":true}"
        )));
        try {
            HttpResponse<java.io.InputStream> response = client.send(HttpRequest.newBuilder(url)
                .timeout(Duration.ofSeconds(8)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() == 200) {
                    byte[] xml = body.readNBytes(8_000_001);
                    if (xml.length <= 8_000_000) {
                        Set<Integer> games = readLibrary(xml);
                        if (games == null) {
                            NextplayServer.json(exchange, 403, "{\"error\":\"library_unavailable\"}");
                        } else {
                            String ids = games.stream().map(String::valueOf).collect(Collectors.joining(","));
                            NextplayServer.json(exchange, 200, "{\"ids\":[" + ids + "]}");
                        }
                        return;
                    }
                }
            }
        } catch (ParserConfigurationException | SAXException | IOException error) {
            // Provider failure is reported without exposing the API key or response body.
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        NextplayServer.json(exchange, 502, "{\"error\":\"steam_unavailable\"}");
    }

    static Set<Integer> readLibrary(byte[] xml) throws ParserConfigurationException, SAXException, IOException {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        if (document.getElementsByTagName("game_count").getLength() == 0) return null;
        var nodes = document.getElementsByTagName("appid");
        Set<Integer> ids = new TreeSet<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            String value = nodes.item(i).getTextContent();
            if (value.matches("[0-9]{1,9}")) {
                int id = Integer.parseInt(value);
                if (id > 0) ids.add(id);
            }
        }
        return ids;
    }

    private void logout(HttpExchange exchange) throws IOException {
        String id = cookieValue(exchange, SESSION_COOKIE);
        if (id != null) sessions.remove(id);
        cookie(exchange, SESSION_COOKIE, "", 0);
        NextplayServer.json(exchange, 200, "{\"steamId\":null}");
    }

    private Session session(HttpExchange exchange) {
        String id = cookieValue(exchange, SESSION_COOKIE);
        if (id == null) return null;
        if (cookieKey != null) return readSignedCookie(SESSION_COOKIE, id);
        Session session = sessions.get(id);
        if (session != null && !session.expires.isAfter(Instant.now())) {
            sessions.remove(id, session);
            return null;
        }
        return session;
    }

    private String signedCookie(String name, String value, Instant expires) {
        String payload = value + "." + expires.getEpochSecond();
        return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature(name, payload));
    }

    private Session readSignedCookie(String name, String value) {
        String[] parts = value.split("\\.", -1);
        String valuePattern = name.equals(SESSION_COOKIE) ? "[0-9]{17}" : "[A-Za-z0-9_-]{43}";
        if (parts.length != 3 || !parts[0].matches(valuePattern) || !parts[1].matches("[0-9]{1,12}")
            || !parts[2].matches("[A-Za-z0-9_-]{43}")) return null;
        if (!MessageDigest.isEqual(signature(name, parts[0] + "." + parts[1]),
            Base64.getUrlDecoder().decode(parts[2]))) return null;
        Instant expires = Instant.ofEpochSecond(Long.parseLong(parts[1]));
        return validStateExpiry(expires) ? new Session(parts[0], expires) : null;
    }

    private byte[] signature(String name, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(cookieKey);
            return mac.doFinal((origin + "\n" + name + "\n" + payload).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Unable to verify Steam cookie", error);
        }
    }

    private static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String returnTo(String state) {
        return origin + "/api/steam/callback?state=" + state;
    }

    private void cookie(HttpExchange exchange, String name, String value, long lifetime) {
        exchange.getResponseHeaders().add("Set-Cookie", name + "=" + value + "; Path=/; Max-Age=" + lifetime
            + "; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : ""));
    }

    private static String cookieValue(HttpExchange exchange, String name) {
        for (String line : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String pair : line.split(";")) if (pair.strip().startsWith(name + "=")) {
                String value = pair.strip().substring(name.length() + 1);
                if (value.matches("[A-Za-z0-9_.-]{1,110}")) return value;
            }
        }
        return null;
    }

    private static String encode(Map<String, String> parameters) {
        return parameters.entrySet().stream().map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)
            + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    private static Map<String, String> decode(String query) {
        if (query == null || query.length() > 10000) throw new IllegalArgumentException("Invalid Steam callback");
        Map<String, String> result = new LinkedHashMap<>();
        for (String field : query.split("&")) {
            String[] pair = field.split("=", 2);
            if (pair.length != 2 || result.putIfAbsent(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) != null) {
                throw new IllegalArgumentException("Invalid Steam callback fields");
            }
        }
        return result;
    }

    private static void redirect(HttpExchange exchange, String target) throws IOException {
        exchange.getResponseHeaders().set("Location", target);
        exchange.sendResponseHeaders(303, -1);
    }
}
