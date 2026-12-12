package nextplay;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class GoogleAccounts {
    private static final String STATE = "nextplay_google_state";
    private static final String SESSION = "nextplay_google";
    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final Duration SESSION_TTL = Duration.ofHours(12);
    private static final String AUTH = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final URI TOKEN = URI.create("https://oauth2.googleapis.com/token");
    private static final String JWT_PATTERN = "[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI origin;
    private final String clientId;
    private final String clientSecret;
    private final String callback;
    private final SecretKeySpec key;

    static GoogleAccounts configured(String publicUrl, String clientId, String clientSecret, String signingKey) {
        if (publicUrl == null || clientId == null || clientId.isBlank() || clientSecret == null
            || clientSecret.isBlank() || signingKey == null || !signingKey.matches("[0-9a-f]{64}")) return null;
        return new GoogleAccounts(URI.create(publicUrl), clientId.strip(), clientSecret.strip(), signingKey);
    }

    private GoogleAccounts(URI uri, String clientId, String clientSecret, String signingKey) {
        origin = URI.create(uri.getScheme() + "://" + uri.getAuthority());
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        callback = origin + "/api/google/callback";
        key = new SecretKeySpec(HexFormat.of().parseHex(signingKey), "HmacSHA256");
    }

    void handle(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        String path = exchange.getRequestURI().getPath();
        String method = path.equals("/api/google/logout") ? "POST" : "GET";
        if (!method.equals(exchange.getRequestMethod())) {
            NextplayServer.methodNotAllowed(exchange, method);
            return;
        }
        switch (path) {
            case "/api/google/login" -> login(exchange);
            case "/api/google/callback" -> callback(exchange);
            case "/api/google/session" -> {
                String subject = verifyCookie(SESSION, readCookie(exchange, SESSION), "[0-9a-f]{64}");
                NextplayServer.json(exchange, 200, "{\"subject\":" + (subject == null ? "null" : "\"" + subject + "\"") + "}");
            }
            case "/api/google/logout" -> {
                if (!origin.toString().equals(exchange.getRequestHeaders().getFirst("Origin"))) {
                    NextplayServer.json(exchange, 403, "{\"error\":\"invalid_origin\"}");
                    return;
                }
                setCookie(exchange, SESSION, "", Duration.ZERO);
                NextplayServer.json(exchange, 200, "{\"subject\":null}");
            }
            default -> NextplayServer.json(exchange, 404, "{\"error\":\"not_found\"}");
        }
    }

    private void login(HttpExchange exchange) throws IOException {
        if (!origin.getAuthority().equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Host"))) {
            SteamAccounts.redirect(exchange, origin + "/api/google/login");
            return;
        }
        String state = SteamAccounts.token();
        setCookie(exchange, STATE, signCookie(STATE, state, STATE_TTL), STATE_TTL);
        String challenge = base64(digest(verifier(state)));
        SteamAccounts.redirect(exchange, AUTH + "?" + SteamAccounts.encode(Map.of(
            "client_id", clientId, "redirect_uri", callback, "response_type", "code", "scope", "openid",
            "state", state, "nonce", nonce(state), "code_challenge", challenge, "code_challenge_method", "S256", "prompt", "select_account"
        )));
    }

    private void callback(HttpExchange exchange) throws IOException {
        String result = "state";
        try {
            Map<String, String> reply = SteamAccounts.decode(exchange.getRequestURI().getRawQuery());
            String state = verifyCookie(STATE, readCookie(exchange, STATE), "[A-Za-z0-9_-]{43}");
            if (state != null && state.equals(reply.get("state"))) {
                setCookie(exchange, STATE, "", Duration.ZERO);
                result = "rejected";
                if ("access_denied".equals(reply.get("error"))) result = "cancel";
                else if (reply.containsKey("code") && !reply.containsKey("error")) {
                    TokenResult token = exchangeCode(reply.get("code"), state);
                    result = token.status;
                    if (token.subject != null) {
                        setCookie(exchange, SESSION, signCookie(SESSION, token.subject, SESSION_TTL), SESSION_TTL);
                        result = "connected";
                    }
                }
            }
        } catch (IllegalArgumentException error) {
            result = "state";
        } catch (IOException error) {
            result = "unavailable";
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            result = "unavailable";
        }
        System.out.println("Google OAuth completed: " + result);
        SteamAccounts.redirect(exchange, "/?google=" + result + "#profile");
    }

    private record TokenResult(String subject, String status) {}

    private TokenResult exchangeCode(String code, String state) throws IOException, InterruptedException {
        String form = SteamAccounts.encode(Map.of("code", code, "client_id", clientId, "client_secret", clientSecret,
            "redirect_uri", callback, "grant_type", "authorization_code", "code_verifier", verifier(state)));
        HttpRequest tokenRequest = HttpRequest.newBuilder(TOKEN).timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        HttpResponse<String> reply = client.send(tokenRequest, HttpResponse.BodyHandlers.ofString());
        if (reply.body().length() > 32768 || reply.statusCode() >= 500) return new TokenResult(null, "unavailable");
        if (reply.statusCode() != 200) {
            String error = stringField(reply.body(), "error", "[a-z_]+", "");
            return new TokenResult(null, switch (error) {
                case "invalid_client", "unauthorized_client" -> "configuration";
                case "invalid_grant" -> "expired";
                default -> "rejected";
            });
        }
        // The ID token is received directly from Google's HTTPS token endpoint. The browser never supplies it.
        String token = stringField(reply.body(), "id_token", JWT_PATTERN, "");
        String subject = verifiedSubject(token, clientId, nonce(state), Instant.now());
        return new TokenResult(subject, subject == null ? "identity" : "connected");
    }

    static String verifiedSubject(String token, String audience, String nonce, Instant now) {
        if (!token.matches(JWT_PATTERN)) return null;
        try {
            String body = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
            String issuer = stringField(body, "iss", "(?:https://)?accounts\\.google\\.com", "");
            if (issuer.isEmpty() || !audience.equals(stringField(body, "aud", "[A-Za-z0-9._-]+", ""))
                || !nonce.equals(stringField(body, "nonce", "[A-Za-z0-9_-]+", ""))) return null;
            String party = stringField(body, "azp", "[A-Za-z0-9._-]+", audience);
            String expiry = field(body, "exp", "([0-9]{1,12})", "0");
            if (!audience.equals(party) || Long.parseLong(expiry) <= now.getEpochSecond()) return null;
            String subject = stringField(body, "sub", "[A-Za-z0-9._:-]{1,255}", "");
            return subject.isEmpty() ? null : HexFormat.of().formatHex(digest(audience + "\n" + subject));
        } catch (IllegalArgumentException error) { return null; }
    }

    private static String stringField(String body, String key, String allowed, String fallback) {
        return field(body, key, "\"(" + allowed + ")\"", fallback);
    }

    private static String field(String body, String key, String valuePattern, String fallback) {
        var matcher = Pattern.compile("[,{]\\s*\"" + key + "\"\\s*:\\s*" + valuePattern + "(?=\\s*[,}])").matcher(body);
        if (!matcher.find()) return fallback;
        String value = matcher.group(1);
        return matcher.find() ? fallback : value;
    }

    private String verifier(String state) { return base64(signature("google_pkce", state)); }
    private String nonce(String state) { return base64(signature("google_nonce", state)); }

    private String signCookie(String name, String value, Duration duration) {
        String payload = value + "." + Instant.now().plus(duration).getEpochSecond();
        return payload + "." + base64(signature(name, payload));
    }

    private String verifyCookie(String name, String cookie, String pattern) {
        String[] parts = cookie.split("\\.", -1);
        if (parts.length != 3 || !parts[0].matches(pattern) || !parts[1].matches("[0-9]{1,12}")
            || !parts[2].matches("[A-Za-z0-9_-]{43}")) return null;
        byte[] expected = signature(name, parts[0] + "." + parts[1]);
        if (Long.parseLong(parts[1]) <= Instant.now().getEpochSecond() ||
            !MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(parts[2]))) return null;
        return parts[0];
    }

    private byte[] signature(String purpose, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal((origin + "\n" + purpose + "\n" + payload).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) { throw new IllegalStateException("Google cookie signing unavailable", error); }
    }

    private static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (GeneralSecurityException error) { throw new IllegalStateException("SHA-256 unavailable", error); }
    }

    private static String base64(byte[] value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }

    private void setCookie(HttpExchange exchange, String name, String value, Duration duration) {
        exchange.getResponseHeaders().add("Set-Cookie", name + "=" + value + "; Path=/; Max-Age=" + duration.toSeconds()
            + "; HttpOnly; SameSite=Lax" + ("https".equals(origin.getScheme()) ? "; Secure" : ""));
    }

    private static String readCookie(HttpExchange exchange, String name) {
        for (String line : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String pair : line.split(";")) {
                String trimmed = pair.strip();
                if (trimmed.startsWith(name + "=")) return trimmed.substring(name.length() + 1);
            }
        }
        return "";
    }
}
