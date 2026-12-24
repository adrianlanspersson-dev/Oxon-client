package se.auktion;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads Twitch and YouTube live chat and collects everyone who types the code word and their IGN. */
class Giveaway {
    static final Pattern TWITCH = Pattern.compile("^:(\\w+)!\\S+ PRIVMSG #\\S+ :(.*)$");

    final Properties settings = new Properties();
    final Map<String, String> entries = new ConcurrentHashMap<>();
    private final Path file;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private volatile int session;
    private volatile SSLSocket twitchSocket;
    volatile boolean open;
    volatile String twitchStatus = "off", youtubeStatus = "off";

    Giveaway(Path file) {
        this.file = file;
        try (Reader in = Files.newBufferedReader(file)) {
            settings.load(in);
        } catch (IOException e) {
            // No saved settings yet
        }
    }

    String get(String key) {
        return settings.getProperty(key, "");
    }

    void set(String key, String value) {
        settings.setProperty(key, value.trim());
        try (Writer out = Files.newBufferedWriter(file)) {
            settings.store(out, "Oxon giveaway");
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    void start() {
        stop();
        if (get("word").isEmpty()) return;
        entries.clear();
        open = true;
        int id = session;
        String channel = get("twitch").toLowerCase().replace("#", "");
        if (!channel.isEmpty()) run(() -> twitch(channel, id));
        if (!get("video").isEmpty() && !get("apikey").isEmpty()) run(() -> youtube(id));
    }

    void stop() {
        open = false;
        session++;
        twitchStatus = youtubeStatus = "off";
        try {
            if (twitchSocket != null) twitchSocket.close();
        } catch (IOException e) {
            // Already closed
        }
    }

    int winners() {
        try {
            return Math.max(1, Math.min(10, Integer.parseInt(get("winners"))));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    static final String[] GAMES = {"Ice Boat", "Anvil Drop", "Lava Rising"};

    int game() {
        try {
            return Math.floorMod(Integer.parseInt(get("game")), GAMES.length);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Stops new entries and draws the finishing order. The winners are removed before the next race. */
    List<String> race() {
        stop();
        List<String> ranking = new ArrayList<>(entries.values());
        Collections.shuffle(ranking);
        List<String> won = ranking.subList(0, Math.min(winners(), ranking.size()));
        entries.values().removeIf(won::contains);
        return ranking;
    }

    private static void run(Runnable task) {
        Thread thread = new Thread(task, "oxon-giveaway");
        thread.setDaemon(true);
        thread.start();
    }

    private synchronized void message(int id, String user, String text) {
        if (id != session || !open) return;
        // Expected: "<code word> <Minecraft name>"
        String[] parts = text.trim().split("\\s+");
        if (parts.length != 2 || !parts[0].equalsIgnoreCase(get("word"))) return;
        String ign = parts[1];
        if (!ign.matches("[A-Za-z0-9_]{3,16}")) return;
        // The same Minecraft name can only be in once
        if (entries.values().stream().noneMatch(ign::equalsIgnoreCase)) entries.put(user, ign);
    }

    private void twitch(String channel, int id) {
        twitchStatus = "connecting";
        try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket("irc.chat.twitch.tv", 6697)) {
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            if (id != session) return;
            twitchSocket = socket;
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            var out = socket.getOutputStream();
            // Anonymous read-only login, no password needed
            out.write(("NICK justinfan48213\r\nJOIN #" + channel + "\r\n").getBytes(StandardCharsets.UTF_8));
            String line;
            while (id == session && (line = in.readLine()) != null) {
                if (line.startsWith("PING")) {
                    out.write(("PONG" + line.substring(4) + "\r\n").getBytes(StandardCharsets.UTF_8));
                } else if (line.contains(" 366 ")) {
                    twitchStatus = "connected";
                }
                Matcher m = TWITCH.matcher(line);
                if (m.matches()) message(id, "twitch:" + m.group(1), m.group(2));
            }
            if (id == session) twitchStatus = "disconnected";
        } catch (IOException e) {
            if (id == session) twitchStatus = "error";
        }
    }

    private JsonObject api(String path) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("https://www.googleapis.com/youtube/v3/" + path))
                .timeout(Duration.ofSeconds(15))
                .header("X-goog-api-key", get("apikey"))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("error " + response.statusCode());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private void youtube(int id) {
        youtubeStatus = "connecting";
        try {
            var videos = api("videos?part=liveStreamingDetails&id=" + encode(get("video"))).getAsJsonArray("items");
            String chat = videos.get(0).getAsJsonObject().getAsJsonObject("liveStreamingDetails")
                    .get("activeLiveChatId").getAsString();
            String page = "";
            while (id == session) {
                JsonObject data = api("liveChat/messages?part=snippet,authorDetails&liveChatId=" + encode(chat)
                        + (page.isEmpty() ? "" : "&pageToken=" + encode(page)));
                // The first page is old chat from before the giveaway started
                if (!page.isEmpty()) {
                    for (JsonElement element : data.getAsJsonArray("items")) {
                        JsonObject item = element.getAsJsonObject();
                        JsonObject snippet = item.getAsJsonObject("snippet");
                        if (!snippet.has("displayMessage")) continue;
                        JsonObject author = item.getAsJsonObject("authorDetails");
                        message(id, "youtube:" + author.get("channelId").getAsString(),
                                snippet.get("displayMessage").getAsString());
                    }
                }
                page = data.get("nextPageToken").getAsString();
                if (id == session) youtubeStatus = "connected";
                Thread.sleep(Math.max(5000, data.get("pollingIntervalMillis").getAsLong()));
            }
        } catch (IOException | RuntimeException e) {
            if (id == session) youtubeStatus = "error, check video ID and API key";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
