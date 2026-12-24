package se.auktion;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Shows the current Spotify song and controls playback. Login uses PKCE, so no client secret is needed. */
class Spotify {
    static final String REDIRECT = "http://127.0.0.1:8765/callback";

    private final Properties settings = new Properties();
    private final Path file;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    // All network calls run here, never on the game thread
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "oxon-spotify");
        thread.setDaemon(true);
        return thread;
    });
    private String accessToken = "";
    private long expiresAt;
    private volatile ServerSocket loginServer;
    volatile String song = "", status = "Not connected";
    volatile boolean playing;

    Spotify(Path file) {
        this.file = file;
        try (Reader in = Files.newBufferedReader(file)) {
            settings.load(in);
            if (!get("refresh").isEmpty()) status = "Connected";
        } catch (IOException e) {
            // No saved settings yet
        }
        worker.scheduleWithFixedDelay(this::poll, 2, 5, TimeUnit.SECONDS);
    }

    synchronized String get(String key) {
        return settings.getProperty(key, "");
    }

    synchronized void set(String key, String value) {
        settings.setProperty(key, value.trim());
        try (Writer out = Files.newBufferedWriter(file)) {
            settings.store(out, "Oxon Spotify");
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /** Waits for Spotify's answer in the background and returns the login page to open. */
    URI login() {
        String verifier = random();
        String state = random();
        try {
            if (loginServer != null) loginServer.close();
            ServerSocket server = new ServerSocket(8765, 1, InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(120000);
            loginServer = server;
            Thread thread = new Thread(() -> waitForLogin(server, verifier, state), "oxon-spotify-login");
            thread.setDaemon(true);
            thread.start();

            byte[] hash = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            status = "Log in using your browser";
            return URI.create("https://accounts.spotify.com/authorize?response_type=code"
                    + "&client_id=" + encode(get("client"))
                    + "&redirect_uri=" + encode(REDIRECT)
                    + "&scope=" + encode("user-read-currently-playing user-modify-playback-state")
                    + "&state=" + state
                    + "&code_challenge_method=S256&code_challenge=" + base64(hash));
        } catch (IOException | NoSuchAlgorithmException e) {
            status = "Could not start login";
            return null;
        }
    }

    private void waitForLogin(ServerSocket server, String verifier, String state) {
        try (server; Socket socket = server.accept()) {
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String request = String.valueOf(in.readLine()); // GET /callback?code=...&state=... HTTP/1.1
            String code = param(request, "code");
            boolean ok = !code.isEmpty() && state.equals(param(request, "state"));
            String page = ok ? "Done, go back to Minecraft." : "Login failed.";
            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\n" + page)
                    .getBytes(StandardCharsets.UTF_8));
            if (ok) {
                worker.execute(() -> token("grant_type=authorization_code&code=" + encode(code)
                        + "&redirect_uri=" + encode(REDIRECT) + "&code_verifier=" + verifier));
            } else {
                status = "Login failed";
            }
        } catch (IOException e) {
            status = "Login timed out";
        }
    }

    private static String param(String request, String name) {
        for (String part : request.split("[?& ]")) {
            if (part.startsWith(name + "=")) return part.substring(name.length() + 1);
        }
        return "";
    }

    private void token(String form) {
        try {
            var request = HttpRequest.newBuilder(URI.create("https://accounts.spotify.com/api/token"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form + "&client_id=" + encode(get("client"))))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                status = "Login error " + response.statusCode();
                return;
            }
            JsonObject data = JsonParser.parseString(response.body()).getAsJsonObject();
            accessToken = data.get("access_token").getAsString();
            expiresAt = System.currentTimeMillis() + (data.get("expires_in").getAsLong() - 60) * 1000;
            if (data.has("refresh_token")) set("refresh", data.get("refresh_token").getAsString());
            status = "Connected";
        } catch (IOException | RuntimeException e) {
            status = "Login error";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private HttpResponse<String> call(String method, String path) throws IOException, InterruptedException {
        if (System.currentTimeMillis() >= expiresAt) {
            token("grant_type=refresh_token&refresh_token=" + encode(get("refresh")));
        }
        var request = HttpRequest.newBuilder(URI.create("https://api.spotify.com/v1/me/player" + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + accessToken)
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void poll() {
        if (get("refresh").isEmpty()) return;
        try {
            var response = call("GET", "/currently-playing");
            if (response.statusCode() == 204) {
                song = "";
                playing = false;
                status = "Connected, nothing is playing";
                return;
            }
            if (response.statusCode() != 200) {
                song = "";
                status = "Spotify error " + response.statusCode();
                return;
            }
            JsonObject data = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject item = data.getAsJsonObject("item");
            List<String> artists = new ArrayList<>();
            if (item.has("artists")) {
                for (JsonElement artist : item.getAsJsonArray("artists")) {
                    artists.add(artist.getAsJsonObject().get("name").getAsString());
                }
            }
            playing = data.get("is_playing").getAsBoolean();
            song = item.get("name").getAsString() + (artists.isEmpty() ? "" : " - " + String.join(", ", artists));
            status = "Connected";
        } catch (IOException | RuntimeException e) {
            song = ""; // ads and podcasts have no song to show
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void control(String method, String path) {
        worker.execute(() -> {
            try {
                int code = call(method, path).statusCode();
                if (code >= 300) status = "Spotify error " + code + " (Premium needed, app must be playing)";
            } catch (IOException | RuntimeException e) {
                status = "Could not reach Spotify";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        worker.schedule(this::poll, 1, TimeUnit.SECONDS);
    }

    void next() {
        control("POST", "/next");
    }

    void previous() {
        control("POST", "/previous");
    }

    void playPause() {
        control("PUT", playing ? "/pause" : "/play");
    }

    private static String random() {
        byte[] bytes = new byte[48];
        new SecureRandom().nextBytes(bytes);
        return base64(bytes);
    }

    private static String base64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
