package se.auktion;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.util.Random;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.core.component.DataComponents;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.input.MouseButtonEvent;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collections;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpResponse;
import java.net.http.HttpRequest;
import java.net.http.HttpClient;
import java.net.URLEncoder;
import java.net.URI;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLParameters;
import com.google.gson.JsonParser;
import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.text.Normalizer;
import java.util.Properties;
import java.io.Writer;
import java.io.Reader;
import net.minecraft.client.gui.Font;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class AuktionMod implements ClientModInitializer {

    final Path file = FabricLoader.getInstance().getConfigDir().resolve("auktion.txt");
    final Giveaway giveaway = new Giveaway(FabricLoader.getInstance().getConfigDir().resolve("oxon-giveaway.properties"));
    final Effects effects = new Effects(FabricLoader.getInstance().getConfigDir().resolve("oxon-effects.properties"));
    final Hud hud = new Hud(FabricLoader.getInstance().getConfigDir().resolve("oxon-hud.properties"));
    double earned, spent, highest;
    String leader, result = "";
    double minBid;
    // For finding the server's wording if a payment is not counted
    String day = "";                 // the date today's numbers belong to
    double dayEarned, daySpent;      // what the totals were when that day began
    final java.util.Set<String> missed = new java.util.HashSet<>();
    Money.Payment last;
    double lastTax;
    // Set by /sell. Lines that are only money count as sales while this lasts.
    long sellUntil;
    double lastSale;
    long lastSaleTime;
    boolean lastSaleOverlay;
    boolean lastOverlay;
    long lastTime;
    Item selected = Items.DIAMOND;
    // Per player this session: [0] = received, [1] = sent
    final Map<String, double[]> players = new LinkedHashMap<>();
    int historyPage;
    double limit = 1e6; // 0 = off
    String warnCommand, warnName; // a large /pay waiting for yes or no
    double warnAmount;
    boolean approved;
    int seconds = 60; // auction length, 10 to 180
    long endsAt;
    boolean running, openMenu;
    private boolean openMove;
    int tab;

    @Override
    public void onInitializeClient() {
        load();

        // C opens the menu. It can be changed under Options > Controls.
        KeyMapping menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.auktion.menu", InputConstants.Type.KEYSYM, InputConstants.KEY_C, KeyMapping.Category.MISC));
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) ->
            dispatcher.register(ClientCommands.literal("oxon")
                .then(ClientCommands.literal("menu").executes(c -> {
                    openMenu = true;
                    return 1;
                }))
                .then(ClientCommands.literal("hud").executes(c -> {
                    openMove = true;
                    return 1;
                }))));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (menuKey.consumeClick()) openMenu = true;
            if (openMenu) {
                openMenu = false;
                client.gui.setScreen(new Menu());
            }
            if (openMove) {
                openMove = false;
                client.gui.setScreen(new MoveScreen(hud, money(todayProfit())));
            }
            if (warnCommand != null && client.player != null) {
                String command = warnCommand;
                warnCommand = null;
                client.gui.setScreen(new PayWarning(warnName, warnAmount, limit, () -> {
                    if (client.player != null) {
                        approved = true;
                        client.player.connection.sendCommand(command);
                        approved = false;
                    }
                }));
            }
            Sfx.tick();
            if (giveaway.tick()) Sfx.chord(3);
            todayProfit();
            if (running && System.currentTimeMillis() >= endsAt) finish();
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            // Also reads the action bar. Players cannot write there.
            String text = Money.clean(message.getString());
            todayProfit(); // start a new day before anything is counted
            Money.Payment payment = Money.read(text);
            if (payment == null) {
                double sold = Money.sale(text);
                long time = System.currentTimeMillis();
                if (sold > 0 && time < sellUntil) {
                    // The same sale in both chat and action bar only counts once
                    if (sold == lastSale && overlay != lastSaleOverlay && time - lastSaleTime < 1000) return;
                    lastSale = sold;
                    lastSaleOverlay = overlay;
                    lastSaleTime = time;
                    sellUntil = time + 300_000; // stays on for the next sale
                    earned += sold;
                    int tier = effects.tier(sold);
                    if (effects.is("on") && tier >= 0) effects.start(tier, sold, "+$" + format(sold) + " sold");
                    save();
                    return;
                }
                missedMoney(text);
                return;
            }
            // The same payment in both chat and action bar only counts once
            long now = System.currentTimeMillis();
            if (last != null && overlay != lastOverlay && now - lastTime < 1000 && payment.received() == last.received()
                    && payment.name().equals(last.name()) && payment.amount() == last.amount()) {
                // Only the chat line shows the tax, so add it if the other one came first
                if (payment.tax() > lastTax) {
                    spent += payment.tax() - lastTax;
                    lastTax = payment.tax();
                    save();
                }
                return;
            }
            last = payment;
            lastTax = payment.tax();
            lastOverlay = overlay;
            lastTime = now;
            String name = payment.name();
            double amount = payment.amount();
            if (payment.received()) {
                earned += amount;
                int tier = effects.tier(amount);
                if (effects.is("on") && tier >= 0) {
                    effects.start(tier, amount, "+$" + format(amount) + (name.isEmpty() ? "" : " from " + name));
                }
                if (!name.isEmpty()) players.computeIfAbsent(name, n -> new double[2])[0] += amount;
                save();
                if (!name.isEmpty() && running && System.currentTimeMillis() < endsAt) {
                    // Every payment is its own bid, they don't add up. On a tie the latest wins.
                    if (amount >= highest && amount >= minBid) {
                        highest = amount;
                        leader = name;
                    }
                }
            } else {
                spent += amount + payment.tax();
                if (!name.isEmpty()) players.computeIfAbsent(name, n -> new double[2])[1] += amount + payment.tax();
                save();
            }
        });

        // Large /pay opens a yes/no warning. The command is only typed once.
        ClientSendMessageEvents.ALLOW_COMMAND.register(command -> {
            if (approved) return true;
            String[] parts = command.trim().split("\\s+");
            // Five minutes, so there is time to fill the sell menu
            if (parts[0].equalsIgnoreCase("sell") || parts[0].equalsIgnoreCase("order")
                    || parts[0].equalsIgnoreCase("orders")) sellUntil = System.currentTimeMillis() + 300_000;
            if (limit == 0 || parts.length != 3 || !parts[0].equalsIgnoreCase("pay")) return true;
            double amount;
            try {
                amount = number(parts[2]);
            } catch (RuntimeException e) {
                return true;
            }
            if (amount < limit) return true;
            warnCommand = command;
            warnName = parts[1];
            warnAmount = amount;
            return false;
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("auktion", "hud"), (graphics, delta) -> {
            if (Minecraft.getInstance().gui.screen() instanceof MoveScreen) return;
            effects.draw(graphics, hud.positions[Hud.BIG]);
            var font = Minecraft.getInstance().font;
            if (effects.is("todaybox")) {
                double today = hud.roll(todayProfit());
                int color = today < 0 ? 0xFFFF7078 : 0xFF6EF09A;
                hud.draw(graphics, font, Hud.MONEY, Items.EMERALD, "TODAY'S PROFIT", money(today), color, -1, false);
                double change = hud.change();
                if (change != 0) { // the newest gain or loss floats up or down from the box
                    String text = money(change);
                    int w = Hud.width(font, "TODAY'S PROFIT", money(today));
                    int x = hud.x(graphics, Hud.MONEY, w), y = hud.y(graphics, Hud.MONEY);
                    int move = (int) (hud.sinceChange() / 120);
                    int at = y < 40 ? y + Hud.HEIGHT + 3 + move : y - 11 - move;
                    graphics.text(font, text, x + w - font.width(text) - 4, at, change < 0 ? 0xFFFF7078 : 0xFF6EF09A);
                }
            }
            if (running) {
                int left = (int) secondsLeft();
                String title = left + "s  " + (leader == null ? "Waiting for bids" : leader);
                hud.draw(graphics, font, Hud.AUCTION, selected, title, leader == null ? "No bids" : "$" + format(highest),
                        0xFFFFD700, left / (double) Math.max(1, seconds), left <= 10);
            }
        });
    }

    /** A loud warning before a large /pay. Escape or No means nothing is sent. */
    static class PayWarning extends Screen {
        private final String name;
        private final double amount, limit;
        private final Runnable pay;
        private final long opened = System.currentTimeMillis();
        private ItemStack head;
        private Button yes;
        private long lastAlarm;
        private int alarms;

        PayWarning(String name, double amount, double limit, Runnable pay) {
            super(Component.literal("Large payment"));
            this.name = name;
            this.amount = amount;
            this.limit = limit;
            this.pay = pay;
        }

        @Override
        protected void init() {
            head = RaceScreen.head(name);
            addRenderableWidget(Button.builder(Component.literal("NO, keep my money"), b -> onClose())
                    .bounds(width / 2 - 154, height - 38, 150, 20).build());
            yes = addRenderableWidget(Button.builder(Component.literal("Yes, pay"), b -> {
                if (System.currentTimeMillis() - opened < 1500) return;
                onClose();
                pay.run();
            }).bounds(width / 2 + 4, height - 38, 150, 20).build());
            yes.active = System.currentTimeMillis() - opened >= 1500;
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        private void huge(GuiGraphicsExtractor graphics, String text, int x, int y, float scale, int color) {
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, y);
            graphics.pose().scale(scale, scale);
            graphics.centeredText(font, text, 0, -4, color);
            graphics.pose().popMatrix();
        }

        private void sign(GuiGraphicsExtractor graphics, int x, int y, boolean bright) {
            for (int row = 0; row < 30; row++) {
                int half = 2 + row * 17 / 30;
                graphics.fill(x - half, y + row, x + half, y + row + 1, bright ? 0xFFFFE030 : 0xFFD0A000);
            }
            graphics.fill(x - 2, y + 10, x + 2, y + 21, 0xFF1A1000);
            graphics.fill(x - 2, y + 24, x + 2, y + 28, 0xFF1A1000);
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            long time = System.currentTimeMillis() - opened;
            boolean flash = time / 250 % 2 == 0;
            boolean extreme = amount >= limit * 10;
            graphics.fillGradient(0, 0, width, height, 0xF0200004, flash ? 0xF0700812 : 0xF0480610);
            // Falling money behind everything
            for (int i = 0; i < (extreme ? 70 : 35); i++) {
                int x = Math.floorMod(i * 167 + 13, width);
                int y = Math.floorMod((int) (time / (6 + i % 4 * 2)) + i * 53, height);
                graphics.text(font, "$", x, y, i % 3 == 0 ? 0x90FFD700 : 0x9055FF55);
            }
            // Moving hazard tape at the top and bottom
            int move = (int) (time / 30 % 24);
            for (int y : new int[]{0, height - 10}) {
                graphics.fill(0, y, width, y + 10, 0xFF111111);
                for (int x = -24 + move; x < width; x += 24) {
                    for (int row = 0; row < 10; row++) graphics.fill(x + row, y + row, x + row + 12, y + row + 1, 0xFFFFD000);
                }
            }
            int mid = width / 2;
            int shake = time < 600 ? (int) (Math.sin(time / 18.0) * 6 * (600 - time) / 600) : 0;
            int title = 30 + Math.max(0, (int) (200 - time) / 4);
            huge(graphics, extreme ? "HUGE PAYMENT!!" : "WARNING!", mid + shake, title, 3f, flash ? 0xFFFF3333 : 0xFFFFFFFF);
            int wide = (int) (font.width(extreme ? "HUGE PAYMENT!!" : "WARNING!") * 3 / 2) + 30;
            if (mid - wide > 20) {
                sign(graphics, mid - wide, title - 17, flash);
                sign(graphics, mid + wide, title - 17, flash);
            }
            graphics.centeredText(font, "You are about to pay", mid, 50, 0xFFFFCCCC);
            double counted = amount * Math.min(1, time / 800.0);
            float pulse = (float) (3 + Math.sin(time / 120.0) * 0.15);
            huge(graphics, "$" + format(time < 800 ? Math.floor(counted) : amount), mid + shake, 72, pulse, 0xFF66FF66);
            graphics.pose().pushMatrix();
            graphics.pose().translate(mid - 16, 90);
            graphics.pose().scale(2f, 2f);
            graphics.item(head, 0, 0);
            graphics.pose().popMatrix();
            huge(graphics, "to " + name, mid, 132, 1.5f, 0xFFFFFFFF);
            if (height > 200) graphics.centeredText(font, "Check the name. Money cannot be taken back.", mid, height - 52, 0xFFFFE066);
            int left = (int) Math.ceil((1500 - time) / 1000.0);
            yes.active = time >= 1500;
            yes.setMessage(Component.literal(yes.active ? "Yes, pay" : "Wait " + left + "..."));
            super.extractRenderState(graphics, mouseX, mouseY, delta);

            if (alarms < 6 && time - lastAlarm > 330) { // short siren
                lastAlarm = time;
                var player = Minecraft.getInstance().player;
                if (player != null) {
                    float pitch = alarms % 2 == 0 ? 0.7f : 1.4f;
                    player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.9f, pitch);
                    player.playSound(SoundEvents.AMETHYST_BLOCK_CHIME, 1f, pitch);
                    if (alarms == 0) player.playSound(SoundEvents.ANVIL_LAND, 0.4f, 0.5f);
                }
                alarms++;
            }
        }
    }

    /** Little tunes built from game sounds. Notes wait here until it is their turn. */
    static class Sfx {
        private record Note(long at, SoundEvent event, float volume, float pitch) {}

        private static final List<Note> notes = new ArrayList<>();

        static void play(int delay, SoundEvent event, float volume, float pitch) {
            if (notes.size() < 200) notes.add(new Note(System.currentTimeMillis() + delay, event, volume, pitch));
        }

        /** Pitch for a number of half tones above (or below) the normal one. */
        private static float tone(int half) {
            return (float) Math.max(0.5, Math.min(2, Math.pow(2, half / 12.0)));
        }

        static void tick() {
            var player = Minecraft.getInstance().player;
            long now = System.currentTimeMillis();
            for (var it = notes.iterator(); it.hasNext(); ) {
                Note note = it.next();
                if (note.at() > now) continue;
                if (player != null) player.playSound(note.event(), note.volume(), note.pitch());
                it.remove();
            }
        }

        static void chord(int base) {
            for (int half : new int[]{base - 5, base - 1, base + 2}) {
                play(0, SoundEvents.AMETHYST_BLOCK_CHIME, 1f, tone(half));
                play(0, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.4f, tone(half));
            }
        }

        /** Da-da-da-DAAA */
        static void fanfare(int delay) {
            int[] when = {0, 130, 260, 420, 620, 760};
            int[] half = {-5, -1, 2, 7, 2, 7};
            for (int i = 0; i < when.length; i++) {
                play(delay + when[i], SoundEvents.EXPERIENCE_ORB_PICKUP, 0.8f, tone(half[i]));
                play(delay + when[i], SoundEvents.AMETHYST_BLOCK_CHIME, 1f, tone(half[i]));
            }
            play(delay + 760, SoundEvents.PLAYER_LEVELUP, 0.7f, 1f);
        }

        /** A shower of coins. */
        static void sparkle(int delay, int count) {
            int[] scale = {-5, -3, -1, 2, 4, 7, 9, 11};
            for (int i = 0; i < count; i++) {
                play(delay + i * 70, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.35f,
                        tone(scale[(int) (Math.random() * scale.length)]));
            }
        }

        static void knockout() {
            play(90, SoundEvents.AMETHYST_BLOCK_CHIME, 0.8f, tone(-2));
            play(210, SoundEvents.AMETHYST_BLOCK_CHIME, 0.8f, tone(-9));
        }
    }

    /** Money gained minus money lost since midnight. */
    double todayProfit() {
        String today = java.time.LocalDate.now().toString();
        if (!today.equals(day)) {
            day = today;
            dayEarned = earned;
            daySpent = spent;
            save();
        }
        return (earned - dayEarned) - (spent - daySpent);
    }

    static String money(double value) {
        return (value < 0 ? "-$" : "+$") + format(Math.abs(value));
    }

    String todayText() {
        return money(todayProfit());
    }

    /** Writes money messages the mod did not understand to a file, so they can be added later. */
    void missedMoney(String text) {
        // Lines with a colon are player chat, those are never money for you
        if (!text.contains("$") || text.contains(":") || text.startsWith("[Oxon]") || missed.size() >= 100) return;
        if (!missed.add(text.replaceAll("\\d", "#"))) return; // one example of each kind
        try {
            Files.writeString(file.resolveSibling("oxon-missed.txt"), text + "\n",
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    static void card(GuiGraphicsExtractor graphics, int x, int y, int w, int h, int accent) {
        graphics.fill(x, y, x + w, y + h, 0xC0181826);
        graphics.fill(x, y, x + w, y + 2, accent);
        frame(graphics, x, y, w, h, 0x30FFFFFF);
    }

    static void frame(GuiGraphicsExtractor graphics, int x, int y, int w, int h, int color) {
        graphics.fill(x, y, x + w, y + 1, color);
        graphics.fill(x, y + h - 1, x + w, y + h, color);
        graphics.fill(x, y + 1, x + 1, y + h - 1, color);
        graphics.fill(x + w - 1, y + 1, x + w, y + h - 1, color);
    }

    long secondsLeft() {
        return Math.max(0, (endsAt - System.currentTimeMillis() + 999) / 1000);
    }

    String itemName() {
        return new ItemStack(selected).getHoverName().getString();
    }

    void start() {
        leader = null;
        highest = 0;
        result = "";
        endsAt = System.currentTimeMillis() + seconds * 1000L;
        running = true;
    }

    void finish() {
        running = false;
        result = leader == null ? "No bids on " + itemName()
                : leader + " won " + itemName() + " for $" + format(highest);
        tell(result);
    }

    static void tell(String text) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.sendSystemMessage(Component.literal("[Oxon] " + text));
    }

    static Component timeText(int s) {
        return Component.literal("Time: " + s / 60 + ":" + (s % 60 < 10 ? "0" : "") + s % 60);
    }

    // 0 = off, then 1M up to 100B
    static final double[] STEPS = steps();

    static double[] steps() {
        double[] steps = new double[27];
        int i = 1;
        for (double decade = 1e6; decade < 1e11; decade *= 10) {
            for (double part : new double[]{1, 2, 3, 5, 7.5}) steps[i++] = decade * part;
        }
        steps[i] = 1e11;
        return steps;
    }

    static Component amountText(int tier, double amount) {
        String[] names = {"BIG", "MEGA", "LEGENDARY"};
        String value = amount <= 0 ? "OFF"
                : amount >= 1e9 ? "$" + trim(amount / 1e9) + "B" : "$" + trim(amount / 1e6) + "M";
        return Component.literal(names[tier] + " from: " + value);
    }

    static String trim(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    /** The step closest to a saved amount, as a slider position. */
    static double position(double amount) {
        int best = 0;
        for (int i = 1; i < STEPS.length; i++) {
            if (Math.abs(STEPS[i] - amount) < Math.abs(STEPS[best] - amount)) best = i;
        }
        return best / (double) (STEPS.length - 1);
    }

    class AmountBar extends AbstractSliderButton {
        final int tier;

        double at() {
            return value;
        }

        AmountBar(int tier, int x, int y, int w) {
            super(x, y, w, 20, amountText(tier, effects.minimum(tier)), position(effects.minimum(tier)));
            this.tier = tier;
        }

        @Override
        protected void updateMessage() {
            setMessage(amountText(tier, effects.minimum(tier)));
        }

        @Override
        protected void applyValue() {
            effects.minimum(tier, STEPS[(int) Math.round(value * (STEPS.length - 1))]);
        }
    }

    class TimeBar extends AbstractSliderButton {
        double at() {
            return value;
        }

        TimeBar(int x, int y, int w) {
            super(x, y, w, 20, timeText(seconds), (seconds - 10) / 170.0);
        }

        @Override
        protected void updateMessage() {
            setMessage(timeText(seconds));
        }

        @Override
        protected void applyValue() {
            // Steps of 5 seconds from 0:10 to 3:00
            seconds = 10 + (int) Math.round(value * 34) * 5;
        }
    }

    static double number(String s) {
        s = s.replace(",", "").toLowerCase();
        double f = s.endsWith("k") ? 1e3 : s.endsWith("m") ? 1e6 : s.endsWith("b") ? 1e9 : 1;
        return Double.parseDouble(f == 1 ? s : s.substring(0, s.length() - 1)) * f;
    }

    static String format(double d) {
        return String.format("%,.0f", d);
    }

    void load() {
        try {
            String[] lines = Files.readString(file).split("\n");
            earned = Double.parseDouble(lines[0]);
            spent = Double.parseDouble(lines[1]);
            limit = Double.parseDouble(lines[2]);
            day = lines[3].trim();
            dayEarned = Double.parseDouble(lines[4]);
            daySpent = Double.parseDouble(lines[5]);
        } catch (IOException | RuntimeException e) {
            // No saved file yet
        }
    }

    void save() {
        try {
            Files.writeString(file, earned + "\n" + spent + "\n" + limit + "\n" + day + "\n" + dayEarned + "\n" + daySpent);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    class Menu extends Screen {
        final List<Item> found = new ArrayList<>();
        final List<Button> slots = new ArrayList<>();
        final List<Button> tabs = new ArrayList<>();
        final Map<String, ItemStack> faces = new LinkedHashMap<>();
        final long opened = System.currentTimeMillis();
        int page;
        boolean wasRunning, sureReset;
        private boolean wasOpen = giveaway.open;
        ItemStack me;
        String myName = "Player";
        boolean sidebar;          // wide screens get the tabs on the left
        int cx, top, bottom;      // middle of the content, top and bottom of the window

        private static final String[] TABS = {"Money", "Auction", "History", "Giveaway"};
        private static final String[] SUBTITLES = {"Money effects and warnings", "Run an item auction",
                "Who paid you and who you paid", "Live chat giveaways"};
        private static final int[] ACCENT = {0xFF4ADE80, 0xFFFFC83D, 0xFF5BB8FF, 0xFFC084FC};

        Menu() {
            super(Component.literal("Oxon Client"));
        }

        Button add(String text, int x, int y, int w, Runnable action) {
            return addRenderableWidget(Button.builder(Component.literal(text), b -> action.run())
                    .bounds(x, y, w, 20).build());
        }

        private static ItemStack icon(int which) {
            return new ItemStack(which == 0 ? Items.EMERALD : which == 1 ? Items.GOLD_INGOT
                    : which == 2 ? Items.BOOK : Items.FIREWORK_ROCKET);
        }

        @Override
        protected void init() {
            slots.clear();
            tabs.clear();
            wasRunning = running;
            sidebar = width >= 424;
            cx = sidebar ? width / 2 + 50 : width / 2;
            int size = Math.min(height, 276);
            top = (height - size) / 2;
            bottom = top + size;
            int x = cx - 150;
            for (int i = 0; i < TABS.length; i++) {
                int t = i;
                Button button = addRenderableWidget(Button.builder(Component.literal(TABS[i]), b -> { tab = t; rebuildWidgets(); })
                        .bounds(sidebar ? cx - 254 : x + i * 75, sidebar ? top + 42 + i * 30 : top + 6,
                                sidebar ? 92 : 74, sidebar ? 26 : 22).build());
                button.active = tab != t;
                tabs.add(button);
            }
            add("Close", x, bottom - 26, sidebar ? 300 : 196, this::onClose);
            add("Move HUD", sidebar ? cx - 254 : x + 200, sidebar ? bottom - 38 : bottom - 26, sidebar ? 92 : 100,
                    () -> minecraft.gui.setScreen(new MoveScreen(hud, todayText())));
            var player = Minecraft.getInstance().player;
            if (player != null) myName = player.getName().getString();
            me = RaceScreen.head(myName);
            if (sidebar) {
                // Two clicks, so the totals can't be cleared by accident
                addRenderableWidget(Button.builder(Component.literal(sureReset ? "Reset: sure?" : "Reset totals"), b -> {
                    if (sureReset) {
                        earned = spent = dayEarned = daySpent = 0;
                        save();
                    }
                    sureReset = !sureReset;
                    rebuildWidgets();
                }).bounds(cx - 254, bottom - 20, 92, 15).build());
            }

            if (tab == 0) {
                toggle("Big money effects", "on", x, top + 36, 148);
                EditBox warn = new EditBox(font, x + 222, top + 37, 78, 18, Component.literal("Warn on /pay from"));
                warn.setHint(Component.literal("0 = off"));
                warn.setValue(String.valueOf((long) limit));
                warn.setResponder(text -> {
                    try {
                        double value = text.isBlank() ? 0 : number(text.trim());
                        if (value >= 0) {
                            limit = value;
                            save();
                        }
                    } catch (RuntimeException e) {
                        // Not a number yet, keep the old limit
                    }
                });
                addRenderableWidget(warn);
                for (int tier = 0; tier < 3; tier++) {
                    addRenderableWidget(new AmountBar(tier, x, top + 60 + tier * 22, 300));
                }
                add("Power: " + Effects.POWER[effects.power()], x, top + 127, 148, () -> {
                    effects.set("power", (effects.power() + 1) % Effects.POWER.length);
                    rebuildWidgets();
                });
                add("Duration: " + effects.seconds() + " sec", x + 152, top + 127, 148, () -> {
                    effects.set("seconds", effects.seconds() >= 10 ? 3 : effects.seconds() + 1);
                    rebuildWidgets();
                });
                toggle("Confetti", "confetti", x, top + 149, 98);
                toggle("Fireworks", "fireworks", x + 101, top + 149, 98);
                toggle("Gold rain", "gold", x + 202, top + 149, 98);
                toggle("Flash", "flash", x, top + 170, 70);
                toggle("Sound", "sound", x + 73, top + 170, 70);
                toggle("Today box", "todaybox", x + 146, top + 170, 100);
                add("Move HUD", x + 249, top + 170, 51, () -> minecraft.gui.setScreen(new MoveScreen(hud, todayText())));
                String[] tests = {"Test BIG", "Test MEGA", "Test LEGEND"};
                for (int i = 0; i < 3; i++) {
                    int tier = i;
                    add(tests[i], x + i * 101, bottom - 50, 98, () -> {
                        double amount = effects.testAmount(tier);
                        effects.start(tier, amount, "+$" + format(amount) + " from TestPlayer");
                    });
                }
            } else if (tab == 3) {
                field("twitch", "Twitch channel", x, top + 36, 50);
                field("video", "YouTube live video ID", x, top + 56, 50);
                EditBox key = new EditBox(font, x, top + 76, 300, 18, Component.literal("YouTube API key"));
                key.setMaxLength(100);
                // The saved key is never shown, so it can't leak on stream
                key.setHint(Component.literal(giveaway.get("apikey").isEmpty()
                        ? "YouTube API key" : "API key saved (paste to replace)"));
                key.setResponder(text -> { if (!text.isBlank()) giveaway.set("apikey", text); });
                addRenderableWidget(key);
                field("word", "Code word (chat: word + IGN)", x, top + 96, 50);
                add("Game: " + (giveaway.randomGame() ? "Surprise me" : Giveaway.GAMES[giveaway.game()]) + "  (choose)",
                        x, bottom - 74, 180, () -> minecraft.gui.setScreen(new GamePicker(this, giveaway)));
                add("Join time: " + Giveaway.clock(giveaway.joinSeconds()), x + 184, bottom - 74, 116, () -> {
                    giveaway.nextJoinTime();
                    rebuildWidgets();
                });
                add("Winners: " + giveaway.winners(), x, bottom - 50, 98, () -> {
                    giveaway.set("winners", String.valueOf(giveaway.winners() % 10 + 1));
                    rebuildWidgets();
                });
                add(giveaway.open ? "Stop entries" : giveaway.soon ? "New giveaway" : "Start giveaway", x + 101, bottom - 50, 98, () -> {
                    if (giveaway.open) giveaway.stop(); else giveaway.start();
                    rebuildWidgets();
                });
                add("Start the show!", x + 202, bottom - 50, 98, () -> {
                    if (giveaway.entries.isEmpty()) return;
                    int winners = giveaway.winners();
                    minecraft.gui.setScreen(new RaceScreen(giveaway.race(), winners, giveaway.pickGame()));
                });
            } else if (tab == 2) {
                add("<", x, bottom - 50, 40, () -> historyPage--);
                add(">", x + 260, bottom - 50, 40, () -> historyPage++);
                add("Reset history", x + 76, bottom - 50, 148, () -> { players.clear(); save(); });
            } else if (running) {
                add("Move HUD", x + 76, top + 132, 148, () -> minecraft.gui.setScreen(new MoveScreen(hud, todayText())));
                add("End now", x, bottom - 50, 148, () -> { finish(); rebuildWidgets(); });
                add("Cancel auction", x + 152, bottom - 50, 148, () -> {
                    running = false;
                    rebuildWidgets();
                });
            } else {
                EditBox search = new EditBox(font, x, top + 34, 300, 18, Component.literal("Search"));
                search.setHint(Component.literal("Search item or block..."));
                search.setResponder(this::search);
                addRenderableWidget(search);

                int rows = Math.max(1, (bottom - top - 178) / 22);
                for (int i = 0; i < rows * 2; i++) {
                    int index = i;
                    slots.add(add("", x + (i % 2) * 152, top + 56 + (i / 2) * 22, 148, () -> {
                        selected = found.get(page * slots.size() + index);
                    }));
                }
                add("<", x, bottom - 74, 40, () -> turn(-1));
                add(">", x + 260, bottom - 74, 40, () -> turn(1));
                EditBox min = new EditBox(font, x + 100, bottom - 96, 200, 18, Component.literal("Minimum bid"));
                min.setHint(Component.literal("e.g. 500k (empty = none)"));
                if (minBid > 0) min.setValue(String.valueOf((long) minBid));
                min.setResponder(value -> {
                    try {
                        minBid = value.isBlank() ? 0 : Math.max(0, Money.amount(value.trim()));
                    } catch (RuntimeException e) {
                        // Not a number yet, keep the old minimum
                    }
                });
                addRenderableWidget(min);
                add("Move HUD", x + 100, top + 56 + rows * 22, 100, () -> minecraft.gui.setScreen(new MoveScreen(hud, todayText())));
                addRenderableWidget(new TimeBar(x, bottom - 50, 148));
                add("Start auction", x + 152, bottom - 50, 148, () -> { start(); rebuildWidgets(); });
                search("");
            }
        }

        void toggle(String label, String key, int x, int y, int w) {
            add(label + ": " + (effects.is(key) ? "ON" : "OFF"), x, y, w, () -> {
                effects.set(key, !effects.is(key));
                rebuildWidgets();
            });
        }

        void field(String key, String hint, int x, int y, int max) {
            EditBox box = new EditBox(font, x, y, 300, 18, Component.literal(hint));
            box.setMaxLength(max);
            box.setHint(Component.literal(hint));
            box.setValue(giveaway.get(key));
            box.setResponder(text -> giveaway.set(key, text));
            addRenderableWidget(box);
        }

        void search(String query) {
            String q = query.toLowerCase();
            found.clear();
            for (Item item : BuiltInRegistries.ITEM) {
                if (item == Items.AIR) continue;
                String id = BuiltInRegistries.ITEM.getKey(item).getPath().replace('_', ' ');
                String name = new ItemStack(item).getHoverName().getString().toLowerCase();
                if (id.contains(q) || name.contains(q)) found.add(item);
            }
            page = 0;
            update();
        }

        void turn(int step) {
            int pages = Math.max(1, (found.size() + slots.size() - 1) / slots.size());
            page = Math.floorMod(page + step, pages);
            update();
        }

        void update() {
            for (int i = 0; i < slots.size(); i++) {
                int n = page * slots.size() + i;
                Button slot = slots.get(i);
                slot.visible = n < found.size();
                if (slot.visible) slot.setMessage(new ItemStack(found.get(n)).getHoverName());
            }
        }

        @Override
        public void tick() {
            if (wasRunning != running) rebuildWidgets();
            if (wasOpen != giveaway.open) {
                wasOpen = giveaway.open;
                if (tab == 3) rebuildWidgets();
            }
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        // ------------------------------------------------------ Drawing

        /** A box with soft corners. */
        private void round(GuiGraphicsExtractor graphics, int x, int y, int w, int h, int color) {
            graphics.fill(x + 2, y, x + w - 2, y + 1, color);
            graphics.fill(x + 1, y + 1, x + w - 1, y + 2, color);
            graphics.fill(x, y + 2, x + w, y + h - 2, color);
            graphics.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
            graphics.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
        }

        private void pill(GuiGraphicsExtractor graphics, int x, int y, int w, int h, int edge, int upper, int lower) {
            round(graphics, x, y, w, h, edge);
            graphics.fillGradient(x + 1, y + 2, x + w - 1, y + h - 2, upper, lower);
            graphics.fill(x + 2, y + 1, x + w - 2, y + 2, upper);
            graphics.fill(x + 2, y + h - 2, x + w - 2, y + h - 1, lower);
        }

        private static int soft(int color, int alpha) {
            return (alpha << 24) | (color & 0xFFFFFF);
        }

        /** Replaces the look of the grey Minecraft buttons and sliders. They still work as before. */
        void paintWidgets(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
            int accent = ACCENT[tab];
            for (var child : children()) {
                if (!(child instanceof AbstractWidget widget) || !widget.visible) continue;
                int x = widget.getX(), y = widget.getY(), w = widget.getWidth(), h = widget.getHeight();
                boolean hover = mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
                if (widget instanceof EditBox) { // recolor the border, keep the text
                    frame(graphics, x + 1, y + 1, w - 2, h - 2, widget.isFocused() ? accent : hover ? 0xFF7A7AA0 : 0xFF3A3A5A);
                    continue;
                }
                boolean slider = widget instanceof AbstractSliderButton;
                if (!slider && !(widget instanceof Button)) continue;
                String label = widget.getMessage().getString();
                int which = tabs.indexOf(widget);
                if (which >= 0) {
                    paintTab(graphics, which, x, y, w, h, hover);
                    continue;
                }
                if (slider) {
                    paintSlider(graphics, widget, x, y, w, h, hover, accent);
                    continue;
                }
                if (label.endsWith(": ON") || label.endsWith(": OFF")) {
                    paintSwitch(graphics, label, x, y, w, h, hover);
                    continue;
                }
                int edge = hover ? accent : 0xFF35355A;
                int upper = hover ? 0xFF3A3A62 : 0xFF2A2A46, lower = hover ? 0xFF2A2A48 : 0xFF1D1D32;
                if (label.startsWith("Start")) {
                    edge = hover ? 0xFFB8FFD0 : 0xFF3FD07A;
                    upper = hover ? 0xFF34B866 : 0xFF279152;
                    lower = hover ? 0xFF238A4B : 0xFF196438;
                } else if (label.startsWith("Reset") || label.startsWith("Cancel") || label.startsWith("Stop")) {
                    edge = hover ? 0xFFFFB0B0 : 0xFFD0505C;
                    upper = hover ? 0xFFC04650 : 0xFF8E2F3A;
                    lower = hover ? 0xFF8A2E38 : 0xFF611E27;
                }
                int slot = slots.indexOf(widget);
                if (slot >= 0) {
                    int n = page * slots.size() + slot;
                    if (n < found.size() && found.get(n) == selected) {
                        edge = accent;
                        upper = 0xFF4A3E18;
                        lower = 0xFF2E260E;
                    }
                }
                pill(graphics, x, y, w, h, edge, upper, lower);
                if (hover) graphics.fill(x + 3, y + 2, x + w - 3, y + 3, 0x50FFFFFF);
                if (label.startsWith("Test")) graphics.fill(x + 6, y + h - 3, x + w - 6, y + h - 2,
                        label.endsWith("LEGEND") ? 0xFFFF55FF : label.endsWith("MEGA") ? 0xFFFFC83D : 0xFF4ADE80);
                int room = slot >= 0 ? 18 : 0; // item buttons keep room for the icon
                String shown = font.plainSubstrByWidth(label, w - room - 6);
                graphics.centeredText(font, shown, x + room + (w - room) / 2, y + (h - 8) / 2, 0xFFF0F0FA);
            }
        }

        private void paintTab(GuiGraphicsExtractor graphics, int which, int x, int y, int w, int h, boolean hover) {
            int accent = ACCENT[which];
            boolean open = tab == which;
            pill(graphics, x, y, w, h, open ? accent : hover ? soft(accent, 0x90) : 0xFF2A2A46,
                    open ? 0xFF2C2C4C : hover ? 0xFF25253F : 0xFF17172A, open ? 0xFF22223A : 0xFF131322);
            if (sidebar) {
                if (open) graphics.fill(x + 1, y + 4, x + 4, y + h - 4, accent);
                graphics.item(icon(which), x + 8, y + (h - 16) / 2);
                graphics.text(font, TABS[which], x + 30, y + (h - 8) / 2, open ? 0xFFFFFFFF : 0xFFA0A0BC);
            } else {
                if (open) graphics.fill(x + 6, y + h - 3, x + w - 6, y + h - 1, accent);
                graphics.centeredText(font, TABS[which], x + w / 2, y + (h - 8) / 2, open ? 0xFFFFFFFF : 0xFFA0A0BC);
            }
        }

        private void paintSwitch(GuiGraphicsExtractor graphics, String label, int x, int y, int w, int h, boolean hover) {
            boolean on = label.endsWith(": ON");
            String name = label.substring(0, label.lastIndexOf(':'));
            pill(graphics, x, y, w, h, hover ? ACCENT[tab] : 0xFF35355A, 0xFF232340, 0xFF1A1A30);
            graphics.text(font, font.plainSubstrByWidth(name, w - 32), x + 6, y + (h - 8) / 2, on ? 0xFFF0F0FA : 0xFF8A8AA6);
            int sx = x + w - 25, sy = y + 5;
            round(graphics, sx, sy, 20, 10, on ? 0xFF2FBF6A : 0xFF4A4A66);
            round(graphics, on ? sx + 11 : sx + 1, sy + 1, 8, 8, on ? 0xFFFFFFFF : 0xFFB8B8CC);
        }

        private void paintSlider(GuiGraphicsExtractor graphics, AbstractWidget widget, int x, int y, int w, int h,
                                 boolean hover, int accent) {
            double at = widget instanceof AmountBar bar ? bar.at() : widget instanceof TimeBar time ? time.at() : 0;
            pill(graphics, x, y, w, h, hover ? accent : 0xFF35355A, 0xFF232340, 0xFF1A1A30);
            int filled = (int) (at * (w - 8));
            graphics.fill(x + 4, y + h - 5, x + w - 4, y + h - 3, 0xFF3A3A5C);
            graphics.fill(x + 4, y + h - 5, x + 4 + filled, y + h - 3, accent);
            round(graphics, x + 1 + filled, y + h - 8, 7, 7, 0xFFFFFFFF);
            String shown = font.plainSubstrByWidth(widget.getMessage().getString(), w - 8);
            graphics.centeredText(font, shown, x + w / 2, y + 3, 0xFFF0F0FA);
        }

        /** The window behind everything: colored header, sidebar, footer and drifting sparkles. */
        private void paintWindow(GuiGraphicsExtractor graphics) {
            long now = System.currentTimeMillis();
            int accent = ACCENT[tab];
            int left = sidebar ? cx - 262 : cx - 158, right = cx + 158, w = right - left;
            int h = bottom - top;
            round(graphics, left - 4, top - 2, w + 8, h + 4, 0x50000000);
            round(graphics, left, top, w, h, soft(accent, 0xC0));
            round(graphics, left + 1, top + 1, w - 2, h - 2, 0xFA10101D);
            graphics.fillGradient(left + 2, top + 2, right - 2, top + 70, soft(accent, 0x34), soft(accent, 0));
            for (int i = 0; i < 18; i++) {
                int x = left + 4 + Math.floorMod(i * 97 + (int) (Math.sin(now / 900.0 + i) * 9), w - 8);
                int y = bottom - 4 - (int) Math.floorMod(now / (40 + i % 5 * 9) + i * 53, (long) h - 8);
                graphics.fill(x, y, x + 1, y + 1, soft(accent, 0x70));
            }
            int sweep = left + 4 + (int) (now / 12 % (w + 200)) - 100;
            for (int i = 0; i < 40; i++) {
                int x = sweep + i;
                if (x > left + 3 && x < right - 4) graphics.fill(x, top + 1, x + 1, top + 3, soft(accent, 0xFF - Math.abs(20 - i) * 12));
            }
            graphics.fill(left + 2, bottom - 29, right - 2, bottom - 28, soft(accent, 0x50));
            if (sidebar) {
                graphics.fill(left + 1, top + 2, left + 104, bottom - 2, 0xC00A0A14);
                graphics.fill(left + 104, top + 2, left + 105, bottom - 2, soft(accent, 0x50));
                graphics.item(new ItemStack(Items.NETHER_STAR), left + 8, top + 10);
                graphics.text(font, "OXON", left + 30, top + 10, 0xFFFFD700);
                graphics.text(font, "CLIENT", left + 30, top + 20, 0xFFB0B0C8);
                graphics.text(font, "v36", left + 100 - font.width("v18"), top + 20, 0xFF6A6A88);
                graphics.fill(left + 8, top + 34, left + 97, top + 35, soft(accent, 0x60));
                profile(graphics, left + 8, top + 164, accent);
                // Page title
                graphics.item(icon(tab), cx - 150, top + 9);
                graphics.text(font, TABS[tab].toUpperCase(), cx - 128, top + 9, 0xFFFFFFFF);
                graphics.text(font, SUBTITLES[tab], cx - 128, top + 20, soft(accent, 0xFF));
                graphics.fill(cx - 150, top + 31, cx + 150, top + 32, soft(accent, 0x50));
            } else {
                graphics.fill(left + 2, top + 30, right - 2, top + 31, soft(accent, 0x50));
            }
        }

        /** 2500000 becomes 2.5M, so big numbers fit in the sidebar. */
        private static String shortMoney(double value) {
            String sign = value < 0 ? "-" : "";
            double v = Math.abs(value);
            String[] units = {"", "K", "M", "B", "T"};
            int unit = 0;
            while (v >= 999.95 && unit < units.length - 1) {
                v /= 1000;
                unit++;
            }
            String number = unit == 0 || v >= 100 ? String.valueOf(Math.round(v))
                    : String.valueOf(Math.round(v * 10) / 10.0).replace(".0", "");
            return sign + "$" + number + units[unit];
        }

        /** Your head, name and money totals in the lower part of the sidebar. */
        private void profile(GuiGraphicsExtractor graphics, int x, int y, int accent) {
            int w = 90, h = bottom - 23 - y;
            if (h < 44) return;
            round(graphics, x, y, w, h, soft(accent, 0x70));
            round(graphics, x + 1, y + 1, w - 2, h - 2, 0xFF141426);
            graphics.item(me, x + 4, y + 4);
            graphics.text(font, font.plainSubstrByWidth(myName, w - 26), x + 23, y + 8, 0xFFFFFFFF);
            graphics.fill(x + 5, y + 23, x + w - 5, y + 24, 0xFF2C2C48);
            double profit = todayProfit(), total = earned - spent;
            int color = profit < 0 ? 0xFFFF7078 : 0xFF6EF09A;
            graphics.centeredText(font, "TODAY", x + w / 2, y + 27, 0xFF8A8AA6);
            String text = (profit > 0 ? "+" : "") + shortMoney(profit);
            boolean large = h >= 80 && font.width(text) * 1.6 < w - 6;
            graphics.pose().pushMatrix();
            graphics.pose().translate(x + w / 2f, y + 37);
            if (large) graphics.pose().scale(1.6f, 1.6f);
            graphics.centeredText(font, text, 0, 0, color);
            graphics.pose().popMatrix();
            if (h < 80) return;
            graphics.fill(x + 5, y + h - 17, x + w - 5, y + h - 16, 0xFF2C2C48);
            graphics.text(font, "Total", x + 6, y + h - 12, 0xFF8A8AA6);
            String all = (total > 0 ? "+" : "") + shortMoney(total);
            graphics.text(font, all, x + w - 6 - font.width(all), y + h - 12, total < 0 ? 0xFFFF7078 : 0xFF6EF09A);
        }

        /** Shows on the tabs when something is going on: time left, or how many have entered. */
        private void badges(GuiGraphicsExtractor graphics) {
            if (running) badge(graphics, tabs.get(1), secondsLeft() + "s", 0xFFD98A00);
            if (giveaway.open) badge(graphics, tabs.get(3), String.valueOf(giveaway.entries.size()), 0xFFE0303A);
        }

        private void badge(GuiGraphicsExtractor graphics, Button on, String text, int color) {
            int w = font.width(text) + 6;
            int x = on.getX() + on.getWidth() - w + 3, y = on.getY() - 3;
            round(graphics, x, y, w, 11, color);
            graphics.text(font, text, x + 3, y + 2, 0xFFFFFFFF);
        }

        /** A small heading with a line on both sides. */
        private void section(GuiGraphicsExtractor graphics, String text, int y) {
            int half = font.width(text) / 2 + 6;
            graphics.fill(cx - 150, y + 4, cx - half, y + 5, 0xFF2C2C48);
            graphics.fill(cx + half, y + 4, cx + 150, y + 5, 0xFF2C2C48);
            graphics.centeredText(font, text, cx, y, 0xFF8A8AA6);
        }

        private void drawGiveaway(GuiGraphicsExtractor graphics) {
            long now = System.currentTimeMillis();
            String state = giveaway.open ? "JOIN NOW! " + Giveaway.clock(giveaway.secondsLeft()) : "ENTRIES CLOSED";
            int dot = !giveaway.open ? 0xFF777777 : now / 500 % 2 == 0 ? 0xFFFF3333 : 0xFF992222;
            round(graphics, cx - 143, top + 121, 7, 7, dot);
            graphics.text(font, state, cx - 132, top + 121, giveaway.open ? 0xFFFF6666 : 0xFFAAAAAA);
            String chats = "Twitch: " + giveaway.twitchStatus + "  YT: " + giveaway.youtubeStatus;
            String shown = font.plainSubstrByWidth(chats, 170);
            graphics.text(font, shown, cx + 144 - font.width(shown), top + 121, 0xFF888888);
            // Huge entry counter
            graphics.pose().pushMatrix();
            graphics.pose().translate(cx - 112, top + 132);
            graphics.pose().scale(2f, 2f);
            graphics.centeredText(font, String.valueOf(giveaway.entries.size()), 0, 0, 0xFFFFD700);
            graphics.pose().popMatrix();
            graphics.centeredText(font, "PLAYERS", cx - 112, top + 151, 0xFFAAAAAA);
            String join = giveaway.get("word").isEmpty() ? "Set a code word to begin"
                    : "Type in chat: " + giveaway.get("word") + " YourIGN";
            if (giveaway.soon) { // time is up
                String soon = giveaway.entries.isEmpty() ? "NO ONE JOINED" : "STARTING SOON";
                graphics.pose().pushMatrix();
                graphics.pose().translate(cx + 30, top + 132);
                graphics.pose().scale(1.5f, 1.5f);
                graphics.centeredText(font, soon, 0, 0, now / 400 % 2 == 0 ? 0xFFFFD700 : 0xFFFFFFFF);
                graphics.pose().popMatrix();
            } else {
                graphics.centeredText(font, font.plainSubstrByWidth(join, 210), cx + 30, top + 134, 0xFF55FFFF);
            }
            // Heads of the players who are in, sliding past
            List<String> names = new ArrayList<>(giveaway.entries.values());
            if (names.isEmpty()) return;
            int visible = Math.min(10, names.size());
            int first = names.size() > 10 ? (int) (now / 600 % names.size()) : 0;
            for (int i = 0; i < visible; i++) {
                String name = names.get((first + i) % names.size());
                if (faces.size() > 200) faces.clear();
                graphics.item(faces.computeIfAbsent(name, RaceScreen::head), cx - 68 + i * 20, top + 146);
            }
        }

        private void drawHistory(GuiGraphicsExtractor graphics) {
            List<String> names = new ArrayList<>(players.keySet());
            int rows = Math.max(1, (bottom - top - 106) / 20);
            int pages = Math.max(1, (names.size() + rows - 1) / rows);
            historyPage = Math.floorMod(historyPage, pages);
            double in = 0, out = 0, biggest = 1;
            for (double[] p : players.values()) {
                in += p[0];
                out += p[1];
                biggest = Math.max(biggest, p[0] + p[1]);
            }
            // Totals
            round(graphics, cx - 150, top + 34, 148, 16, 0xFF14301F);
            round(graphics, cx + 2, top + 34, 148, 16, 0xFF33171D);
            graphics.centeredText(font, "IN  $" + format(in), cx - 76, top + 38, 0xFF6EF09A);
            graphics.centeredText(font, "OUT  $" + format(out), cx + 76, top + 38, 0xFFFF8088);
            if (names.isEmpty()) {
                graphics.item(new ItemStack(Items.BOOK), cx - 8, top + 76);
                graphics.centeredText(font, "No payments this session", cx, top + 98, 0xFFAAAAAA);
            }
            for (int i = historyPage * rows; i < Math.min(names.size(), (historyPage + 1) * rows); i++) {
                String name = names.get(i);
                double[] p = players.get(name);
                int y = top + 53 + (i - historyPage * rows) * 20;
                round(graphics, cx - 150, y, 300, 19, 0xFF1C1C32);
                graphics.item(faces.computeIfAbsent(name, RaceScreen::head), cx - 147, y + 1);
                graphics.text(font, font.plainSubstrByWidth(name, 92), cx - 128, y + 5, 0xFFFFFFFF);
                String got = "+$" + format(p[0]), paid = "-$" + format(p[1]);
                graphics.text(font, got, cx + 58 - font.width(got), y + 5, 0xFF6EF09A);
                graphics.text(font, paid, cx + 146 - font.width(paid), y + 5, 0xFFFF8088);
                graphics.fill(cx - 128, y + 16, cx - 128 + (int) (274 * (p[0] + p[1]) / biggest), y + 17, 0x805BB8FF);
            }
            if (pages > 1) graphics.text(font, (historyPage + 1) + "/" + pages, cx + 82, bottom - 44, 0xFFAAAAAA);
        }

        private void drawRunning(GuiGraphicsExtractor graphics) {
            round(graphics, cx - 140, top + 36, 280, 90, 0xFFFFC83D);
            round(graphics, cx - 139, top + 37, 278, 88, 0xFF1A1628);
            graphics.item(new ItemStack(selected), cx - 132, top + 43);
            graphics.text(font, font.plainSubstrByWidth(itemName(), 180), cx - 110, top + 47, 0xFFFFFFFF);
            String left = secondsLeft() + "s";
            graphics.pose().pushMatrix();
            graphics.pose().translate(cx + 132 - font.width(left) * 2, top + 43);
            graphics.pose().scale(2f, 2f);
            graphics.text(font, left, 0, 0, 0xFFFFE066);
            graphics.pose().popMatrix();
            graphics.centeredText(font, leader == null ? "No bids yet" + (minBid > 0 ? " (min $" + format(minBid) + ")" : "")
                    : "Leader: " + leader, cx, top + 70, 0xFFAAAAC0);
            if (leader != null) {
                graphics.pose().pushMatrix();
                graphics.pose().translate(cx, top + 84);
                graphics.pose().scale(2f, 2f);
                graphics.centeredText(font, "$" + format(highest), 0, 0, 0xFF6EF09A);
                graphics.pose().popMatrix();
            }
            graphics.centeredText(font, "Players bid with /pay. Refund the losers!", cx, top + 110, 0xFF8A8AA6);
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            paintWindow(graphics);
            if (tab == 3) card(graphics, cx - 150, top + 117, 300, Math.max(47, bottom - top - 195),
                    giveaway.open ? 0xFFFF4444 : 0xFFC084FC);
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            paintWidgets(graphics, mouseX, mouseY);
            if (sidebar) badges(graphics);
            if (!sidebar) graphics.text(font, "v36", cx - 144, bottom - 20, 0xFF8A8AA6);
            if (tab == 3) {
                drawGiveaway(graphics);
            } else if (tab == 2) {
                drawHistory(graphics);
            } else if (tab == 0) {
                graphics.text(font, "Warn /pay:", cx + 8, top + 42, 0xFFAAAAC0);
                if (bottom - top >= 262) section(graphics, "TRY YOUR EFFECTS", bottom - 64);
            } else if (running) {
                drawRunning(graphics);
            } else {
                for (int i = 0; i < slots.size(); i++) {
                    int n = page * slots.size() + i;
                    if (n < found.size()) {
                        graphics.item(new ItemStack(found.get(n)), slots.get(i).getX() + 2, slots.get(i).getY() + 2);
                    }
                }
                graphics.text(font, "Minimum bid:", cx - 150, bottom - 91, 0xFFAAAAC0);
                graphics.centeredText(font, "Selected: " + itemName(), cx, bottom - 72, 0xFF55FFFF);
                graphics.centeredText(font, result, cx, bottom - 61, 0xFFFFFF55);
            }
            effects.draw(graphics, hud.positions[Hud.BIG]);
        }
    }

    /** Draws the boxes on screen and remembers where the player put them. */
    static class Hud {
        static final int MONEY = 0, AUCTION = 1, SONG = 2, BIG = 3; // BIG is the money effect window
        static final int HEIGHT = 32;
        // Position as a share of the free space, so it works with any window size
        private static final double[][] DEFAULTS = {{1, 0.02}, {1, 0.13}, {0, 0.02}, {0.5, 0.02}};

        final double[][] positions = new double[4][2];
        private final Path file;

        Hud(Path file) {
            this.file = file;
            Properties saved = new Properties();
            try (Reader in = Files.newBufferedReader(file)) {
                saved.load(in);
            } catch (IOException e) {
                // Nothing saved yet
            }
            for (int i = 0; i < 4; i++) {
                for (int axis = 0; axis < 2; axis++) {
                    try {
                        positions[i][axis] = Double.parseDouble(saved.getProperty(i + "." + axis));
                    } catch (RuntimeException e) {
                        positions[i][axis] = DEFAULTS[i][axis];
                    }
                }
            }
        }

        static int width(Font font, String title, String value) {
            return Math.max(112, Math.max(font.width(title), (int) (font.width(value) * 1.3f)) + 40);
        }

        // For the small "+$500" that floats up when the number changes
        private double shown, target, change;
        private long changedAt;
        private boolean started;

        /** Lets the number roll to its new value instead of jumping. */
        double roll(double value) {
            long now = System.currentTimeMillis();
            if (!started) {
                started = true;
                shown = target = value;
            } else if (value != target) {
                change = value - target;
                changedAt = now;
                target = value;
            }
            shown = now - changedAt > 900 ? target : shown + (target - shown) * 0.12;
            return Math.round(shown);
        }

        double change() {
            return System.currentTimeMillis() - changedAt < 1800 ? change : 0;
        }

        long sinceChange() {
            return System.currentTimeMillis() - changedAt;
        }

        int x(GuiGraphicsExtractor graphics, int box, int width) {
            return (int) Math.round(positions[box][0] * Math.max(0, graphics.guiWidth() - width));
        }

        int y(GuiGraphicsExtractor graphics, int box) {
            return (int) Math.round(positions[box][1] * Math.max(0, graphics.guiHeight() - HEIGHT));
        }

        /** A glowing card: icon, small title, big value. bar is 0 to 1, or negative for none. */
        void draw(GuiGraphicsExtractor graphics, Font font, int box, Item icon, String title, String value,
                  int color, double bar, boolean alert) {
            long now = System.currentTimeMillis();
            int w = width(font, title, value);
            int x = x(graphics, box, w);
            int y = y(graphics, box);
            int rgb = color & 0xFFFFFF;
            boolean pulse = alert && now / 250 % 2 == 0;
            // Glow, shadow and body
            graphics.fill(x - 2, y - 1, x + w + 2, y + HEIGHT + 1, (pulse ? 0x80000000 : 0x28000000) | rgb);
            graphics.fill(x + 1, y + 2, x + w + 1, y + HEIGHT + 2, 0x60000000);
            graphics.fillGradient(x, y + 1, x + w, y + HEIGHT - 1, 0xEE1B1B30, 0xEE0C0C16);
            graphics.fill(x + 1, y, x + w - 1, y + 1, color);
            graphics.fill(x + 1, y + HEIGHT - 1, x + w - 1, y + HEIGHT, 0x80000000 | rgb);
            graphics.fill(x, y + 1, x + 1, y + HEIGHT - 1, color);
            graphics.fill(x + w - 1, y + 1, x + w, y + HEIGHT - 1, 0x80000000 | rgb);
            // Icon in a tinted square
            graphics.fill(x + 4, y + 6, x + 24, y + 26, 0x40000000 | rgb);
            graphics.item(new ItemStack(icon), x + 6, y + 8 + (int) Math.round(Math.sin(now / 300.0)));
            graphics.text(font, title, x + 29, y + 5, 0xFFB8B8D0);
            graphics.pose().pushMatrix();
            graphics.pose().translate(x + 29, y + 16);
            graphics.pose().scale(1.3f, 1.3f);
            graphics.text(font, value, 0, 0, color);
            graphics.pose().popMatrix();
            // A shine that passes now and then
            int sweep = (int) (now % 3200 / 4);
            for (int i = 0; i < 14; i++) {
                int sx = x + sweep - 40 + i;
                if (sx > x && sx < x + w - 1) graphics.fill(sx, y + 1, sx + 1, y + HEIGHT - 1, 0x06FFFFFF * (7 - Math.abs(7 - i)));
            }
            if (bar >= 0) {
                graphics.fill(x + 2, y + HEIGHT - 3, x + w - 2, y + HEIGHT - 1, 0xFF2A2A40);
                graphics.fill(x + 2, y + HEIGHT - 3, x + 2 + (int) ((w - 4) * Math.min(1, bar)), y + HEIGHT - 1, color);
            }
        }

        void reset() {
            for (int i = 0; i < 4; i++) positions[i] = DEFAULTS[i].clone();
            save();
        }

        void save() {
            Properties saved = new Properties();
            for (int i = 0; i < 4; i++) {
                for (int axis = 0; axis < 2; axis++) saved.setProperty(i + "." + axis, String.valueOf(positions[i][axis]));
            }
            try (Writer out = Files.newBufferedWriter(file)) {
                saved.store(out, "Oxon HUD");
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    /** Big money effects. Every show picks different effects, and more money means more of everything. */
    static class Effects {
        static final String[] POWER = {"Low", "Medium", "INSANE"};
        private static final int[] COLORS = {0xFFFF5555, 0xFF55FF55, 0xFF55AAFF, 0xFFFFFF55, 0xFFFF55FF, 0xFFFFAA00};

        private final Properties settings = new Properties();
        private final Path file;
        private long startedAt, endsAt;
        private String text = "", payer = "";
        private ItemStack payerHead;
        private double progress; // how far towards the next tier
        private int level;
        private double boost; // 0 at the tier's minimum, 1 when it reaches the next tier
        private double amount, wild = 1; // wild grows with the size of the money, not just the tier
        private final java.util.List<Integer> shows = new java.util.ArrayList<>();
        private int lastShow = -1;
        private long seed;

        private static final String[] SHOWS = {"COIN FOUNTAIN", "FIREWORK FINALE", "GEM STORM",
                "METEOR JACKPOT", "GOLD VORTEX", "THUNDER STRIKE"};
        /** Main colour, light colour and dark colour for each tier. */
        private static final int[][] THEME = {
                {0xFFFFC21A, 0xFFFFF2A8, 0xFF6B4300},
                {0xFF2FE6E0, 0xFFD2FFFC, 0xFF06545C},
                {0xFFE04CFF, 0xFFFFD6FF, 0xFF4A0A6E}};
        private static final long HIT = 420, COUNTED = 2300;

        Effects(Path file) {
            this.file = file;
            try (Reader in = Files.newBufferedReader(file)) {
                settings.load(in);
            } catch (IOException e) {
                // Nothing saved yet
            }
        }

        boolean is(String key) {
            return Boolean.parseBoolean(settings.getProperty(key, "true"));
        }

        double number(String key, double fallback) {
            try {
                return Double.parseDouble(settings.getProperty(key));
            } catch (RuntimeException e) {
                return fallback;
            }
        }

        static final String[] TIERS = {"BIG MONEY!", "MEGA MONEY!!", "LEGENDARY!!!"};
        private static final String[] KEYS = {"minimum", "mega", "legendary"};
        private static final double[] AMOUNTS = {1e6, 10e6, 100e6};

        double minimum(int tier) {
            return number(KEYS[tier], AMOUNTS[tier]);
        }

        void minimum(int tier, double value) {
            set(KEYS[tier], value);
        }

        /** The highest tier the amount reaches, or -1 if it is too small for any. */
        int tier(double amount) {
            for (int tier = 2; tier >= 0; tier--) {
                if (minimum(tier) > 0 && amount >= minimum(tier)) return tier; // 0 = off
            }
            return -1;
        }

        int power() {
            return Math.floorMod((int) number("power", 1), POWER.length);
        }

        int seconds() {
            return (int) Math.max(3, Math.min(10, number("seconds", 5)));
        }

        void set(String key, Object value) {
            settings.setProperty(key, String.valueOf(value));
            try (Writer out = Files.newBufferedWriter(file)) {
                settings.store(out, "Oxon effects");
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        /** The amount that counts as 100 % boost: the next higher minimum, or ten times this one. */
        private double ceiling(int tier, double floor) {
            for (int next = tier + 1; next < 3; next++) {
                if (minimum(next) > floor) return minimum(next);
            }
            return floor * 10;
        }

        /** A test amount somewhere between this tier and the next. */
        double testAmount(int tier) {
            double floor = minimum(tier) > 0 ? minimum(tier) : AMOUNTS[tier];
            return floor * Math.pow(ceiling(tier, floor) / floor, Math.random() * 0.99);
        }

        void start(int tier, double amount, String message) {
            long now = System.currentTimeMillis();
            // A small payment never cuts off a bigger show
            if (now < endsAt && tier < level) return;
            level = tier;
            double floor = minimum(tier) > 0 ? minimum(tier) : AMOUNTS[tier];
            // Logarithmic, so both small and huge steps between minimums feel even
            boost = Math.max(0, Math.min(1, Math.log(amount / floor) / Math.log(ceiling(tier, floor) / floor)));
            progress = boost;
            // "+$5M from Steve" -> "from Steve", the amount gets its own big counter
            int space = message.indexOf(' ');
            String source = space < 0 ? "" : message.substring(space + 1);
            payer = source.startsWith("from ") ? source.substring(5) : "";
            payerHead = payer.isEmpty() ? null : RaceScreen.head(payer);
            long percent = Math.round(Math.max(0, amount / floor - 1) * 100);
            text = (source.isEmpty() ? "" : source + "   ") + "+" + percent + "% over min";
            this.amount = amount;
            // 1 for the smallest big payment, up to 4 for one that is 1000 times bigger
            wild = 1 + Math.max(0, Math.min(3, Math.log10(Math.max(1, amount / Math.max(1, minimum(0) > 0 ? minimum(0) : AMOUNTS[0])))));
            startedAt = now;
            seed = (long) (Math.random() * 100000);
            endsAt = now + (seconds() + tier * 3) * 1000L + (long) (boost * 3000);
            choose(tier + 1);
            var player = Minecraft.getInstance().player;
            if (!is("sound") || player == null) return;
            // Whoosh, boom, a counter that climbs in pitch, then the pay-off
            AuktionMod.Sfx.play(0, SoundEvents.FIREWORK_ROCKET_LAUNCH, 1f, 0.6f);
            AuktionMod.Sfx.play((int) HIT, SoundEvents.FIREWORK_ROCKET_LARGE_BLAST, 1f, 0.7f);
            AuktionMod.Sfx.play((int) HIT, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
            for (int i = 0; i < 13; i++) {
                AuktionMod.Sfx.play((int) HIT + 150 + i * 130, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.6f, 0.6f + i * 0.1f);
            }
            AuktionMod.Sfx.play((int) COUNTED, SoundEvents.PLAYER_LEVELUP, 1f, 1f);
            AuktionMod.Sfx.fanfare((int) COUNTED);
            AuktionMod.Sfx.sparkle((int) COUNTED + 200, (int) (10 * wild));
            if (tier >= 1) {
                AuktionMod.Sfx.play((int) HIT, SoundEvents.TOTEM_USE, 0.8f, 1f);
                AuktionMod.Sfx.play((int) COUNTED, SoundEvents.BEACON_ACTIVATE, 1f, 1.2f);
            }
            if (tier >= 2) {
                AuktionMod.Sfx.play((int) HIT, SoundEvents.LIGHTNING_BOLT_THUNDER, 0.4f, 1f);
                AuktionMod.Sfx.play((int) COUNTED + 100, SoundEvents.ENDER_DRAGON_DEATH, 0.4f, 1.3f);
                AuktionMod.Sfx.fanfare((int) COUNTED + 1500);
            }
            for (int show : shows) { // each kind of show brings its own noise
                for (int i = 0; i < 5; i++) {
                    if ((show == 1 || show == 4) && i > 0) break; // one firework sound, not a stream
                    int when = 700 + i * 620 + show * 45;
                    if (show == 1) AuktionMod.Sfx.play(when, SoundEvents.FIREWORK_ROCKET_BLAST, 0.8f, 0.8f + i * 0.1f);
                    if (show == 2) AuktionMod.Sfx.play(when, SoundEvents.AMETHYST_BLOCK_CHIME, 1f, 0.8f + i * 0.2f);
                    if (show == 3) AuktionMod.Sfx.play(when, SoundEvents.FIRECHARGE_USE, 0.6f, 0.7f + i * 0.1f);
                    if (show == 4) AuktionMod.Sfx.play(when, SoundEvents.FIREWORK_ROCKET_TWINKLE, 0.5f, 1.2f);
                    if (show == 5 && i % 2 == 0) AuktionMod.Sfx.play(when, SoundEvents.LIGHTNING_BOLT_THUNDER, 0.25f, 1.4f);
                }
            }
        }

        /** Picks which shows to run: one for BIG, two for MEGA, three for LEGENDARY. */
        private void choose(int count) {
            String[] needs = {"gold", "fireworks", "gold", "fireworks", "gold", "fireworks"};
            java.util.List<Integer> possible = new java.util.ArrayList<>();
            for (int i = 0; i < SHOWS.length; i++) if (is(needs[i])) possible.add(i);
            java.util.Collections.shuffle(possible);
            // Never start with the same one twice in a row
            if (possible.size() > 1 && possible.get(0) == lastShow) java.util.Collections.swap(possible, 0, 1);
            shows.clear();
            shows.addAll(possible.subList(0, Math.min(count, possible.size())));
            if (!shows.isEmpty()) lastShow = shows.get(0);
        }

        // ------------------------------------------------------- Building blocks

        private double fade = 1; // drops to 0 while the show leaves the screen

        private int a(int color) {
            return ((int) ((color >>> 24) * fade) << 24) | (color & 0xFFFFFF);
        }

        private static int alpha(int color, double alpha) {
            return ((int) Math.max(0, Math.min(255, alpha)) << 24) | (color & 0xFFFFFF);
        }

        private static int rand(long i, int range) {
            long x = i * 0x9E3779B97F4A7C15L;
            x ^= x >>> 29;
            x *= 0xBF58476D1CE4E5B9L;
            x ^= x >>> 32;
            return (int) Math.floorMod(x, (long) Math.max(1, range));
        }

        private void item(GuiGraphicsExtractor graphics, ItemStack stack, double x, double y, double scale, double turn) {
            if (scale * fade < 0.1) return;
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) x, (float) y);
            graphics.pose().rotate((float) turn);
            graphics.pose().scale((float) (scale * fade), (float) (scale * fade));
            graphics.item(stack, -8, -8);
            graphics.pose().popMatrix();
        }

        private void disc(GuiGraphicsExtractor graphics, double x, double y, double rx, double ry, int color) {
            int rows = (int) Math.ceil(ry);
            for (int row = -rows; row < rows; row++) {
                double part = (row + 0.5) / ry;
                if (Math.abs(part) >= 1) continue;
                int half = (int) Math.round(rx * Math.sqrt(1 - part * part));
                graphics.fill((int) x - half, (int) y + row, (int) x + half, (int) y + row + 1, color);
            }
        }

        /** A gold coin that spins around its own axis. */
        private void coin(GuiGraphicsExtractor graphics, double x, double y, double radius, double spin) {
            radius *= fade;
            if (radius < 1.5) return;
            double wide = Math.max(1, Math.abs(Math.cos(spin)) * radius);
            disc(graphics, x, y, wide + 1, radius + 1, a(0xFF5A3600));
            disc(graphics, x, y, wide, radius, a(0xFFE89C00));
            disc(graphics, x - wide * 0.12, y - radius * 0.1, wide * 0.72, radius * 0.72, a(0xFFFFD83A));
            if (wide > radius * 0.45) {
                graphics.fill((int) x - 1, (int) (y - radius * 0.45), (int) x + 1, (int) (y + radius * 0.45), a(0xFFA86C00));
            }
            graphics.fill((int) (x - wide * 0.5), (int) (y - radius * 0.6), (int) (x - wide * 0.5) + 2,
                    (int) (y - radius * 0.6) + 2, a(0xFFFFFFFF));
        }

        private void sparkle(GuiGraphicsExtractor graphics, double x, double y, double size, int color) {
            int s = (int) (size * fade), px = (int) x, py = (int) y;
            if (s < 1) return;
            graphics.fill(px - s, py, px + s + 1, py + 1, a(color));
            graphics.fill(px, py - s, px + 1, py + s + 1, a(color));
            graphics.fill(px - 1, py - 1, px + 2, py + 2, a(0xFFFFFFFF));
        }

        private void ring(GuiGraphicsExtractor graphics, double cx, double cy, double radius, int thick, int color) {
            int points = (int) Math.min(220, 24 + radius);
            for (int k = 0; k < points; k++) {
                int px = (int) (cx + Math.cos(k * Math.PI * 2 / points) * radius);
                int py = (int) (cy + Math.sin(k * Math.PI * 2 / points) * radius * 0.7);
                graphics.fill(px - thick, py - thick, px + thick, py + thick, color);
            }
        }

        private void line(GuiGraphicsExtractor graphics, double x0, double y0, double x1, double y1, int thick, int color) {
            double length = Math.hypot(x1 - x0, y1 - y0);
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) x0, (float) y0);
            graphics.pose().rotate((float) Math.atan2(y1 - y0, x1 - x0));
            graphics.fill(0, -thick / 2, (int) length + 1, thick - thick / 2, color);
            graphics.pose().popMatrix();
        }

        // ------------------------------------------------------- The six shows

        /** Two jets of coins from the bottom corners, raining back down. */
        private void fountain(GuiGraphicsExtractor graphics, long time, int w, int h, double power) {
            int count = (int) Math.min(64, 26 * wild * power);
            for (int side = 0; side < 2; side++) {
                double from = side == 0 ? w * 0.08 : w * 0.92;
                graphics.fillGradient((int) from - 18, h - 70, (int) from + 18, h, 0x00FFC21A, a(0x90FFC21A));
                for (int i = 0; i < count; i++) {
                    long age = (time + i * 2100L / count + side * 53) % 2100;
                    long round = (time + i * 2100L / count) / 2100;
                    double t = age / 1000.0;
                    double vx = (side == 0 ? 1 : -1) * (w * 0.03 + rand(seed + i + round * 97 + side, Math.max(1, w / 4)));
                    double vy = h * 0.75 + rand(seed + i * 7 + round, h / 2);
                    double x = from + vx * t, y = h + 8 - vy * t + h * 0.55 * t * t;
                    if (y < h + 8) coin(graphics, x, y, 4 + i % 3 * 1.5, time / 90.0 + i);
                }
            }
        }

        /** Rockets climb, then burst into spheres, rings and stars. */
        private void finale(GuiGraphicsExtractor graphics, long time, int w, int h, double power) {
            int rockets = (int) (3 + wild * 1.5 * power);
            for (int r = 0; r < rockets; r++) {
                long age = (time + r * 1600L / rockets) % 1600;
                long round = (time + r * 1600L / rockets) / 1600;
                long id = seed + round * 131 + r * 17;
                double x = 20 + rand(id, w - 40), top = 22 + rand(id + 1, h / 2);
                int color = COLORS[rand(id + 2, COLORS.length)];
                if (age < 500) {
                    double part = 1 - Math.pow(1 - age / 500.0, 2);
                    double y = h - (h - top) * part;
                    graphics.fillGradient((int) x - 1, (int) y, (int) x + 1, (int) y + 34, a(0xD0FFE0A0), 0x00FF8020);
                    sparkle(graphics, x, y, 3, color);
                    continue;
                }
                double t = (age - 500) / 1100.0;
                double reach = (34 + rand(id + 3, 40)) * (1 - Math.pow(1 - t, 3));
                double dim = t < 0.55 ? 1 : 1 - (t - 0.55) / 0.45;
                if (t < 0.25) disc(graphics, x, top, 26 * (1 - t * 3), 26 * (1 - t * 3), a(alpha(color, 90)));
                int shape = rand(id + 4, 3);
                for (int k = 0; k < 40; k++) {
                    double angle = k * Math.PI / 20;
                    double far = shape == 0 ? reach * (0.45 + 0.55 * (k % 2)) // double sphere
                            : shape == 1 ? reach // ring
                            : reach * (0.45 + 0.55 * Math.abs(Math.cos(angle * 2.5))); // star
                    double px = x + Math.cos(angle) * far, py = top + Math.sin(angle) * far + t * t * 26;
                    line(graphics, x + Math.cos(angle) * far * 0.75, top + Math.sin(angle) * far * 0.75 + t * t * 18,
                            px, py, 1, a(alpha(color, 150 * dim)));
                    if (k % 3 != 0 || (time / 80 + k) % 2 == 0) {
                        graphics.fill((int) px - 1, (int) py - 1, (int) px + 2, (int) py + 2, a(alpha(k % 5 == 0 ? -1 : color, 255 * dim)));
                    }
                }
            }
        }

        /** Gems falling in three layers, the near ones big and fast. */
        private void gemStorm(GuiGraphicsExtractor graphics, long time, int w, int h, double power) {
            ItemStack[] gems = {new ItemStack(Items.DIAMOND), new ItemStack(Items.EMERALD),
                    new ItemStack(Items.AMETHYST_SHARD), new ItemStack(Items.NETHER_STAR)};
            for (int layer = 0; layer < 3; layer++) {
                int count = (int) ((14 - layer * 3) * wild * power);
                double speed = 0.07 + layer * 0.06;
                for (int i = 0; i < count; i++) {
                    long id = seed + i * 31L + layer * 977;
                    double y = (rand(id, h + 60) + time * speed) % (h + 60) - 30;
                    double x = rand(id + 1, w) + Math.sin(time / 400.0 + i) * 8 * (layer + 1);
                    if (layer > 0) line(graphics, x, y - 10 - layer * 10, x, y, 1 + layer, a(0x5066F0FF));
                    item(graphics, gems[i % 4], x, y, 0.6 + layer * 0.55, Math.sin(time / 300.0 + i) * 0.5);
                    if ((time / 110 + i) % 9 == 0) sparkle(graphics, x + 5, y - 5, 3 + layer * 2, 0xFFBFFFFF);
                }
            }
        }

        /** Burning meteors that slam into the ground and throw gold. */
        private void meteors(GuiGraphicsExtractor graphics, long time, int w, int h, double power) {
            ItemStack[] loot = {new ItemStack(Items.GOLD_BLOCK), new ItemStack(Items.EMERALD_BLOCK),
                    new ItemStack(Items.DIAMOND_BLOCK)};
            int count = (int) (4 + wild * 2 * power);
            for (int i = 0; i < count; i++) {
                long age = (time + i * 1300L / count) % 1300;
                long round = (time + i * 1300L / count) / 1300;
                double land = rand(seed + round * 211 + i * 157, w), ground = h - 26;
                if (age < 750) {
                    double part = Math.pow(age / 750.0, 1.4);
                    double x = land - (1 - part) * 150, y = -30 + part * (ground + 30);
                    for (int k = 9; k >= 1; k--) {
                        double flick = Math.sin(time / 40.0 + k + i) * 2;
                        disc(graphics, x - k * 6 + flick, y - k * 8, 11 - k, 11 - k,
                                a(k < 3 ? 0xE0FFF0A0 : k < 6 ? 0xC0FF9A1A : 0x80E0340A));
                    }
                    item(graphics, loot[i % 3], x, y, 1.8, age / 120.0);
                } else {
                    double hit = (age - 750) / 550.0;
                    if (hit < 0.3) disc(graphics, land, ground, 40 * (1 - hit * 2), 18 * (1 - hit * 2), a(0xC0FFF0C0));
                    ring(graphics, land, ground, 10 + hit * 60, 1, a(alpha(0xFFFFAA20, 255 * (1 - hit))));
                    for (int k = 0; k < 12; k++) {
                        double angle = Math.PI * (0.08 + 0.84 * k / 11.0);
                        double px = land + Math.cos(angle) * hit * 75;
                        double py = ground - Math.sin(angle) * hit * 95 + hit * hit * 80;
                        if (k % 2 == 0) coin(graphics, px, py, 4, time / 70.0 + k);
                        else graphics.fill((int) px, (int) py, (int) px + 4, (int) py + 4, a(alpha(0xFFFF7A1A, 255 * (1 - hit))));
                    }
                }
            }
        }

        /** A ring of coins orbiting the sign: the far half goes behind it, the near half in front. */
        private void vortex(GuiGraphicsExtractor graphics, long time, int cx, int cy, int w, double power, boolean front) {
            int arms = level + 2;
            for (int arm = 0; arm < arms; arm++) {
                int count = (int) (30 * power / arms * wild);
                for (int i = 0; i < count; i++) {
                    double angle = time / 520.0 + i * Math.PI * 2 / count + arm * 0.7;
                    double depth = Math.sin(angle);
                    if (depth > 0 != front) continue;
                    double rx = Math.min(w * 0.47, 150 + arm * 26), ry = 46 + arm * 12;
                    double x = cx + Math.cos(angle) * rx, y = cy + depth * ry + (arm - arms / 2.0) * 9;
                    coin(graphics, x, y, 4.5 + depth * 2.5, time / 110.0 + i + arm);
                }
            }
        }

        /** Lightning from the sky into the corners of the sign. */
        private void thunder(GuiGraphicsExtractor graphics, long time, int w, int cx, int cy, int half, double power) {
            int bolts = (int) (2 + power + level);
            for (int b = 0; b < bolts; b++) {
                long age = (time + b * 700L / bolts) % 700;
                long round = (time + b * 700L / bolts) / 700;
                if (age > 260) continue;
                long id = seed + round * 53 + b * 11;
                double x = rand(id, w), y = 0;
                double endX = cx + (b % 2 == 0 ? -half : half), endY = cy - 38 + rand(id + 1, 76);
                for (int k = 1; k <= 7; k++) {
                    double nx = x + (endX - x) / (8 - k) + (k < 7 ? rand(id + k * 3, 34) - 17 : 0);
                    double ny = y + (endY - y) / (8 - k) + (k < 7 ? rand(id + k * 5, 14) - 7 : 0);
                    line(graphics, x, y, nx, ny, 5, a(alpha(THEME[level][0], 130 - age / 3)));
                    line(graphics, x, y, nx, ny, 2, a(alpha(0xFFFFFFFF, 255 - age / 2.0)));
                    x = nx;
                    y = ny;
                }
                disc(graphics, endX, endY, 9 - age / 40, 9 - age / 40, a(0xB0FFFFFF));
            }
        }

        // ------------------------------------------------------- The sign in the middle

        private void backdrop(GuiGraphicsExtractor graphics, long time, int w, int h, int cx, int cy) {
            // Darker edges make the colours pop, the middle of the screen stays clear to play
            int steps = 14;
            for (int i = 0; i < steps; i++) {
                int color = a(alpha(0, (steps - i) * (7 + level * 2)));
                graphics.fill(i * 5, 0, i * 5 + 5, h, color);
                graphics.fill(w - i * 5 - 5, 0, w - i * 5, h, color);
            }
            graphics.fillGradient(0, 0, w, 60, a(0x90000000), 0);
            int rays = 14 + level * 4;
            for (int i = 0; i < rays; i++) {
                int color = level == 2 ? COLORS[i % COLORS.length] : THEME[level][0];
                graphics.pose().pushMatrix();
                graphics.pose().translate(cx, cy);
                graphics.pose().rotate((float) (i * Math.PI * 2 / rays + time / 2400.0));
                graphics.fill(34, -2, w / 2, 2, a(alpha(color, 46)));
                graphics.fill(70, -6, w / 2, 6, a(alpha(color, 22)));
                graphics.pose().popMatrix();
            }
            for (int k = 4; k >= 1; k--) disc(graphics, cx, cy, 40 + k * 32, 24 + k * 17, a(alpha(THEME[level][0], 13)));
            if (level == 2) { // pillars of light on both sides
                for (int side = 0; side < 2; side++) {
                    int x = side == 0 ? w / 12 : w - w / 12;
                    int color = COLORS[(int) (time / 500 + side * 2) % COLORS.length];
                    for (int k = 3; k >= 1; k--) graphics.fill(x - k * 7, 0, x + k * 7, h, a(alpha(color, 26)));
                }
            }
        }

        private void crown(GuiGraphicsExtractor graphics, int x, int y) {
            graphics.fill(x - 17, y - 2, x + 17, y + 6, a(0xFF6B4300));
            graphics.fill(x - 16, y - 1, x + 16, y + 5, a(0xFFFFD700));
            for (int point = -1; point <= 1; point++) {
                for (int k = 0; k < 9; k++) {
                    int half = k / 2 + 1;
                    int px = x + point * 12;
                    graphics.fill(px - half, y - 10 + k, px + half, y - 9 + k, a(0xFFFFD700));
                }
                disc(graphics, x + point * 12, y - 11, 2.5, 2.5, a(point == 0 ? 0xFFFF3355 : 0xFF55DDFF));
            }
        }

        private void sign(GuiGraphicsExtractor graphics, long time, int w, int cx, int cy, int half) {
            var font = Minecraft.getInstance().font;
            int[] theme = THEME[level];
            double in = Math.min(1, Math.max(0, (time - HIT) / 300.0));
            double pop = in < 1 ? 1 + 0.6 * (1 - in) - Math.sin(in * Math.PI) * 0.12 : 1;
            graphics.pose().pushMatrix();
            graphics.pose().translate(cx, cy);
            graphics.pose().scale((float) pop, (float) pop);

            // The plate with a double metal edge
            graphics.fill(-half - 3, -31, half + 3, 46, a(0xFF0A0614));
            graphics.fill(-half - 2, -33, half + 2, 48, a(0xFF0A0614));
            graphics.fill(-half - 1, -31, half + 1, 46, a(theme[0]));
            graphics.fill(-half + 1, -29, half - 1, 44, a(theme[2]));
            graphics.fillGradient(-half + 3, -27, half - 3, 42, a(0xF61E1836), a(0xF609060F));
            graphics.fill(-half + 3, -27, half - 3, -26, a(alpha(theme[1], 120)));
            long shine = time % 1700; // a gleam that sweeps across
            if (shine < 700) {
                int sx = -half + (int) ((half * 2 + 30) * shine / 700.0) - 15;
                for (int k = 0; k < 68; k += 4) {
                    int x = sx - k / 3;
                    if (x > -half + 3 && x + 9 < half - 3) graphics.fill(x, -26 + k, x + 9, -22 + k, a(0x24FFFFFF));
                }
            }
            for (int corner = 0; corner < 4; corner++) { // gems in the corners
                int x = corner % 2 == 0 ? -half : half, y = corner < 2 ? -30 : 45;
                for (int k = -5; k <= 5; k++) {
                    int wide = 5 - Math.abs(k);
                    graphics.fill(x - wide - 1, y + k, x + wide + 1, y + k + 1, a(0xFF0A0614));
                    graphics.fill(x - wide, y + k, x + wide, y + k + 1, a(k < 0 ? theme[1] : theme[0]));
                }
            }

            // The amount rolls up, then lands with a thump
            double part = Math.max(0, Math.min(1, (time - HIT - 100) / (double) (COUNTED - HIT - 100)));
            double shown = part >= 1 ? amount : Math.floor(amount * (1 - Math.pow(1 - part, 3)));
            String money = "$" + AuktionMod.format(shown);
            double land = Math.max(0, 1 - (time - COUNTED) / 260.0);
            float grow = (float) Math.min(3.6 + (time >= COUNTED ? land * 1.2 : 0), (half * 2 - 16.0) / Math.max(1, font.width(money)));
            graphics.pose().pushMatrix();
            graphics.pose().translate(0, -3);
            graphics.pose().scale(grow, grow);
            graphics.centeredText(font, money, 1, -3, a(0xFF003A0A));
            graphics.centeredText(font, money, 0, -4, a(time >= COUNTED && land > 0.4 ? 0xFFFFFFFF : 0xFF5CFF6E));
            graphics.pose().popMatrix();

            // How far this is towards the next tier
            int bar = half - 18;
            graphics.fill(-bar - 1, 15, bar + 1, 21, a(0xFF000000));
            graphics.fill(-bar, 16, bar, 20, a(0xFF2A2440));
            int filled = (int) (bar * 2 * progress * part);
            graphics.fillGradient(-bar, 16, -bar + filled, 20, a(theme[1]), a(theme[0]));
            if (filled > 2) graphics.fill(-bar + filled - 2, 15, -bar + filled, 21, a(0xFFFFFFFF));

            // Who it came from
            String line = font.plainSubstrByWidth(text, half * 2 - 34);
            int left = -font.width(line) / 2 + (payerHead != null ? 8 : 0);
            if (payerHead != null) item(graphics, payerHead, left - 11, 32, 1, 0);
            graphics.text(font, line, left, 28, a(0xFFFFFFFF));
            graphics.pose().popMatrix();

            // A ribbon with the title, its letters dropping in one by one
            String title = TIERS[level];
            float big = (float) Math.min(2.4 + level * 0.3, (w - 30.0) / font.width(title));
            int wide = (int) (font.width(title) * big / 2) + 14, top = cy - 52;
            if (time > HIT - 100) {
                for (int side = -1; side <= 1; side += 2) { // ribbon tails
                    for (int k = 0; k < 20; k++) {
                        int x = cx + side * (wide + k);
                        int notch = k > 12 ? k - 12 : 0;
                        graphics.fill(Math.min(x, x + side), top - 7, Math.max(x, x + side), top + 9 - notch, a(theme[2]));
                        graphics.fill(Math.min(x, x + side), top + 9 + notch, Math.max(x, x + side), top + 17, a(theme[2]));
                    }
                }
                graphics.fill(cx - wide - 1, top - 13, cx + wide + 1, top + 14, a(0xFF0A0614));
                graphics.fillGradient(cx - wide, top - 12, cx + wide, top + 13, a(theme[0]), a(theme[2]));
                graphics.fill(cx - wide, top - 12, cx + wide, top - 11, a(theme[1]));
            }
            float x = cx - font.width(title) * big / 2;
            for (int i = 0; i < title.length(); i++) {
                String letter = String.valueOf(title.charAt(i));
                double drop = Math.max(0, Math.min(1, (time - HIT - i * 45) / 220.0));
                if (drop > 0) {
                    double wave = time > COUNTED ? Math.sin(time / 130.0 - i * 0.6) * 2 : 0;
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(x, (float) (top - (1 - drop * drop) * 60 + wave));
                    graphics.pose().scale(big, big);
                    graphics.text(font, letter, 1, -3, a(0xFF1A0A00));
                    graphics.text(font, letter, 0, -4, a(level == 2 ? COLORS[(int) (time / 120 + i) % COLORS.length] : 0xFFFFFFFF));
                    graphics.pose().popMatrix();
                }
                x += font.width(letter) * big;
            }
            if (level == 2 && time > HIT + 400) crown(graphics, cx, top - 20);
        }

        /** Paper that pops out of the sign and then flutters down. */
        private void confetti(GuiGraphicsExtractor graphics, long time, int w, int h, int cx, int cy, int count) {
            for (int i = 0; i < count; i++) {
                long age = time - HIT - (i % 3 == 0 ? 0 : rand(i, 900));
                if (age < 0) continue;
                double t = age / 1000.0;
                double x, y;
                if (i % 3 == 0 && t < 2.2) { // the first pop
                    double angle = rand(seed + i, 628) / 100.0, speed = 90 + rand(seed + i * 3, w / 2);
                    double slow = 1 - Math.exp(-t * 2.2);
                    x = cx + Math.cos(angle) * speed * slow;
                    y = cy + Math.sin(angle) * speed * slow * 0.7 + t * t * 40;
                } else {
                    x = rand(seed + i * 5, w) + Math.sin(time / 260.0 + i) * 14;
                    y = (rand(i * 11, h) + age * (0.05 + i % 5 * 0.012)) % h;
                }
                int wide = Math.max(1, (int) Math.abs(Math.sin(time / 120.0 + i) * 5));
                graphics.fill((int) x, (int) y, (int) x + wide, (int) y + 3, a(COLORS[i % COLORS.length]));
            }
        }

        /** How much the big money window is shrunk, so it only takes a small corner of the screen. */
        static float size(int screenW, int screenH) {
            return (float) Math.min(0.42, Math.min((screenW - 16) / 340.0, screenH * 0.3 / 170));
        }

        /** spot is where the player put the window, as a share of the free space. */
        void draw(GuiGraphicsExtractor graphics, double[] spot) {
            long now = System.currentTimeMillis();
            if (now >= endsAt) return;
            long time = now - startedAt;
            // Everything plays inside a small window at the top, the rest of the screen stays free
            int screenW = graphics.guiWidth(), screenH = graphics.guiHeight();
            int w = 340, h = 170;
            float small = size(screenW, screenH);
            int boxW = (int) (w * small), boxH = (int) (h * small), boxX = (int) Math.round(spot[0] * (screenW - boxW)),
                    boxY = (int) Math.round(spot[1] * (screenH - boxH));
            var font = Minecraft.getInstance().font;
            double power = new double[]{0.6, 1, 1.6}[power()] * (0.85 + boost * 0.3);
            fade = Math.max(0, Math.min(1, Math.min(time / 250.0, (endsAt - now) / 600.0)));
            int half = Math.min(132, w / 2 - 26);
            int cx = w / 2;
            int cy = 88 - (int) ((1 - Math.min(1, (endsAt - now) / 600.0)) * 40);

            graphics.fill(boxX - 1, boxY - 1, boxX + boxW + 1, boxY + boxH + 1, a(alpha(THEME[level][0], 200)));
            graphics.fill(boxX, boxY, boxX + boxW, boxY + boxH, a(0xC00C0818));
            graphics.enableScissor(boxX, boxY, boxX + boxW, boxY + boxH);
            graphics.pose().pushMatrix();
            graphics.pose().translate(boxX, boxY);
            graphics.pose().scale(small, small);
            window(graphics, time, w, h, cx, cy, half, power * 0.6, font);
            graphics.pose().popMatrix();
            graphics.disableScissor();
        }

        private void window(GuiGraphicsExtractor graphics, long time, int w, int h, int cx, int cy, int half,
                double power, net.minecraft.client.gui.Font font) {
            backdrop(graphics, time, w, h, cx, cy);

            if (time < HIT) { // one huge coin falls out of the sky
                double part = time / (double) HIT;
                double y = -40 + (cy + 40) * part * part;
                for (int k = 1; k < 6; k++) disc(graphics, cx, y - k * 14, 22 - k * 3, 22 - k * 3, alpha(THEME[level][1], 90 - k * 14));
                coin(graphics, cx, y, 24, time / 60.0);
                return;
            }
            long since = time - HIT;

            for (int show : shows) {
                if (show == 0) fountain(graphics, since, w, h, power);
                else if (show == 1) finale(graphics, since, w, h, power);
                else if (show == 2) gemStorm(graphics, since, w, h, power);
                else if (show == 3) meteors(graphics, since, w, h, power);
                else if (show == 4) vortex(graphics, since, cx, cy + 36, w, power, false);
            }

            // The impact: rings and coins blown in every direction
            if (since < 900) {
                for (int k = 0; k < 3; k++) {
                    long age = since - k * 110;
                    if (age > 0) ring(graphics, cx, cy, age * 0.55, 2, a(alpha(k == 1 ? -1 : THEME[level][0], 230 - age / 3.5)));
                }
            }
            if (since < 1500) {
                int count = (int) (16 * wild);
                double t = since / 1000.0;
                for (int i = 0; i < count; i++) {
                    double angle = i * 2.39996, speed = 110 + rand(seed + i, 260);
                    coin(graphics, cx + Math.cos(angle) * speed * t, cy + Math.sin(angle) * speed * t * 0.7 + 260 * t * t,
                            3 + i % 4, since / 80.0 + i);
                }
            }

            // Paper goes behind the sign, so the numbers stay easy to read
            if (is("confetti")) confetti(graphics, time, w, h, cx, cy, (int) Math.min(420, 70 * wild * power * (level + 1)));
            sign(graphics, time, w, cx, cy, half);

            if (shows.contains(4)) vortex(graphics, since, cx, cy + 36, w, power, true); // passes under the sign
            if (shows.contains(5)) thunder(graphics, since, w, cx, cy, half, power);

            // Twinkles around the sign once the number has landed
            long landed = time - COUNTED;
            if (landed > 0) {
                for (int i = 0; i < 16; i++) {
                    long age = (landed + i * 137L) % 800, round = (landed + i * 137L) / 800;
                    double x = cx - half - 24 + rand(i * 31 + round, half * 2 + 48);
                    double y = cy - 58 + rand(i * 17 + round * 7, 118);
                    sparkle(graphics, x, y, Math.sin(age / 800.0 * Math.PI) * 6, THEME[level][1]);
                }
                if (landed < 500) ring(graphics, cx, cy, 60 + landed * 0.45, 1, a(alpha(THEME[level][1], 220 - landed / 2.5)));
            }

            // One soft flash on impact that fades out, never a strobe
            if (is("flash") && since < 350) {
                graphics.fill(0, 0, w, h, alpha(THEME[level][1], (350 - since) / 350.0 * (60 + level * 30)));
            }
            if (!shows.isEmpty() && time > COUNTED) {
                String name = SHOWS[shows.get((int) (time / 1600 % shows.size()))];
                graphics.centeredText(font, name, cx, cy + 56, a(alpha(THEME[level][1], 220)));
            }
        }
    }

    /** Reads payment messages. Only whole lines count, so chat like "Bob: Al paid you $5" is ignored. */
    static class Money {
        record Payment(boolean received, String name, double amount, double tax) {}

        private static final String NAME = "(?<name>\\.?\\w{1,16})";
        // Whatever stands between the words and the digits: $, a space, or a special money symbol
        private static final String SYMBOL = "[^0-9A-Za-z]{0,4}";
        private static final String NUMBER = "\\d[\\d,]*(?:\\.\\d+)? ?(?:[kmbtKMBT](?![A-Za-z]))?";
        private static final String AMOUNT = SYMBOL + "(?<amount>" + NUMBER + ")";
        // A rank like [VIP] or a few symbols may stand in front. Player chat has more than that.
        private static final String PREFIX = "(?:\\[[^\\]:]{1,16}\\] ?|[^\\p{L}\\p{N}:._$\\[<]{1,4} ?)?";
        private static final Pattern[] RECEIVED = {
                line(NAME + " (?:has )?paid you " + AMOUNT),
                line("you were paid " + AMOUNT + " by " + NAME),
                line("you (?:have )?received " + AMOUNT + " from " + NAME)
        };
        private static final Pattern SENT = line("you (?:have )?paid " + NAME + " " + AMOUNT
                + "(?: \\(\\+" + SYMBOL + "(?<tax>" + NUMBER + ") tax\\))?");
        // Auction house or shop: "You bought 64 Stone for $ 1.2K". The item can be any words.
        private static final Pattern BOUGHT = line("you (?:have )?bought .{1,80}? for " + AMOUNT
                + "(?: \\(\\+" + SYMBOL + "(?<tax>" + NUMBER + ") tax\\))?");
        // After /sell the message is only the money, like "$ 1.2K" or "+$ 64"
        private static final Pattern SALE = Pattern.compile("^\\+? ?[^0-9A-Za-z+ ]{1,3} ?\\+?(?<amount>" + " ?" + NUMBER + ")$");
        // Other ways to gain or lose money. These need a real $ sign, so "You got 5 Diamonds" never counts.
        private static final String DOLLARS = "\\$ ?(?<amount>" + NUMBER + ")(?![A-Za-z0-9])";
        private static final String REST = "(?:[ ,.!(].{0,80})?";
        private static final Pattern BUYER = other(NAME + " (?:has )?(?:bought|purchased) your .{1,80}? for " + DOLLARS);
        private static final Pattern[] GAINED = {
                other("you (?:have )?(?:received|earned|got|won|gained|collected|claimed|were given|were refunded) " + DOLLARS),
                other("you (?:have )?(?:sold|delivered) .{1,80}? (?:for|and (?:received|earned|got)) " + DOLLARS),
                other("your .{1,80}? (?:sold|was bought|has been bought|has sold)(?: by [.\\w]{1,17})? for " + DOLLARS),
                other("(?:refunded|sold) .{0,60}?" + DOLLARS)
        };
        private static final Pattern[] LOST = {
                other("you (?:have )?(?:spent|lost|paid) " + DOLLARS),
                other("you (?:have )?(?:bought|purchased|placed|created|ordered|upgraded|rented) .{1,80}? (?:for|costing) " + DOLLARS),
                other("(?:-|you were charged |you were fined )" + DOLLARS)
        };

        private static Pattern other(String body) {
            return Pattern.compile("^" + PREFIX + body + REST + "$", Pattern.CASE_INSENSITIVE);
        }

        // Some servers write with small capital letters; these are the ones for a to z
        private static final String SMALL = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";

        private static Pattern line(String body) {
            return Pattern.compile("^" + PREFIX + body + "[.!]?$", Pattern.CASE_INSENSITIVE);
        }

        /** Removes color codes, fancy letters and double spaces. */
        static String clean(String text) {
            String plain = Normalizer.normalize(text.replaceAll("§.", ""), Normalizer.Form.NFKC);
            StringBuilder out = new StringBuilder();
            for (char c : plain.toCharArray()) {
                int i = SMALL.indexOf(c);
                out.append(i >= 0 ? (char) ('a' + i) : c == 'ꞯ' ? 'q' : c);
            }
            return out.toString().replaceAll("\\s+", " ").trim();
        }

        /** Returns null if the line is not a payment. */
        static Payment read(String text) {
            String line = clean(text);
            for (Pattern pattern : RECEIVED) {
                Matcher m = pattern.matcher(line);
                if (m.matches()) return new Payment(true, m.group("name"), amount(m.group("amount")), 0);
            }
            Matcher m = SENT.matcher(line);
            if (m.matches()) return new Payment(false, m.group("name"), amount(m.group("amount")), tax(m));
            m = BOUGHT.matcher(line);
            // A purchase has no player name
            if (m.matches()) return new Payment(false, "", amount(m.group("amount")), tax(m));
            m = BUYER.matcher(line);
            if (m.matches()) return new Payment(true, m.group("name"), amount(m.group("amount")), 0);
            for (Pattern pattern : GAINED) {
                m = pattern.matcher(line);
                if (m.matches()) return new Payment(true, "", amount(m.group("amount")), 0);
            }
            for (Pattern pattern : LOST) {
                m = pattern.matcher(line);
                if (m.matches()) return new Payment(false, "", amount(m.group("amount")), 0);
            }
            return null;
        }

        /** The money in a /sell message, or 0 if the line is something else. */
        static double sale(String text) {
            Matcher m = SALE.matcher(clean(text));
            return m.matches() ? amount(m.group("amount")) : 0;
        }

        private static double tax(Matcher m) {
            return m.group("tax") == null ? 0 : amount(m.group("tax"));
        }

        static double amount(String s) {
            s = s.replace(",", "").replace(" ", "").toLowerCase();
            int unit = "kmbt".indexOf(s.charAt(s.length() - 1));
            if (unit >= 0) s = s.substring(0, s.length() - 1);
            return Double.parseDouble(s) * Math.pow(1000, unit + 1);
        }
    }

    /** Reads Twitch and YouTube live chat and collects everyone who types the code word and their IGN. */
    static class Giveaway {
        static final Pattern TWITCH = Pattern.compile("^:(\\w+)!\\S+ PRIVMSG #\\S+ :(.*)$");

        final Properties settings = new Properties();
        final Map<String, String> entries = new ConcurrentHashMap<>();
        private final Path file;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        private volatile int session;
        private volatile SSLSocket twitchSocket;
        volatile boolean open;
        /** True when the join timer has run out and the show is about to start. */
        volatile boolean soon;
        private volatile long closesAt;
        static final int[] JOIN_TIMES = {30, 60, 90, 120, 180, 240, 300, 360, 420, 480, 540, 600};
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
            closesAt = System.currentTimeMillis() + joinSeconds() * 1000L;
            open = true;
            int id = session;
            String channel = get("twitch").toLowerCase().replace("#", "");
            if (!channel.isEmpty()) run(() -> twitch(channel, id));
            if (!get("video").isEmpty() && !get("apikey").isEmpty()) run(() -> youtube(id));
        }

        void stop() {
            open = false;
            soon = false;
            session++;
            twitchStatus = youtubeStatus = "off";
            try {
                if (twitchSocket != null) twitchSocket.close();
            } catch (IOException e) {
                // Already closed
            }
        }

        int joinSeconds() {
            try {
                return Math.max(10, Math.min(600, Integer.parseInt(get("jointime"))));
            } catch (NumberFormatException e) {
                return 60;
            }
        }

        void nextJoinTime() {
            int now = joinSeconds(), next = JOIN_TIMES[0];
            for (int time : JOIN_TIMES) {
                if (time > now) {
                    next = time;
                    break;
                }
            }
            set("jointime", String.valueOf(next));
        }

        static String clock(int seconds) {
            return seconds / 60 + ":" + (seconds % 60 < 10 ? "0" : "") + seconds % 60;
        }

        int secondsLeft() {
            return (int) Math.max(0, (closesAt - System.currentTimeMillis() + 999) / 1000);
        }

        /** Closes the entries when the time is up. True only the moment that happens. */
        boolean tick() {
            if (!open || System.currentTimeMillis() < closesAt) return false;
            stop();
            soon = true;
            return true;
        }

        int winners() {
            try {
                return Math.max(1, Math.min(10, Integer.parseInt(get("winners"))));
            } catch (NumberFormatException e) {
                return 1;
            }
        }

        static final String[] GAMES = {"Ice Boat", "Anvil Drop", "Lava Rising", "Boss Arena", "TNT Run", "Warden",
                "Block Party", "UFO Invasion", "Shark Attack", "Sumo Knockoff", "Lucky Wheel", "Elytra Race"};

        boolean randomGame() {
            return get("game").equals("random");
        }

        /** The game for the next show. */
        int pickGame() {
            return randomGame() ? (int) (Math.random() * GAMES.length) : game();
        }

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
            if (id != session || !open || System.currentTimeMillis() >= closesAt) return;
            // Expected: "<code word> <Minecraft name>"
            String[] parts = text.trim().split("\\s+");
            if (parts.length != 2 || !parts[0].equalsIgnoreCase(get("word"))) return;
            String ign = parts[1];
            // Java names, or Bedrock names that start with a dot
            if (!ign.matches("[A-Za-z0-9_]{3,16}|\\.[A-Za-z0-9_]{2,16}")) return;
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

    /** Drag the boxes to where you want them. */
    static class MoveScreen extends Screen {
        private final String[] NAMES = {"TODAY'S PROFIT", "AUCTION", "SONG"};
        private final String[] VALUES = {"+$0", "$1,000,000", ""};
        private static final Item[] ICONS = {Items.EMERALD, Items.DIAMOND, Items.JUKEBOX};
        private static final int[] COLORS = {0xFF55FF55, 0xFFFFD700, 0xFF1DB954};

        private final Hud hud;
        private int dragged = -1;
        private double grabX, grabY;

        MoveScreen(Hud hud, String today) {
            super(Component.literal("Move boxes"));
            this.hud = hud;
            VALUES[Hud.MONEY] = today;
        }

        @Override
        protected void init() {
            addRenderableWidget(Button.builder(Component.literal("Reset positions"), b -> hud.reset())
                    .bounds(width / 2 - 102, height / 2, 100, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose())
                    .bounds(width / 2 + 2, height / 2, 100, 20).build());
        }

        private int boxX(int box) {
            return (int) Math.round(hud.positions[box][0] * (width - Hud.width(font, NAMES[box], VALUES[box])));
        }

        private int boxY(int box) {
            return (int) Math.round(hud.positions[box][1] * (height - Hud.HEIGHT));
        }

        private int bigW() {
            return (int) (340 * Effects.size(width, height));
        }

        private int bigH() {
            return (int) (170 * Effects.size(width, height));
        }

        private int bigX() {
            return (int) Math.round(hud.positions[Hud.BIG][0] * (width - bigW()));
        }

        private int bigY() {
            return (int) Math.round(hud.positions[Hud.BIG][1] * (height - bigH()));
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            for (int box = Hud.AUCTION; box >= Hud.MONEY; box--) {
                int x = boxX(box);
                int y = boxY(box);
                if (event.x() >= x && event.x() < x + Hud.width(font, NAMES[box], VALUES[box])
                        && event.y() >= y && event.y() < y + Hud.HEIGHT) {
                    dragged = box;
                    grabX = event.x() - x;
                    grabY = event.y() - y;
                    return true;
                }
            }
            if (event.x() >= bigX() && event.x() < bigX() + bigW() && event.y() >= bigY() && event.y() < bigY() + bigH()) {
                dragged = Hud.BIG;
                grabX = event.x() - bigX();
                grabY = event.y() - bigY();
                return true;
            }
            return super.mouseClicked(event, doubleClick);
        }

        @Override
        public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
            if (dragged < 0) return super.mouseDragged(event, dx, dy);
            int w = dragged == Hud.BIG ? bigW() : Hud.width(font, NAMES[dragged], VALUES[dragged]);
            int h = dragged == Hud.BIG ? bigH() : Hud.HEIGHT;
            hud.positions[dragged][0] = Math.max(0, Math.min(1, (event.x() - grabX) / (width - w)));
            hud.positions[dragged][1] = Math.max(0, Math.min(1, (event.y() - grabY) / (height - h)));
            return true;
        }

        @Override
        public boolean mouseReleased(MouseButtonEvent event) {
            if (dragged >= 0) {
                dragged = -1;
                hud.save();
            }
            return super.mouseReleased(event);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            graphics.fill(bigX() - 1, bigY() - 1, bigX() + bigW() + 1, bigY() + bigH() + 1, 0xFFFFD700);
            graphics.fill(bigX(), bigY(), bigX() + bigW(), bigY() + bigH(), 0xE00C0818);
            graphics.centeredText(font, "BIG MONEY", bigX() + bigW() / 2, bigY() + bigH() / 2 - 4, 0xFFFFD700);
            graphics.centeredText(font, "Drag the boxes where you want them", width / 2, height / 2 - 16, 0xFFFFFFFF);
            for (int box = Hud.MONEY; box <= Hud.AUCTION; box++) {
                hud.draw(graphics, font, box, ICONS[box], NAMES[box], VALUES[box], COLORS[box], -1, false);
            }
        }
    }

    /** Ice boat, anvil drop or lava rising. The placing is drawn before the game starts. */
    static class RaceScreen extends Screen {
        static final double MILLIS = 97000;

        /** Moves a late moment so it stays the same number of seconds before the end. */
        private static double late(double at) {
            return 1 - (1 - at) * 50000 / MILLIS;
        }
        private static final double PACE = MILLIS / 18000; // keeps wobbles and pacing at the same speed
        // The show runs longer than MILLIS: the end is played in slow motion
        private double slowFrom() {
            return 1 - (racing() ? 12000 : 9000) / MILLIS; // the boats must still be racing when it starts
        }
        private boolean racing() {
            return game == 0 || game == 11;
        }

        private static final long FAST = 88000, SLOW = 18000, SHOW = FAST + SLOW, HOLD = 3200; // the winner is shown big before the podium
        private long duelAt = -1, photoAt = -1;
        private int lastAlive = -1;
        private static final int INTRO = 4500; // title and 3, 2, 1 before the race
        private static final int[] CONFETTI = {0xFFFF5555, 0xFF55FF55, 0xFF5599FF, 0xFFFFFF55, 0xFFFF55FF, 0xFFFFAA00};

        private record Racer(String name, ItemStack head, int place, double arrives, double phase) {}

        private final List<String> ranking;
        private final int winners;
        private final int game;
        private final List<Racer> racers = new ArrayList<>();
        private final List<ItemStack> heads = new ArrayList<>();
        private long startedAt;
        private boolean announced;
        private int beeps, step;
        private String news = "", leading = "";
        private long newsAt;
        private long lastTick;
        private boolean finished;
        /** One attack of the Warden. It can catch a few players at once. */
        private record Strike(double at, int attack, List<Racer> victims) {}
        private final List<Strike> strikes = new ArrayList<>();
        private String moveCall = "", heardCall = ""; // big texts, drawn above the name tags
        private float moveSize = 1;
        private static final String[] BOSS_MOVES = {"SWORD SLASH", "DASH ATTACK", "BLADE STORM", "LIGHTNING STRIKE", "FIRE SLAM"};
        private static final String[] SHARK_MOVES = {"SHARK BITE", "TENTACLE GRAB", "TIDAL WAVE"};
        private final int[] bossPos = new int[2]; // where the boss is standing right now
        private static final String[] MOVES = {"SONIC BOOM", "GROUND SLAM", "SCULK SPIKES", "SOUL GRAB", "LEAP SMASH"};
        private String boss = "Host";
        private final List<Miss> misses = new ArrayList<>();
        private int missesHeard;

        /** An anvil that lands next to somebody who gets away. */
        private record Miss(double at, double x, double y) {}
        private final java.util.Set<String> warned = new java.util.HashSet<>();
        private final List<String> gone = new ArrayList<>();
        private final java.util.Map<String, ItemStack> podium = new java.util.HashMap<>();

        RaceScreen(List<String> ranking, int winners, int game) {
            super(Component.literal(Giveaway.GAMES[game]));
            this.game = game;
            this.ranking = ranking;
            this.winners = Math.min(winners, ranking.size());
        }

        @Override
        protected void init() {
            addRenderableWidget(Button.builder(Component.literal("Close"), b -> onClose())
                    .bounds(width / 2 - 100, height - 26, 200, 20).build());
            if (startedAt != 0) return; // keep the race going if the window is resized
            startedAt = System.currentTimeMillis();

            // Everybody who joined is in the game; the map grows to make room
            int count = ranking.size();
            Random random = new Random();
            for (int place = 0; place < count; place++) {
                String name = ranking.get(place);
                double arrives = racing() ? finishTime(place, count) : outTime(place, count);
                racers.add(new Racer(name, head(name), place, arrives, random.nextDouble() * Math.PI * 2));
            }
            if (game == 5 || game == 3 || (game >= 6 && game <= 8)) planStrikes(random);
            Collections.shuffle(racers);
            if (game == 10) planWheel();
            var player = net.minecraft.client.Minecraft.getInstance().player;
            boss = player == null ? "Host" : player.getName().getString();
            misses.clear();
            if (game == 1) planMisses(random);
            if (game == 4) planTnt(random);
        }

        /** Puts the losers into groups of one to three that go out together. The final stays one on one. */
        private void planStrikes(Random random) {
            strikes.clear();
            List<Racer> out = new ArrayList<>(racers);
            out.removeIf(r -> r.arrives() > 1);
            out.sort((a, b) -> Double.compare(a.arrives(), b.arrives()));
            int[] sizes = {2, 1, 3, 2, 3, 1};
            int[] group = game == 3 ? new int[]{2, 4, 2} : game == 5 ? new int[]{1, 2, 3}
                    : game == 8 ? new int[]{1, 2, 1} : game == 7 ? new int[]{1} : new int[]{0}; // attacks that reach several players
            int[] alone = game == 3 ? new int[]{0, 1, 0, 3} : game == 5 ? new int[]{0, 4} : new int[]{0};
            int at = 0, turn = random.nextInt(sizes.length), many = random.nextInt(3), single = 0;
            while (at < out.size()) {
                int size = Math.min(sizes[turn++ % sizes.length], out.size() - 1 - at); // the last one is alone
                size = Math.max(1, size);
                double when = out.get(at + size / 2).arrives();
                List<Racer> victims = new ArrayList<>();
                for (int i = at; i < at + size; i++) {
                    Racer r = out.get(i);
                    Racer moved = new Racer(r.name(), r.head(), r.place(), when, r.phase());
                    racers.set(racers.indexOf(r), moved);
                    victims.add(moved);
                }
                at += size;
                int attack = size > 1 ? group[many++ % group.length] : alone[single++ % alone.length];
                strikes.add(new Strike(when, attack, victims));
            }
        }

        private static String names(List<Racer> victims) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < victims.size(); i++) {
                if (i > 0) text.append(i == victims.size() - 1 ? " and " : ", ");
                text.append(victims.get(i).name());
            }
            return text.toString();
        }

        /** Ice boat: the leader and the runner-up fight to the line, the rest trail behind. */
        private double finishTime(int place, int count) {
            if (place < winners) return late(0.955 + 0.035 * place / Math.max(1, winners));
            if (winners == 1 && place == 1) return late(0.975);
            return late(1.06 + 0.25 * place / Math.max(1, count));
        }

        /** Elimination games: everybody else goes out early enough to leave a long final between two. */
        private double outTime(int place, int count) {
            if (place < winners) return 2; // winners never go out
            int losers = count - winners, order = count - 1 - place;
            if (order == losers - 1) return late(0.955);
            return late(0.765) * (order + 1) / (losers - 1); // evenly spread, and the 1v1 stays as long as before
        }

        static ItemStack head(String name) {
            ItemStack head = new ItemStack(Items.PLAYER_HEAD);
            if (name.startsWith(".")) return head; // Bedrock skins can't be looked up by name
            head.set(DataComponents.PROFILE, ResolvableProfile.createUnresolved(name));
            return head;
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        /** Repeats a 16x16 block texture over an area. sheet is the height of the PNG, frame is the animation frame. */
        private static void tile(GuiGraphicsExtractor graphics, String block, int x, int y, int w, int h, int frame, int sheet) {
            Identifier texture = Identifier.withDefaultNamespace("textures/block/" + block + ".png");
            for (int dx = 0; dx < w; dx += 16) {
                for (int dy = 0; dy < h; dy += 16) {
                    graphics.blit(RenderPipelines.GUI_TEXTURED, texture, x + dx, y + dy, 0, frame * 16,
                            Math.min(16, w - dx), Math.min(16, h - dy), 16, sheet);
                }
            }
        }

        private static void big(GuiGraphicsExtractor graphics, ItemStack stack, int x, int y, float scale) {
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, y);
            graphics.pose().scale(scale, scale);
            graphics.item(stack, 0, 0);
            graphics.pose().popMatrix();
        }

        private static void frame(GuiGraphicsExtractor graphics, int x, int y, int w, int h, int color) {
            graphics.fill(x - 1, y - 1, x + w + 1, y, color);
            graphics.fill(x - 1, y + h, x + w + 1, y + h + 1, color);
            graphics.fill(x - 1, y, x, y + h, color);
            graphics.fill(x + w, y, x + w + 1, y + h, color);
        }

        private void banner(GuiGraphicsExtractor graphics, String text) {
            int w = font.width(text) + 40;
            int x = width / 2 - w / 2;
            graphics.fill(x - 3, 6, x + w + 3, 17, 0xF0101022);
            graphics.fillGradient(x, 2, x + w, 21, 0xF03A2C66, 0xF0120E28);
            frame(graphics, x + 1, 3, w - 2, 17, 0xFFFFD700);
            graphics.fill(x + 2, 4, x + w - 2, 5, 0x50FFFFFF);
            for (int side = 0; side < 2; side++) {
                int cx = side == 0 ? x + 10 : x + w - 10;
                for (int k = -3; k <= 3; k++) {
                    int half = 3 - Math.abs(k);
                    graphics.fill(cx - half, 11 + k, cx + half + 1, 12 + k, k < 0 ? 0xFFFFF2A0 : 0xFFE0A800);
                }
            }
            graphics.centeredText(font, text, width / 2, 8, 0xFFFFE066);
        }

        private void sound(SoundEvent event, float volume, float pitch) {
            var player = net.minecraft.client.Minecraft.getInstance().player;
            if (player != null) player.playSound(event, volume, pitch);
        }

        private void huge(GuiGraphicsExtractor graphics, String text, int x, int y, float scale, int color) {
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, y);
            graphics.pose().scale(scale, scale);
            graphics.centeredText(font, text, 0, -4, color);
            graphics.pose().popMatrix();
        }

        private void confetti(GuiGraphicsExtractor graphics, long time, int amount) {
            for (int i = 0; i < amount; i++) {
                int x = Math.floorMod(i * 131 + (int) (Math.sin(time / 300.0 + i) * 10), width);
                int y = Math.floorMod((int) (time / (9 + i % 5 * 3)) + i * 37, height - 30);
                int w = (time / 120 + i) % 3 == 0 ? 1 : 3; // flutters
                graphics.fill(x, y, x + w, y + 3, CONFETTI[i % CONFETTI.length]);
            }
        }

        private void rays(GuiGraphicsExtractor graphics, long time, int x, int y, int color) {
            for (int i = 0; i < 16; i++) {
                graphics.pose().pushMatrix();
                graphics.pose().translate(x, y);
                graphics.pose().rotate((float) (i * Math.PI / 8 + time / 2500.0));
                graphics.fill(16, -4, Math.max(width, height) / 2, 4, color);
                graphics.pose().popMatrix();
            }
        }

        private void shockwave(GuiGraphicsExtractor graphics, int x, int y, double radius, int color) {
            for (int k = 0; k < 64; k++) {
                int px = x + (int) (Math.cos(k * Math.PI / 32) * radius);
                int py = y + (int) (Math.sin(k * Math.PI / 32) * radius * 0.6);
                graphics.fill(px - 1, py - 1, px + 2, py + 2, color);
            }
        }

        private void intro(GuiGraphicsExtractor graphics, long elapsed) {
            int mid = width / 2;
            rays(graphics, elapsed, mid, height / 3, 0x1CFFD700);
            // The title drops in one letter at a time
            String title = Giveaway.GAMES[game].toUpperCase();
            float scale = Math.min(3.4f, (width - 30f) / Math.max(1, font.width(title)));
            double pen = mid - font.width(title) * scale / 2;
            for (int i = 0; i < title.length(); i++) {
                String letter = title.substring(i, i + 1);
                double fall = Math.min(1, Math.max(0, (elapsed - i * 70) / 280.0));
                double bounce = fall < 1 ? (1 - fall * fall) * -90 : Math.sin(elapsed / 160.0 + i) * 2;
                if (fall > 0) {
                    graphics.pose().pushMatrix();
                    graphics.pose().translate((float) pen, (float) (34 + bounce));
                    graphics.pose().scale(scale, scale);
                    graphics.text(font, letter, 0, 0, i % 2 == 0 ? 0xFFFFD700 : 0xFFFFA726);
                    graphics.pose().popMatrix();
                }
                pen += font.width(letter) * scale;
            }
            graphics.centeredText(font, ranking.size() + (ranking.size() == 1 ? " player" : " players") + "  -  "
                    + winners + (winners == 1 ? " winner" : " winners"), mid, 62, 0xFFFFFFFF);
            graphics.centeredText(font, RULES[game], mid, 72, 0xFF7FE8FF);
            // Meet the players: cards that pop in one after another
            int columns = Math.max(3, Math.min(8, (width - 20) / 54));
            int count = Math.min(columns * 2, ranking.size());
            if (ranking.size() > count) { // too many for cards: a wall of every single face
                crowdWall(graphics, elapsed);
                count = 0;
            }
            while (heads.size() < count) heads.add(head(ranking.get(Math.floorMod(heads.size() * 7 + 3, ranking.size()))));
            for (int i = 0; i < count; i++) {
                long age = elapsed - 400 - i * 110L;
                if (age < 0) continue;
                int inRow = Math.min(columns, count - i / columns * columns);
                int x = mid - inRow * 27 + (i % columns) * 54;
                int y = 82 + i / columns * 40 + (age < 160 ? (int) (10 - age / 16) : 0);
                if (y + 36 > height - 58) continue;
                int color = TEAM[i % TEAM.length];
                graphics.fill(x + 2, y, x + 52, y + 36, 0xD0141428);
                graphics.fill(x + 2, y, x + 52, y + 2, color);
                if (age < 120) graphics.fill(x + 2, y, x + 52, y + 36, 0x80FFFFFF);
                big(graphics, heads.get(i), x + 15, y + 3, 1.5f);
                tag(graphics, ranking.get(Math.floorMod(i * 7 + 3, ranking.size())), x + 27, y + 28, 48, 0xFFFFFFFF);
            }
            if (elapsed > INTRO - 3000) {
                long into = elapsed - (INTRO - 3000);
                int number = 3 - (int) (into / 1000);
                float pop = 5 + 6 * Math.max(0, 1 - (into % 1000) / 300f);
                int color = number == 3 ? 0xFFFF5555 : number == 2 ? 0xFFFFAA00 : 0xFFFFFF55;
                int y = Math.min(height - 62, height * 3 / 4);
                graphics.fill(0, 84, width, height - 30, heads.size() > 16 ? 0x60000010 : 0xA0000010); // the cards step back for the countdown
                shockwave(graphics, mid, y, (into % 1000) / 6.0, color);
                huge(graphics, String.valueOf(number), mid, y, pop, color);
                if (beeps < 4 - number) {
                    beeps = 4 - number;
                    sound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1f, 0.6f + beeps * 0.1f);
                    AuktionMod.Sfx.chord(beeps * 2 - 6);
                }
            }
        }

        private void crowdWall(GuiGraphicsExtractor graphics, long elapsed) {
            int top = 84, room = Math.max(20, height - 34 - top), n = ranking.size();
            int size = 32;
            while (size > 4 && ((width - 20) / size) * (room / size) < n) size--;
            int columns = Math.max(1, (width - 20) / size);
            while (heads.size() < n) heads.add(head(ranking.get(heads.size())));
            for (int i = 0; i < n; i++) {
                long age = elapsed - 300 - i * Math.min(60L, 1200L / n);
                if (age < 0) continue;
                int inRow = Math.min(columns, n - i / columns * columns);
                int x = width / 2 - inRow * size / 2 + (i % columns) * size;
                int y = top + i / columns * size + (age < 150 ? (int) (8 - age / 20) : 0);
                float scale = (size - 2) / 12f;
                graphics.fill(x, y + size - 3, x + size - 2, y + size - 1, TEAM[i % TEAM.length]);
                big(graphics, heads.get(i), x - (int) (2 * scale), y - (int) (2 * scale), scale);
            }
        }

        private static final int[] TEAM = {0xFFE5484D, 0xFF3B82F6, 0xFF35C46A, 0xFFF5C21B,
                0xFFB45CF0, 0xFFFF8A3D, 0xFF22C7C7, 0xFFFF6FAE};

        private int playBottom() {
            return height - 56;
        }

        private int trackTop() {
            return 26 + Math.max(40, (playBottom() - 26) / 4);
        }

        private int perRow() {
            return Math.max(2, (width - 16) / 40);
        }

        private int maxTiers() {
            return Math.max(1, Math.min(3, (playBottom() - 26) / 62));
        }

        private static int color(Racer r) {
            return TEAM[Math.floorMod(r.name().hashCode(), TEAM.length)];
        }

        private static int shade(int color, double factor) {
            int red = Math.min(255, (int) ((color >> 16 & 255) * factor));
            int green = Math.min(255, (int) ((color >> 8 & 255) * factor));
            int blue = Math.min(255, (int) ((color & 255) * factor));
            return 0xFF000000 | red << 16 | green << 8 | blue;
        }

        private record Tag(String name, int x, int y, int maxWidth, int color) {}
        private final List<Tag> tags = new ArrayList<>();
        private boolean holdTags;

        /** Draws the collected names, moving any that would land on top of another one. */
        private void placeTags(GuiGraphicsExtractor graphics, double t) {
            holdTags = false;
            java.util.Set<String> duel = new java.util.HashSet<>();
            for (Racer r : finalists(t)) duel.add(r.name());
            List<int[]> used = new ArrayList<>();
            tags.sort((a, b) -> a.y() != b.y() ? Integer.compare(a.y(), b.y()) : Integer.compare(a.x(), b.x()));
            for (Tag tag : tags) {
                String shown = font.plainSubstrByWidth(tag.name(), (int) (tag.maxWidth() / 0.75f));
                int half = (int) (font.width(shown) * 0.75f / 2) + 2;
                int x = Math.max(half, Math.min(width - half, tag.x()));
                int y = tag.y();
                for (int shift : new int[]{0, 9, 18, -9, 27}) {
                    y = tag.y() + shift;
                    boolean free = true;
                    for (int[] box : used) {
                        if (Math.abs(box[0] - x) < box[2] + half && Math.abs(box[1] - y) < 8) free = false;
                    }
                    if (free) break;
                }
                used.add(new int[]{x, y, half});
                tag(graphics, tag.name(), x, y, tag.maxWidth(), duel.contains(tag.name()) ? 0xFFFFD700 : tag.color());
            }
            tags.clear();
        }

        /** Small text with its own centre, for name tags. */
        private void tag(GuiGraphicsExtractor graphics, String name, int x, int y, int maxWidth, int color) {
            if (holdTags) {
                tags.add(new Tag(name, x, y, maxWidth, color));
                return;
            }
            String shown = font.plainSubstrByWidth(name, (int) (maxWidth / 0.75f));
            int half = (int) (font.width(shown) * 0.75f / 2) + 2;
            graphics.fill(x - half + 1, y - 2, x + half - 1, y + 8, 0xC00A0C18);
            graphics.fill(x - half, y - 1, x + half, y + 7, 0xC00A0C18);
            graphics.fill(x - half + 2, y + 7, x + half - 2, y + 8, 0xA0000000 | color & 0xFFFFFF);
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, y);
            graphics.pose().scale(0.75f, 0.75f);
            graphics.centeredText(font, shown, 0, 0, color);
            graphics.pose().popMatrix();
        }

        // ---------------------------------------------------------------- Ice boat

        private void stars(GuiGraphicsExtractor graphics, long elapsed, int bottom) {
            for (int i = 0; i < 60; i++) {
                int x = Math.floorMod(i * 89 + i * i * 7, width);
                int y = Math.floorMod(i * 47, Math.max(1, bottom));
                graphics.fill(x, y, x + 1, y + 1, (elapsed / 400 + i) % 5 == 0 ? 0xFFFFFFFF : 0x80FFFFFF);
            }
        }

        private void aurora(GuiGraphicsExtractor graphics, long elapsed, int y) {
            for (int x = 0; x < width; x += 4) {
                int wave = (int) (Math.sin(x / 47.0 + elapsed / 1100.0) * 8 + Math.sin(x / 19.0 - elapsed / 700.0) * 3);
                graphics.fillGradient(x, y + wave - 14, x + 4, y + wave, 0x0032FFB0, 0x5532FFB0);
                graphics.fillGradient(x, y + wave, x + 4, y + wave + 10, 0x557A5CFF, 0x007A5CFF);
            }
        }

        private void mountains(GuiGraphicsExtractor graphics, double scroll, int base, int span, int tall, int rock) {
            for (int x = 0; x < width; x += 2) {
                double at = x + scroll;
                int index = (int) Math.floor(at / span);
                double inside = at / span - index;
                int peak = tall - Math.floorMod(index * 37, tall / 3 + 1);
                int h = (int) (peak * (1 - Math.abs(inside - 0.5) * 1.8)) + Math.floorMod((int) at / 6 * 13, 4);
                if (h <= 0) continue;
                graphics.fill(x, base - h, x + 2, base, rock);
                int snow = h - (peak - 12);
                if (snow > 0) graphics.fill(x, base - h, x + 2, base - h + snow + Math.floorMod((int) at / 4 * 7, 3), 0xFFE9F4FF);
            }
        }

        /** A boat seen from the side, with a moving paddle and the player's head. */
        /** Where the middle of the ice track is, this far down the hill. */
        private double trackX(double world) {
            double ease = Math.max(0, Math.min(1, (world - 40) / 160));
            double amp = width * 0.14 * ease;
            return width / 2.0 + amp * (Math.sin(world / 150) + 0.4 * Math.sin(world / 61 + 1));
        }

        private int trackHalf() {
            return (int) Math.max(56, Math.min(width * 0.25, 150));
        }

        private void pine(GuiGraphicsExtractor graphics, int x, int y, int size) {
            oval(graphics, x + 4, y + 2, size, size / 3, 0x30203860);
            graphics.fill(x - 1, y - 3, x + 2, y + 2, 0xFF5A3A1C);
            for (int tier = 0; tier < 3; tier++) {
                int half = size - tier * size / 4, base = y - 3 - tier * size * 2 / 3;
                for (int row = 0; row < size; row += 2) {
                    int w = Math.max(1, half * (size - row) / size);
                    graphics.fill(x - w, base - row - 2, x + w, base - row, row > size / 2 ? 0xFF2F6B48 : 0xFF1D4A36);
                }
                graphics.fill(x - half + 1, base - 2, x - half / 3, base, 0xFFF4FAFF);
            }
        }

        /** A boat seen from above, its bow pointing down the hill. */
        private void boat(GuiGraphicsExtractor graphics, Racer r, double x, double y, double lean, double air,
                          long elapsed, boolean moving) {
            int team = color(r);
            float size = (float) (0.82 + air * 0.3);
            oval(graphics, (int) (x + 4 + air * 12), (int) (y + 4 + air * 16), 10, 15, 0x50103860);
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) x, (float) y);
            graphics.pose().rotate((float) lean);
            graphics.pose().scale(size, size);
            double swing = moving ? Math.sin(elapsed / 90.0 + r.phase()) : 0.3;
            for (int side = -1; side <= 1; side += 2) { // oars
                streak(graphics, side * 7, 0, side * 18, -swing * 9, 2, 0xFF6B4423);
                oval(graphics, side * 19, (int) (-swing * 10), 2, 4, 0xFFC89058);
            }
            for (int row = -14; row < 17; row++) { // the hull narrows towards the bow
                int half = row < -11 ? 7 : row < 6 ? 9 : Math.max(1, 9 - (row - 5) * 9 / 12);
                graphics.fill(-half - 1, row, half + 1, row + 1, 0xFF3A2410);
                graphics.fill(-half, row, half, row + 1, row % 4 == 0 ? 0xFFA8743C : 0xFFC89058);
                if (half > 3) {
                    graphics.fill(-half, row, -half + 2, row + 1, team);
                    graphics.fill(half - 2, row, half, row + 1, shade(team, 0.75));
                }
            }
            graphics.fill(-5, -5, 5, 4, shade(team, 0.9));
            graphics.fill(-5, -5, 5, -3, shade(team, 1.35));
            big(graphics, r.head(), -7, -9, 0.9f);
            graphics.pose().popMatrix();
        }

        /** Ice boats racing downhill: the track winds from the top of the screen to the bottom. */
        private void iceRace(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int top = 24, bottom = playBottom(), view = bottom - top, half = trackHalf();
            int start = top + 46;
            double length = view * 18, lead = 0;
            for (Racer r : racers) lead = Math.max(lead, position(r, t));
            // The camera follows the leader and stops when the finish is in view
            double camera = Math.max(0, Math.min(start + lead * length - (top + view * 0.62),
                    start + length - (top + view * 0.72)));

            graphics.enableScissor(0, top, width, bottom); // nothing sticks out over the title or the panel
            graphics.fillGradient(0, top, width, bottom, 0xFFF2F8FF, 0xFFCFE2F6);
            for (int i = 0; i < 90; i++) { // bumps and sparkle in the snow
                int x = noise(i * 7 + 1, width);
                int y = top + Math.floorMod(noise(i * 13 + 5, 2000) - (int) camera, view);
                oval(graphics, x, y, 7 + i % 4 * 3, 2 + i % 3, i % 2 == 0 ? 0x30A8C4E8 : 0x60FFFFFF);
            }
            // The track, one thin slice at a time
            for (int y = top; y < bottom; y += 3) {
                double world = y - start + camera;
                int c = (int) trackX(world);
                int stripe = Math.floorMod((int) world, 48);
                graphics.fill(c - half - 12, y, c + half + 12, y + 3, 0x28306090);
                graphics.fill(c - half - 8, y, c + half + 8, y + 3, 0xFFFFFFFF);
                graphics.fill(c - half - 3, y, c + half + 3, y + 3, Math.floorMod((int) world, 36) < 18 ? 0xFFE5484D : 0xFFF4F8FF);
                graphics.fill(c - half, y, c + half, y + 3, stripe < 24 ? 0xFF9CCBFA : 0xFF93C2F6);
                graphics.fill(c - half, y, c - half + 9, y + 3, 0x503070C0);
                graphics.fill(c + half - 9, y, c + half, y + 3, 0x503070C0);
                graphics.fill(c - half / 2, y, c - half / 2 + 9, y + 3, 0x30FFFFFF);
                graphics.fill(c + half / 3, y, c + half / 3 + 3, y + 3, 0x40FFFFFF);
                if (stripe < 20) graphics.fill(c - 1, y, c + 1, y + 3, 0x90FFFFFF);
            }
            double[] ramps = {0.05, 0.1, 0.16, 0.21, 0.27, 0.33, 0.39, 0.45, 0.51, 0.57, 0.63, 0.69, 0.75, 0.81, 0.87, 0.93};
            for (double ramp : ramps) {
                int y = (int) (start + ramp * length - camera);
                if (y < top - 40 || y > bottom + 20) continue;
                int c = (int) trackX(ramp * length);
                graphics.fillGradient(c - half + 4, y - 14, c + half - 4, y + 10, 0x103A78D8, 0xC03A78D8);
                graphics.fill(c - half + 4, y + 10, c + half - 4, y + 13, 0xFFFFFFFF);
                for (int x = c - half + 18; x < c + half - 12; x += 30) { // arrows pointing downhill
                    int color = (elapsed / 150 + x / 30) % 2 == 0 ? 0xFFFFE066 : 0xFFFFFFFF;
                    for (int k = 0; k < 6; k++) {
                        graphics.fill(x - 6 + k, y - 8 + k, x - 3 + k, y - 5 + k, color);
                        graphics.fill(x + 6 - k - 3, y - 8 + k, x + 6 - k, y - 5 + k, color);
                    }
                }
            }
            int line = (int) (start - camera) - 14;
            if (line > top - 6) { // start line
                int c = (int) trackX(0);
                graphics.fill(c - half, line, c + half, line + 3, 0xFFE5484D);
            }
            int goal = (int) (start + length - camera) + 12;
            if (goal < bottom + 40) {
                int c = (int) trackX(length);
                for (int x = c - half; x < c + half; x += 6) {
                    for (int row = 0; row < 2; row++) graphics.fill(x, goal + row * 6, Math.min(c + half, x + 6), goal + row * 6 + 6,
                            ((x - c + half) / 6 + row) % 2 == 0 ? 0xFFFFFFFF : 0xFF14141C);
                }
                for (int side = -1; side <= 1; side += 2) {
                    int px = c + side * (half + 8);
                    graphics.fill(px - 2, goal - 30, px + 2, goal + 12, 0xFF6A6A78);
                    graphics.fill(px - 2, goal - 30, px + side * 18, goal - 18, 0xFFE5484D);
                }
                graphics.fill(c - 26, goal + 15, c + 26, goal + 27, 0xFFE5484D);
                graphics.centeredText(font, "FINISH", c, goal + 17, 0xFFFFFFFF);
                for (int i = 0; i < 40; i++) { // fans waiting at the line
                    int side = i % 2 == 0 ? -1 : 1;
                    int x = c + side * (half + 16 + i % 4 * 8), y = goal - 30 + noise(i * 3, 60);
                    int jump = (int) (Math.abs(Math.sin(elapsed / 150.0 + i)) * 4);
                    graphics.fill(x - 2, y - 7 - jump, x + 3, y - jump, TEAM[i % TEAM.length]);
                    graphics.fill(x - 2, y - 11 - jump, x + 3, y - 7 - jump, 0xFFD9A27A);
                }
            }
            // Trees on both banks
            int first = (int) Math.floor((camera - 80) / 34);
            for (int k = first; k < first + view / 34 + 6; k++) {
                int y = (int) (start + k * 34 - camera);
                if (y < top + 20 || y > bottom + 6) continue;
                for (int side = -1; side <= 1; side += 2) {
                    for (int deep = 0; deep < 3; deep++) {
                        int seed = Math.floorMod(k * 31 + side * 7 + deep * 101, 997);
                        int x = (int) trackX(k * 34) + side * (half + 26 + deep * 34 + noise(seed, 18));
                        if (x > -10 && x < width + 10) pine(graphics, x, y + noise(seed + 3, 16), 7 + noise(seed + 9, 5));
                    }
                }
            }
            List<double[]> order = new ArrayList<>();
            int n = racers.size();
            for (int i = 0; i < n; i++) {
                Racer r = racers.get(i);
                double travelled = position(r, t) * length;
                if (t > r.arrives()) travelled += Math.min(34, (t - r.arrives()) * MILLIS / 25); // glides past the line
                double lane = n == 1 ? 0 : (i + 0.5) / n * 2 - 1;
                double weave = t > 0 && t < r.arrives() ? Math.sin(t * 24 * PACE + r.phase()) * 0.09 : 0;
                double x = trackX(travelled) + (lane * 0.8 + weave) * half;
                double y = start + travelled - camera - (i % 2) * (n > 8 ? 16 : 6);
                order.add(new double[]{x, y, i, travelled});
            }
            order.sort((a, b) -> Double.compare(a[1], b[1]));
            for (double[] p : order) {
                Racer r = racers.get((int) p[2]);
                double x = p[0], y = p[1], travelled = p[3];
                boolean moving = t < r.arrives() && t > 0;
                double air = 0;
                for (double ramp : ramps) {
                    double past = travelled - ramp * length;
                    if (past >= 0 && past < 70) air = Math.sin(past / 70 * Math.PI);
                }
                double lean = -Math.atan2(trackX(travelled + 16) - trackX(travelled - 16), 32);
                where.put(r.name(), new int[]{(int) x, (int) y + 8});
                if (y < top + 12 || y > bottom - 4) { // too far behind or ahead: an arrow shows them
                    boolean above = y < top + 12;
                    int edge = above ? top + 6 : bottom - 6;
                    graphics.fill((int) x - 3, edge - 3, (int) x + 3, edge + 3, color(r));
                    tag(graphics, r.name(), (int) x, edge - (above ? -6 : 14), 54, 0xC0FFFFFF);
                    continue;
                }
                boolean fast = false;
                if (moving && t > 0.02 && position(r, t) < 0.98) {
                    fast = (position(r, t + 0.004) - position(r, t)) / 0.004 * r.arrives() >= 1.45;
                }
                if (moving) {
                    for (int k = 0; k < 18; k++) { // spray thrown up behind
                        int age = (int) ((elapsed / 6 + k * 23 + (int) (r.phase() * 50)) % 100);
                        int side = k % 2 == 0 ? -1 : 1;
                        int px = (int) x + side * (5 + age / 8), py = (int) y - 12 - age / 3;
                        graphics.fill(px, py, px + 3, py + 3, ((235 - age * 2) << 24) | 0xFFFFFF);
                    }
                    streak(graphics, x - 6, y - 46, x - 5, y - 14, 2, 0x70FFFFFF);
                    streak(graphics, x + 6, y - 46, x + 5, y - 14, 2, 0x70FFFFFF);
                    if (fast) {
                        for (int k = -1; k <= 1; k++) {
                            int flame = 10 + (int) ((elapsed / 40 + k * 7 + 14) % 12);
                            graphics.fill((int) x + k * 4 - 2, (int) y - 15 - flame, (int) x + k * 4 + 2, (int) y - 13,
                                    k == 0 ? 0xE0FFD040 : 0xC0FF7A1A);
                        }
                    }
                }
                boat(graphics, r, x, y, lean, air, elapsed, moving);
                if (air > 0.7 && (int) p[2] % 4 == 0) graphics.text(font, "WOOO!", (int) x + 12, (int) y - 20, 0xFF2060C0);
                tag(graphics, r.name(), (int) x, (int) y + 19, 60, r.place() < winners && !moving && t > 0 ? 0xFFFFD700 : 0xFFFFFFFF);
                if (t > 0.03 && position(r, t) >= lead) {
                    graphics.fill((int) x - 6, (int) y - 20, (int) x + 7, (int) y - 17, 0xFFFFC400);
                    for (int k = 0; k < 3; k++) graphics.fill((int) x - 6 + k * 5, (int) y - 24, (int) x - 3 + k * 5, (int) y - 20, 0xFFFFC400);
                }
            }
            for (int i = 0; i < 60; i++) { // falling snow
                int x = Math.floorMod(i * 97 + (int) (Math.sin(elapsed / 500.0 + i) * 8), width);
                int y = top + Math.floorMod((int) (elapsed / (20 + i % 4 * 9)) + i * 53, view - 3);
                int size = 1 + (i % 7 == 0 ? 1 : 0);
                graphics.fill(x, y, x + size + 1, y + size + 1, 0xC0FFFFFF);
            }
            graphics.disableScissor();
        }

        // ---------------------------------------------------- Anvil drop and lava

        /** A small standing player: the head on a body in the team colour. */
        /** A player's body with outline, shaded armour, belt, hands and shoes. The head is drawn on top by the caller. */
        private void sprite(GuiGraphicsExtractor graphics, int team, int x, int feet, int liftLeft, int liftRight,
                            int armLeft, int armRight) {
            // Drawn on a grid twice as fine, so there is room for details
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, feet);
            graphics.pose().scale(0.5f, 0.5f);
            int ll = liftLeft * 2, lr = liftRight * 2, al = armLeft * 2, ar = armRight * 2;
            int edge = 0xFF0A0A12, pants = 0xFF35407A, skin = 0xFFD9A27A, boot = 0xFF4A4A58;
            int light = shade(team, 1.35), dark = shade(team, 0.6);
            int wave = (int) Math.round(Math.sin(System.currentTimeMillis() / 130.0 + x) * 2);
            for (int k = 0; k < 8; k++) { // a cape that flutters behind
                int half = 9 + k / 2, sway = wave * k / 4;
                graphics.fill(-half + sway - 1, -23 + k * 2, half + sway + 1, -20 + k * 2, edge);
                graphics.fill(-half + sway, -23 + k * 2, half + sway, -21 + k * 2, k % 2 == 0 ? dark : shade(team, 0.48));
            }
            for (int side = 0; side < 2; side++) { // legs and boots
                int lx = side == 0 ? -7 : 1, lift = side == 0 ? ll : lr;
                graphics.fill(lx - 1, -12, lx + 7, -lift + 2, edge);
                graphics.fill(lx, -11, lx + 6, -lift, side == 0 ? pants : shade(pants, 0.75));
                graphics.fill(lx, -11, lx + 1, -lift, shade(pants, 1.3));
                graphics.fill(lx, -lift - 4, lx + 6, -lift, boot);
                graphics.fill(lx, -lift - 4, lx + 6, -lift - 3, 0xFF8A8A9C);
            }
            graphics.fill(-8, -25, 8, -9, edge); // chest plate
            graphics.fillGradient(-7, -24, 7, -12, light, dark);
            graphics.fill(-7, -24, -5, -13, shade(team, 1.6));
            graphics.fill(-1, -22, 1, -13, dark);
            graphics.fill(-5, -21, -2, -18, 0xB0FFFFFF);
            graphics.fill(-7, -12, 7, -10, 0xFF3A2A14);
            graphics.fill(-2, -13, 2, -9, 0xFFFFD700);
            graphics.fill(-1, -12, 1, -10, 0xFFFFF4B0);
            for (int side = 0; side < 2; side++) { // arms with shoulder guards
                int left = side == 0 ? -12 : 6, arm = side == 0 ? al : ar;
                graphics.fill(left - 1, -25 + arm, left + 7, -8 + arm, edge);
                graphics.fill(left, -24 + arm, left + 6, -20 + arm, light);
                graphics.fill(left, -24 + arm, left + 6, -23 + arm, 0xFFFFFFFF);
                graphics.fill(left + 1, -20 + arm, left + 5, -14 + arm, side == 0 ? team : dark);
                graphics.fill(left + 1, -14 + arm, left + 5, -9 + arm, side == 0 ? skin : shade(skin, 0.8));
            }
            graphics.pose().popMatrix();
        }

        private void figure(GuiGraphicsExtractor graphics, Racer r, int x, int feet, boolean scared, long elapsed) {
            int team = color(r);
            int shake = scared ? (int) Math.round(Math.sin(elapsed / 25.0)) : 0;
            x += shake;
            sprite(graphics, team, x, feet - 2, 0, 0, scared ? -6 : 0, scared ? -6 : 0);
            big(graphics, r.head(), x - 7, feet - 25, 0.9f);
            if (scared) graphics.text(font, "!", x + 8, feet - 24, 0xFFFF5555);
        }

        private void anvil(GuiGraphicsExtractor graphics, int x, int y) {
            graphics.fill(x - 10, y - 1, x + 10, y + 5, 0xFF121216); // outline
            graphics.fill(x - 5, y + 4, x + 5, y + 9, 0xFF121216);
            graphics.fill(x - 8, y + 7, x + 8, y + 12, 0xFF121216);
            graphics.fill(x - 9, y, x + 9, y + 4, 0xFF5A5A62);
            graphics.fill(x - 9, y, x + 9, y + 1, 0xFF9A9AA6);
            graphics.fill(x - 4, y + 4, x + 4, y + 8, 0xFF3A3A42);
            graphics.fill(x - 7, y + 8, x + 7, y + 11, 0xFF4A4A52);
            graphics.fill(x - 7, y + 8, x + 7, y + 9, 0xFF77777F);
            graphics.fill(x - 7, y + 1, x - 2, y + 2, 0xFFE0E0EA); // glint
            graphics.fill(x + 6, y + 1, x + 9, y + 4, 0xFF44444C);
        }

        /** Where racer number i stands: {x, top of its tier, height of the tier, tier}. */
        private int[] spot(int i) {
            int row = perRow();
            int tiers = Math.max(1, (racers.size() + row - 1) / row);
            int each = (racers.size() + tiers - 1) / tiers;
            int tier = i / each;
            int inTier = Math.min(each, racers.size() - tier * each);
            int gap = Math.min(64, (width - 16) / Math.max(1, inTier));
            int x = width / 2 - gap * inTier / 2 + gap / 2 + (i % each) * gap;
            int tall = Math.min(110, (playBottom() - 26) / tiers);
            int top = 26 + (playBottom() - 26 - tall * tiers) / 2 + tier * tall;
            return new int[]{x, top, tall, tier, gap, tiers};
        }

        // ------------------------------------------------------- Drama

        /** The one who goes out last (or the first boat), who gets the big finish. */
        private Racer finisher() {
            Racer last = null;
            for (Racer r : racers) {
                if (racing() ? r.place() == 0 : r.arrives() <= 1 && (last == null || r.arrives() > last.arrives())) last = r;
            }
            return last;
        }

        /** Slow motion look and the special finishing move of each game. */
        private void cinema(GuiGraphicsExtractor graphics, double t, long elapsed) {
            Racer last = finisher();
            if (last != null && !racing() && racers.indexOf(last) >= 0) {
                double left = (last.arrives() - t) * MILLIS;
                if (game == 1 && left > 0 && left < 900) { // a giant anvil for the last one
                    double[] at = run(last, t);
                    int x = screenX(at[0]), y = screenY(at[1]);
                    oval(graphics, x, y, (int) (34 - left / 40), (int) (12 - left / 100), 0x80000000);
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(x, (float) (y - 30 - left / 6));
                    graphics.pose().scale(3f, 3f);
                    anvil(graphics, 0, 0);
                    graphics.pose().popMatrix();
                }
                if (game == 3 && left > -200 && left < 900) { // the boss charges a beam
                    double[] at = run(last, Math.min(t, last.arrives()));
                    int x = screenX(at[0]), y = screenY(at[1]) - 6;
                    int bx = bossPos[0], by = bossPos[1] - 52;
                    if (left > 300) {
                        double charge = (900 - left) / 600;
                        shockwave(graphics, bx, by, 60 * (1 - charge) + 4, 0xFFFF60FF);
                        oval(graphics, bx, by, (int) (4 + 10 * charge), (int) (4 + 10 * charge), 0xE0FF80FF);
                    } else {
                        bolt(graphics, bx, by, x, y, elapsed, 0xFFFF40FF);
                        bolt(graphics, bx, by, x, y, elapsed + 97, 0xFFFFFFFF);
                        oval(graphics, x, y, 18, 14, 0xC0FF80FF);
                    }
                }
            }
        }

        /** The slow motion frame belongs to the screen, so the camera does not move it. */
        private void slowFrame(GuiGraphicsExtractor graphics, double t, long elapsed) {
            if (t <= slowFrom() || t >= 1) return;
            int bar = (int) Math.min(6, (t - slowFrom()) * MILLIS / 125);
            graphics.fill(0, 24, width, 24 + bar, 0xFF000000);
            graphics.fill(0, playBottom() - bar, width, playBottom(), 0xFF000000);
            graphics.text(font, "SLOW MOTION", 8, playBottom() - 20, elapsed / 250 % 2 == 0 ? 0xFFFFFFFF : 0x90FFFFFF);
        }

        /** Kill feed, how many are left, the final duel and the photo finish. */
        private void moments(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int mid = width / 2;
            if (racing()) {
                Racer first = finisher();
                if (first == null) return;
                if (photoAt < 0 && t >= first.arrives()) photoAt = elapsed;
                long since = elapsed - photoAt;
                if (photoAt >= 0 && since < 1800) {
                    if (since < 200) graphics.fill(0, 24, width, playBottom(), 0xB0FFFFFF);
                    graphics.fill(0, height / 2 - 34, width, height / 2 + 34, 0xE0101020);
                    graphics.fill(0, height / 2 - 34, width, height / 2 - 32, 0xFFFFD700);
                    graphics.fill(0, height / 2 + 32, width, height / 2 + 34, 0xFFFFD700);
                    int slide = (int) Math.max(0, 200 - since);
                    big(graphics, first.head(), 24 - slide, height / 2 - 24, 3f);
                    huge(graphics, "PHOTO FINISH!", mid + 20 + slide, height / 2 - 12, 2.2f, 0xFFFFD700);
                    huge(graphics, first.name() + " takes it!", mid + 20 - slide, height / 2 + 14, 1.5f, 0xFFFFFFFF);
                }
                return;
            }
            // Who went out, newest first
            boolean finalTwo = winners == 1 && racers.size() - gone.size() == 2;
            for (int i = 0; i < (finalTwo ? 0 : Math.min(4, gone.size())); i++) {
                String name = gone.get(gone.size() - 1 - i);
                for (Racer r : racers) {
                    if (!r.name().equals(name)) continue;
                    String shown = font.plainSubstrByWidth(name, 70);
                    int w = font.width(shown) + 30, x = width - w - 4, y = 38 + i * 15;
                    graphics.fill(x, y, x + w, y + 13, i == 0 ? 0xE0601820 : 0x90101018);
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(x + 2, y);
                    graphics.pose().scale(0.8f, 0.8f);
                    graphics.item(r.head(), 0, 0);
                    graphics.pose().popMatrix();
                    graphics.text(font, shown, x + 17, y + 3, 0xFFFFFFFF);
                    graphics.text(font, "X", x + w - 10, y + 3, 0xFFFF5555);
                }
            }
            int alive = racers.size() - gone.size();
            if (alive != lastAlive) {
                if (lastAlive >= 0 && alive == winners + 1 && racers.size() >= winners + 2) {
                    duelAt = elapsed;
                    AuktionMod.Sfx.fanfare(0);
                    sound(SoundEvents.ENDER_DRAGON_GROWL, 0.6f, 1.1f);
                }
                lastAlive = alive;
            }
            long since = elapsed - duelAt;
            if (duelAt < 0 || since > 1900 || t >= 1) return;
            int y = height / 2 - 4;
            graphics.fill(0, y - 30, width, y + 30, 0xD0140610);
            graphics.fill(0, y - 30, width, y - 28, 0xFFFF3B3B);
            graphics.fill(0, y + 28, width, y + 30, 0xFFFF3B3B);
            List<Racer> standing = new ArrayList<>();
            for (Racer r : racers) if (!gone.contains(r.name())) standing.add(r);
            int slide = (int) Math.max(0, 250 - since);
            if (standing.size() == 2) {
                big(graphics, standing.get(0).head(), mid - 100 - slide, y - 22, 2.5f);
                big(graphics, standing.get(1).head(), mid + 60 + slide, y - 22, 2.5f);
                tag(graphics, standing.get(0).name(), mid - 80 - slide, y + 18, 80, 0xFFFFFFFF);
                tag(graphics, standing.get(1).name(), mid + 80 + slide, y + 18, 80, 0xFFFFFFFF);
                huge(graphics, "VS", mid, y, (float) (3 + Math.sin(since / 90.0) * 0.4), 0xFFFFD700);
            } else {
                huge(graphics, "FINAL " + standing.size() + "!", mid, y - 10, 3f, 0xFFFFD700);
                for (int i = 0; i < standing.size() && i < 12; i++) {
                    graphics.item(standing.get(i).head(), mid - Math.min(12, standing.size()) * 10 + i * 20 + 2, y + 6);
                }
            }
        }

        // ------------------------------------------------------- Set pieces, one kind for every mode

        /** Something big going on around each arena. It gets wilder near the end. */
        private void spectacle(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            boolean wild = t > 0.65;
            graphics.enableScissor(0, 24, width, bottom);
            switch (game) {
                case 0 -> winterShow(graphics, elapsed, bottom, wild);
                case 1 -> craneShow(graphics, elapsed, bottom, wild);
                case 2 -> dragonLava(graphics, elapsed, bottom, wild);
                case 3 -> infernoShow(graphics, elapsed, bottom, wild);
                case 4 -> balloonShow(graphics, elapsed, bottom, wild);
                case 5 -> deepDark(graphics, elapsed, bottom, wild);
                case 6 -> discoShow(graphics, elapsed, bottom, wild);
                case 7 -> mothership(graphics, elapsed, bottom, wild);
                case 8 -> oceanShow(graphics, elapsed, bottom, wild);
                case 9 -> festival(graphics, elapsed, bottom, wild);
                case 10 -> casino(graphics, elapsed, bottom, wild);
                default -> skyBeasts(graphics, elapsed, bottom, wild);
            }
            graphics.disableScissor();
        }

        private void box(GuiGraphicsExtractor graphics, int x, int y, int w, int h, int color) {
            graphics.fill(x, y, x + w, y + h, color);
        }

        private void balloon(GuiGraphicsExtractor graphics, int x, int y, int color) {
            oval(graphics, x, y, 13, 15, color);
            oval(graphics, x, y, 5, 15, 0x60FFFFFF);
            oval(graphics, x - 6, y - 6, 3, 4, 0x80FFFFFF);
            streak(graphics, x - 9, y + 11, x - 4, y + 22, 1, 0xFF3A2A1A);
            streak(graphics, x + 9, y + 11, x + 4, y + 22, 1, 0xFF3A2A1A);
            box(graphics, x - 5, y + 22, 10, 7, 0xFF8A5A2A);
            box(graphics, x - 5, y + 22, 10, 2, 0xFFB07A40);
        }

        private void meteors(GuiGraphicsExtractor graphics, long elapsed, int bottom, int count) {
            for (int i = 0; i < count; i++) {
                long age = (elapsed + i * 977L) % 2600;
                long round = (elapsed + i * 977L) / 2600;
                int x = (int) Math.floorMod(round * 197 + i * 149, (long) width + 80) - (int) (age / 14);
                int y = 10 + (int) (age / 11);
                for (int k = 8; k >= 1; k--) box(graphics, x + k * 4, y - k * 5, 3 + (8 - k) / 2, 3 + (8 - k) / 2,
                        ((200 - k * 22) << 24) | (k < 4 ? 0xFFC040 : 0xFF5010));
                glow(graphics, x + 3, y + 3, 10, 0xFF8020, 120);
                box(graphics, x, y, 7, 7, 0xFF5A2A1A);
                box(graphics, x + 1, y + 1, 3, 3, 0xFFFFE066);
            }
        }

        private void winterShow(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            for (int i = 0; i < 3; i++) { // ski lift over the track
                int x = Math.floorMod((int) (elapsed / 28) + i * (width / 3 + 30), width + 80) - 40;
                int y = 33 + (int) (Math.sin(x * 0.02) * 3);
                box(graphics, x, y - 8, 1, 8, 0xFF333340);
                box(graphics, x - 8, y, 17, 12, i % 2 == 0 ? 0xFFE5484D : 0xFFF5A623);
                box(graphics, x - 6, y + 2, 5, 5, 0xFFCFEFFF);
                box(graphics, x + 2, y + 2, 5, 5, 0xFFCFEFFF);
            }
            box(graphics, 0, 25, width, 1, 0xFF333340);
            for (int side = 0; side < 2; side++) { // yetis throwing snowballs
                int x = side == 0 ? 42 : width - 48, y = bottom - 14;
                boolean up = (elapsed / 500 + side) % 2 == 0;
                box(graphics, x - 7, y - 16, 15, 16, 0xFFE8F0FA);
                box(graphics, x - 5, y - 25, 11, 10, 0xFFF8FBFF);
                box(graphics, x - 3, y - 22, 7, 5, 0xFF7A90B0);
                box(graphics, x - 2, y - 21, 2, 2, 0xFF101018);
                box(graphics, x + 2, y - 21, 2, 2, 0xFF101018);
                box(graphics, x - 11, up ? y - 26 : y - 14, 4, 12, 0xFFD8E4F4);
                box(graphics, x + 8, up ? y - 14 : y - 26, 4, 12, 0xFFD8E4F4);
                long age = (elapsed + side * 800) % 1600;
                if (age < 1100) {
                    double part = age / 1100.0;
                    int bx = x + (int) ((side == 0 ? 1 : -1) * part * width * 0.28), by = y - 24 - (int) (Math.sin(part * Math.PI) * 50);
                    oval(graphics, bx, by, 4, 4, 0xFFFFFFFF);
                    oval(graphics, bx - (side == 0 ? 7 : -7), by + 2, 2, 2, 0x90FFFFFF);
                }
            }
            for (int i = 0; i < 2; i++) { // penguins sliding past
                int x = i == 0 ? 74 : width - 82;
                int y = Math.floorMod((int) (elapsed / (wild ? 9 : 16)) + i * 90, bottom + 40) - 10;
                oval(graphics, x, y, 6, 8, 0xFF181C28);
                oval(graphics, x, y + 2, 4, 5, 0xFFFFFFFF);
                box(graphics, x - 2, y + 7, 5, 3, 0xFFF5A623);
            }
        }

        private void craneShow(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            box(graphics, 0, 26, width, 4, 0xFFC89A10);
            for (int x = 0; x < width; x += 10) box(graphics, x, 26, 4, 4, 0xFF22222C);
            for (int i = 0; i < (wild ? 4 : 2); i++) {
                int x = 50 + (int) ((Math.sin(elapsed / (900.0 + i * 260) + i * 2) + 1) / 2 * (width - 100));
                double swing = Math.sin(elapsed / 260.0 + i) * 9;
                box(graphics, x - 6, 30, 12, 4, 0xFF8A6A10);
                streak(graphics, x, 33, x + swing, 52, 1, 0xFFB0B0C0);
                anvil(graphics, x + (int) swing, 56);
            }
            for (int side = 0; side < 2; side++) { // iron golems cheering
                int x = side == 0 ? 46 : width - 46, y = bottom - 4;
                int lift = (elapsed / 300 + side) % 2 == 0 ? 8 : 0;
                box(graphics, x - 8, y - 22, 16, 14, 0xFFD8D4C8);
                box(graphics, x - 5, y - 30, 10, 9, 0xFFE6E2D6);
                box(graphics, x - 3, y - 27, 2, 2, 0xFFD02020);
                box(graphics, x + 2, y - 27, 2, 2, 0xFFD02020);
                box(graphics, x - 1, y - 25, 3, 6, 0xFFB0A898);
                box(graphics, x - 13, y - 22 - lift, 5, 18, 0xFFCFCABC);
                box(graphics, x + 8, y - 22 - lift, 5, 18, 0xFFCFCABC);
                box(graphics, x - 6, y - 8, 5, 8, 0xFFB8B2A4);
                box(graphics, x + 1, y - 8, 5, 8, 0xFFB8B2A4);
                box(graphics, x - 6, y - 17, 4, 5, 0xFF4A8A3A);
            }
        }

        private void dragonLava(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            long cycle = elapsed % 6000;
            int x = 60 + (int) Math.floorMod(elapsed / 6000 * 173, (long) Math.max(1, width - 120));
            if (cycle < 3200) { // a lava serpent rears up and breathes fire
                double up = Math.sin(cycle / 3200.0 * Math.PI);
                int head = bottom + 20 - (int) (up * (wild ? 90 : 70));
                for (int y = bottom + 10; y > head; y -= 7) {
                    int sway = (int) (Math.sin(y / 14.0 + elapsed / 200.0) * 7);
                    oval(graphics, x + sway, y, 9, 7, 0xF0B0260A);
                    oval(graphics, x + sway, y, 4, 5, 0xF0FF8A1A);
                }
                int sway = (int) (Math.sin(head / 14.0 + elapsed / 200.0) * 7), face = x < width / 2 ? 1 : -1;
                glow(graphics, x + sway, head, 30, 0xFF6010, 110);
                oval(graphics, x + sway, head, 13, 10, 0xFFC0300A);
                box(graphics, x + sway + (face > 0 ? 6 : -18), head, 13, 6, 0xFFC0300A);
                box(graphics, x + sway - 9, head - 15, 3, 9, 0xFF3A1A10);
                box(graphics, x + sway + 6, head - 15, 3, 9, 0xFF3A1A10);
                box(graphics, x + sway + face * 4 - 2, head - 4, 4, 3, 0xFFFFE066);
                if (cycle > 900 && cycle < 2400) {
                    for (int k = 0; k < 16; k++) {
                        double go = ((elapsed + k * 55) % 500) / 500.0;
                        int size = 3 + (int) (go * 7);
                        box(graphics, x + sway + face * (18 + (int) (go * 80)), head + 3 + (int) (Math.sin(k * 2.3) * go * 22),
                                size, size, ((int) (230 * (1 - go)) << 24) | (go < 0.4 ? 0xFFE066 : 0xFF5A10));
                    }
                }
            }
            meteors(graphics, elapsed, bottom, wild ? 4 : 1);
        }

        private void infernoShow(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            for (int i = 0; i < 4; i++) { // braziers in the corners
                int x = i % 2 == 0 ? 42 : width - 42, y = i < 2 ? 62 : bottom - 6;
                glow(graphics, x, y - 16, 34, 0xFF7010, wild ? 120 : 80);
                box(graphics, x - 7, y - 10, 14, 5, 0xFF2A2A32);
                box(graphics, x - 2, y - 6, 4, 8, 0xFF1A1A20);
                for (int k = 0; k < 14; k++) {
                    double go = ((elapsed + k * 67 + i * 131) % 600) / 600.0;
                    int size = Math.max(1, (int) (6 * (1 - go)));
                    box(graphics, x - 5 + k * 7 % 11 - size / 2, y - 11 - (int) (go * (wild ? 34 : 22)), size, size,
                            go < 0.35 ? 0xFFFFF0A0 : go < 0.65 ? 0xFFFFA020 : 0xC0E03010);
                }
            }
            meteors(graphics, elapsed, bottom, wild ? 5 : 2);
            if (wild && elapsed % 2300 < 260) {
                int x = 70 + (int) Math.floorMod(elapsed / 2300 * 211, (long) Math.max(1, width - 140));
                graphics.fill(0, 24, width, bottom, 0x30FFFFFF);
                bolt(graphics, x, 24, x + 20, 80, elapsed, 0xFFFFE0FF);
            }
        }

        private void balloonShow(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            int[] colours = {0xFFE5484D, 0xFF4A90E2, 0xFFF5A623};
            for (int i = 0; i < 3; i++) { // TNT bombers
                int x = Math.floorMod((int) (elapsed / (wild ? 22 : 38)) + i * (width / 3 + 40), width + 80) - 40;
                int y = 44 + i % 2 * 12 + (int) (Math.sin(elapsed / 500.0 + i) * 3);
                balloon(graphics, x, y, colours[i]);
                long age = (elapsed + i * 700) % 2100;
                int dy = y + 30 + (int) (age * age / 26000);
                if (dy < bottom - 14) {
                    box(graphics, x - 3, dy, 7, 8, 0xFFD02820);
                    box(graphics, x - 3, dy + 3, 7, 2, 0xFFFFFFFF);
                    box(graphics, x, dy - 3, 1, 3, 0xFF202020);
                    box(graphics, x - 1, dy - 5, 3, 3, elapsed / 80 % 2 == 0 ? 0xFFFFE066 : 0xFFFF7010);
                } else if (age < 1900) {
                    explosion(graphics, x, bottom - 12, (age % 400), 1.0);
                }
            }
        }

        private void deepDark(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            for (int i = 0; i < 18; i++) { // sculk tendrils growing from the floor
                int x = i * width / 17;
                int tall = 10 + noise(i * 5 + 2, 22) + (wild ? 8 : 0);
                double lean = Math.sin(elapsed / 600.0 + i) * 5;
                streak(graphics, x, bottom, x + lean, bottom - tall, 2, 0xE0062830);
                oval(graphics, x + (int) lean, bottom - tall, 3, 3, (elapsed / 250 + i) % 5 == 0 ? 0xFF8CFFF4 : 0xFF17808A);
            }
            for (int i = 0; i < (wild ? 9 : 5); i++) { // lost souls drifting up
                long age = (elapsed + i * 877L) % 4200;
                int x = 30 + noise(i * 13 + 7, width - 60) + (int) (Math.sin(age / 250.0 + i) * 9);
                int y = bottom - (int) (age / 26);
                int alpha = (int) (170 * Math.sin(age / 4200.0 * Math.PI));
                if (alpha < 8) continue;
                oval(graphics, x, y, 6, 7, (alpha << 24) | 0x9CF8F0);
                for (int k = 1; k < 5; k++) box(graphics, x - 2 + (int) (Math.sin(age / 130.0 + k) * 3), y + 5 + k * 3, 4 - k / 2, 3,
                        ((alpha - k * 25 > 0 ? alpha - k * 25 : 0) << 24) | 0x5FD8D0);
                box(graphics, x - 3, y - 2, 2, 3, (alpha << 24) | 0x04181C);
                box(graphics, x + 2, y - 2, 2, 3, (alpha << 24) | 0x04181C);
            }
            for (int i = 0; i < 2; i++) { // eyes watching from the dark
                if ((elapsed + i * 1900) % 3800 > 1500) continue;
                int x = i == 0 ? 60 : width - 76, y = 40 + i * 6;
                glow(graphics, x + 7, y + 2, 16, 0x30E0D0, 90);
                box(graphics, x, y, 5, 3, 0xFF8CFFF4);
                box(graphics, x + 10, y, 5, 3, 0xFF8CFFF4);
            }
        }

        private void discoShow(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            for (int side = 0; side < 2; side++) { // lasers
                int from = side == 0 ? 0 : width;
                for (int k = 0; k < (wild ? 4 : 2); k++) {
                    double to = width / 2.0 + Math.sin(elapsed / (500.0 + k * 130) + side * 2 + k) * width * 0.45;
                    streak(graphics, from, 24, to, bottom, 2, 0x30000000 | (CONFETTI[(side * 3 + k) % CONFETTI.length] & 0xFFFFFF));
                }
            }
            for (int i = 0; i < width / 9; i++) { // equaliser along the floor
                int tall = 3 + (int) (Math.abs(Math.sin(elapsed / 140.0 + i * 1.7) * Math.sin(elapsed / 310.0 + i)) * (wild ? 24 : 15));
                box(graphics, i * 9 + 1, bottom - tall, 7, tall, 0xB0000000 | (CONFETTI[i % CONFETTI.length] & 0xFFFFFF));
            }
            for (int side = 0; side < 2; side++) { // speakers
                int x = side == 0 ? 36 : width - 58, thump = elapsed / 230 % 2 == 0 ? 1 : 0;
                box(graphics, x, 28, 22, 30, 0xFF14141C);
                oval(graphics, x + 11, 37, 6 + thump, 6 + thump, 0xFF3A3A4A);
                oval(graphics, x + 11, 50, 4 + thump, 4 + thump, 0xFF3A3A4A);
                oval(graphics, x + 11, 37, 2, 2, 0xFFB0B0C0);
            }
            for (int i = 0; i < 8; i++) {
                long age = (elapsed + i * 450L) % 2400;
                int x = 40 + noise(i * 17 + 3, width - 80) + (int) (Math.sin(age / 200.0) * 6), y = bottom - 30 - (int) (age / 22);
                int color = ((int) (255 * (1 - age / 2400.0)) << 24) | (CONFETTI[i % CONFETTI.length] & 0xFFFFFF);
                box(graphics, x, y + 6, 4, 3, color);
                box(graphics, x + 3, y - 2, 1, 9, color);
                box(graphics, x + 3, y - 2, 5, 2, color);
            }
        }

        private void mothership(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            int mid = width / 2;
            for (int i = 0; i < 5; i++) { // scout ships zipping about
                int x = Math.floorMod((i % 2 == 0 ? 1 : -1) * (int) (elapsed / (6 + i)) + i * 119, width + 60) - 30;
                int y = 30 + i * 9 + (int) (Math.sin(elapsed / 190.0 + i) * 6);
                oval(graphics, x, y, 10, 3, 0xFF8A93A8);
                oval(graphics, x, y - 3, 4, 3, 0xFF8CFFD0);
                box(graphics, x - 1, y + 2, 2, 2, elapsed / 110 % 2 == 0 ? 0xFFFF5555 : 0xFFFFFF55);
            }
            if (wild) { // the mothership arrives for the end
                int y = 34 + (int) (Math.sin(elapsed / 420.0) * 3);
                glow(graphics, mid, y, 120, 0x40FF90, 60);
                oval(graphics, mid, y - 6, 46, 16, 0xFF5CD8A0);
                oval(graphics, mid, y + 4, 130, 13, 0xFF3A4258);
                oval(graphics, mid, y + 1, 110, 8, 0xFF5A657E);
                for (int k = -10; k <= 10; k++) oval(graphics, mid + k * 11, y + 9, 2, 2, (elapsed / 90 + k) % 3 == 0 ? 0xFFFFFF80 : 0xFF40E080);
            }
            for (int i = 0; i < 2; i++) { // little aliens waving at the edges
                int x = i == 0 ? 44 : width - 44, hop = (int) (Math.abs(Math.sin(elapsed / 260.0 + i)) * 6);
                int y = bottom - 6 - hop;
                box(graphics, x - 4, y - 10, 8, 10, 0xFF4CC060);
                oval(graphics, x, y - 17, 9, 8, 0xFF7CE88C);
                oval(graphics, x - 4, y - 17, 3, 4, 0xFF0A140C);
                oval(graphics, x + 4, y - 17, 3, 4, 0xFF0A140C);
                box(graphics, x + 5, y - 12 - hop, 3, 7, 0xFF7CE88C);
            }
            for (int i = 0; i < 2; i++) {
                long age = (elapsed + i * 1300L) % 2700;
                if (age > 700) continue;
                int x = noise((int) ((elapsed + i * 1300L) / 2700) * 7 + i, width) + (int) (age / 5), y = 28 + i * 18 + (int) (age / 12);
                streak(graphics, x - 30, y - 12, x, y, 1, 0xD0FFFFFF);
            }
        }

        private void oceanShow(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            int ship = width - 110 + (int) (Math.sin(elapsed / 2600.0) * 26), deck = 52 + (int) (Math.sin(elapsed / 420.0) * 2);
            box(graphics, ship - 24, deck, 48, 8, 0xFF5A3418);
            box(graphics, ship - 18, deck + 8, 36, 4, 0xFF46260F);
            box(graphics, ship - 1, deck - 24, 2, 24, 0xFF2A1A0A);
            box(graphics, ship - 15, deck - 21, 30, 15, 0xFF181820);
            oval(graphics, ship, deck - 15, 4, 4, 0xFFF0F0E8);
            streak(graphics, ship - 6, deck - 9, ship + 6, deck - 9, 1, 0xFFF0F0E8);
            for (int i = 0; i < 6; i++) { // seagulls
                int x = Math.floorMod((int) (elapsed / (18 + i * 2)) + i * 83, width + 40) - 20;
                int y = 32 + i * 5, flap = (int) (Math.sin(elapsed / 120.0 + i) * 3);
                streak(graphics, x - 6, y - flap, x, y, 1, 0xFFFFFFFF);
                streak(graphics, x, y, x + 6, y - flap, 1, 0xFFFFFFFF);
            }
            long every = wild ? 2800 : 5200, age = elapsed % every;
            if (age < 1500) { // a great white leaps over everybody
                boolean right = elapsed / every % 2 == 0;
                double part = age / 1500.0;
                int x = (int) ((right ? part * 0.7 + 0.15 : 0.85 - part * 0.7) * width);
                int y = bottom + 20 - (int) (Math.sin(part * Math.PI) * (bottom - 70));
                graphics.pose().pushMatrix();
                graphics.pose().translate(x, y);
                graphics.pose().rotate((float) ((right ? 1 : -1) * (part - 0.5) * 1.8));
                int d = right ? 1 : -1;
                oval(graphics, 0, 0, 30, 11, 0xFF5A6E86);
                oval(graphics, d * 3, 4, 24, 6, 0xFFE8EEF4);
                for (int k = 0; k < 12; k++) box(graphics, -6 + k / 2, -11 - (12 - k), 1 + k / 2, 2, 0xFF4A5C72);
                for (int k = 0; k < 10; k++) {
                    box(graphics, -d * (28 + k) - 1, -k - 2, 3, 3, 0xFF4A5C72);
                    box(graphics, -d * (28 + k) - 1, k - 1, 3, 3, 0xFF4A5C72);
                }
                box(graphics, d * 16 - 1, -5, 3, 3, 0xFF000000);
                box(graphics, d * 14 - 9, 2, 19, 5, 0xFF7A1010);
                for (int k = -8; k <= 8; k += 4) box(graphics, d * 14 + k, 2, 2, 2, 0xFFFFFFFF);
                graphics.pose().popMatrix();
                for (double edge : new double[]{0, 1}) { // splashes where it leaves and lands
                    double near = Math.abs(part - edge);
                    if (near > 0.2) continue;
                    int sx = (int) ((right ? edge * 0.7 + 0.15 : 0.85 - edge * 0.7) * width);
                    for (int k = 0; k < 18; k++) {
                        double angle = Math.PI + k * Math.PI / 17, far = 8 + near * 190;
                        box(graphics, sx + (int) (Math.cos(angle) * far), bottom - 6 + (int) (Math.sin(angle) * far * 0.8), 3, 3, 0xE0E8FAFF);
                    }
                }
            }
        }

        private void festival(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            for (int i = 0; i <= width / 36; i++) { // paper lanterns on a string
                int x = i * 36 + 8, y = 31 + (int) (Math.sin(i * 1.3) * 3 + Math.sin(elapsed / 500.0 + i) * 2);
                box(graphics, x - 18, 26, 37, 1, 0xFF4A2A1A);
                box(graphics, x, 26, 1, y - 26, 0xFF4A2A1A);
                glow(graphics, x, y + 7, 12, 0xFF9030, 70);
                oval(graphics, x, y + 7, 7, 8, 0xFFE83828);
                box(graphics, x - 4, y, 8, 2, 0xFF2A1810);
                box(graphics, x - 4, y + 13, 8, 2, 0xFF2A1810);
                box(graphics, x - 1, y + 3, 2, 9, 0xFFFFD060);
            }
            for (int side = 0; side < 2; side++) { // taiko drummers
                int x = side == 0 ? 48 : width - 48, y = bottom - 6;
                boolean hit = (elapsed / (wild ? 150 : 300) + side) % 2 == 0;
                oval(graphics, x, y - 10, 15, 13, 0xFF7A2A18);
                oval(graphics, x, y - 10, 10, 9, 0xFFF0E0C0);
                box(graphics, x - 5, y - 38, 10, 13, 0xFF202848);
                box(graphics, x - 5, y - 47, 10, 9, 0xFFD9A27A);
                box(graphics, x - 6, y - 46, 12, 3, 0xFFFFFFFF);
                streak(graphics, x - 5, y - 34, x - 12, hit ? y - 16 : y - 44, 2, 0xFFD9A27A);
                streak(graphics, x + 5, y - 34, x + 12, hit ? y - 44 : y - 16, 2, 0xFFD9A27A);
                if (hit) shockwave(graphics, x, y - 10, 16 + elapsed % 150 / 8.0, 0x80FFFFFF);
            }
            for (int i = 0; i < (wild ? 60 : 30); i++) { // cherry blossom petals
                int x = Math.floorMod(i * 97 + (int) (elapsed / (22 + i % 4 * 6)) + (int) (Math.sin(elapsed / 400.0 + i) * 8), width);
                int y = 24 + Math.floorMod(i * 41 + (int) (elapsed / (26 + i % 5 * 5)), Math.max(1, bottom - 24));
                box(graphics, x, y, 3, 2, i % 2 == 0 ? 0xFFFFB7D0 : 0xFFFF8FB8);
                box(graphics, x + 1, y + 2, 1, 1, 0xFFFFD0E0);
            }
        }

        private void casino(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            int speed = wild ? 80 : 160, k = 0;
            for (int x = 5; x < width - 4; x += 13) {
                for (int y : new int[]{28, bottom - 5}) {
                    boolean on = Math.floorMod(x / 13 + (y > 30 ? -1 : 1) * (int) (elapsed / speed), 3) == 0;
                    if (on) glow(graphics, x, y, 7, 0xFFE060, 110);
                    oval(graphics, x, y, 3, 3, on ? 0xFFFFF4B0 : 0xFF7A5A20);
                }
            }
            for (int y = 42; y < bottom - 12; y += 13) {
                for (int x : new int[]{5, width - 6}) {
                    boolean on = Math.floorMod(y / 13 + (x < 30 ? 1 : -1) * (int) (elapsed / speed), 3) == 0;
                    oval(graphics, x, y, 3, 3, on ? 0xFFFFF4B0 : 0xFF7A5A20);
                }
            }
            for (int i = 0; i < 26; i++) { // gold raining down the sides
                int x = i % 2 == 0 ? 14 + noise(i * 3, 90) : width - 104 + noise(i * 7, 90);
                int y = 24 + Math.floorMod(i * 53 + (int) (elapsed / (wild ? 7 : 12)), Math.max(1, bottom - 24));
                int half = 1 + (int) Math.abs(Math.sin(elapsed / 130.0 + i) * 3);
                box(graphics, x - half, y, half * 2, 7, 0xC0F5C21B);
                box(graphics, x - 1, y + 2, 1, 3, 0xC0FFF4B0);
            }
            if (wild) huge(graphics, "WHO WILL IT BE?", width / 2, bottom - 14, 1.4f, RAINBOW[(int) (elapsed / 160 % RAINBOW.length)]);
        }

        private void skyBeasts(GuiGraphicsExtractor graphics, long elapsed, int bottom, boolean wild) {
            long every = wild ? 5000 : 8000, age = elapsed % every;
            if (age < 4200) { // the ender dragon flies by
                int x = width + 80 - (int) (age / 4200.0 * (width + 160));
                int y = 56 + (int) (Math.sin(age / 500.0) * 14);
                double flap = Math.sin(elapsed / 140.0);
                for (int k = 0; k < 9; k++) oval(graphics, x + 18 + k * 8, y + (int) (Math.sin(elapsed / 160.0 + k * 0.7) * k), 9 - k / 2, 7 - k / 2, 0xFF181420);
                for (int k = 0; k < 24; k++) {
                    int wy = (int) (flap * k * 1.5);
                    box(graphics, x - 6 + k * 2, y - 4 - wy - (24 - k) / 3, 3, (24 - k) / 2 + 3, k % 6 == 0 ? 0xFF4A3A5A : 0xE02A2036);
                }
                oval(graphics, x, y, 19, 10, 0xFF221C2C);
                box(graphics, x - 30, y - 8, 17, 12, 0xFF221C2C);
                box(graphics, x - 38, y - 3, 10, 6, 0xFF2E263A);
                box(graphics, x - 26, y - 6, 4, 3, 0xFFE070FF);
                box(graphics, x - 18, y - 13, 3, 6, 0xFF6A5A78);
                for (int k = 0; k < 10; k++) {
                    double go = ((elapsed + k * 60) % 600) / 600.0;
                    box(graphics, x - 40 - (int) (go * 50), y + (int) (Math.sin(k * 2.0) * go * 16), 3 + (int) (go * 4), 3 + (int) (go * 4),
                            ((int) (220 * (1 - go)) << 24) | 0xC050F0);
                }
            }
            int[] colours = {0xFF55C060, 0xFFE5484D};
            for (int i = 0; i < 2; i++) {
                int x = width - Math.floorMod((int) (elapsed / (45 + i * 20)) + i * 210, width + 80) + 40;
                balloon(graphics, x, bottom - 62 + i * 24 + (int) (Math.sin(elapsed / 600.0 + i) * 4), colours[i]);
            }
            for (int burst = 0; burst < (wild ? 4 : 1); burst++) {
                long since = (elapsed + burst * 431L) % 1700;
                long round = (elapsed + burst * 431L) / 1700;
                if (since > 900) continue;
                int cx = (int) Math.floorMod(round * 181 + burst * 97, (long) width), cy = 38 + (int) Math.floorMod(round * 29 + burst * 17, 50L);
                double radius = 30 * Math.sin(since / 900.0 * Math.PI / 2);
                for (int k = 0; k < 16; k++) box(graphics, cx + (int) (Math.cos(k * Math.PI / 8) * radius), cy + (int) (Math.sin(k * Math.PI / 8) * radius), 2, 2,
                        CONFETTI[(int) ((round + burst) % CONFETTI.length)]);
            }
        }

        // ------------------------------------------------------- TV show layer, the same for every mode

        private int seenOut, stageAlive = -1;
        private long cardAt = -10000, ribbonAt = -10000;
        private final List<Racer> cardOut = new ArrayList<>();
        private int cardPlace;
        private String ribbon = "";
        private boolean revealed;

        private void broadcast(GuiGraphicsExtractor graphics, double t, long elapsed) {
            if (racing()) {
                raceRail(graphics, t);
                int part = t >= 0.75 ? 3 : t >= 0.5 ? 2 : t >= 0.25 ? 1 : 0;
                if (part != stageAlive) {
                    if (stageAlive >= 0 && part > stageAlive) {
                        ribbon(part == 1 ? "FIRST QUARTER DONE" : part == 2 ? "HALFWAY THERE!" : "LAST STRETCH!", elapsed);
                    }
                    stageAlive = part;
                }
            } else {
                int alive = racers.size() - gone.size();
                if (stageAlive >= 0 && alive < stageAlive && alive > winners + 1) {
                    int all = racers.size();
                    if (all >= 6 && winners < 3 && stageAlive > 3 && alive <= 3) ribbon("ONLY " + alive + " LEFT!", elapsed);
                    else if (all >= 9 && stageAlive > 5 && alive <= 5) ribbon("TOP " + alive + "!", elapsed);
                    else if (all >= 16 && stageAlive > 10 && alive <= 10) ribbon("TOP " + alive + "!", elapsed);
                    else if (all >= 8 && stageAlive > all / 2 && alive <= all / 2) ribbon("HALF ARE OUT!", elapsed);
                }
                stageAlive = alive;
                if (gone.size() > seenOut) { // somebody just went out
                    cardOut.clear();
                    for (String name : gone.subList(seenOut, gone.size())) {
                        for (Racer r : racers) if (r.name().equals(name)) cardOut.add(r);
                    }
                    cardPlace = alive + 1;
                    cardAt = elapsed;
                    seenOut = gone.size();
                }
                if (game != 10 && racers.size() <= 40) roster(graphics);
                outCard(graphics, t, elapsed);
            }
            drawRibbon(graphics, t, elapsed);
        }

        /** A column of faces on the left: who is still in and who is out. */
        private void roster(GuiGraphicsExtractor graphics) {
            int top = 50, rows = Math.max(1, (playBottom() - top - 2) / 10);
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                int x = 3 + i / rows * 12, y = top + i % rows * 10;
                boolean out = gone.contains(r.name());
                graphics.fill(x - 1, y - 1, x + 10, y + 10, out ? 0x90401018 : 0xB0FFD700);
                big(graphics, r.head(), x, y, 0.56f);
                if (out) {
                    graphics.fill(x, y, x + 9, y + 9, 0xA0000000);
                    for (int k = 1; k < 8; k++) {
                        graphics.fill(x + k, y + k, x + k + 2, y + k + 1, 0xFFFF4040);
                        graphics.fill(x + 7 - k, y + k, x + 9 - k, y + k + 1, 0xFFFF4040);
                    }
                }
            }
        }

        /** Races: a little map on the right that shows how far everybody has come. */
        private void raceRail(GuiGraphicsExtractor graphics, double t) {
            if (racers.size() > 60) return;
            int x = width - 12, top = 56, bottom = playBottom() - 20;
            graphics.fill(x - 2, top - 2, x + 2, bottom + 2, 0xC0101020);
            graphics.fill(x - 1, top, x + 1, bottom, 0xFFFFFFFF);
            for (int k = 0; k < 6; k++) { // finish flag
                graphics.fill(x - 9 + k * 3, bottom + 3, x - 6 + k * 3, bottom + 6, k % 2 == 0 ? 0xFFFFFFFF : 0xFF14141C);
                graphics.fill(x - 9 + k * 3, bottom + 6, x - 6 + k * 3, bottom + 9, k % 2 == 1 ? 0xFFFFFFFF : 0xFF14141C);
            }
            for (Racer r : racers) {
                int y = top + (int) (position(r, t) * (bottom - top));
                graphics.fill(x - 6, y - 5, x + 5, y + 6, color(r));
                big(graphics, r.head(), x - 5, y - 4, 0.56f);
            }
        }

        /** Big card for whoever just went out, with the place they got. */
        private void outCard(GuiGraphicsExtractor graphics, double t, long elapsed) {
            long since = elapsed - cardAt;
            if (cardOut.isEmpty() || since > 1600 || t >= 1 || !finalists(t).isEmpty() || (duelAt >= 0 && elapsed - duelAt < 1900)) return;
            boolean one = cardOut.size() == 1;
            String top = one ? cardOut.get(0).name() : cardOut.size() + " PLAYERS";
            String low = one ? "OUT!  #" + cardPlace : "OUT AT ONCE!";
            int w = Math.max(120, (int) (font.width(top) * 1.2) + 50), x = width / 2 - w / 2;
            int y = 26 - (int) (Math.max(0, 180 - since) / 4) - (int) (Math.max(0, since - 1400) / 4);
            graphics.fill(x - 2, y - 2, x + w + 2, y + 30, 0x80FF3030);
            graphics.fillGradient(x, y, x + w, y + 28, 0xF0501420, 0xF0180810);
            graphics.fill(x, y + 26, x + w, y + 28, 0xFFFF4040);
            big(graphics, cardOut.get(0).head(), x + 4, y + 2, 1.5f);
            huge(graphics, top, x + 30 + (w - 34) / 2, y + 8, 1.2f, 0xFFFFFFFF);
            float stamp = 1.2f + Math.max(0, 250 - since) / 160f; // slams down
            huge(graphics, low, x + 30 + (w - 34) / 2, y + 20, stamp, 0xFFFF6060);
            if (since < 120) graphics.fill(x, y, x + w, y + 28, 0x90FFFFFF);
        }

        private void ribbon(String text, long elapsed) {
            ribbon = text;
            ribbonAt = elapsed;
            sound(SoundEvents.FIREWORK_ROCKET_TWINKLE, 0.7f, 1.1f);
            AuktionMod.Sfx.chord(3);
        }

        /** A gold ribbon that flies across the screen when the game reaches a new stage. */
        private void drawRibbon(GuiGraphicsExtractor graphics, double t, long elapsed) {
            long since = elapsed - ribbonAt;
            if (since > 1500 || t >= 1) return;
            int slide = since < 220 ? (int) ((220 - since) * width / 220) : since > 1200 ? (int) -((since - 1200) * width / 300) : 0;
            int y = playBottom() / 2 + 8;
            graphics.fill(slide, y - 16, width + slide, y + 16, 0xE0140C30);
            graphics.fill(slide, y - 16, width + slide, y - 13, 0xFFFFD700);
            graphics.fill(slide, y + 13, width + slide, y + 16, 0xFFFFD700);
            for (int i = 0; i < 16; i++) { // speed lines
                int x = Math.floorMod(i * 97 + (int) (elapsed / 2), width);
                graphics.fill(x + slide, y - 11 + i * 7 % 22, x + slide + 18, y - 10 + i * 7 % 22, 0x60FFFFFF);
            }
            huge(graphics, ribbon, width / 2 + slide, y, 2.4f, 0xFFFFE066);
        }

        /** The moment the game is decided: the winners fill the screen. */
        private void winnerReveal(GuiGraphicsExtractor graphics, long since) {
            if (!revealed) {
                revealed = true;
                AuktionMod.Sfx.fanfare(0);
                sound(SoundEvents.TOTEM_USE, 0.6f, 1f);
            }
            int count = Math.min(Math.min(winners, ranking.size()), 5), mid = width / 2, y = height / 2 - 8;
            graphics.fill(0, 0, width, height - 30, ((int) Math.min(210, since) << 24) | 0x0A0620);
            rays(graphics, since, mid, y, 0x30FFD700);
            shockwave(graphics, mid, y, since / 4.0, 0xFFFFE066);
            shockwave(graphics, mid, y, Math.max(0, since - 250) / 5.0, 0xFFFFFFFF);
            float size = (float) ((count == 1 ? 5 : 2.5) * Math.min(1, since / 350.0) + Math.max(0, 1 - Math.abs(since - 420) / 120.0) * 0.6);
            int step = (int) (16 * (count == 1 ? 5 : 2.5)) + 8;
            for (int i = 0; i < count; i++) {
                ItemStack face = podium.computeIfAbsent(ranking.get(i), RaceScreen::head);
                int x = mid + i * step - (count - 1) * step / 2;
                big(graphics, face, x - (int) (8 * size), y - (int) (8 * size), size);
                if (count > 1) tag(graphics, ranking.get(i), x, y + 24, step - 4, 0xFFFFFFFF);
            }
            huge(graphics, winners == 1 ? "WINNER!" : "WINNERS!", mid, y - 58, (float) (3 + Math.sin(since / 110.0) * 0.2),
                    RAINBOW[(int) (since / 130 % RAINBOW.length)]);
            if (count == 1) huge(graphics, ranking.get(0), mid, y + 54, 2.2f, 0xFFFFFFFF);
            confetti(graphics, since, 160);
            if (since < 160) graphics.fill(0, 0, width, height - 30, 0xC0FFFFFF);
        }

        // ------------------------------------------------------- Effects and the final duel

        private final java.util.Map<String, int[]> where = new java.util.HashMap<>();
        private record Burst(int x, int y, long at, Racer racer) {}
        private final List<Burst> bursts = new ArrayList<>();
        private long stageAt = -1;
        private int impacts;

        /** A round, soft light made of rings. */
        private void glow(GuiGraphicsExtractor graphics, int x, int y, int radius, int rgb, int strength) {
            for (int k = 8; k >= 1; k--) {
                oval(graphics, x, y, radius * k / 8, radius * k / 8, (Math.max(1, strength / 8) << 24) | rgb);
            }
        }

        /** Flash, shock rings, sparks and a head flying off when somebody goes out. */
        private void drawBursts(GuiGraphicsExtractor graphics, long elapsed) {
            for (Burst b : bursts) {
                long age = elapsed - b.at();
                if (age < 0 || age > 1500) continue;
                int x = b.x(), y = b.y() - 8, team = color(b.racer()) & 0xFFFFFF;
                if (age < 700) { // a pillar of light marks the spot
                    int fade = (int) (150 * (1 - age / 700.0)), half = (int) (12 - age / 70);
                    graphics.fillGradient(x - half, 24, x + half, y + 10, team, (fade << 24) | team);
                    graphics.fillGradient(x - half / 3 - 1, 24, x + half / 3 + 1, y + 10, 0x00FFFFFF, (fade << 24) | 0xFFFFFF);
                    glow(graphics, x, y, 30, team, fade);
                    for (int k = 0; k < 7; k++) { // cracks in the ground
                        double angle = k * 0.9 + b.x();
                        double long_ = Math.min(1, age / 140.0) * (14 + k * 5 % 13);
                        streak(graphics, x, y + 8, x + Math.cos(angle) * long_, y + 8 + Math.sin(angle) * long_ * 0.4,
                                1, (fade << 24) | 0xFFF0C0);
                    }
                }
                if (age < 800) {
                    for (int k = 0; k < 14; k++) { // streaks flying out
                        double angle = k * Math.PI / 7 + 0.2, near = age / 9.0, far = near + 16 * (1 - age / 800.0);
                        streak(graphics, x + Math.cos(angle) * near, y + Math.sin(angle) * near,
                                x + Math.cos(angle) * far, y + Math.sin(angle) * far, 1,
                                ((int) (255 * (1 - age / 800.0)) << 24) | 0xFFFFFF);
                    }
                }
                for (int k = 0; k < 9; k++) { // smoke
                    double part = age / 1500.0;
                    int sx = x + (int) (Math.cos(k * 2.1) * (6 + part * 26)), sy = y + 6 - (int) (part * (18 + k * 3));
                    oval(graphics, sx, sy, (int) (4 + part * 7), (int) (3 + part * 6), ((int) (90 * (1 - part)) << 24) | 0x9090A0);
                }
                if (age < 220) glow(graphics, x, y, (int) (14 + age / 6), 0xFFFFFF, (int) (230 - age));
                if (age < 600) {
                    int alpha = (int) (255 * (1 - age / 600.0));
                    shockwave(graphics, x, y + 6, 6 + age / 9.0, (alpha << 24) | 0xFFFFFF);
                    shockwave(graphics, x, y + 6, 2 + age / 14.0, (alpha << 24) | team);
                }
                for (int k = 0; k < 26; k++) {
                    double angle = k * 2.39996, speed = 24 + (k * 37 % 46), time = age / 1000.0;
                    int px = x + (int) (Math.cos(angle) * speed * time * 1.4);
                    int py = y + (int) (Math.sin(angle) * speed * time - 46 * time + 90 * time * time);
                    int size = age < 500 ? 3 : age < 1000 ? 2 : 1;
                    graphics.fill(px, py, px + size, py + size,
                            k % 3 == 0 ? 0xFFFFE066 : k % 3 == 1 ? 0xFF000000 | team : 0xFFFFFFFF);
                }
                if (age < 1100) { // the head pops off
                    double time = age / 1000.0;
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(x + (float) ((b.x() % 2 == 0 ? 40 : -40) * time), y - (float) (120 * time - 130 * time * time) - 6);
                    graphics.pose().rotate((float) (age / 90.0));
                    big(graphics, b.racer().head(), -8, -8, 1f);
                    graphics.pose().popMatrix();
                }
            }
        }

        /** A line in any direction. */
        private void streak(GuiGraphicsExtractor graphics, double x0, double y0, double x1, double y1, int thick, int color) {
            double length = Math.hypot(x1 - x0, y1 - y0);
            if (length < 1) return;
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) x0, (float) y0);
            graphics.pose().rotate((float) Math.atan2(y1 - y0, x1 - x0));
            graphics.fill(0, -thick / 2, (int) length + 1, thick - thick / 2, color);
            graphics.pose().popMatrix();
        }

        /** Depth and light on top of every game: particles near and far, and a colour of its own. */
        private void atmosphere(GuiGraphicsExtractor graphics, long elapsed) {
            int bottom = playBottom(), tall = bottom - 24;
            int[] tint = {0x3FA8FF, 0xFFB040, 0xFF6A10, 0xFF2040, 0xFFE080, 0x10D8E0, 0xC040FF, 0x40FF80, 0x20A0FF,
                    0xFFFFFF, 0xFFC040, 0xFFB060};
            graphics.fillGradient(0, 24, width, 24 + tall / 3, 0x2A000000 | tint[game], tint[game]);
            graphics.fillGradient(0, bottom - tall / 4, width, bottom, tint[game], 0x22000000 | tint[game]);
            for (int i = 0; i < 70; i++) {
                int near = i % 3 + 1; // bigger and faster means closer
                int rise = (int) (elapsed / (70 / near) + i * 97);
                int sway = (int) (Math.sin(elapsed / 700.0 + i) * 6 * near);
                int x = Math.floorMod(i * 149 + sway + (game == 0 ? (int) (-elapsed / (24 / near)) : 0), width);
                boolean falling = game == 0 || game == 1 || game == 4 || game == 6;
                int y = 24 + (falling ? Math.floorMod(rise, tall - 4) : tall - 4 - Math.floorMod(rise, tall - 4));
                int color = game == 0 ? 0xFFFFFF : game == 1 ? 0xE8D8B0 : game == 2 ? (i % 2 == 0 ? 0xFFC040 : 0xFF6A20)
                        : game == 3 ? 0xFF7040 : game == 4 ? 0xFFFFFF : game == 5 ? 0x6FF6FF : game == 6 ? PARTY[i % 5] & 0xFFFFFF
                        : game == 7 ? 0x80FF90 : game == 10 ? 0xFFE066 : 0xFFFFFF;
                graphics.fill(x, y, x + near, y + near, ((60 + near * 45) << 24) | color);
                if (near == 3) glow(graphics, x + 1, y + 1, 7, color, 56);
                if (near > 1 && (game == 2 || game == 3 || game == 5)) { // a little tail
                    graphics.fill(x, y + near, x + 1, y + near + near * 2, (50 << 24) | color);
                }
            }
        }

        /** Lights and details that belong to each game. */
        private void scenery(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            if (game == 1 || game == 3) { // floodlights sweeping the arena
                for (int side = 0; side < 2; side++) {
                    int from = side == 0 ? 6 : width - 6;
                    double to = width / 2.0 + Math.sin(elapsed / 900.0 + side * 3) * width / 4;
                    for (int k = 0; k < 3; k++) {
                        streak(graphics, from, 26, to, bottom - 40, 22 - k * 7, game == 3 ? 0x12FF5040 : 0x12FFF0C0);
                    }
                    glow(graphics, from, 28, 16, game == 3 ? 0xFF6040 : 0xFFF2C0, 160);
                }
            }
            if (game == 1) { // craters and settling dust where anvils have hit
                for (Burst b : bursts) {
                    int alpha = (int) Math.max(60, 170 - (elapsed - b.at()) / 30);
                    for (int k = 0; k < 9; k++) {
                        double angle = k * 0.7 + b.x(), far = 10 + k * 7 % 11;
                        streak(graphics, b.x() + Math.cos(angle) * 8, b.y() + Math.sin(angle) * 3,
                                b.x() + Math.cos(angle) * far * 1.6, b.y() + Math.sin(angle) * far * 0.6, 1, alpha << 24 | 0x40301C);
                    }
                }
            }
            if (game == 3) { // a circle of runes turning under the boss
                int x = bossPos[0], y = bossPos[1] - 4;
                glow(graphics, x, y - 26, 62, 0xFF2A30, 80);
                for (int k = 0; k < 36; k++) {
                    double angle = k * Math.PI / 18 + elapsed / 1400.0;
                    int px = x + (int) (Math.cos(angle) * 58), py = y + (int) (Math.sin(angle) * 20);
                    int size = k % 6 == 0 ? 3 : 1;
                    graphics.fill(px - size, py - size, px + size, py + size, k % 6 == 0 ? 0xFFFFC040 : 0xB0FF5040);
                }
            }
            if (game == 2) { // lava bubbles that swell and burst
                int surface = bottom - 14 - (int) (t * 16);
                for (int i = 0; i < 12; i++) {
                    long time = elapsed + i * 317L;
                    int age = (int) (time % 1300);
                    int x = noise((int) (time / 1300) * 17 + i * 5, width);
                    if (age < 950) {
                        int size = 2 + age / 150;
                        oval(graphics, x, surface + 2, size, size, 0xE0FF9A20);
                        graphics.fill(x - size / 2, surface + 2 - size / 2, x - size / 2 + 2, surface + 2 - size / 2 + 1, 0xFFFFF2B0);
                    } else {
                        for (int k = -2; k <= 2; k++) {
                            int up = (age - 950) / 14;
                            graphics.fill(x + k * (3 + up / 2), surface - up + k * k, x + k * (3 + up / 2) + 2,
                                    surface - up + k * k + 2, 0xFFFFC040);
                        }
                    }
                }
            }
            if (game == 2) { // heat from below
                graphics.fillGradient(0, bottom - 70, width, bottom, 0x00FF5000, 0x50FF7A10);
                for (int i = 0; i < 5; i++) {
                    glow(graphics, width * (i * 2 + 1) / 10, bottom - 8, 34 + (int) (Math.sin(elapsed / 500.0 + i) * 5), 0xFF8020, 70);
                }
            }
        }

        /** The two who are left, or nothing when it is not yet a duel. */
        private List<Racer> finalists(double t) {
            List<Racer> two = new ArrayList<>();
            if (winners != 1 || racers.size() < 2 || t >= 1) return two;
            for (Racer r : racers) {
                if (racing() ? t > late(0.62) && r.place() < 2 : !gone.contains(r.name())) two.add(r);
            }
            if (two.size() != 2) two.clear();
            two.sort((a, b) -> a.name().compareTo(b.name()));
            return two;
        }

        /** Dims everything except the circles of light. */
        private void dim(GuiGraphicsExtractor graphics, List<int[]> lights, int strength) {
            int cell = Math.max(4, (int) Math.round(4 * zoom())), bottom = playBottom();
            for (int y = 24; y < bottom; y += cell) {
                int from = 0, last = -1;
                for (int x = 0; x <= width + cell; x += cell) {
                    int dark = -1;
                    if (x < width) {
                        double lit = 0;
                        for (int[] light : lights) {
                            double dx = x + cell / 2 - light[0], dy = y + cell / 2 - light[1];
                            lit = Math.max(lit, 1 - Math.sqrt(dx * dx + dy * dy) / light[2]);
                        }
                        dark = (int) (strength * (1 - Math.max(0, Math.min(1, lit * 2.4)))) / 8 * 8;
                    }
                    if (dark != last) {
                        if (last > 0) graphics.fill(from, y, Math.min(width, x), Math.min(bottom, y + cell), last << 24);
                        from = x;
                        last = dark;
                    }
                }
            }
        }

        /** On the map: spotlights, golden rings and attacks that only just miss. */
        private void duelStage(GuiGraphicsExtractor graphics, double t, long elapsed) {
            List<Racer> two = finalists(t);
            if (two.isEmpty()) return;
            if (stageAt < 0) stageAt = elapsed;
            if (game == 10) return;
            long age = elapsed - stageAt;
            List<int[]> lights = new ArrayList<>();
            for (Racer r : two) {
                int[] at = where.get(r.name());
                if (at != null) lights.add(new int[]{at[0], at[1] - 10, 62});
            }
            if (lights.size() < 2) return;
            double last = 0;
            for (Racer r : two) last = Math.max(last, racing() ? 0 : Math.min(1, r.arrives()));
            if (game != 5) dim(graphics, lights, (int) Math.min(game == 3 ? 56 : 104, age / 6));
            for (Racer r : two) {
                int[] at = where.get(r.name());
                int pulse = (int) (Math.sin(elapsed / 130.0) * 2);
                shockwave(graphics, at[0], at[1], 13 + pulse, 0xC0FFD700);
                for (int k = 0; k < 6; k++) { // golden sparks circling
                    double angle = elapsed / 350.0 + k * Math.PI / 3;
                    int x = at[0] + (int) (Math.cos(angle) * 16), y = at[1] - 12 + (int) (Math.sin(angle) * 7);
                    graphics.fill(x, y, x + 2, y + 2, 0xFFFFE066);
                }
            }
            // Near misses, until the real finishing blow is on its way
            if (age < 1700 || (!racing() && (last - t) * MILLIS < 1300)) return;
            long beat = (age - 1700) % 1500;
            int round = (int) ((age - 1700) / 1500);
            int[] target = where.get(two.get(round % 2).name());
            int x = target[0] + (round / 2 % 2 == 0 ? 24 : -24), y = target[1];
            if (beat < 700) {
                double go = beat / 700.0;
                oval(graphics, x, y, 9, 3, elapsed / 90 % 2 == 0 ? 0xC0FF2222 : 0x60FF2222);
                if (game == 1) {
                    anvil(graphics, x, (int) (26 + (y - 37) * go * go));
                } else if (game == 2) {
                    fireball(graphics, x - 30, playBottom() - 6, x, y - 4, go, 40);
                } else if (game == 3) {
                    fireball(graphics, arenaX(), arenaY() - 34, x, y - 4, go, 26);
                } else if (game == 4) {
                    int py = (int) (26 + (y - 36) * go * go);
                    graphics.fill(x - 4, py, x + 4, py + 10, 0xFFD8342C);
                    graphics.fill(x - 4, py + 3, x + 4, py + 6, 0xFFF2F2F2);
                    graphics.fill(x, py - 4, x + 1, py, elapsed / 70 % 2 == 0 ? 0xFFFFE066 : 0xFFFF7A1A);
                } else if (game == 5) {
                    for (int k = 0; k < 3; k++) shockwave(graphics, x, y - 6, (1 - go) * 40 + k * 6, 0xC02CE0E6);
                } else {
                    for (int k = 0; k < 4; k++) { // a falling icicle
                        int py = (int) (26 + (y - 40) * go * go) + k * 3;
                        graphics.fill(x - 3 + k / 2 + 1, py, x + 3 - k / 2, py + 3, 0xFFCFF4FF);
                    }
                }
            } else if (beat < 1200) {
                long since = beat - 700;
                int rgb = game == 0 ? 0xCFF4FF : game == 1 ? 0xC8BBAA : game == 5 ? 0x2CE0E6 : 0xFF8A2A;
                glow(graphics, x, y - 4, (int) (10 + since / 14), rgb, (int) (220 - since / 3));
                dust(graphics, x, y, since, rgb);
                graphics.centeredText(font, round % 3 == 0 ? "CLOSE ONE!" : round % 3 == 1 ? "MISSED!" : "WOW!",
                        target[0], Math.max(58, target[1] - 44 - (int) (since / 60)), 0xFF7CFF7C);
                if (impacts <= round) {
                    impacts = round + 1;
                    sound(SoundEvents.FIREWORK_ROCKET_BLAST, 0.5f, 0.7f);
                }
            }
        }

        /** At the top of the screen: the two finalists face to face. */
        private void duelCards(GuiGraphicsExtractor graphics, double t, long elapsed) {
            List<Racer> two = finalists(t);
            if (two.isEmpty() || stageAt < 0 || elapsed - stageAt < (racing() ? 0 : 1900)) return;
            int w = Math.min(130, width / 2 - 26), y = 25;
            double slide = Math.max(0, 1 - (elapsed - stageAt - (racing() ? 0 : 1900)) / 300.0);
            for (int side = 0; side < 2; side++) {
                Racer r = two.get(side);
                int x = side == 0 ? 4 - (int) (slide * w) : width - 4 - w + (int) (slide * w);
                int team = color(r);
                graphics.fill(x, y, x + w, y + 24, 0xE0101020);
                frame(graphics, x + 1, y + 1, w - 2, 22, elapsed / 300 % 2 == side ? 0xFFFFD700 : 0xFF8A7420);
                graphics.fill(side == 0 ? x : x + w - 3, y, side == 0 ? x + 3 : x + w, y + 24, team);
                big(graphics, r.head(), side == 0 ? x + 6 : x + w - 26, y + 2, 1.25f);
                String name = font.plainSubstrByWidth(r.name(), w - 34);
                graphics.text(font, name, side == 0 ? x + 29 : x + w - 29 - font.width(name), y + 4, 0xFFFFFFFF);
                for (int k = 0; k < 10; k++) { // nerves
                    double level = 6 + 3 * Math.sin(elapsed / 210.0 + side * 2) + (t - 0.6) * 8;
                    int bx = side == 0 ? x + 29 + k * 6 : x + w - 34 - k * 6;
                    if (bx < x + 2 || bx + 5 > x + w - 2) continue;
                    graphics.fill(bx, y + 15, bx + 5, y + 19, k < level ? k > 6 ? 0xFFFF4444 : 0xFF7CFF7C : 0xFF303040);
                }
            }
            huge(graphics, "1 VS 1", width / 2, 37, 1.3f + (float) Math.abs(Math.sin(elapsed / 220.0)) * 0.2f, 0xFFFF5555);
        }

        // ------------------------------------------------------- Scenery

        private static int noise(int i, int range) {
            return Math.floorMod(i * 7919 + i * i * 131, Math.max(1, range));
        }

        /** Darker corners, so the middle of the screen stands out. */
        private void vignette(GuiGraphicsExtractor graphics) {
            int bottom = playBottom();
            for (int i = 0; i < 9; i++) {
                int color = (9 - i) * 9 << 24;
                graphics.fill(i * 4, 24, i * 4 + 4, bottom, color);
                graphics.fill(width - i * 4 - 4, 24, width - i * 4, bottom, color);
            }
            graphics.fillGradient(0, bottom - 18, width, bottom, 0x00000000, 0x60000000);
        }

        private void nightSky(GuiGraphicsExtractor graphics, long elapsed, int top) {
            int x = width - 70, y = 42;
            glow(graphics, x, y, 24, 0xBFE0FF, 110);
            oval(graphics, x, y, 8, 8, 0xFFF2F6FF);
            oval(graphics, x + 3, y - 2, 2, 2, 0xFFD0D8EA);
            oval(graphics, x - 3, y + 3, 1, 1, 0xFFD0D8EA);
            long shot = elapsed % 4200; // a shooting star now and then
            if (shot < 700) {
                int round = (int) (elapsed / 4200);
                int sx = noise(round + 3, width - 120) + (int) (shot / 5), sy = 28 + noise(round, 14) + (int) (shot / 30);
                for (int k = 0; k < 9; k++) graphics.fill(sx - k * 3, sy - k / 2, sx - k * 3 + 3, sy - k / 2 + 1, (240 - k * 26) << 24 | 0xFFFFFF);
            }
        }

        /** Behind the arena: a skyline and two sweeping searchlights. */
        private void arenaSky(GuiGraphicsExtractor graphics, long elapsed, boolean nether) {
            int horizon = arenaY() - radiusY() + 16;
            for (int x = 0, i = 0; x < width; x += 22, i++) {
                int tall = 8 + noise(i, 26);
                graphics.fill(x, horizon - tall, x + 20, horizon + 40, nether ? 0xFF22070C : 0xFF0D1430);
                for (int w = 0; w < 3; w++) {
                    if (noise(i * 3 + w, 3) != 0) continue;
                    graphics.fill(x + 3 + w * 6, horizon - tall + 4, x + 5 + w * 6, horizon - tall + 7,
                            nether ? 0xFFFF7A2A : 0xFFFFE08A);
                }
            }
            for (int side = 0; side < 2; side++) {
                int from = side == 0 ? 10 : width - 10;
                double swing = Math.sin(elapsed / 1300.0 + side * 2) * 0.35 + (side == 0 ? 0.75 : -0.75);
                graphics.pose().pushMatrix();
                graphics.pose().translate(from, horizon + 10);
                graphics.pose().rotate((float) (swing - Math.PI / 2));
                graphics.fill(0, -3, width / 2, 3, 0x22FFFFFF);
                graphics.fill(0, -9, width / 2, 9, nether ? 0x14FF5030 : 0x1480B0FF);
                graphics.pose().popMatrix();
            }
        }

        /** On the arena: flashing cameras, banners and, for the boss, a ring of fire. */
        private void arenaLife(GuiGraphicsExtractor graphics, long elapsed, boolean nether) {
            int x = arenaX(), y = arenaY(), rx = radiusX(), ry = radiusY();
            for (int i = 0; i < 7; i++) { // camera flashes in the stands
                long round = (elapsed + i * 233L) / 640;
                if ((elapsed + i * 233L) % 640 > 110) continue;
                double angle = noise((int) round + i * 31, 628) / 100.0;
                int cx = x + (int) (Math.cos(angle) * (rx + 17)), cy = y + (int) (Math.sin(angle) * (ry + 10));
                if (cy > playBottom() - 4) continue;
                glow(graphics, cx, cy, 7, 0xFFFFFF, 190);
                graphics.fill(cx - 1, cy - 1, cx + 2, cy + 2, 0xFFFFFFFF);
            }
            for (int i = 0; i < 6; i++) { // banners along the far wall
                double angle = Math.PI * 1.18 + i * Math.PI * 0.128;
                int bx = x + (int) (Math.cos(angle) * (rx + 3)), by = y + (int) (Math.sin(angle) * (ry + 2));
                int wave = (int) Math.round(Math.sin(elapsed / 220.0 + i));
                graphics.fill(bx - 4, by - 2, bx + 4, by + 10, nether ? 0xFF8A0E14 : TEAM[i]);
                graphics.fill(bx - 4, by + 10 + wave, bx - 1, by + 13 + wave, nether ? 0xFF8A0E14 : TEAM[i]);
                graphics.fill(bx + 1, by + 10 - wave, bx + 4, by + 13 - wave, nether ? 0xFF8A0E14 : TEAM[i]);
                graphics.fill(bx - 1, by + 2, bx + 1, by + 6, 0xFFFFD700);
            }
            if (nether) {
                glow(graphics, x, y + 10, ry * 3 / 4, 0xFF2A10, 70);
                for (int i = 0; i < 70; i++) {
                    double angle = i * Math.PI * 2 / 70;
                    int fx = x + (int) (Math.cos(angle) * (rx - 3)), fy = y + (int) (Math.sin(angle) * (ry - 2));
                    int flame = 2 + (int) (Math.abs(Math.sin(elapsed / 120.0 + i * 1.7)) * 5);
                    graphics.fill(fx - 1, fy - flame, fx + 2, fy, 0xB0FF5A12);
                    graphics.fill(fx, fy - flame / 2, fx + 1, fy, 0xFFFFD050);
                }
            }
        }

        /** Stalactites, glowing crystals and heat behind the parkour. */
        private void caveDepth(GuiGraphicsExtractor graphics, double camera, int bottom, long elapsed) {
            glow(graphics, width / 3, bottom - bottom / 3, bottom / 3, 0xFF5A10, 90);
            glow(graphics, width * 3 / 4, bottom - bottom / 4, bottom / 4, 0xFF8A20, 80);
            for (int i = 0; i < 9; i++) { // crystals drifting past on the far wall
                int x = 14 + noise(i, width - 28);
                int y = 24 + (int) Math.floorMod(noise(i + 9, 997) + (long) (camera * 0.45), (long) bottom - 24);
                int rgb = i % 3 == 0 ? 0x55FFEE : i % 3 == 1 ? 0xC060FF : 0xFFD040;
                glow(graphics, x, y, 9 + (int) (Math.sin(elapsed / 300.0 + i) * 2), rgb, 100);
                graphics.fill(x - 1, y - 4, x + 1, y + 3, 0xFF000000 | rgb);
                graphics.fill(x + 1, y - 1, x + 3, y + 3, 0xC0000000 | rgb);
            }
            for (int i = 0; i < width / 26 + 1; i++) {
                int x = i * 26 + noise(i, 12), tall = 6 + noise(i + 5, 20);
                for (int k = 0; k < tall; k += 2) {
                    int half = Math.max(1, (tall - k) * 6 / tall);
                    graphics.fill(x - half, 24 + k, x + half, 26 + k, 0xFF160806);
                }
                long drop = (elapsed + i * 617L) % 2600;
                if (i % 3 == 0 && drop < 1100) {
                    int y = 24 + tall + (int) (drop * drop / 6000);
                    if (y < bottom - 8) graphics.fill(x, y, x + 2, y + 4, 0xFFFF9A2A);
                }
            }
        }

        private void lavaShine(GuiGraphicsExtractor graphics, int surface, int bottom, long elapsed) {
            for (int i = 0; i < 14; i++) { // bubbles that swell and burst
                long age = (elapsed + i * 397L) % 1500;
                long round = (elapsed + i * 397L) / 1500;
                int x = noise((int) round * 13 + i, width), y = surface + 4 + noise(i + (int) round, Math.max(1, bottom - surface - 6));
                if (age < 1100) {
                    int size = 1 + (int) (age / 260);
                    oval(graphics, x, y, size + 1, size, 0xC0FF8A1A);
                    oval(graphics, x, y - 1, size, Math.max(1, size - 1), 0xFFFFC040);
                } else {
                    for (int k = 0; k < 5; k++) {
                        int px = x + (int) (Math.cos(k * 1.3) * (age - 1100) / 30), py = y - (int) (Math.abs(Math.sin(k * 1.3 + 1)) * (age - 1100) / 25);
                        graphics.fill(px, py, px + 2, py + 2, 0xFFFFD050);
                    }
                }
            }
            graphics.fillGradient(0, surface - 46, width, surface - 20, 0x00FF5000, 0x30FF5000);
        }

        /** A bright sky with a sun, islands drifting by and birds. */
        private void skyIslands(GuiGraphicsExtractor graphics, int bottom, long elapsed) {
            for (int i = 0; i < 5; i++) {
                int w = 34 + noise(i, 26);
                int x = (int) Math.floorMod(noise(i + 2, 900) + elapsed / (60 + i * 14), (long) width + 80) - 60;
                int y = i % 2 == 0 ? 40 + noise(i, bottom / 4) : bottom - 46 - noise(i, 30);
                y += (int) Math.round(Math.sin(elapsed / 700.0 + i) * 2);
                graphics.fill(x, y, x + w, y + 4, 0xC05FB04A);
                graphics.fill(x + 2, y + 4, x + w - 2, y + 9, 0xC0795336);
                graphics.fill(x + 8, y + 9, x + w - 9, y + 14, 0xC05E3F29);
                graphics.fill(x + w / 3, y - 9, x + w / 3 + 3, y, 0xC06E4621);
                graphics.fill(x + w / 3 - 5, y - 17, x + w / 3 + 8, y - 8, 0xC03E8E3A);
            }
            for (int i = 0; i < 4; i++) {
                int x = (int) Math.floorMod(noise(i, 700) + elapsed / (16 + i * 3), (long) width + 40) - 20;
                int y = 44 + i * 9 + (int) (Math.sin(elapsed / 300.0 + i) * 4);
                int flap = (int) (elapsed / 160 + i) % 2 == 0 ? -2 : 1;
                graphics.fill(x - 4, y + flap, x - 1, y + flap + 1, 0xFF203050);
                graphics.fill(x - 1, y, x + 2, y + 1, 0xFF203050);
                graphics.fill(x + 2, y + flap, x + 5, y + flap + 1, 0xFF203050);
            }
        }

        private int lanternX(int i) {
            return i % 2 == 0 ? 22 : width - 22;
        }

        private int lanternY(int i, int bottom) {
            return i < 2 ? 62 : bottom - 24;
        }

        /** Pillars, soul lanterns and twitching sculk sensors. */
        private void ancientCity(GuiGraphicsExtractor graphics, int bottom, long elapsed) {
            for (int i = 0; i < 5; i++) {
                int x = width * i / 5 + width / 10;
                graphics.fill(x - 9, 24, x + 9, 24 + 26 + noise(i, 18), 0xB0101C24);
                graphics.fill(x - 12, 24, x + 12, 30, 0xC0182830);
            }
            for (int i = 0; i < 7; i++) {
                int x = 26 + noise(i + 4, width - 52), y = 52 + noise(i + 11, bottom - 66);
                graphics.fill(x - 7, y, x + 7, y + 5, 0xFF0A3440);
                graphics.fill(x - 7, y, x + 7, y + 1, 0xFF1C7080);
                int twitch = (int) Math.round(Math.sin(elapsed / 130.0 + i * 2) * 2);
                graphics.fill(x - 6 + twitch, y - 6, x - 4 + twitch, y, 0xFF2CE0E6);
                graphics.fill(x + 4 - twitch, y - 6, x + 6 - twitch, y, 0xFF2CE0E6);
            }
            for (int i = 0; i < 4; i++) {
                int x = lanternX(i), y = lanternY(i, bottom);
                glow(graphics, x, y, 22, 0x40E8F0, 90);
                graphics.fill(x, y - 14, x + 1, y - 5, 0xFF556070);
                graphics.fill(x - 4, y - 5, x + 5, y + 6, 0xFF26303C);
                int flicker = (int) (elapsed / 110 + i) % 3;
                graphics.fill(x - 2, y - 2 - flicker / 2, x + 3, y + 4, 0xFF8FF6FF);
            }
        }

        // ------------------------------------------------------- TNT Run

        private static final int TICKS = 300;
        private int REBUILD = 15; // ticks until a block comes back
        private int COLUMNS = 24, ROWS = 12; // the TNT floor grows with the players
        private int[][][] path;                       // [racer][tick] = {column, row}
        private final List<List<Integer>> blown = new ArrayList<>(); // for each tile, the ticks when it was left

        private boolean inside(int c, int r) {
            double nx = (c + 0.5) / COLUMNS * 2 - 1, ny = (r + 0.5) / ROWS * 2 - 1;
            return nx * nx + ny * ny <= 1.2;
        }

        private boolean solid(int c, int r, double tick) {
            for (int when : blown.get(r * COLUMNS + c)) if (tick >= when && tick < when + REBUILD) return false;
            return true;
        }

        /** Works out every step before the game starts, so nobody ever stands on a missing block. */
        private void planTnt(Random random) {
            blown.clear();
            double grow = Math.max(1, Math.sqrt(racers.size() / 24.0));
            COLUMNS = (int) Math.ceil(24 * grow);
            ROWS = (int) Math.ceil(12 * grow);
            // fewer holes at once when the floor is crowded
            REBUILD = Math.max(3, Math.min(22, COLUMNS * ROWS * 3 / 5 / Math.max(1, racers.size())));
            for (int i = 0; i < COLUMNS * ROWS; i++) blown.add(new ArrayList<>());
            path = new int[racers.size()][TICKS + 2][];
            java.util.Set<Integer> taken = new java.util.HashSet<>();
            for (int i = 0; i < racers.size(); i++) {
                int c, r;
                do {
                    c = random.nextInt(COLUMNS);
                    r = random.nextInt(ROWS);
                } while (!inside(c, r) || !taken.add(r * COLUMNS + c));
                path[i][0] = new int[]{c, r};
            }
            for (int tick = 1; tick <= TICKS + 1; tick++) {
                for (int i = 0; i < racers.size(); i++) {
                    int[] from = path[i][tick - 1];
                    if (tick - 1 >= racers.get(i).arrives() * TICKS) { // already fallen
                        path[i][tick] = from;
                        taken.remove(from[1] * COLUMNS + from[0]);
                        continue;
                    }
                    List<int[]> near = new ArrayList<>(), far = new ArrayList<>();
                    for (int c = 0; c < COLUMNS; c++) {
                        for (int r = 0; r < ROWS; r++) {
                            if (!inside(c, r) || taken.contains(r * COLUMNS + c) || !solid(c, r, tick)) continue;
                            int apart = Math.max(Math.abs(c - from[0]), Math.abs(r - from[1]));
                            if (apart <= 1) near.add(new int[]{c, r});
                            else if (apart <= 5) far.add(new int[]{c, r});
                        }
                    }
                    List<int[]> choice = near.isEmpty() ? far : near;
                    if (choice.isEmpty()) {
                        path[i][tick] = from;
                        continue;
                    }
                    int[] to = choice.get(random.nextInt(choice.size()));
                    taken.remove(from[1] * COLUMNS + from[0]);
                    taken.add(to[1] * COLUMNS + to[0]);
                    blown.get(from[1] * COLUMNS + from[0]).add(tick);
                    path[i][tick] = to;
                }
            }
            // The block under somebody who is out goes too
            for (int i = 0; i < racers.size(); i++) {
                if (racers.get(i).arrives() > 1) continue;
                int tick = (int) Math.ceil(racers.get(i).arrives() * TICKS);
                int[] at = path[i][tick];
                blown.get(at[1] * COLUMNS + at[0]).add(tick);
            }
        }

        /** Day turns to sunset and then night while the floor disappears. */
        private void tntSky(GuiGraphicsExtractor graphics, double t, long elapsed, int bottom) {
            int top = t < 0.5 ? mix(0x4E9BE8, 0x5A3A9A, t / 0.5) : mix(0x5A3A9A, 0x080A24, (t - 0.5) / 0.5);
            int low = t < 0.5 ? mix(0xA8DCFF, 0xFF8A4A, t / 0.5) : mix(0xFF8A4A, 0x3A1A40, (t - 0.5) / 0.5);
            graphics.fillGradient(0, 24, width, bottom, top, low);
            if (t > 0.45) {
                int alpha = (int) Math.min(255, (t - 0.45) * 800);
                for (int i = 0; i < 70; i++) {
                    int x = noise(i * 13 + 1, width), y = 26 + noise(i * 29 + 7, Math.max(1, bottom / 2));
                    int size = i % 11 == 0 ? 2 : 1;
                    if ((elapsed / 300 + i) % 6 != 0) graphics.fill(x, y, x + size, y + size, (alpha << 24) | 0xFFFFFF);
                }
            }
            int sunX = 46 + (int) (t * (width - 92)), sunY = 44 + (int) (Math.pow(t * 2 - 1, 2) * 26);
            glow(graphics, sunX, sunY, 34, t > 0.72 ? 0xC8D8FF : 0xFFE060, 170);
            oval(graphics, sunX, sunY, 10, 10, t > 0.72 ? 0xFFEDF2FF : 0xFFFFF2A0);
            for (int layer = 0; layer < 2; layer++) { // hills far away
                int color = 0xFF000000 | mix(low & 0xFFFFFF, 0x101028, 0.3 + layer * 0.25) & 0xFFFFFF;
                for (int x = 0; x < width; x += 4) {
                    int tall = (int) (22 + Math.sin(x / (53.0 - layer * 19) + layer * 2) * 12 + Math.sin(x / 17.0 + layer) * 5);
                    graphics.fill(x, bottom - 46 + layer * 16 - tall, x + 4, bottom, color);
                }
            }
        }

        private static int mix(int a, int b, double part) {
            part = Math.max(0, Math.min(1, part));
            int color = 0xFF000000;
            for (int shift = 0; shift <= 16; shift += 8) {
                int from = a >> shift & 255, to = b >> shift & 255;
                color |= (int) (from + (to - from) * part) << shift;
            }
            return color;
        }

        /** The lake of lava under the floor, with waves. */
        private void tntLava(GuiGraphicsExtractor graphics, long elapsed, int bottom) {
            int surface = bottom - 20;
            glow(graphics, width / 2, bottom, width / 3, 0xFF6A10, 90);
            graphics.fillGradient(0, surface - 34, width, surface, 0x00FF6A10, 0x90FF6A10);
            tile(graphics, "lava_still", 0, surface, width, bottom - surface, (int) (elapsed / 110 % 20), 320);
            for (int x = 0; x < width; x += 3) {
                int wave = (int) (Math.sin(x / 17.0 + elapsed / 260.0) * 2 + Math.sin(x / 7.0 - elapsed / 190.0));
                graphics.fill(x, surface + wave - 2, x + 3, surface + wave + 1, 0xFFFFD24A);
            }
            for (int i = 0; i < 26; i++) { // embers rising
                int age = (int) ((elapsed / 3 + i * 137) % 700);
                int x = noise(i * 31 + 3, width) + (int) (Math.sin(age / 60.0 + i) * 7);
                graphics.fill(x, surface - age / 9, x + 2, surface - age / 9 + 2, ((255 - age / 3) << 24) | 0xFFB030);
            }
        }

        private void explosion(GuiGraphicsExtractor graphics, int x, int y, double since, double size) {
            if (since < 0 || since > 600) return;
            int alpha = (int) Math.max(0, 255 - since / 2.4);
            glow(graphics, x, y, (int) ((16 + since / 9) * size), 0xFF7A18, alpha);
            for (int k = 0; k < 7; k++) {
                double angle = k * 0.9, far = since / 18 * size;
                int radius = (int) Math.max(1, (9 - since / 80) * size);
                oval(graphics, x + (int) (Math.cos(angle) * far), y + (int) (Math.sin(angle) * far * 0.7), radius, radius,
                        (alpha << 24) | (k % 2 == 0 ? 0xFFB030 : 0xFFF2C0));
            }
            shockwave(graphics, x, y, (8 + since / 6) * size, (alpha << 24) | 0xFFFFFF);
        }

        private void tntRun(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            tntSky(graphics, t, elapsed, bottom);
            for (int i = 0; i < 9; i++) {
                int x = Math.floorMod(i * 113 + (int) (elapsed / (30 + i % 3 * 20)), width + 80) - 60;
                int y = 30 + Math.floorMod(i * 61, Math.max(1, bottom - 50));
                oval(graphics, x + 22, y + 3, 26, 6, 0x34FFFFFF);
                oval(graphics, x + 16, y - 1, 13, 7, 0x34FFFFFF);
            }
            skyIslands(graphics, bottom, elapsed);
            tntLava(graphics, elapsed, bottom);
            if (path == null) return;
            int tile = Math.max(7, Math.min(18, Math.min((width - 40) / COLUMNS, (bottom - 74) / ROWS)));
            int left = width / 2 - COLUMNS * tile / 2, top = 24 + (bottom - 24 - ROWS * tile) / 2 + 8;
            double tick = t * TICKS;
            int standing = 0, total = 0;
            for (int r = 0; r < ROWS; r++) { // the floor casts a shadow on the lava
                int from = -1, to = -1;
                for (int c = 0; c < COLUMNS; c++) {
                    if (!inside(c, r)) continue;
                    if (from < 0) from = c;
                    to = c;
                }
                if (from >= 0) graphics.fill(left + from * tile + 8, top + r * tile + 14, left + (to + 1) * tile + 8,
                        top + (r + 1) * tile + 14, 0x2C000000);
            }
            for (int r = 0; r < ROWS; r++) {
                for (int c = 0; c < COLUMNS; c++) {
                    if (!inside(c, r)) continue;
                    int x = left + c * tile, y = top + r * tile;
                    total++;
                    double gone = -1, back = 99, soon = 99;
                    for (int when : blown.get(r * COLUMNS + c)) {
                        double since = tick - when;
                        if (since >= 0 && since < REBUILD) gone = since;
                        else if (since >= REBUILD && since < REBUILD + 1.5) back = since - REBUILD;
                        else if (since < 0 && since > -0.9) soon = -since;
                    }
                    if (gone >= 0) {
                        if (gone < 2.6) { // the primed block tumbles down and explodes
                            double part = gone / 2.6;
                            double fy = y + tile / 2.0 + part * part * (bottom - 26 - y);
                            if (part < 0.86) {
                                graphics.pose().pushMatrix();
                                graphics.pose().translate(x + tile / 2f, (float) fy);
                                graphics.pose().rotate((float) (part * ((c + r) % 2 == 0 ? 5 : -5)));
                                float size = (float) ((1 - part * 0.45) * (tile - 1) / 16.0);
                                graphics.pose().scale(size, size);
                                tile(graphics, "tnt_side", -8, -8, 16, 16, 0, 16);
                                if ((int) (gone * 6) % 2 == 0) graphics.fill(-8, -8, 8, 8, 0xB0FFFFFF);
                                graphics.pose().popMatrix();
                            } else if ((c * 3 + r) % 3 == 0) { // some of them, so it is not one big blur
                                explosion(graphics, x + tile / 2, bottom - 20, (part - 0.86) / 0.14 * 500, 0.7);
                            }
                        }
                        continue;
                    }
                    standing++;
                    int rise = back < 1.5 ? (int) ((1.5 - back) * 8) : 0; // new blocks float up
                    int sink = soon < 0.9 ? (int) ((0.9 - soon) * 3) : 0;
                    block(graphics, x, y + rise + sink, tile);
                    if (rise > 0) graphics.fill(x, y + rise, x + tile - 1, y + rise + tile - 1, 0x6080FFFF);
                    if (soon < 0.9 && t > 0) { // somebody is standing here: it lights up
                        int flash = (int) (elapsed / 70 % 2 == 0 ? 0xC0 : 0x50);
                        graphics.fill(x, y + sink, x + tile - 1, y + sink + tile - 1, (flash << 24) | 0xFFFFFF);
                    }
                }
            }
            List<double[]> order = new ArrayList<>();
            for (int i = 0; i < racers.size(); i++) {
                double u = Math.min(tick, racers.get(i).arrives() * TICKS);
                int step = Math.min(TICKS, (int) u);
                double part = Math.min(1, (u - step) / 0.75);
                int[] a = path[i][step], b = path[i][step + 1];
                double x = left + (a[0] + (b[0] - a[0]) * part + 0.5) * tile;
                double y = top + (a[1] + (b[1] - a[1]) * part) * tile + tile * 0.6;
                boolean moved = a[0] != b[0] || a[1] != b[1];
                double hop = moved && t > 0 ? Math.sin(part * Math.PI) * (6 + Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1])) * 4) : 0;
                order.add(new double[]{x, y, hop, i, (a[0] - b[0]) * tile, (a[1] - b[1]) * tile});
            }
            order.sort((a, b) -> Double.compare(a[1], b[1]));
            for (double[] p : order) {
                Racer r = racers.get((int) p[3]);
                int x = (int) p[0], y = (int) p[1];
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    oval(graphics, x, y, (int) (8 - p[2] / 6), 3, 0x70000000);
                    if (p[2] > 2) { // a streak of their own colour behind the jump
                        double length = Math.hypot(p[4], p[5]) + 0.01;
                        for (int k = 1; k <= 4; k++) {
                            int px = x + (int) (p[4] / length * k * 5), py = y - 9 - (int) p[2] + (int) (p[5] / length * k * 5) + k;
                            graphics.fill(px - 3 + k / 2, py - 3 + k / 2, px + 3 - k / 2, py + 3 - k / 2,
                                    ((170 - k * 36) << 24) | color(r) & 0xFFFFFF);
                        }
                    }
                    runner(graphics, r, x, y - (int) p[2], since > -1100, elapsed);
                    if (p[2] > 16) graphics.text(font, "whoa!", x + 7, y - (int) p[2] - 24, 0xFFFFFF55);
                    tag(graphics, r.name(), x, y + 2, 54, r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else if (since < 1100) { // spinning all the way down into the lava
                    double part = since / 1100;
                    double fy = y - 8 - Math.sin(Math.min(1, part * 3) * Math.PI) * 14 + part * part * (bottom - 20 - y + 8);
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(x, (float) fy);
                    graphics.pose().rotate((float) (since / 110));
                    sprite(graphics, color(r), 0, 8, 2, 0, -6, -6);
                    big(graphics, r.head(), -6, -14, 0.75f);
                    graphics.pose().popMatrix();
                    explosion(graphics, x, y, since, 1.2);
                    for (int k = 0; k < 12; k++) { // TNT pieces
                        int px = x + (int) (Math.cos(k * 0.53) * since / 14);
                        int py = y + (int) (Math.sin(k * 0.53) * since / 30 - since / 9 * (k % 3) / 2 + since * since / 6000);
                        graphics.fill(px, py, px + 4, py + 4, k % 3 == 0 ? 0xFFEDE6DA : 0xFFD8342C);
                    }
                    soul(graphics, x, y, since);
                } else if (since < 1700) { // the splash
                    double part = (since - 1100) / 600;
                    glow(graphics, x, bottom - 18, 26, 0xFFC030, (int) (220 * (1 - part)));
                    for (int k = -5; k <= 5; k++) {
                        int py = bottom - 18 - (int) (Math.sin(part * Math.PI) * (26 - Math.abs(k) * 3));
                        graphics.fill(x + (int) (k * (3 + part * 9)), py, x + (int) (k * (3 + part * 9)) + 3, py + 3, 0xFFFFC040);
                    }
                }
            }
            if (t > 0.62 && t < 1) { // sudden death: burning TNT falls from the sky
                for (int i = 0; i < 5; i++) {
                    long time = elapsed + i * 431L;
                    int age = (int) (time % 1400);
                    int x = noise((int) (time / 1400) * 19 + i * 7, width);
                    int y = 26 + age * (bottom - 46) / 1100;
                    if (age < 1100) {
                        for (int k = 1; k < 6; k++) graphics.fill(x - 3 + k / 2, y - k * 6, x + 3 - k / 2, y - k * 6 + 5,
                                ((200 - k * 34) << 24) | 0xFF9020);
                        graphics.fill(x - 4, y - 4, x + 4, y + 4, 0xFFD8342C);
                        graphics.fill(x - 4, y - 1, x + 4, y + 1, 0xFFF2F2F2);
                    } else {
                        explosion(graphics, x, bottom - 20, (age - 1100) * 2, 0.8);
                    }
                }
            }
            if (t > 0.6 && t < 0.645) huge(graphics, "SUDDEN DEATH!", width / 2, bottom - 36, 2f, elapsed / 140 % 2 == 0 ? 0xFFFF4020 : 0xFFFFE060);
            int percent = total == 0 ? 100 : standing * 100 / total;
            graphics.text(font, "FLOOR", 8, 30, 0xFFFFE0A0);
            graphics.fill(8, 40, 70, 45, 0xC0000000);
            graphics.fill(9, 41, 9 + percent * 60 / 100, 44, percent > 60 ? 0xFF55FF55 : percent > 35 ? 0xFFFFC030 : 0xFFFF4040);
        }

        private void block(GuiGraphicsExtractor graphics, int x, int y, int tile) {
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, y);
            graphics.pose().scale((tile - 1) / 16f, (tile - 1) / 16f);
            tile(graphics, "tnt_side", 0, 0, 16, 16, 0, 16);
            graphics.pose().popMatrix();
            graphics.fill(x, y + tile - 1, x + tile - 1, y + tile + 2, 0xFF5E100C); // the side, so it looks solid
            graphics.fill(x, y, x + tile - 1, y + 1, 0x60FFFFFF);
        }

        // ------------------------------------------------------- Warden

        private static final int CELL = 6;

        /** Where a hider is: creeping around, then frozen with fear just before being found. */
        private int[] hider(Racer r, double t) {
            double until = Math.min(t, r.arrives() - 900 / MILLIS);
            double[] at = run(r, until);
            return new int[]{screenX(at[0] * 0.96), screenY(at[1] * 0.96)};
        }

        /** The Warden stalks the arena slowly; its attacks reach the victims. Returns {x, y, walking, height}. */
        private double[] wardenAt(double t) {
            double x = arenaX(), y = arenaY(), from = 0.02;
            for (Strike strike : strikes) {
                double tx = 0, ty = 0;
                for (Racer r : strike.victims()) {
                    int[] at = hider(r, strike.at());
                    tx += at[0];
                    ty += at[1];
                }
                tx /= strike.victims().size();
                ty /= strike.victims().size();
                boolean leap = strike.attack() == 4;
                double part = leap ? 1 : 0.4;
                double toX = x + (tx - x) * part + (leap ? (tx > width / 2.0 ? -28 : 28) : 0);
                double toY = y + (ty - y) * part;
                if (t < strike.at()) {
                    if (leap) { // one big jump just before it strikes
                        double go = Math.max(0, Math.min(1, 1 - (strike.at() - t) * MILLIS / 700));
                        return new double[]{x + (toX - x) * go, y + (toY - y) * go, 0, Math.sin(go * Math.PI) * 60};
                    }
                    double go = Math.max(0, Math.min(1, (t - from) / Math.max(0.001, strike.at() - 900 / MILLIS - from)));
                    go = go * go * (3 - 2 * go);
                    return new double[]{x + (toX - x) * go, y + (toY - y) * go, go > 0 && go < 1 ? 1 : 0, 0};
                }
                x = toX;
                y = toY;
                from = strike.at() + 500 / MILLIS;
            }
            return new double[]{x, y, 0, 0};
        }

        /** What the attacks look like, first charging and then hitting. */
        private void attacks(GuiGraphicsExtractor graphics, double t, long elapsed, int wx, int wy) {
            for (Strike strike : strikes) {
                double left = (strike.at() - t) * MILLIS, since = -left;
                if (left > 900 || since > 800) continue;
                int move = strike.attack();
                double charge = Math.max(0, Math.min(1, 1 - left / 900));
                if (left > 0) {
                    glow(graphics, wx, wy - 34, (int) (14 + 26 * charge), 0x40F8FF, (int) (80 + 150 * charge));
                    for (int k = 0; k < 12; k++) { // energy drawn into its chest
                        double angle = k * Math.PI / 6 + elapsed / 300.0, far = 60 * (1 - (elapsed / 400.0 + k / 12.0) % 1);
                        graphics.fill((int) (wx + Math.cos(angle) * far), (int) (wy - 34 + Math.sin(angle) * far * 0.7),
                                (int) (wx + Math.cos(angle) * far) + 2, (int) (wy - 34 + Math.sin(angle) * far * 0.7) + 2, 0xFF9FFBFF);
                    }
                    moveCall = MOVES[move] + "!";
                    moveSize = (float) (1.4 + charge * 0.5);
                }
                if (move == 1 && left <= 0) { // the slam rolls over the floor
                    double reach = since * 0.45;
                    int alpha = (int) Math.max(0, 255 - since / 3);
                    glow(graphics, wx, wy, (int) (30 + since / 6), 0x2CE0E6, alpha);
                    for (int k = 0; k < 3; k++) {
                        if (reach - k * 16 > 4) shockwave(graphics, wx, wy, reach - k * 16, (alpha << 24) | (k == 1 ? 0xFFFFFF : 0x2CE0E6));
                    }
                }
                for (Racer r : strike.victims()) {
                    int[] at = hider(r, t);
                    int x = at[0], y = at[1];
                    if (move == 0 && left <= 0 && since < 550) { // rings that fly to the victim
                        for (int k = 1; k <= 14; k++) {
                            double part = k / 14.0;
                            if (part > since / 140) break;
                            shockwave(graphics, (int) (wx + (x - wx) * part), (int) (wy - 34 + (y - 8 - wy + 34) * part),
                                    4 + k + since / 60, ((int) Math.max(0, 250 - since / 3) << 24) | 0x8FF6FF);
                        }
                        streak(graphics, wx, wy - 34, x, y - 8, 7, ((int) Math.max(0, 180 - since / 3) << 24) | 0x40E8FF);
                        streak(graphics, wx, wy - 34, x, y - 8, 2, ((int) Math.max(0, 255 - since / 3) << 24) | 0xFFFFFF);
                    }
                    if (move == 1 && left <= 0) { // a glowing crack to every victim
                        double grow = Math.min(1, since / 160);
                        int alpha = (int) Math.max(0, 255 - since / 3.2);
                        double px = wx, py = wy;
                        for (int k = 1; k <= 8 && k / 8.0 <= grow; k++) {
                            double jag = k == 8 ? 0 : noise(k * 5 + x, 17) - 8;
                            double nx = wx + (x - wx) * k / 8.0 + jag, ny = wy + (y - wy) * k / 8.0 + jag * 0.5;
                            streak(graphics, px, py, nx, ny, 5, (alpha / 2 << 24) | 0x20C8D0);
                            streak(graphics, px, py, nx, ny, 2, (alpha << 24) | 0xE0FFFF);
                            px = nx;
                            py = ny;
                        }
                    }
                    if (move == 2) {
                        if (left > 0) { // the ground turns to sculk under them
                            oval(graphics, x, y, (int) (6 + 14 * charge), (int) (2 + 5 * charge), 0xD0041418);
                            shockwave(graphics, x, y, 22 - 12 * charge, ((int) (220 * charge) << 24) | 0x2CE0E6);
                        } else if (since < 750) { // and spikes shoot up
                            double up = since < 110 ? since / 110 : 1 - Math.max(0, since - 450) / 300;
                            glow(graphics, x, y - 8, 26, 0x2CE0E6, (int) (180 * Math.max(0, up)));
                            for (int k = -3; k <= 3; k++) {
                                int tall = (int) ((34 - Math.abs(k) * 7) * Math.max(0, up));
                                for (int row = 0; row < tall; row += 2) {
                                    int half = Math.max(1, (int) (3.5 * (1 - row / (double) tall)));
                                    graphics.fill(x + k * 5 - half, y - row - 2, x + k * 5 + half, y - row,
                                            row > tall * 0.65 ? 0xFFBFFCFF : row > tall * 0.3 ? 0xFF1FA8B8 : 0xFF0B4652);
                                }
                            }
                        }
                    }
                    if (move == 3 && since < 600) { // tendrils that reach out and grab
                        double grow = left > 0 ? charge : 1;
                        int alpha = left > 0 ? 255 : (int) Math.max(0, 255 - since / 2.4);
                        for (int arm = -1; arm <= 1; arm += 2) {
                            double px = wx + arm * 14, py = wy - 40;
                            for (int k = 1; k <= 18 && k / 18.0 <= grow; k++) {
                                double part = k / 18.0, bend = Math.sin(part * Math.PI);
                                double wiggle = Math.sin(part * 9 - elapsed / 90.0 + arm) * 7 * bend;
                                double nx = wx + arm * 14 + (x - wx - arm * 14) * part + wiggle;
                                double ny = wy - 40 + (y - 8 - wy + 40) * part - bend * 26 * (arm > 0 ? 1 : 0.5) + wiggle * 0.5;
                                int thick = Math.max(2, 7 - k / 3);
                                streak(graphics, px, py, nx, ny, thick, (alpha << 24) | 0x0E4C5A);
                                streak(graphics, px, py, nx, ny, Math.max(1, thick / 3), (alpha << 24) | 0x5FF0FF);
                                px = nx;
                                py = ny;
                            }
                        }
                        if (left <= 0) glow(graphics, x, y - 8, 24, 0x5FF0FF, alpha);
                    }
                    if (move == 4 && left <= 0 && since < 600) { // landing on top of them
                        int alpha = (int) Math.max(0, 255 - since / 2.4);
                        glow(graphics, x, y, (int) (22 + since / 10), 0x2CE0E6, alpha);
                        shockwave(graphics, x, y, 8 + since / 5, (alpha << 24) | 0xFFFFFF);
                        for (int k = 0; k < 14; k++) { // broken floor flying
                            int px = x + (int) (Math.cos(k * 0.45) * since / 7);
                            int py = y - (int) (Math.abs(Math.sin(k * 1.7)) * since / 6 - since * since / 3500);
                            graphics.fill(px, py, px + 4, py + 4, k % 2 == 0 ? 0xFF2A2A34 : 0xFF0E5560);
                        }
                    }
                }
            }
        }

        private void wardenBody(GuiGraphicsExtractor graphics, int x, int feet, long elapsed, boolean walking,
                                boolean roaring) {
            int step = walking ? (int) Math.round(Math.sin(elapsed / 140.0) * 8) : 0;
            int breathe = (int) Math.round(Math.sin(elapsed / 320.0) * 3);
            oval(graphics, x, feet, 26, 8, 0x90000000);
            glow(graphics, x, feet - 36, 52, 0x18B8C8, 90);
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, feet - (roaring ? 3 : 0));
            graphics.pose().scale(0.55f, 0.55f); // drawn extra detailed, and a bit bigger
            int edge = 0xFF04141A, skin = 0xFF155262, lit = 0xFF1F7686, dark = 0xFF0A2A36, glow = 0xFF4CF4FA, bone = 0xFFD6E0CC;
            for (int side = -1; side <= 1; side += 2) { // legs
                int up = Math.max(0, side < 0 ? step : -step);
                int left = side < 0 ? -26 : 5;
                graphics.fill(left - 2, -36, left + 23, -up + 2, edge);
                graphics.fill(left, -34, left + 21, -up, dark);
                graphics.fill(left, -34, left + 5, -up, skin);
                for (int k = 0; k < 3; k++) graphics.fill(left + 2 + k * 7, -up - 4, left + 6 + k * 7, -up, bone);
            }
            graphics.fill(-37, -96 + breathe, 37, -30, edge); // body
            graphics.fillGradient(-35, -94 + breathe, 35, -32, lit, dark);
            for (int k = 0; k < 26; k++) { // sculk freckles
                graphics.fill(-32 + noise(k * 7, 62), -90 + breathe + noise(k * 3 + 1, 54), -29 + noise(k * 7, 62),
                        -87 + breathe + noise(k * 3 + 1, 54), k % 3 == 0 ? 0xFF2FB8C4 : 0xFF07202A);
            }
            graphics.fill(-15, -84 + breathe, 15, -40 + breathe, 0xFF041218); // the open chest
            oval(graphics, 0, -62 + breathe, 13, 17, 0x6030E8F0);
            oval(graphics, 0, -62 + breathe, 8, 11, glow);
            oval(graphics, 0, -63 + breathe, 3, 5, 0xFFFFFFFF);
            for (int k = 0; k < 4; k++) { // ribs that curl around the soul
                int y = -82 + k * 11 + breathe;
                for (int side = -1; side <= 1; side += 2) {
                    graphics.fill(Math.min(side * 29, side * 9), y, Math.max(side * 29, side * 9), y + 5, bone);
                    graphics.fill(Math.min(side * 9, side * 5), y + 3, Math.max(side * 9, side * 5), y + 9, 0xFFA8B4A0);
                }
            }
            for (int side = -1; side <= 1; side += 2) { // long arms with claws
                int lift = roaring ? -38 : side * step;
                int left = side < 0 ? -56 : 37;
                graphics.fill(left - 2, -94 + breathe + lift, left + 21, -26 + breathe + lift, edge);
                graphics.fillGradient(left, -92 + breathe + lift, left + 19, -28 + breathe + lift, skin, dark);
                graphics.fill(left, -92 + breathe + lift, left + 4, -30 + breathe + lift, lit);
                graphics.fill(left + 6, -70 + breathe + lift, left + 12, -64 + breathe + lift, glow);
                for (int k = 0; k < 3; k++) graphics.fill(left + 1 + k * 7, -28 + breathe + lift, left + 5 + k * 7, -19 + breathe + lift, bone);
            }
            graphics.fill(-28, -142 + breathe, 28, -94 + breathe, edge); // head
            graphics.fillGradient(-26, -140 + breathe, 26, -96 + breathe, lit, skin);
            graphics.fill(-20, -117 + breathe, 20, -(roaring ? 94 : 102) + breathe, 0xFF03101A);
            for (int k = -18; k < 18; k += 7) {
                graphics.fill(k + 1, -117 + breathe, k + 5, -111 + breathe, bone);
                if (roaring) graphics.fill(k + 3, -101 + breathe, k + 6, -95 + breathe, bone);
            }
            int flick = (int) (elapsed / 120 % 2) * 2;
            for (int side = -1; side <= 1; side += 2) { // the glowing horns
                for (int k = 0; k < 6; k++) {
                    int px = side * (30 + k * 7), py = -136 + breathe - (k > 2 ? (k - 2) * 7 : 0) - flick * (k / 3);
                    graphics.fill(px - 6, py - 7, px + 6, py + 7, edge);
                    graphics.fill(px - 4, py - 5, px + 4, py + 5, k < 3 ? 0xFF14606E : glow);
                }
            }
            graphics.pose().popMatrix();
        }

        private void wardenGame(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            tile(graphics, "deepslate_tiles", 0, 24, width, bottom - 24, 0, 16);
            graphics.fill(0, 24, width, bottom, 0x70020A10);
            for (int i = 0; i < 26; i++) { // patches of sculk
                int x = Math.floorMod(i * 149 + 31, Math.max(1, width - 32));
                int y = 30 + Math.floorMod(i * 83 + i * i * 13, Math.max(1, bottom - 66));
                tile(graphics, "sculk", x, y, 16 + i % 3 * 8, 10 + i % 2 * 8, (int) (elapsed / 250 + i) % 4, 64);
            }
            ancientCity(graphics, bottom, elapsed);
            double[] beast = wardenAt(t);
            int wx = (int) beast[0], wy = Math.max(112, (int) beast[1] + 14);
            int air = (int) beast[3];
            boolean roaring = false;
            Racer hunted = null;
            for (Racer r : racers) {
                double left = (r.arrives() - t) * MILLIS;
                if (left < 800 && left > -300) roaring = true;
                if (left > 0 && (hunted == null || r.arrives() < hunted.arrives()) && r.arrives() <= 1) hunted = r;
            }

            List<Racer> order = new ArrayList<>(racers);
            order.sort((a, b) -> Integer.compare(hider(a, t)[1], hider(b, t)[1]));
            boolean drawn = false;
            List<int[]> lights = new ArrayList<>();
            lights.add(new int[]{wx, wy - 36, 92});
            for (int i = 0; i < 4; i++) lights.add(new int[]{lanternX(i), lanternY(i, bottom), 34});
            for (Racer r : order) {
                int[] at = hider(r, t);
                if (!drawn && at[1] > wy) {
                    wardenBody(graphics, wx, wy - air, elapsed, beast[2] > 0, roaring);
                    drawn = true;
                }
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    lights.add(new int[]{at[0], at[1] - 10, 36});
                    boolean frozen = since > -900;
                    int shiver = frozen ? (int) (elapsed / 40 % 2) : 0;
                    runner(graphics, r, at[0] + shiver, at[1], frozen, elapsed);
                    // a little soul lantern
                    graphics.fill(at[0] + 6, at[1] - 9, at[0] + 10, at[1] - 4, 0xFF8FF6FF);
                    graphics.fill(at[0] + 7, at[1] - 11, at[0] + 9, at[1] - 9, 0xFF3A4450);
                } else {
                    fallen(graphics, r, at[0], at[1]);
                    lights.add(new int[]{at[0], at[1] - 4, 16});
                }
            }
            if (!drawn) wardenBody(graphics, wx, wy - air, elapsed, beast[2] > 0, roaring);

            // Darkness everywhere except around the lights. It closes in as the game goes on.
            double shrink = 1 - 0.3 * t;
            int cell = Math.max(4, (int) Math.round(4 * zoom()));
            for (int y = 24; y < bottom; y += cell) {
                int runFrom = 0, runDark = -1;
                for (int x = 0; x <= width + cell; x += cell) {
                    int dark = -1;
                    if (x < width) {
                        double lit = 0;
                        for (int[] light : lights) {
                            double reach = light[2] * shrink;
                            double dx = x + cell / 2 - light[0], dy = y + cell / 2 - light[1];
                            if (Math.abs(dx) < reach && Math.abs(dy) < reach)
                                lit = Math.max(lit, 1 - Math.sqrt(dx * dx + dy * dy) / reach);
                        }
                        dark = (int) (176 * (1 - Math.min(1, lit * 2.2))) / 11 * 11;
                    }
                    if (dark != runDark) {
                        if (runDark > 0) graphics.fill(runFrom, y, Math.min(width, x), Math.min(bottom, y + cell), runDark << 24);
                        runFrom = x;
                        runDark = dark;
                    }
                }
            }

            // Glowing veins, soul fire and shriekers shine through the dark
            for (int i = 0; i < 9; i++) {
                double px = noise(i * 13 + 2, width), py = 40 + noise(i * 29 + 5, Math.max(1, bottom - 60));
                for (int k = 0; k < 7; k++) {
                    double nx = px + noise(i * 7 + k, 21) - 10, ny = py + noise(i + k * 11, 13) - 6;
                    streak(graphics, px, py, nx, ny, 1, 0x6030C8D0);
                    px = nx;
                    py = ny;
                }
            }
            for (int i = 0; i < 4; i++) {
                int lx = lanternX(i), ly = lanternY(i, bottom);
                glow(graphics, lx, ly, 26, 0x30D8E8, 110);
                for (int k = 0; k < 7; k++) { // soul fire
                    int age = (int) ((elapsed / 3 + k * 47 + i * 31) % 300);
                    int px = lx + (int) (Math.sin(age / 40.0 + k) * 4), py = ly - age / 14;
                    int size = age < 150 ? 3 : 2;
                    graphics.fill(px, py, px + size, py + size, ((255 - age * 3 / 4) << 24) | (age < 100 ? 0xD0FFFF : 0x30C0E0));
                }
            }
            attacks(graphics, t, elapsed, wx, wy - air);

            // Names, floating souls and glowing things stay visible in the dark
            for (Racer r : racers) {
                int[] at = hider(r, t);
                double since = (t - r.arrives()) * MILLIS;
                tag(graphics, r.name(), at[0], at[1] + 2, 60, since >= 0 ? 0xFF5FA8B0
                        : r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                soul(graphics, at[0], at[1], since);
                if (since < 0 && since > -900) bubble(graphics, "shh...", at[0], at[1] - 40);
            }
            for (int i = 0; i < 30; i++) { // drifting sculk souls
                int x = Math.floorMod(i * 131 + (int) (Math.sin(elapsed / 600.0 + i) * 14), width);
                int y = bottom - Math.floorMod((int) (elapsed / (30 + i % 4 * 12)) + i * 47, bottom - 30);
                graphics.fill(x, y, x + 2, y + 2, 0x902CE0E6);
            }
            // Eyes of the beast
            for (int side = -1; side <= 1; side += 2) {
                glow(graphics, wx + side * 7, wy - air - 70, 8, 0x8FFBFF, 200);
                graphics.fill(wx + side * 7 - 3, wy - air - 71, wx + side * 7 + 3, wy - air - 69, 0xFFDFFFFF);
            }

            if (hunted != null) {
                int[] at = hider(hunted, t);
                double left = (hunted.arrives() - t) * MILLIS;
                if (left < 900) { // it has heard someone: rings around the victim
                    for (int k = 0; k < 3; k++) {
                        double part = (elapsed / 500.0 + k / 3.0) % 1;
                        shockwave(graphics, at[0], at[1] - 8, 30 * (1 - part) + 4, ((int) (220 * part) << 24) | 0x2CE0E6);
                    }
                    String heard = hunted.name();
                    for (Strike strike : strikes) if (strike.victims().contains(hunted)) heard = names(strike.victims());
                    heardCall = "IT HEARS " + heard + "...";
                }
            }
            // Noise meter
            double noise = hunted == null ? 0 : Math.max(0.1, 1 - (hunted.arrives() - t) * MILLIS / 1800);
            graphics.text(font, "NOISE", 8, 30, 0xFF7FF4FA);
            for (int k = 0; k < 12; k++) {
                boolean on = k < noise * 12 + Math.sin(elapsed / 90.0 + k);
                graphics.fill(40 + k * 5, 30, 44 + k * 5, 38, on ? k > 8 ? 0xFFFF4444 : 0xFF2CE0E6 : 0xFF14303A);
            }
        }

        // ------------------------------------------------------- Block Party

        private static final int[] PARTY = {0xFFE5383B, 0xFF2F6BFF, 0xFF2FBF4F, 0xFFF5C518, 0xFFA03CE0};
        private static final String[] PARTY_NAMES = {"RED", "BLUE", "GREEN", "YELLOW", "PURPLE"};
        private int callColor = 0xFFFFFFFF;

        private int partyColumns() {
            return Math.max(9, (width - 40) / 30);
        }

        private int partyRows() {
            return Math.max(4, (playBottom() - 66) / 24);
        }

        private static int mixed(int a, int b) {
            long x = (a * 0x9E3779B97F4A7C15L) ^ (b * 0xC2B2AE3D27D4EB4FL);
            x ^= x >>> 29;
            x *= 0xBF58476D1CE4E5B9L;
            x ^= x >>> 32;
            return (int) (x & 0x7FFFFFFF);
        }

        private int tileColor(int c, int r, int round) {
            return mixed(round * 61 + c / 2, r / 1 + 7) % PARTY.length;
        }

        private int targetColor(int round) {
            // only a colour that is actually on the floor this round
            int c = mixed(round, 3) % partyColumns(), r = mixed(round, 5) % partyRows();
            return tileColor(c, r, round);
        }

        private int roundAt(double t) {
            int round = 0;
            while (round < strikes.size() && t >= strikes.get(round).at() + 500 / MILLIS) round++;
            return round;
        }

        /** Which tile somebody stands on when a round is called: survivors find the colour, the others do not. */
        private int[] partySpot(Racer r, int round) {
            int columns = partyColumns(), rows = partyRows(), target = targetColor(round);
            boolean safe = round >= strikes.size() || !strikes.get(round).victims().contains(r);
            int start = mixed(r.place() + 11, round + 1) % (columns * rows);
            for (int k = 0; k < columns * rows; k++) {
                int i = (start + k) % (columns * rows);
                if ((tileColor(i % columns, i / columns, round) == target) == safe) return new int[]{i % columns, i / columns};
            }
            return new int[]{start % columns, start / columns};
        }

        private void blockParty(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom(), columns = partyColumns(), rows = partyRows();
            int tw = (width - 24) / columns, th = (bottom - 62) / rows;
            int left = (width - tw * columns) / 2, top = 54;
            graphics.fillGradient(0, 24, width, bottom, 0xFF12062A, 0xFF2C0C4A);
            for (int i = 0; i < 6; i++) { // disco beams
                double swing = Math.sin(elapsed / 700.0 + i * 1.7) * width / 4;
                int color = PARTY[i % PARTY.length] & 0xFFFFFF;
                streak(graphics, width / 2.0, 40, width * (i + 0.5) / 6 + swing, bottom, 16, 0x1C000000 | color);
                streak(graphics, width / 2.0, 40, width * (i + 0.5) / 6 + swing, bottom, 6, 0x24000000 | color);
            }
            int round = roundAt(t);
            Strike strike = round < strikes.size() ? strikes.get(round) : null;
            int target = targetColor(round);
            double left1 = strike == null ? 9999 : (strike.at() - t) * MILLIS;
            boolean dropped = strike != null && left1 < 260;
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < columns; c++) {
                    int colour = tileColor(c, r, round);
                    int x = left + c * tw, y = top + r * th;
                    if (dropped && colour != target) {
                        double fall = Math.min(1, (260 - left1) / 300);
                        if (fall < 1) {
                            int shrink = (int) (fall * tw / 2);
                            graphics.fill(x + shrink, y + (int) (fall * 14) + shrink * th / tw, x + tw - 1 - shrink,
                                    y + th - 1 + (int) (fall * 14) - shrink * th / tw, shade(PARTY[colour], 1 - fall * 0.7));
                        }
                        continue;
                    }
                    int base = PARTY[colour];
                    graphics.fill(x, y, x + tw - 1, y + th - 1, shade(base, 0.82));
                    graphics.fill(x, y, x + tw - 1, y + 2, shade(base, 1.35));
                    graphics.fill(x, y + th - 3, x + tw - 1, y + th - 1, shade(base, 0.5));
                    graphics.fill(x + 3, y + 4, x + tw - 4, y + th - 5, base);
                    if ((elapsed / 420 + c + r) % 7 == 0) graphics.fill(x + 3, y + 4, x + tw - 4, y + th - 5, 0x50FFFFFF);
                    if (strike != null && colour == target && left1 < 1500 && elapsed / 120 % 2 == 0) {
                        frame(graphics, x + 1, y + 1, tw - 3, th - 3, 0xFFFFFFFF);
                    }
                }
            }
            // the disco ball
            int bx = width / 2, by = 42;
            glow(graphics, bx, by, 30, 0xFFFFFF, 90);
            oval(graphics, bx, by, 11, 11, 0xFF9AA4B8);
            for (int gy = -8; gy < 8; gy += 4) {
                for (int gx = -8; gx < 8; gx += 4) {
                    if (gx * gx + gy * gy > 80) continue;
                    boolean lit = (gx / 4 + gy / 4 + elapsed / 160) % 3 == 0;
                    graphics.fill(bx + gx, by + gy, bx + gx + 3, by + gy + 3, lit ? 0xFFFFFFFF : 0xFFC8D0E4);
                }
            }
            double prevAt = round == 0 ? 0 : strikes.get(round - 1).at();
            double start = prevAt + 500 / MILLIS;
            double end = strike == null ? start + 0.02 : strike.at() - 420 / MILLIS;
            double go = Math.max(0, Math.min(1, (t - start) / Math.max(0.0005, end - start)));
            go = go * go * (3 - 2 * go);
            List<double[]> order = new ArrayList<>();
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                double out = (t - r.arrives()) * MILLIS;
                int use = out >= 0 ? indexOfStrike(r) : round;
                int[] to = partySpot(r, use);
                int[] from = use == 0 ? new int[]{mixed(r.place(), 99) % columns, mixed(r.place(), 98) % rows} : partySpot(r, use - 1);
                double part = out >= 0 ? 1 : go;
                double jitter = mixed(r.place(), 5) % 9 - 4;
                double x = left + (from[0] + (to[0] - from[0]) * part + 0.5) * tw + jitter;
                double y = top + (from[1] + (to[1] - from[1]) * part + 0.8) * th;
                order.add(new double[]{x, y, i, part > 0 && part < 1 ? 1 : 0});
            }
            order.sort((a, b) -> Double.compare(a[1], b[1]));
            for (double[] p : order) {
                Racer r = racers.get((int) p[2]);
                int x = (int) p[0], y = (int) p[1];
                double out = (t - r.arrives()) * MILLIS;
                if (out < 0) {
                    int dance = p[3] > 0 ? 0 : (int) (Math.abs(Math.sin(elapsed / 140.0 + r.phase())) * 4);
                    runner(graphics, r, x, y - dance, dropped, elapsed);
                    tag(graphics, r.name(), x, y + 2, 54, r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else if (out < 700) {
                    falling(graphics, r, x, y, out);
                }
            }
            if (strike != null && left1 < 1700 && t > 0.02) {
                callColor = PARTY[target];
                moveCall = "RUN TO " + PARTY_NAMES[target] + "!";
                moveSize = 1.8f;
            }
        }

        private int indexOfStrike(Racer r) {
            for (int i = 0; i < strikes.size(); i++) if (strikes.get(i).victims().contains(r)) return i;
            return 0;
        }

        /** Somebody tumbling away into the depths. */
        private void falling(GuiGraphicsExtractor graphics, Racer r, int x, int y, double since) {
            double part = since / 700;
            float size = (float) Math.max(0.1, 1 - part * 0.85);
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, (float) (y - 10 + part * part * 46));
            graphics.pose().rotate((float) (since / 110));
            graphics.pose().scale(size, size);
            sprite(graphics, color(r), 0, 10, 2, 0, -6, -6);
            big(graphics, r.head(), -6, -12, 0.75f);
            graphics.pose().popMatrix();
        }

        // ------------------------------------------------------- UFO Invasion

        private int[] still(Racer r, double t) {
            double[] at = run(r, Math.min(t, r.arrives() - 900 / MILLIS));
            return new int[]{screenX(at[0]), screenY(at[1] * 0.72) + radiusY() / 4};
        }

        /** Where the flying saucer is hovering. */
        private double[] ufoAt(double t) {
            double x = width / 2.0, y = 56, from = 0;
            for (Strike strike : strikes) {
                double tx = 0;
                for (Racer r : strike.victims()) tx += still(r, strike.at())[0];
                tx /= strike.victims().size();
                if (t < strike.at() + 700 / MILLIS) {
                    double go = Math.max(0, Math.min(1, (t - from) / Math.max(0.001, strike.at() - 600 / MILLIS - from)));
                    go = go * go * (3 - 2 * go);
                    return new double[]{x + (tx - x) * go, y + Math.sin(t * 700 * PACE) * 3};
                }
                x = tx;
                from = strike.at() + 700 / MILLIS;
            }
            return new double[]{x + Math.sin(t * 60 * PACE) * 40, y + Math.sin(t * 700 * PACE) * 3};
        }

        private void cow(GuiGraphicsExtractor graphics, int x, int y, boolean right) {
            int face = right ? 1 : -1;
            graphics.fill(x - 9, y - 10, x + 9, y - 3, 0xFFEDE6DA);
            graphics.fill(x - 6, y - 10, x - 1, y - 6, 0xFF3A2A20);
            graphics.fill(x + 3, y - 7, x + 7, y - 3, 0xFF3A2A20);
            for (int leg = -8; leg <= 6; leg += 4) graphics.fill(x + leg, y - 3, x + leg + 2, y, 0xFF5A4636);
            graphics.fill(x + face * 8 - 3, y - 14, x + face * 8 + 4, y - 7, 0xFF3A2A20);
            graphics.fill(x + face * 10 - 1, y - 10, x + face * 10 + 3, y - 7, 0xFFE8A8A0);
        }

        private void ufoInvasion(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom(), horizon = 24 + (bottom - 24) * 2 / 5;
            graphics.fillGradient(0, 24, width, horizon, 0xFF050818, 0xFF1B2A5A);
            stars(graphics, elapsed, horizon - 24);
            glow(graphics, width - 50, 46, 30, 0xD8E4FF, 120);
            oval(graphics, width - 50, 46, 11, 11, 0xFFF0F4FF);
            for (int x = 0; x < width; x += 4) { // dark hills
                int tall = (int) (14 + Math.sin(x / 61.0) * 9 + Math.sin(x / 23.0) * 4);
                graphics.fill(x, horizon - tall, x + 4, horizon, 0xFF0C1430);
            }
            int barn = width / 6; // the barn
            graphics.fill(barn - 20, horizon - 24, barn + 20, horizon, 0xFF5A1C1C);
            for (int k = 0; k < 10; k++) graphics.fill(barn - 24 + k * 2, horizon - 25 - k, barn + 24 - k * 2, horizon - 24 - k, 0xFF2A1010);
            graphics.fill(barn - 6, horizon - 13, barn + 6, horizon, 0xFFFFC860);
            graphics.fillGradient(0, horizon, width, bottom, 0xFF1F4A24, 0xFF0E2412);
            for (int i = 0; i < 120; i++) { // grass and crops
                int x = noise(i * 7 + 1, width), y = horizon + 6 + noise(i * 13 + 3, Math.max(1, bottom - horizon - 8));
                graphics.fill(x, y - 3, x + 1, y, 0xFF3F7A38);
                graphics.fill(x + 2, y - 2, x + 3, y, 0xFF356830);
            }
            for (int x = 4; x < width; x += 22) graphics.fill(x, horizon - 4, x + 3, horizon + 7, 0xFF6E4A28);
            graphics.fill(0, horizon - 1, width, horizon + 1, 0xFF6E4A28);
            cow(graphics, width / 4 + (int) (Math.sin(elapsed / 1900.0) * 18), horizon + 16, Math.cos(elapsed / 1900.0) > 0);
            cow(graphics, width * 3 / 4 + (int) (Math.sin(elapsed / 2300.0) * 22), bottom - 10, Math.cos(elapsed / 2300.0) > 0);

            double[] ufo = ufoAt(t);
            int ux = (int) ufo[0], uy = (int) ufo[1];
            // the search light under it
            double sweep = Math.sin(elapsed / 420.0) * 40;
            streak(graphics, ux, uy + 6, ux + sweep, bottom - 8, 26, 0x10C8FFC0);
            oval(graphics, (int) (ux + sweep), bottom - 10, 22, 6, 0x22C8FFC0);
            List<Racer> order = new ArrayList<>(racers);
            order.sort((a, b) -> Integer.compare(still(a, t)[1], still(b, t)[1]));
            for (Racer r : order) {
                int[] at = still(r, t);
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    runner(graphics, r, at[0], at[1], since > -900, elapsed);
                    tag(graphics, r.name(), at[0], at[1] + 2, 54, r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else {
                    oval(graphics, at[0], at[1], 11, 4, 0x8020FF60); // the scorch mark they left
                    tag(graphics, r.name(), at[0], at[1] + 2, 54, 0xFF70FF90);
                }
            }
            for (Strike strike : strikes) {
                double since = (t - strike.at()) * MILLIS;
                if (since < -600 || since > 700) continue;
                double strength = since < 0 ? (since + 600) / 600 : 1 - Math.max(0, since - 500) / 200;
                for (Racer r : strike.victims()) {
                    int[] at = still(r, t);
                    int alpha = (int) (110 * strength);
                    for (int y = uy + 6; y < at[1]; y += 3) { // a cone of green light
                        double part = (y - uy - 6) / (double) Math.max(1, at[1] - uy - 6);
                        int x = (int) (ux + (at[0] - ux) * part), half = 4 + (int) (part * 11);
                        graphics.fill(x - half, y, x + half, y + 3, (alpha / 2 << 24) | 0x60FF80);
                    }
                    for (int k = 0; k < 4; k++) { // rings travelling up
                        double part = 1 - (elapsed / 380.0 + k / 4.0) % 1;
                        int x = (int) (ux + (at[0] - ux) * part), y = (int) (uy + 6 + (at[1] - uy - 6) * part);
                        oval(graphics, x, y, 5 + (int) (part * 9), 2, (alpha << 24) | 0xC0FFD0);
                    }
                    if (since >= 0) { // up they go
                        double part = Math.min(1, since / 650);
                        float size = (float) (1 - part * 0.7);
                        graphics.pose().pushMatrix();
                        graphics.pose().translate((float) (at[0] + (ux - at[0]) * part), (float) (at[1] - 10 + (uy + 8 - at[1] + 10) * part));
                        graphics.pose().rotate((float) (since / 140));
                        graphics.pose().scale(size, size);
                        if (part < 1) {
                            sprite(graphics, color(r), 0, 10, 3, 1, -6, -6);
                            big(graphics, r.head(), -6, -12, 0.75f);
                        }
                        graphics.pose().popMatrix();
                    }
                    where.put(r.name(), new int[]{at[0], at[1]});
                }
                if (since < 0) {
                    moveCall = (strike.victims().size() > 1 ? "MULTI BEAM!" : "TRACTOR BEAM!");
                    callColor = 0xFF80FF90;
                    moveSize = 1.5f;
                }
            }
            // the saucer
            glow(graphics, ux, uy, 40, 0x60FF90, 80);
            oval(graphics, ux, uy - 7, 13, 11, 0xC0A8F0FF);
            oval(graphics, ux, uy - 7, 5, 6, 0xFF4CD04C); // the alien
            graphics.fill(ux - 3, uy - 9, ux - 1, uy - 6, 0xFF101010);
            graphics.fill(ux + 1, uy - 9, ux + 3, uy - 6, 0xFF101010);
            oval(graphics, ux, uy + 1, 36, 10, 0xFF3A4254);
            oval(graphics, ux, uy - 1, 34, 8, 0xFFA8B4C8);
            oval(graphics, ux, uy - 3, 22, 4, 0xFFD8E0F0);
            oval(graphics, ux, uy + 7, 14, 4, 0xFF80FF90);
            for (int k = -3; k <= 3; k++) {
                boolean on = (elapsed / 140 + k + 3) % 3 == 0;
                graphics.fill(ux + k * 9 - 2, uy + 1, ux + k * 9 + 2, uy + 4, on ? 0xFFFFE066 : 0xFFFF5060);
            }
        }

        // ------------------------------------------------------- Shark Attack

        /** Every raft has its own patch of sea, so nobody floats on top of anybody else. */
        private int[] raft(Racer r, long elapsed) {
            int n = racers.size(), top = 24 + (playBottom() - 24) / 3, tall = playBottom() - top - 26;
            int columns = Math.max(1, (int) Math.ceil(Math.sqrt(n * (width - 40.0) / Math.max(1, tall) * 0.6)));
            int rows = Math.max(1, (n + columns - 1) / columns);
            int i = r.place() * 37 % n; // spread out; any clash is solved by stepping forward
            if (n % 37 == 0) i = r.place();
            int c = i % columns, row = i / columns;
            int inRow = row == rows - 1 ? n - row * columns : columns;
            double cell = (width - 40.0) / columns;
            double x = 20 + (width - 40 - inRow * cell) / 2 + (c + 0.5) * cell + (row % 2 == 0 ? -5 : 5);
            double y = top + 10 + (rows == 1 ? tall / 2.0 : row * (tall - 12.0) / (rows - 1));
            return new int[]{(int) (x + Math.sin(elapsed / 800.0 + r.phase()) * 3),
                    (int) (y + Math.sin(elapsed / 420.0 + r.phase() * 2) * 2)};
        }

        private void fin(GuiGraphicsExtractor graphics, int x, int y, int face) {
            for (int k = 0; k < 9; k++) graphics.fill(x - face * k / 2 - 1 - (8 - k) / 2, y - 9 + k, x - face * k / 2 + 2 + k / 2,
                    y - 8 + k, k < 2 ? 0xFF8A9AAE : 0xFF5C6C82);
            graphics.fill(x - 11, y, x + 11, y + 1, 0x90FFFFFF);
        }

        private void sharkAttack(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom(), horizon = 24 + (bottom - 24) / 4;
            graphics.fillGradient(0, 24, width, horizon, 0xFF3A2A6A, 0xFFFF9A50);
            glow(graphics, width / 3, horizon, 46, 0xFFC040, 160);
            oval(graphics, width / 3, horizon, 15, 15, 0xFFFFE080);
            graphics.fillGradient(0, horizon, width, bottom, 0xFF1E7CA8, 0xFF062040);
            for (int y = horizon + 3; y < horizon + 40; y += 4) { // the sun on the water
                int half = 6 + (y - horizon) / 2 + (int) (Math.sin(elapsed / 200.0 + y) * 5);
                graphics.fill(width / 3 - half, y, width / 3 + half, y + 1, 0x70FFD060);
            }
            for (int row = horizon + 6; row < bottom; row += 11) { // rolling waves
                int drift = (int) (elapsed / (26 + row % 3 * 8));
                for (int x = -40 + Math.floorMod(row * 7 + drift, 38); x < width; x += 38) {
                    graphics.fill(x, row, x + 14, row + 1, 0x60BFF0FF);
                    graphics.fill(x + 3, row - 1, x + 10, row, 0x40FFFFFF);
                }
            }
            for (int i = 0; i < 3; i++) { // fins circling
                double angle = elapsed / (1700.0 + i * 500) + i * 2.1;
                int x = width / 2 + (int) (Math.cos(angle) * (width / 2 - 30));
                int y = (horizon + bottom) / 2 + (int) (Math.sin(angle) * (bottom - horizon) / 2.6);
                fin(graphics, x, y, Math.sin(angle) > 0 ? -1 : 1);
            }
            List<Racer> order = new ArrayList<>(racers);
            order.sort((a, b) -> Integer.compare(raft(a, elapsed)[1], raft(b, elapsed)[1]));
            for (Racer r : order) {
                int[] at = raft(r, elapsed);
                int x = at[0], y = at[1];
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    oval(graphics, x, y + 6, 19, 4, 0x50001830);
                    for (int k = -2; k <= 2; k++) { // logs of the raft
                        graphics.fill(x + k * 7 - 3, y - 1, x + k * 7 + 3, y + 5, 0xFF8A5A2E);
                        graphics.fill(x + k * 7 - 3, y - 1, x + k * 7 + 3, y, 0xFFC08A50);
                    }
                    graphics.fill(x - 17, y + 1, x + 17, y + 2, 0xFF5A3A1A);
                    runner(graphics, r, x, y + 1, since > -900, elapsed);
                    tag(graphics, r.name(), x, y + 8, 50, r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else {
                    for (int k = 0; k < 5; k++) { // broken planks drifting
                        int px = x + (int) (Math.cos(k * 1.3) * Math.min(22, 6 + since / 40));
                        int py = y + 2 + (int) (Math.sin(k * 2.1) * 6 + Math.sin(elapsed / 300.0 + k) * 1.5);
                        graphics.fill(px - 4, py, px + 4, py + 2, 0xA08A5A2E);
                    }
                    tag(graphics, r.name(), x, y + 8, 50, 0xFFFF8080);
                }
            }
            for (Strike strike : strikes) {
                double since = (t - strike.at()) * MILLIS;
                if (since < -900 || since > 700) continue;
                int move = strike.attack();
                if (since < 0) {
                    moveCall = SHARK_MOVES[move] + "!";
                    callColor = 0xFF9FE8FF;
                    moveSize = 1.5f;
                }
                for (Racer r : strike.victims()) {
                    int[] at = raft(r, elapsed);
                    int x = at[0], y = at[1];
                    if (since < 0) { // a shadow grows under the raft
                        double near = (since + 900) / 900;
                        oval(graphics, x, y + 4, (int) (8 + near * 16), (int) (3 + near * 5), ((int) (80 + near * 120) << 24) | 0x020A18);
                        if (move == 0) fin(graphics, x - (int) ((1 - near) * 60) - 14, y + 4, 1);
                    } else if (move == 0) { // the shark leaps over the raft
                        double part = Math.min(1, since / 650);
                        graphics.pose().pushMatrix();
                        graphics.pose().translate((float) (x - 40 + part * 80), (float) (y + 6 - Math.sin(part * Math.PI) * 46));
                        graphics.pose().rotate((float) ((part - 0.5) * 2.2));
                        oval(graphics, 0, 0, 24, 9, 0xFF5C6C82);
                        oval(graphics, 3, 3, 18, 5, 0xFFE8EEF4);
                        for (int k = 0; k < 9; k++) graphics.fill(-30 + k, -k, -28 + k, k, 0xFF5C6C82);
                        for (int k = 0; k < 8; k++) graphics.fill(-4 + k / 2, -8 - k, 6 - k / 2, -7 - k, 0xFF5C6C82);
                        graphics.fill(12, -4, 15, -1, 0xFF101018);
                        graphics.fill(10, 2, 24, 6, 0xFF7A1418);
                        for (int k = 10; k < 24; k += 3) graphics.fill(k, 2, k + 2, 4, 0xFFFFFFFF);
                        graphics.pose().popMatrix();
                        if (part < 0.6) big(graphics, r.head(), x - 46 + (int) (part * 100), y - 4 - (int) (Math.sin(part * Math.PI) * 46), 0.8f);
                    } else if (move == 1) { // tentacles pull the raft under
                        double up = since < 180 ? since / 180 : 1 - Math.max(0, since - 420) / 280;
                        for (int side = -1; side <= 1; side += 2) {
                            double px = x + side * 22, py = y + 8;
                            for (int k = 1; k <= 12 && k / 12.0 <= up; k++) {
                                double nx = x + side * (22 - k * 1.7) + Math.sin(k / 2.0 + elapsed / 90.0) * 3;
                                double ny = y + 8 - Math.sin(k / 12.0 * Math.PI * 0.8) * 34;
                                streak(graphics, px, py, nx, ny, Math.max(2, 9 - k / 2), 0xFF8A2A9A);
                                streak(graphics, px, py, nx, ny, 1, 0xFFE0A0F0);
                                px = nx;
                                py = ny;
                            }
                        }
                        if (since < 500) big(graphics, r.head(), x - 6, y - 18 + (int) (since / 16), 0.8f);
                    } else { // a tidal wave rolls over them
                        int wx = x - 70 + (int) (since / 650 * 140);
                        int alpha = (int) Math.max(0, 230 - since / 4);
                        for (int k = -24; k <= 24; k += 3) {
                            int tall = (int) (38 * Math.max(0, Math.cos(k / 24.0 * Math.PI / 2)));
                            graphics.fill(wx + k, y + 8 - tall, wx + k + 3, y + 8, (alpha << 24) | 0x2A90C8);
                            graphics.fill(wx + k + (tall > 20 ? 4 : 0), y + 8 - tall - 3, wx + k + 7, y + 8 - tall + 2, (alpha << 24) | 0xF0FCFF);
                        }
                    }
                    if (since >= 0) { // splash
                        double part = since / 700;
                        for (int k = 0; k < 14; k++) {
                            double angle = Math.PI + k * Math.PI / 13;
                            int px = x + (int) (Math.cos(angle) * (8 + part * 30));
                            int py = y + 4 + (int) (Math.sin(angle) * part * 60 + part * part * 48);
                            graphics.fill(px, py, px + 3, py + 3, ((int) (240 * (1 - part)) << 24) | 0xE8F8FF);
                        }
                        shockwave(graphics, x, y + 4, 6 + since / 14, ((int) (200 * (1 - part)) << 24) | 0xFFFFFF);
                    }
                }
            }
        }

        // ------------------------------------------------------- Sumo Knockoff

        private void sumo(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom(), cx = width / 2, cy = arenaY() - 4;
            graphics.fillGradient(0, 24, width, bottom, 0xFF5AB0FF, 0xFFD8F0FF);
            for (int i = 0; i < 14; i++) { // clouds far below
                int x = Math.floorMod(i * 89 + (int) (elapsed / (34 + i % 3 * 20)), width + 90) - 45;
                int y = 34 + noise(i * 5 + 2, Math.max(1, bottom - 40));
                oval(graphics, x, y, 30, 8, 0x90FFFFFF);
                oval(graphics, x - 6, y - 4, 14, 8, 0x90FFFFFF);
            }
            double size = 1 - 0.34 * t; // the ring gets smaller
            int rx = (int) (radiusX() * size), ry = (int) (radiusY() * size * 0.9);
            oval(graphics, cx, cy + 18, rx, ry, 0x40203060);
            oval(graphics, cx, cy + 10, rx, ry, 0xFF7A4E28);
            oval(graphics, cx, cy + 6, rx, ry, 0xFF9A683A);
            oval(graphics, cx, cy, rx, ry, 0xFFF0E0B0);
            oval(graphics, cx, cy, rx - 5, ry - 4, elapsed / 240 % 2 == 0 && t > 0.6 ? 0xFFFF5040 : 0xFFD8342C);
            oval(graphics, cx, cy, rx - 12, ry - 9, 0xFFE8D29A);
            oval(graphics, cx, cy, rx / 3, ry / 3, 0xFFD8BC80);
            graphics.fill(cx - 12, cy - 8, cx - 9, cy + 8, 0xFFFFFFFF);
            graphics.fill(cx + 9, cy - 8, cx + 12, cy + 8, 0xFFFFFFFF);
            List<double[]> order = new ArrayList<>();
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                double u = Math.min(t, r.arrives() - 700 / MILLIS);
                double[] a = run(r, u);
                double s = 1 - 0.34 * Math.min(t, r.arrives());
                double x = cx + a[0] * (radiusX() * s - 18), y = cy + a[1] * (radiusY() * s * 0.9 - 12);
                double since = (t - r.arrives()) * MILLIS;
                if (since > -700) { // shoved towards the edge
                    double go = Math.min(1, (since + 700) / 700);
                    double angle = Math.atan2(a[1], a[0]);
                    double ex = cx + Math.cos(angle) * radiusX() * s, ey = cy + Math.sin(angle) * radiusY() * s * 0.9;
                    x += (ex - x) * go * go;
                    y += (ey - y) * go * go;
                }
                order.add(new double[]{x, y, i});
            }
            order.sort((a, b) -> Double.compare(a[1], b[1]));
            for (double[] p : order) {
                Racer r = racers.get((int) p[2]);
                int x = (int) p[0], y = (int) p[1];
                double since = (t - r.arrives()) * MILLIS;
                int out = x >= cx ? 1 : -1;
                if (since < 0) {
                    if (since > -700) { // the one shoving them
                        int sx = x - out * (int) (16 + (-since) / 9);
                        for (int k = 0; k < 4; k++) streak(graphics, sx - out * 24, y - 16 + k * 4, sx - out * 8, y - 16 + k * 4, 1, 0xA0FFFFFF);
                        oval(graphics, sx, y, 9, 3, 0x60000000);
                        sprite(graphics, 0xFF30303A, sx, y, 2, 0, -5, -5);
                        oval(graphics, sx, y - 18, 7, 7, 0xFFE8B890);
                        graphics.fill(sx - 7, y - 26, sx + 7, y - 21, 0xFF18181C);
                    }
                    runner(graphics, r, x, y, since > -700, elapsed);
                    tag(graphics, r.name(), x, y + 2, 54, r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else if (since < 900) {
                    double part = since / 900;
                    float scale = (float) (1 - part * 0.8);
                    graphics.pose().pushMatrix();
                    graphics.pose().translate((float) (x + out * part * 90), (float) (y - 10 - Math.sin(part * 2.4) * 44 + part * part * 50));
                    graphics.pose().rotate((float) (out * since / 90));
                    graphics.pose().scale(scale, scale);
                    sprite(graphics, color(r), 0, 10, 3, 0, -6, -6);
                    big(graphics, r.head(), -6, -12, 0.75f);
                    graphics.pose().popMatrix();
                    if (since < 420) {
                        huge(graphics, "BONK!", x - out * 6, y - 34 - (int) (since / 20), 1.5f, 0xFFFFE040);
                        shockwave(graphics, x, y - 8, 4 + since / 9, ((int) (255 - since / 2) << 24) | 0xFFFFFF);
                    }
                }
            }
        }

        // ------------------------------------------------------- Lucky Wheel

        private final List<Racer> wheelOrder = new ArrayList<>(); // first out first
        private double[] wheelStops = new double[0];
        private double wheelTicked;

        /** Works out where the wheel has to stop for every player it takes out. */
        private void planWheel() {
            wheelOrder.clear();
            for (Racer r : racers) if (r.arrives() <= 1) wheelOrder.add(r);
            wheelOrder.sort((a, b) -> Double.compare(a.arrives(), b.arrives()));
            wheelStops = new double[wheelOrder.size()];
            List<Racer> left = new ArrayList<>(racers);
            double rotation = 0, from = 0;
            for (int k = 0; k < wheelOrder.size(); k++) {
                Racer r = wheelOrder.get(k);
                double mid = (left.indexOf(r) + 0.5) * Math.PI * 2 / left.size();
                double gap = (r.arrives() - from) * MILLIS;
                int turns = gap > 6000 ? 6 : gap > 1500 ? 3 : gap > 500 ? 1 : 0;
                double delta = -Math.PI / 2 - mid - rotation;
                delta = ((delta % (Math.PI * 2)) + Math.PI * 2) % (Math.PI * 2);
                rotation += delta + turns * Math.PI * 2;
                wheelStops[k] = rotation;
                from = r.arrives();
                left.remove(r);
            }
        }

        private void wheel(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom(), cx = width / 2, cy = (30 + bottom) / 2 + 3;
            int radius = Math.max(30, Math.min((bottom - 40) / 2, width / 2 - 90));
            graphics.fillGradient(0, 24, width, bottom, 0xFF2A0A3A, 0xFF080418);
            for (int i = 0; i < 20; i++) { // sunburst behind the wheel
                graphics.pose().pushMatrix();
                graphics.pose().translate(cx, cy);
                graphics.pose().rotate((float) (i * Math.PI / 10 + elapsed / 4000.0));
                graphics.fill(radius, -9, width, 9, i % 2 == 0 ? 0x18FFC040 : 0x14FF40C0);
                graphics.pose().popMatrix();
            }
            stars(graphics, elapsed, bottom - 30);
            int k = 0;
            while (k < wheelOrder.size() && t >= wheelOrder.get(k).arrives()) k++;
            List<Racer> alive = new ArrayList<>(racers);
            for (int i = 0; i < k; i++) alive.remove(wheelOrder.get(i));
            double rotation = k == 0 ? 0 : wheelStops[k - 1];
            if (k < wheelOrder.size()) {
                double start = k == 0 ? 0 : wheelOrder.get(k - 1).arrives() + Math.min(250 / MILLIS,
                        (wheelOrder.get(k).arrives() - wheelOrder.get(k - 1).arrives()) / 3);
                double part = Math.max(0, Math.min(1, (t - start) / Math.max(0.0005, wheelOrder.get(k).arrives() - start)));
                double eased = 1 - Math.pow(1 - part, 3);
                rotation += (wheelStops[k] - rotation) * eased;
            }
            int m = Math.max(1, alive.size());
            double slice = Math.PI * 2 / m;
            glow(graphics, cx, cy, radius + 34, 0xFFC040, 90);
            oval(graphics, cx, cy, radius + 9, radius + 9, 0xFF5A3A08);
            oval(graphics, cx, cy, radius + 7, radius + 7, 0xFFF5C21B);
            oval(graphics, cx, cy, radius + 2, radius + 2, 0xFF2A1A08);
            int steps = 180;
            int deep = (int) Math.ceil(radius * Math.PI / steps) + 1;
            for (int s = 0; s < steps; s++) { // the slices, drawn as thin spokes
                double angle = (s + 0.5) * Math.PI * 2 / steps;
                double local = angle - rotation;
                local = ((local % (Math.PI * 2)) + Math.PI * 2) % (Math.PI * 2);
                int index = Math.min(m - 1, (int) (local / slice));
                int colour = m <= 8 ? TEAM[index % TEAM.length] : TEAM[(index + (index / TEAM.length)) % TEAM.length];
                graphics.pose().pushMatrix();
                graphics.pose().translate(cx, cy);
                graphics.pose().rotate((float) angle);
                graphics.fill(0, -deep, radius, deep, shade(colour, index % 2 == 0 ? 0.92 : 0.72));
                graphics.fill(radius - 7, -deep, radius, deep, shade(colour, 1.15));
                graphics.pose().popMatrix();
            }
            for (int i = 0; i < m; i++) {
                Racer r = alive.get(i);
                double mid = rotation + (i + 0.5) * slice;
                if (m > 1 && m <= 60) streak(graphics, cx, cy, cx + Math.cos(rotation + i * slice) * radius,
                        cy + Math.sin(rotation + i * slice) * radius, 1, 0xC0FFF4C0);
                int hx = cx + (int) (Math.cos(mid) * radius * 0.8), hy = cy + (int) (Math.sin(mid) * radius * 0.8);
                where.put(r.name(), new int[]{hx, hy + 8});
                if (m <= 40) big(graphics, r.head(), hx - 8, hy - 8, m <= 14 ? 1f : 0.7f);
                if (m <= 18) { // names run along the slice
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(cx, cy);
                    graphics.pose().rotate((float) mid);
                    boolean flip = Math.cos(mid) < 0;
                    graphics.pose().translate(radius * 0.42f, 0);
                    if (flip) graphics.pose().rotate((float) Math.PI);
                    graphics.pose().scale(0.75f, 0.75f);
                    graphics.centeredText(font, font.plainSubstrByWidth(r.name(), (int) (radius * 0.55 / 0.75)), 0, -4, 0xFFFFFFFF);
                    graphics.pose().popMatrix();
                }
            }
            for (int i = 0; i < 24; i++) { // bulbs around the rim
                double angle = i * Math.PI / 12;
                int x = cx + (int) (Math.cos(angle) * (radius + 5)), y = cy + (int) (Math.sin(angle) * (radius + 5));
                boolean on = (i + elapsed / 160) % 3 == 0;
                if (on) glow(graphics, x, y, 6, 0xFFF0A0, 200);
                graphics.fill(x - 1, y - 1, x + 2, y + 2, on ? 0xFFFFFFFF : 0xFFB08820);
            }
            oval(graphics, cx, cy, 15, 15, 0xFF5A3A08);
            oval(graphics, cx, cy, 13, 13, 0xFFF5C21B);
            huge(graphics, String.valueOf(alive.size()), cx, cy + 1, 1.2f, 0xFF3A2400);
            // the pointer, which clicks as slices go past
            double passing = Math.floor((-Math.PI / 2 - rotation) / slice);
            if (passing != wheelTicked && t > 0 && t < 1) {
                wheelTicked = passing;
                if (elapsed - lastTick > 70 || elapsed < lastTick) {
                    lastTick = elapsed;
                    sound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.25f, 1.7f);
                }
            }
            for (int row = 0; row < 16; row++) graphics.fill(cx - 9 + row / 2 + 1, cy - radius - 12 + row, cx + 9 - row / 2,
                    cy - radius - 11 + row, row < 2 ? 0xFFFFFFFF : 0xFFFF2A40);
            // who is under the pointer right now
            if (m > 1 && t > 0 && t < 1) {
                double local = -Math.PI / 2 - rotation;
                local = ((local % (Math.PI * 2)) + Math.PI * 2) % (Math.PI * 2);
                Racer on = alive.get(Math.min(m - 1, (int) (local / slice)));
                int side = Math.max(44, cx - radius - 50);
                big(graphics, on.head(), side - 16, cy - 30, 2f);
                tag(graphics, on.name(), side, cy + 8, 86, 0xFFFFE066);
                graphics.centeredText(font, "IN DANGER", side, cy - 44, elapsed / 200 % 2 == 0 ? 0xFFFF5050 : 0xFFFFFFFF);
            }
            if (k > 0) {
                Racer last = wheelOrder.get(k - 1);
                where.put(last.name(), new int[]{cx, cy - radius + 14});
                int side = Math.min(width - 44, cx + radius + 50);
                big(graphics, last.head(), side - 16, cy - 22, 2f);
                graphics.centeredText(font, "OUT!", side, cy - 36, 0xFFFF5050);
                tag(graphics, last.name(), side, cy + 16, 86, 0xFFFF8080);
            }
        }

        // ------------------------------------------------------- Elytra Race

        private void elytraRace(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int top = 40, bottom = playBottom();
            double length = width * 12.5, lead = 0;
            for (Racer r : racers) lead = Math.max(lead, position(r, t));
            double camera = Math.max(0, Math.min(30 + lead * length - width * 0.62, 30 + length - width * 0.74));
            graphics.fillGradient(0, 24, width, bottom, 0xFF2A5AD0, 0xFFFFC080);
            glow(graphics, width - 60, 50, 40, 0xFFF0C0, 170);
            oval(graphics, width - 60, 50, 12, 12, 0xFFFFF6D0);
            mountains(graphics, camera * 0.1, bottom, 130, (bottom - 24) * 2 / 5, 0xFF6A78C0);
            mountains(graphics, camera * 0.22 + 70, bottom, 90, (bottom - 24) / 4, 0xFF3E4A88);
            for (int i = 0; i < 16; i++) { // clouds rushing past
                int x = Math.floorMod(i * 137 - (int) (camera * (0.4 + i % 3 * 0.3)), width + 100) - 50;
                int y = 30 + noise(i * 11 + 3, Math.max(1, bottom - 50));
                oval(graphics, x, y, 28, 7, 0x50FFFFFF);
                oval(graphics, x + 9, y - 4, 13, 8, 0x50FFFFFF);
            }
            int lane = Math.min(24, (bottom - top - 8) / Math.max(1, racers.size()));
            int first = top + (bottom - top - lane * racers.size()) / 2;
            double[] rings = {0.04, 0.09, 0.14, 0.19, 0.24, 0.29, 0.34, 0.39, 0.44, 0.49, 0.54, 0.59, 0.64, 0.69, 0.74, 0.79, 0.84, 0.89, 0.94};
            for (double ring : rings) { // golden rings to fly through
                int x = (int) (30 + ring * length - camera) + 14;
                if (x < -20 || x > width + 20) continue;
                int cy = (top + bottom) / 2, tall = (bottom - top) / 2 - 2;
                for (int k = 0; k < 44; k++) {
                    double angle = k * Math.PI / 22;
                    int px = x + (int) (Math.cos(angle) * 9), py = cy + (int) (Math.sin(angle) * tall);
                    graphics.fill(px - 2, py - 2, px + 3, py + 3, (elapsed / 120 + k) % 6 == 0 ? 0xFFFFFFE0 : 0xFFF5C21B);
                }
            }
            int goal = (int) (30 + length - camera) + 28;
            if (goal < width + 40) {
                for (int y = top - 6; y < bottom; y += 5) {
                    for (int c = 0; c < 2; c++) graphics.fill(goal + c * 5, y, goal + c * 5 + 5, Math.min(bottom, y + 5),
                            ((y - top + 600) / 5 + c) % 2 == 0 ? 0xFFFFFFFF : 0xFF14141C);
                }
                graphics.centeredText(font, "FINISH", goal + 5, top - 15, 0xFFFFFFFF);
            }
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                boolean moving = t < r.arrives();
                int x = (int) (30 + position(r, t) * length - camera);
                int y = first + i * lane + lane / 2 + (int) Math.round(Math.sin(elapsed / 230.0 + r.phase()) * 3);
                boolean boosting = false;
                for (double ring : rings) {
                    double past = position(r, t) - ring;
                    if (past >= 0 && past < 0.009) boosting = true;
                }
                int team = color(r);
                if (moving) {
                    for (int k = 1; k <= 12; k++) { // firework trail
                        int px = x - 8 - k * (boosting ? 6 : 4);
                        int py = y + (int) (Math.sin(elapsed / 90.0 + k + i) * k / 3);
                        int size = Math.max(1, 4 - k / 3);
                        graphics.fill(px, py, px + size, py + size, ((230 - k * 18) << 24) | (k % 3 == 0 ? 0xFFFFFF
                                : boosting ? 0xFFA020 : team & 0xFFFFFF));
                    }
                }
                int flap = (int) Math.round(Math.sin(elapsed / 110.0 + r.phase()) * 3);
                for (int k = 0; k < 14; k++) { // the two wings
                    graphics.fill(x - k, y - 3 - k * (7 + flap) / 14, x + 7 - k, y - 1 - k * (7 + flap) / 14, 0xFF8C86B8);
                    graphics.fill(x - k, y + 3 + k * (7 + flap) / 14, x + 7 - k, y + 5 + k * (7 + flap) / 14, 0xFF6E6896);
                }
                graphics.fill(x - 8, y - 3, x + 10, y + 4, 0xFF10101A);
                graphics.fill(x - 7, y - 2, x + 9, y + 3, team);
                graphics.fill(x - 15, y - 1, x - 8, y + 2, 0xFF35407A);
                big(graphics, r.head(), x + 6, y - 7, 0.75f);
                where.put(r.name(), new int[]{x, y + 6});
                tag(graphics, r.name(), x + 52, y - 3, 62, 0xFFFFFFFF);
                if (!moving) graphics.text(font, "\u2714", x + 88, y - 4, 0xFF20C040);
                if (t > 0.03 && position(r, t) >= lead) {
                    graphics.fill(x + 6, y - 11, x + 18, y - 8, 0xFFFFD700);
                    for (int k = 0; k < 3; k++) graphics.fill(x + 6 + k * 5, y - 14, x + 8 + k * 5, y - 11, 0xFFFFD700);
                }
            }
        }

        // ------------------------------------------------- Show extras

        private static final String[] RULES = {"Race down the ice track. First boat down wins!",
                "Dodge the anvils. Beware the storms!", "Jump for your life. Don't look down!",
                "Survive the king of the arena!", "Keep moving, the floor won't wait!",
                "Stay quiet. It hunts by sound...",
                "Run to the right colour before the floor goes!", "They came for your cows. And you.",
                "Stay on your raft. Something is hungry.", "Stay inside the ring!", "Round and round. Who will it be?",
                "Fly through the rings, first one home wins!"};
        private static final String[] TITLES = {"ICE BOAT CHAMPION", "ANVIL SURVIVOR", "PARKOUR CHAMPION",
                "BOSS SLAYER", "TNT RUN CHAMPION", "WARDEN SURVIVOR",
                "DANCE FLOOR CHAMPION", "LAST ONE ON EARTH", "SHARK SURVIVOR", "SUMO CHAMPION", "THE LUCKY ONE",
                "SKY CHAMPION"};
        private static final String[][] HYPE = {
                {"Unbelievable speed!", "What a race!", "Neck and neck!"},
                {"So close!", "Did you SEE that?", "Keep your eyes up!"},
                {"What a jump!", "The lava is hungry!", "Don't look down!"},
                {"The king is angry!", "Nobody is safe!", "Run!"},
                {"The floor is vanishing!", "Tiptoe time!", "Just in time!"},
                {"Quiet...", "It is getting closer.", "Hold your breath!"},
                {"Move those feet!", "Drop the beat!", "Which colour next?"},
                {"They are watching!", "Don't look up!", "Moo?"},
                {"Something moved down there!", "Hold on tight!", "Don't fall in!"},
                {"What a shove!", "Push!", "Right on the edge!"},
                {"Round it goes!", "Not me, not me...", "Here it comes!"},
                {"Full speed!", "Through the ring!", "What a flight!"}};

        /** A commentator who says something when nothing else is happening. */
        private void hype(GuiGraphicsExtractor graphics, double t, long elapsed) {
            if (t < 0.08 || t > 0.95 || elapsed - newsAt < 2600) return;
            int which = (int) (elapsed / 2100);
            graphics.centeredText(font, "\"" + HYPE[game][which % HYPE[game].length] + "\"", width / 2, height - 52, 0xFF9FD8FF);
        }

        /** Extra weather and fun on top of the older games. */
        private void extras(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            if (game == 0 && t > 0.4 && t < 0.58) { // blizzard
                graphics.fill(0, 24, width, bottom, 0x30E0F0FF);
                for (int i = 0; i < 220; i++) {
                    int x = Math.floorMod(i * 61 - (int) (elapsed / (3 + i % 3)), width);
                    int y = 24 + Math.floorMod(i * 37 + (int) (elapsed / (9 + i % 5)), bottom - 26);
                    graphics.fill(x, y, x + 3 + i % 4, y + 1, 0xC0FFFFFF);
                }
                huge(graphics, "BLIZZARD!", width / 2, 70, 2f, 0xFFFFFFFF);
            }
            if (game == 3 && t > 0.6 && t < 1) { // little skeleton minions join the angry boss
                for (int i = 0; i < 6; i++) {
                    double angle = elapsed / 900.0 + i * Math.PI / 3;
                    int x = arenaX() + (int) (Math.cos(angle) * radiusX() * 0.36);
                    int y = arenaY() + 12 + (int) (Math.sin(angle) * radiusY() * 0.36);
                    int step = (int) (elapsed / 130 + i) % 2;
                    graphics.fill(x - 3, y - 5, x - 1, y - step, 0xFFD8D8D0);
                    graphics.fill(x + 1, y - 5, x + 3, y - 1 + step, 0xFFD8D8D0);
                    graphics.fill(x - 3, y - 11, x + 3, y - 5, 0xFFB8B8B0);
                    graphics.fill(x - 4, y - 18, x + 4, y - 11, 0xFFE8E8E0);
                    graphics.fill(x - 3, y - 16, x - 1, y - 14, 0xFF202020);
                    graphics.fill(x + 1, y - 16, x + 3, y - 14, 0xFF202020);
                }
            }
            if (game == 4) { // fuses spark along the edges
                for (int i = 0; i < 24; i++) {
                    int x = Math.floorMod(i * 211 + (int) (elapsed / 9), width);
                    int y = i % 2 == 0 ? 27 : bottom - 4;
                    graphics.fill(x, y, x + 2, y + 2, elapsed / 80 % 2 == i % 2 ? 0xFFFFE066 : 0xFFFF7A1A);
                }
            }
        }

        // ------------------------------------------------- Ice boat extras

        // ------------------------------------------------------- Extra fun

        /** How hard the screen shakes, in pixels, after somebody is knocked out. */
        private int shake(double t) {
            double strongest = 0;
            for (Racer r : racers) {
                double since = (t - r.arrives()) * MILLIS;
                if (since >= 0 && since < 350) strongest = Math.max(strongest, 1 - since / 350);
            }
            return (int) Math.round(strongest * (game == 5 || game == 3 || game == 4 ? 9 : 5)); // the Warden hits hard
        }

        private void bubble(GuiGraphicsExtractor graphics, String text, int x, int y) {
            int w = font.width(text) + 8;
            int left = Math.max(2, Math.min(width - w - 2, x - w / 2));
            graphics.fill(left - 1, y - 1, left + w + 1, y + 12, 0xFF222222);
            graphics.fill(left, y, left + w, y + 11, 0xFFFFFFFF);
            graphics.fill(x - 2, y + 12, x + 2, y + 15, 0xFFFFFFFF);
            graphics.text(font, text, left + 4, y + 2, 0xFF222222);
        }

        /** A little ghost that floats up from somebody who is out, and K.O.! */
        private void soul(GuiGraphicsExtractor graphics, int x, int y, double since) {
            if (since < 0 || since > 1400) return;
            int rise = (int) (since / 30);
            int alpha = (int) (230 * (1 - since / 1400));
            int sway = (int) Math.round(Math.sin(since / 120) * 3);
            oval(graphics, x + sway, y - 18 - rise, 5, 6, (alpha << 24) | 0xDDEEFF);
            graphics.fill(x + sway - 3, y - 20 - rise, x + sway - 1, y - 18 - rise, (alpha << 24) | 0x223344);
            graphics.fill(x + sway + 1, y - 20 - rise, x + sway + 3, y - 18 - rise, (alpha << 24) | 0x223344);
            if (since < 700) huge(graphics, "K.O.!", x, y - 14, (float) (1 + Math.max(0, 300 - since) / 200), 0xFFFFDD33);
        }

        private void bolt(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, long elapsed, int color) {
            for (int k = 0; k <= 14; k++) {
                int jitter = k == 0 || k == 14 ? 0 : (int) (Math.sin(k * 12.9 + elapsed / 40) * 5);
                int px = x0 + (x1 - x0) * k / 14 + jitter, py = y0 + (y1 - y0) * k / 14 + jitter / 2;
                graphics.fill(px - 1, py - 1, px + 2, py + 2, color);
            }
        }

        private void fireball(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, double go, int arc) {
            for (int k = 7; k >= 0; k--) {
                double back = Math.max(0, go - k * 0.04);
                int px = x0 + (int) ((x1 - x0) * back);
                int py = y0 + (int) ((y1 - y0) * back - Math.sin(back * Math.PI) * arc);
                int half = (9 - k) / 2;
                graphics.fill(px - half, py - half, px + half + 1, py + half + 1,
                        k == 0 ? 0xFFFFF0A0 : k < 3 ? 0xFFFF9A1A : 0x90D83A0A);
            }
        }

        // --------------------------------------------- Boss: extra show

        private static final String[] TAUNTS = {"Nobody escapes!", "Who is next?", "Too slow!", "Run, little ones!",
                "Is that all?", "Bow to your king!"};

        /** Glowing cracks, shockwaves and meteors under the players. */
        private void bossGround(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int x = arenaX(), y = arenaY() + 12, rx = radiusX(), ry = radiusY();
            boolean rage = t > 0.6;
            for (int crack = 0; crack < (rage ? 9 : 4); crack++) {
                double angle = crack * 2.39996;
                int glow = elapsed / 160 % 2 == 0 ? 0xFFFF7A1A : 0xFFFFB03A;
                for (int k = 3; k < 16; k++) {
                    double far = k / 20.0;
                    double bend = angle + Math.sin(k * 1.7 + crack) * 0.18;
                    int px = x + (int) (Math.cos(bend) * far * rx), py = y - 8 + (int) (Math.sin(bend) * far * ry);
                    graphics.fill(px, py, px + 3, py + 2, glow);
                }
            }
            double wave = elapsed % 2600 / 700.0;
            if (wave < 1 && t > 0.05) {
                for (int k = 0; k < 60; k++) {
                    double angle = k * Math.PI / 30;
                    int px = x + (int) (Math.cos(angle) * rx * wave * 0.9), py = y + (int) (Math.sin(angle) * ry * wave * 0.8);
                    graphics.fill(px, py, px + 3, py + 2, ((int) (200 * (1 - wave)) << 24) | 0xFFD0A0);
                }
            }
        }

        /** Arrows that bounce off the boss, the kill counter, rage bar, taunts and meteors. */
        private void bossShow(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bx = bossPos[0], by = bossPos[1];
            boolean rage = t > 0.6;
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                if (r.arrives() < t || t <= 0 || t >= 1) continue;
                long cycle = (elapsed + i * 431L) % 2300;
                if (cycle > 700) continue;
                double[] at = run(r, t);
                int x = screenX(at[0]), y = screenY(at[1]) - 10;
                double go = cycle / 450.0;
                if (go < 1) {
                    for (int k = 0; k < 6; k++) {
                        double back = Math.max(0, go - k * 0.025);
                        int px = x + (int) ((bx - x) * back), py = y + (int) ((by - 30 - y) * back - Math.sin(back * Math.PI) * 18);
                        graphics.fill(px, py, px + 2, py + 2, k == 0 ? 0xFFEEEEEE : 0xFF9A6A3A);
                    }
                } else {
                    int spread = (int) ((cycle - 450) / 20);
                    for (int k = 0; k < 6; k++) {
                        int px = bx + (int) (Math.cos(k) * spread), py = by - 30 + (int) (Math.sin(k) * spread);
                        graphics.fill(px, py, px + 2, py + 2, 0xFFFFFFAA);
                    }
                }
            }
            if (rage && t < 1) {
                for (int i = 0; i < 7; i++) {
                    double fall = (elapsed + i * 347L) % 900 / 900.0;
                    long round = (elapsed + i * 347L) / 900;
                    int x = (int) Math.floorMod(round * 191 + i * 83, (long) width);
                    int y = 40 + (int) (fall * (playBottom() - 60));
                    for (int k = 0; k < 5; k++) graphics.fill(x - k * 4, y - k * 7, x - k * 4 + 5 - k, y - k * 7 + 5 - k,
                            k == 0 ? 0xFFFFD050 : 0x90FF5A12);
                }
            }
            if (finalists(t).isEmpty()) { // the final has the top of the screen to itself
                graphics.text(font, "KILLS: " + gone.size(), 6, 36, 0xFFFF6666);
            }
            int speak = (int) (elapsed / 2600);
            if (finalists(t).isEmpty() && t > 0.04 && t < 0.97 && (t < 0.6 || t > 0.84 || (t > 0.69 && t < 0.75)) && elapsed % 2600 < 1500)
                bubble(graphics, TAUNTS[speak % TAUNTS.length], bx + 72, by - 50);
            if (t > 0.6 && t < 0.64) huge(graphics, "THE BOSS IS ENRAGED!", width / 2, 52, 1.6f, 0xFFFF3333);
        }

        // --------------------------------------------- Lava: extra show

        private void geysers(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            for (int g = 0; g < 4; g++) {
                long cycle = (elapsed + g * 977L) % 3100;
                long round = (elapsed + g * 977L) / 3100;
                if (cycle > 900) continue;
                int x = 12 + (int) Math.floorMod(round * 157 + g * 211, (long) Math.max(1, width - 24));
                int tall = (int) (Math.sin(cycle / 900.0 * Math.PI) * (40 + t * 60));
                graphics.fill(x - 4, bottom - tall, x + 5, bottom, 0xC0FF6A0A);
                graphics.fill(x - 2, bottom - tall - 4, x + 3, bottom, 0xE0FFC030);
                for (int k = 0; k < 8; k++) {
                    int px = x + (int) (Math.sin(k * 2.4) * (cycle / 30)), py = bottom - tall - (int) (Math.cos(k * 1.7) * 10) - 4;
                    graphics.fill(px, py, px + 3, py + 3, 0xFFFF9A2A);
                }
            }
        }

        /** A ghast that flies over and shoots whoever is about to fall. */
        private void ghast(GuiGraphicsExtractor graphics, double t, long elapsed, int[] px, int[] py) {
            Racer next = null;
            for (Racer r : racers) if (r.arrives() > t && (next == null || r.arrives() < next.arrives())) next = r;
            double left = next == null ? 99999 : (next.arrives() - t) * MILLIS;
            int x = (width - feedRoom()) / 2 + (int) (Math.sin(elapsed / 1100.0) * ((width - feedRoom()) / 2 - 62)) + 14;
            int y = 56 + (int) (Math.sin(elapsed / 330.0) * 4);
            boolean shooting = left < 700;
            for (int k = 0; k < 5; k++) {
                int sway = (int) Math.round(Math.sin(elapsed / 200.0 + k) * 2);
                graphics.fill(x - 12 + k * 6 + sway, y + 12, x - 9 + k * 6 + sway, y + 20 + k % 2 * 4, 0xFFCFCFD4);
            }
            graphics.fill(x - 14, y - 14, x + 14, y + 13, 0xFFF0F0F2);
            graphics.fill(x + 8, y - 14, x + 14, y + 13, 0xFFD4D4DA);
            int eye = shooting ? 0xFFE0261C : 0xFF444450;
            graphics.fill(x - 9, y - 4, x - 3, y - (shooting ? 0 : 2), eye);
            graphics.fill(x + 3, y - 4, x + 9, y - (shooting ? 0 : 2), eye);
            if (shooting) graphics.fill(x - 4, y + 3, x + 4, y + 10, 0xFF33222A);
            else graphics.fill(x - 3, y + 5, x + 3, y + 7, 0xFF555560);
            if (shooting && left > 0) {
                int i = racers.indexOf(next);
                fireball(graphics, x, y + 8, px[i], py[i] - 8, 1 - left / 700, 12);
            }
        }

        // -------------------------------------------- The round arena

        private int arenaX() {
            return width / 2;
        }

        private int arenaY() {
            return (26 + playBottom()) / 2 + 8;
        }

        private int radiusY() {
            return Math.max(30, (playBottom() - 26) / 2 - 12);
        }

        private int radiusX() {
            return Math.min(width / 2 - 24, radiusY() * 5 / 2);
        }

        /** Where a player is running at time t, as a share of the arena from its centre. */
        private double[] run(Racer r, double t) {
            double seconds = t * MILLIS / 1000;
            int direction = r.place() % 2 == 0 ? 1 : -1;
            double angle = r.phase() + direction * seconds * 0.35 + Math.sin(seconds * 1.3 + r.phase() * 3) * 0.8;
            double far = 0.66 + 0.28 * Math.sin(seconds * 1.9 + r.phase() * 5);
            if (game == 3) far = Math.max(0.5, far); // keep away from the boss
            return new double[]{Math.cos(angle) * far, Math.sin(angle) * far};
        }

        private int screenX(double x) {
            return arenaX() + (int) Math.round(x * (radiusX() - 12));
        }

        private int screenY(double y) {
            return arenaY() + (int) Math.round(y * (radiusY() - 8));
        }

        private void oval(GuiGraphicsExtractor graphics, int x, int y, int rx, int ry, int color) {
            for (int row = -ry; row < ry; row++) {
                double part = (row + 0.5) / ry;
                int half = (int) (rx * Math.sqrt(Math.max(0, 1 - part * part)));
                graphics.fill(x - half, y + row, x + half, y + row + 1, color);
            }
        }

        /** An oval floor or wall built from a real block texture. */
        private void texturedOval(GuiGraphicsExtractor graphics, String block, int cx, int cy, int rx, int ry) {
            Identifier texture = Identifier.withDefaultNamespace("textures/block/" + block + ".png");
            int step = ry > 100 ? 8 : 4, limit = playBottom();
            for (int y = Math.floorDiv(cy - ry, step) * step; y < Math.min(cy + ry, limit); y += step) {
                double part = (y + step / 2.0 - cy) / ry;
                if (Math.abs(part) >= 1) continue;
                int half = (int) (rx * Math.sqrt(1 - part * part));
                int x = cx - half;
                while (x < cx + half) {
                    int u = Math.floorMod(x, 16), w = Math.min(16 - u, cx + half - x);
                    graphics.blit(RenderPipelines.GUI_TEXTURED, texture, x, y, u, Math.floorMod(y, 16), w, step, 16, 16);
                    x += w;
                }
            }
        }

        private void arena(GuiGraphicsExtractor graphics, long elapsed) {
            boolean nether = game == 3;
            graphics.fillGradient(0, 24, width, playBottom(), nether ? 0xFF1A0508 : 0xFF101A38, nether ? 0xFF45101A : 0xFF33508A);
            stars(graphics, elapsed, arenaY() - radiusY());
            arenaSky(graphics, elapsed, nether);
            int x = arenaX(), y = arenaY(), rx = radiusX(), ry = radiusY();
            // Stands with a cheering crowd
            oval(graphics, x, y + 4, rx + 26, ry + 16, nether ? 0xFF24181C : 0xFF2A2A3A);
            for (int i = 0; i < 90; i++) {
                double angle = i * Math.PI * 2 / 90;
                int row = i % 2;
                int cx = x + (int) (Math.cos(angle) * (rx + 12 + row * 8));
                int cy = y + (int) (Math.sin(angle) * (ry + 7 + row * 5));
                if (cy > playBottom() - 4) continue;
                int jump = (elapsed / 200 + i * 7) % 9 == 0 ? 2 : 0;
                graphics.fill(cx - 2, cy - 2 - jump, cx + 2, cy + 3 - jump, TEAM[i % TEAM.length] & 0xC0FFFFFF);
                graphics.fill(cx - 1, cy - 5 - jump, cx + 2, cy - 2 - jump, 0xFFD9A27A);
            }
            // Stone wall and a real block floor
            texturedOval(graphics, nether ? "polished_blackstone" : "stone_bricks", x, y + 4, rx + 6, ry + 5);
            oval(graphics, x, y + 4, rx + 6, ry + 5, 0x40000000);
            texturedOval(graphics, nether ? "polished_blackstone" : "smooth_stone", x, y, rx + 3, ry + 2);
            texturedOval(graphics, nether ? "netherrack" : "sand", x, y, rx, ry);
            oval(graphics, x, y, rx, ry, nether ? 0x20100000 : 0x18804000);
            oval(graphics, x, y, rx * 2 / 3, ry * 2 / 3, 0x14FFFFFF);
            oval(graphics, x, y, rx / 3, ry / 3, 0x14FFFFFF);
            shockwave(graphics, x, y, rx / 2.0, nether ? 0x50FF5020 : 0x30805020);
            for (int i = 0; i < 120; i++) {
                double angle = i * 2.39996;
                double far = Math.sqrt(i / 125.0);
                int px = x + (int) (Math.cos(angle) * far * rx);
                int py = y + (int) (Math.sin(angle) * far * ry);
                graphics.fill(px, py, px + 2, py + 1, nether ? 0x60FF7A30 : 0x50806030);
            }
            arenaLife(graphics, elapsed, nether);
            // Torches around the edge
            for (int i = 0; i < 8; i++) {
                double angle = i * Math.PI / 4 + Math.PI / 8;
                int tx = x + (int) (Math.cos(angle) * (rx + 3));
                int ty = y + (int) (Math.sin(angle) * (ry + 2));
                glow(graphics, tx, ty - 11, 13, 0xFF9A2A, 80);
                graphics.fill(tx - 1, ty - 9, tx + 1, ty, 0xFF6E4621);
                int flame = (int) ((elapsed / 90 + i) % 3);
                graphics.fill(tx - 2, ty - 13 - flame, tx + 2, ty - 9, 0xFFFF9A2A);
                graphics.fill(tx - 1, ty - 11 - flame, tx + 1, ty - 9, 0xFFFFE066);
            }
        }

        /** A running player in the arena, with moving legs. */
        private void runner(GuiGraphicsExtractor graphics, Racer r, int x, int feet, boolean scared, long elapsed) {
            int team = color(r);
            where.put(r.name(), new int[]{x, feet});
            oval(graphics, x, feet, 7, 2, 0x60000000);
            boolean step1 = (elapsed / 110 + r.place()) % 2 == 0;
            int up = scared ? -4 : 0;
            sprite(graphics, team, x, feet, step1 ? 2 : 0, step1 ? 0 : 2,
                    scared ? up : step1 ? -1 : 1, scared ? up : step1 ? 1 : -1);
            big(graphics, r.head(), x - 6, feet - 22, 0.75f);
            if (scared) graphics.text(font, "!", x + 6, feet - 22, 0xFFFF3333);
        }

        private void fallen(GuiGraphicsExtractor graphics, Racer r, int x, int y) {
            oval(graphics, x, y, 9, 3, color(r));
            graphics.fill(x - 3, y - 9, x + 3, y - 2, 0xFF8A8A96); // grave stone
            graphics.fill(x - 2, y - 11, x + 2, y - 9, 0xFF8A8A96);
            graphics.fill(x - 1, y - 8, x + 1, y - 3, 0xFF3A3A42);
            graphics.fill(x - 2, y - 7, x + 2, y - 5, 0xFF3A3A42);
        }

        private void dust(GuiGraphicsExtractor graphics, int x, int y, double since, int color) {
            if (since < 0 || since > 800) return;
            for (int k = 0; k < 16; k++) {
                double angle = k * Math.PI / 8;
                double far = 6 + since / 24;
                int px = x + (int) (Math.cos(angle) * far);
                int py = y - 2 + (int) (Math.sin(angle) * far / 2.5);
                int size = since < 400 ? 3 : 2;
                graphics.fill(px, py, px + size, py + size, ((int) (220 - since / 4) << 24) | color);
            }
        }

        /** Anvils that miss. They only land where nobody who is still alive is standing. */
        private void planMisses(Random random) {
            for (double at = 0.07; at < late(0.96) && !racers.isEmpty(); at += (at > 0.36 && at < 0.46) || (at > 0.64 && at < 0.74) ? 0.006 / PACE : 0.028 / PACE) {
                Racer chased = racers.get(random.nextInt(racers.size()));
                double[] spot = run(chased, at - 0.045);
                boolean clear = true;
                for (Racer r : racers) {
                    if (r.arrives() < at) continue;
                    double[] now = run(r, at);
                    if (Math.hypot(now[0] - spot[0], (now[1] - spot[1]) * 0.45) < 0.13) clear = false;
                }
                if (clear) misses.add(new Miss(at, spot[0], spot[1]));
            }
        }

        private void falling(GuiGraphicsExtractor graphics, int x, int y, double left) {
            int size = (int) (11 - Math.max(0, left) / 110);
            oval(graphics, x, y, Math.max(3, size), Math.max(1, size / 3), 0x90000000);
            if (left < 450) {
                double fall = 1 - left / 450;
                int height = (int) ((1 - fall * fall) * (y - 20));
                for (int k = 1; k < 4; k++) graphics.fill(x - 6 + k * 3, y - 11 - height - k * 7, x - 5 + k * 3, y - 11 - height - k * 7 + 5, 0x80FFFFFF);
                anvil(graphics, x, y - 11 - height);
            }
        }

        private void anvilDrop(GuiGraphicsExtractor graphics, double t, long elapsed) {
            arena(graphics, elapsed);
            boolean storm = (t > 0.36 && t < 0.47) || (t > 0.64 && t < 0.75);
            if (storm) { // dark sky, lightning and lots of anvils
                graphics.fill(0, 24, width, playBottom(), 0x50000018);
                if (elapsed % 1400 < 90) graphics.fill(0, 24, width, playBottom(), 0x40FFFFFF);
                huge(graphics, "ANVIL STORM!", width / 2, 44, 2f, elapsed / 150 % 2 == 0 ? 0xFFFF5555 : 0xFFFFE066);
            }
            List<Racer> order = new ArrayList<>(racers);
            order.sort((a, b) -> Double.compare(run(a, Math.min(t, a.arrives()))[1], run(b, Math.min(t, b.arrives()))[1]));
            for (Miss miss : misses) { // old anvils stuck in the sand
                double since = (t - miss.at()) * MILLIS;
                if (since >= 0 && since < 1400) {
                    anvil(graphics, screenX(miss.x()), screenY(miss.y()) - 11);
                    dust(graphics, screenX(miss.x()), screenY(miss.y()), since, 0xC8BBAA);
                    if (since < 700) graphics.text(font, "miss!", screenX(miss.x()) - 10, screenY(miss.y()) - 22 - (int) since / 70, 0xFF55FF55);
                }
            }
            for (Racer r : order) {
                double[] at = run(r, Math.min(t, r.arrives()));
                int x = screenX(at[0]), y = screenY(at[1]);
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    // Dive out of the way when an anvil lands close by
                    int dive = 0;
                    for (Miss miss : misses) {
                        double landed = (t - miss.at()) * MILLIS;
                        if (landed > -250 && landed < 200 && Math.hypot(at[0] - miss.x(), at[1] - miss.y()) < 0.3)
                            dive = (int) (Math.sin((landed + 250) / 450 * Math.PI) * 11);
                    }
                    y -= dive;
                    if (dive > 6) graphics.text(font, "dodge!", x + 7, y - 22, 0xFF66FFFF);
                    runner(graphics, r, x, y, since > -1100, elapsed);
                    tag(graphics, r.name(), x, y + 2, 60, r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else {
                    oval(graphics, x, y, 11, 4, color(r));
                    anvil(graphics, x, y - 11);
                    dust(graphics, x, y, since, 0xC8BBAA);
                    tag(graphics, r.name(), x, y + 2, 60, 0xFFFF6666);
                }
            }
            for (Miss miss : misses) {
                double left = (miss.at() - t) * MILLIS;
                if (left > 0 && left < 800) falling(graphics, screenX(miss.x()), screenY(miss.y()), left);
            }
            for (Racer r : racers) {
                double left = (r.arrives() - t) * MILLIS;
                if (left > 0 && left < 1100) {
                    double[] at = run(r, Math.min(t, r.arrives()));
                    falling(graphics, screenX(at[0]), screenY(at[1]), left);
                }
            }
        }

        // ------------------------------------------------------- Boss arena

        /** You: a giant in dark armour with a crown and a sword. */
        /** A diamond sword held at (x, y). Angle 0 points straight up. */
        private void sword(GuiGraphicsExtractor graphics, double x, double y, double angle, float size) {
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) x, (float) y);
            graphics.pose().rotate((float) angle);
            graphics.pose().scale(size, size);
            graphics.fill(-4, -38, 4, -2, 0xFF06302A);
            graphics.fill(-3, -36, 3, -3, 0xFF33EBCB);
            graphics.fill(-1, -36, 1, -3, 0xFFB8FFF0);
            graphics.fill(-2, -40, 2, -36, 0xFF33EBCB);
            graphics.fill(-9, -3, 9, 1, 0xFF1B6E62);
            graphics.fill(-2, 1, 2, 9, 0xFF6B4A22);
            graphics.fill(-3, 9, 3, 12, 0xFF1B6E62);
            graphics.pose().popMatrix();
        }

        /** The boss: walks, turns, raises the sword and swings it. */
        private void giant(GuiGraphicsExtractor graphics, int x, int feet, long elapsed, boolean walking, boolean rage,
                           int face, double swing, int air) {
            int breathe = (int) Math.round(Math.sin(elapsed / 250.0));
            int step = walking ? (int) Math.round(Math.sin(elapsed / 90.0) * 5) : 0;
            oval(graphics, x, feet, 22, 6, 0x90000000);
            oval(graphics, x, feet, 28 + (int) (elapsed / 120 % 6), 8, 0x30FF2222);
            if (rage) { // fire follows the angry boss
                for (int k = -26; k <= 24; k += 5) {
                    int flame = 14 + (int) (Math.abs(Math.sin(elapsed / 110.0 + k)) * 28);
                    graphics.fill(x + k, feet - air - flame, x + k + 4, feet - air, 0x70FF3A0A);
                    graphics.fill(x + k + 1, feet - air - flame / 2, x + k + 3, feet - air, 0xA0FFB020);
                }
            }
            int y = feet - air;
            for (int k = 0; k < 14; k++) { // the cape streams out behind
                int trail = walking ? k * -face * 2 / 2 : 0;
                int wave = (int) (Math.sin(elapsed / 110.0 + k / 2.0) * k / 4);
                graphics.fill(x - 14 - k / 3 + trail + wave, y - 34 + breathe + k * 2, x + 14 + k / 3 + trail + wave,
                        y - 32 + breathe + k * 2, k % 3 == 0 ? 0xFF5C0A10 : 0xFF8A1420);
            }
            for (int side = -1; side <= 1; side += 2) { // legs
                int up = Math.max(0, side * step);
                int left = side < 0 ? x - 10 : x + 2;
                graphics.fill(left - 1, y - 15, left + 9, y - up + 1, 0xFF0A0A10);
                graphics.fill(left, y - 14, left + 8, y - up, 0xFF2A2A36);
                graphics.fill(left, y - up - 4, left + 8, y - up, 0xFF4A4A5C);
            }
            graphics.fill(x - 13, y - 35 + breathe, x + 13, y - 13, 0xFF0A0A10);
            graphics.fillGradient(x - 12, y - 34 + breathe, x + 12, y - 14, 0xFF55556C, 0xFF24242E);
            graphics.fill(x - 3, y - 27 + breathe, x + 3, y - 21 + breathe, 0xFFFF3333);
            glow(graphics, x, y - 24 + breathe, 9, 0xFF3020, 120);
            graphics.fill(x - 12, y - 17, x + 12, y - 14, 0xFFF5C21B);
            for (int side = -1; side <= 1; side += 2) { // shoulder spikes
                graphics.fill(x + side * 16 - 6, y - 37 + breathe, x + side * 16 + 6, y - 30 + breathe, 0xFF6A6A80);
                graphics.fill(x + side * 19 - 2, y - 43 + breathe, x + side * 19 + 2, y - 37 + breathe, 0xFFD8D8E4);
            }
            int off = -face; // the free arm
            graphics.fill(x + off * 16 - 4, y - 32 + breathe - step, x + off * 16 + 4, y - 14 + breathe - step, 0xFF3A3A48);
            big(graphics, podium.computeIfAbsent(boss, RaceScreen::head), x - 16, y - 62 + breathe, 2f);
            graphics.fill(x - 11, y - 62 + breathe, x + 11, y - 58 + breathe, 0xFFFFD700); // crown
            for (int k = -11; k <= 7; k += 9) graphics.fill(x + k, y - 67 + breathe, x + k + 4, y - 62 + breathe, 0xFFFFD700);
            if (rage) { // glowing eyes
                graphics.fill(x - 12, y - 48 + breathe, x - 4, y - 44 + breathe, 0xFFFF2020);
                graphics.fill(x + 4, y - 48 + breathe, x + 12, y - 44 + breathe, 0xFFFF2020);
            }
            // Sword arm on the side he is facing
            int hx = x + face * 19, hy = y - 22 + breathe;
            double angle = face * (swing < 0 ? 0.45 + (walking ? Math.sin(elapsed / 90.0) * 0.25 : 0)
                    : swing < 0.5 ? 0.45 - swing / 0.5 * 1.7 : -1.25 + Math.min(1, (swing - 0.5) / 0.2) * 3.6);
            streak(graphics, x + face * 12, y - 30 + breathe, hx, hy, 8, 0xFF3A3A48);
            sword(graphics, hx, hy, angle, 1.15f);
            tag(graphics, "BOSS " + boss, x, feet + 3, 110, 0xFFFF5555);
        }

        private int[] prey(Racer r, double t) {
            double[] at = run(r, Math.min(t, r.arrives() - 900 / MILLIS)); // frozen with fear at the end
            return new int[]{screenX(at[0]), screenY(at[1])};
        }

        /** Where the boss is, never so high up that his head leaves the arena. */
        private double[] bossAt(double t) {
            double[] at = bossPath(t);
            at[1] = Math.max(114, at[1]);
            return at;
        }

        /** Returns {x, y, walking, height, facing}. */
        private double[] bossPath(double t) {
            double x = arenaX(), y = arenaY() + 12, from = 0.01, face = 1;
            for (Strike strike : strikes) {
                int move = strike.attack();
                double tx = 0, ty = 0;
                for (Racer r : strike.victims()) {
                    int[] at = prey(r, strike.at());
                    tx += at[0];
                    ty += at[1];
                }
                tx /= strike.victims().size();
                ty /= strike.victims().size();
                int side = tx >= x ? 1 : -1;
                double toX, toY;
                if (move == 0) {          // walks right up to the victim
                    toX = tx - side * 30;
                    toY = ty + 1;
                } else if (move == 1) {   // stops at a distance, then dashes
                    toX = tx - side * 90;
                    toY = ty;
                } else {                  // comes part of the way
                    toX = x + (tx - x) * 0.55;
                    toY = y + (ty - y) * 0.55;
                }
                toX = Math.max(30, Math.min(width - 30, toX));
                double wind = move == 1 ? 650 : 500;
                if (t < strike.at() - wind / MILLIS) {
                    double go = Math.max(0, Math.min(1, (t - from) / Math.max(0.001, strike.at() - wind / MILLIS - from)));
                    go = go * go * (3 - 2 * go);
                    return new double[]{x + (toX - x) * go, y + (toY - y) * go, go > 0 && go < 1 ? 1 : 0, 0,
                            toX >= x ? 1 : -1};
                }
                if (t < strike.at() + 450 / MILLIS) {
                    double left = (strike.at() - t) * MILLIS;
                    if (move == 1) { // through the victim and out on the other side
                        double go = Math.max(0, Math.min(1, (220 - left) / 260));
                        return new double[]{toX + (tx + side * 34 - toX) * go, toY, 0, 0, side};
                    }
                    double air = move == 4 && left > 0 ? Math.sin(Math.max(0, Math.min(1, 1 - left / 500)) * Math.PI) * 34 : 0;
                    return new double[]{toX, toY, 0, air, side};
                }
                x = move == 1 ? Math.max(30, Math.min(width - 30, tx + side * 34)) : toX;
                y = toY;
                face = side;
                from = strike.at() + 450 / MILLIS;
            }
            double stroll = Math.sin(t * 90 * PACE) * 14; // nothing left to hit: he paces
            return new double[]{x + stroll, y, 1, 0, Math.cos(t * 90 * PACE) > 0 ? 1 : face};
        }

        /** How far the sword swing has come, from 0 to 1, or -1 when the sword rests. */
        private double swingAt(double t) {
            for (Strike strike : strikes) {
                double since = (t - strike.at()) * MILLIS;
                if (since > -500 && since < 450) return Math.min(1, (since + 500) / 700);
            }
            return -1;
        }

        /** The boss attacks: first a warning on the floor, then the hit. */
        private void bossStrikes(GuiGraphicsExtractor graphics, double t, long elapsed, double[] beast) {
            int bx = (int) beast[0], by = (int) (beast[1] - beast[3]), face = (int) beast[4];
            for (Strike strike : strikes) {
                double left = (strike.at() - t) * MILLIS, since = -left;
                if (left > 900 || since > 700) continue;
                int move = strike.attack();
                double charge = Math.max(0, Math.min(1, 1 - left / 900));
                if (left > 0) {
                    moveCall = BOSS_MOVES[move] + "!";
                    moveSize = (float) (1.4 + charge * 0.5);
                    heardCall = boss + " is after " + names(strike.victims());
                }
                if (move == 1 && left < 240 && since < 260) { // afterimages behind the dash
                    for (int k = 1; k <= 5; k++) {
                        int gx = bx - face * k * 17;
                        int alpha = Math.max(0, 150 - k * 25 - (int) Math.max(0, since / 2)) << 24;
                        graphics.fill(gx - 12, by - 36, gx + 12, by - 2, alpha | 0xFF4040);
                        graphics.fill(gx - 16, by - 60, gx + 16, by - 36, alpha | 0xFF8060);
                        streak(graphics, gx - face * 26, by - 20 - k * 3, gx, by - 20 - k * 3, 2, alpha | 0xFFFFFF);
                    }
                }
                if (move == 4 && left <= 0) { // a ring of fire from where the sword hit the ground
                    double reach = since * 0.4;
                    int alpha = (int) Math.max(0, 255 - since / 2.8);
                    glow(graphics, bx, by, (int) (26 + since / 8), 0xFF7A10, alpha);
                    for (int k = 0; k < 28; k++) {
                        double angle = k * Math.PI / 14;
                        int px = bx + (int) (Math.cos(angle) * reach), py = by + (int) (Math.sin(angle) * reach * 0.45);
                        int tall = 6 + (int) (Math.abs(Math.sin(k * 2.3 + elapsed / 60.0)) * 14);
                        graphics.fill(px - 2, py - tall, px + 3, py, (alpha << 24) | 0xFF5A08);
                        graphics.fill(px - 1, py - tall / 2, px + 2, py, (alpha << 24) | 0xFFD040);
                    }
                }
                for (Racer r : strike.victims()) {
                    int[] at = prey(r, t);
                    int x = at[0], y = at[1];
                    if (left > 0) oval(graphics, x, y, (int) (8 + charge * 6), (int) (3 + charge * 2),
                            elapsed / 90 % 2 == 0 ? 0xA0FF2222 : 0x60FF2222);
                    if (move == 2 && left < 500 && since < 260) { // spinning swords flying to each victim
                        double go = Math.max(0, Math.min(1, 1 - left / 500));
                        for (int k = 3; k >= 0; k--) {
                            double back = Math.max(0, go - k * 0.06);
                            double px = bx + (x - bx) * back, py = by - 30 + (y - 8 - by + 30) * back - Math.sin(back * Math.PI) * 26;
                            if (k == 0) sword(graphics, px, py, elapsed / 40.0, 0.8f);
                            else oval(graphics, (int) px, (int) py, 8 - k, 8 - k, (130 - k * 35) << 24 | 0x60FFE0);
                        }
                    }
                    if (move == 3 && left <= 0 && since < 420) { // lightning called down by the sword
                        bolt(graphics, bx + face * 26, by - 66, x, y - 6, elapsed, 0xC0BDE8FF);
                        int px = x;
                        for (int py = 24; py < y; py += 9) {
                            int next = x + noise(py * 7 + (int) (since / 60), 15) - 7;
                            streak(graphics, px, py, next, Math.min(y, py + 9), 6, 0x605AB8FF);
                            streak(graphics, px, py, next, Math.min(y, py + 9), 2, 0xFFFFFFFF);
                            px = next;
                        }
                        glow(graphics, x, y - 4, 30, 0x80D0FF, (int) (255 - since / 2));
                        if (since < 60) graphics.fill(0, 24, width, playBottom(), 0x30FFFFFF);
                    }
                    if (move == 3 && left > 0 && left < 500) bolt(graphics, bx + face * 24, by - 66, bx + face * 24, 26, elapsed, 0xA0BDE8FF);
                    if ((move == 0 || move == 1 || move == 2) && left <= 0 && since < 420) { // the cut
                        int alpha = (int) Math.max(0, 255 - since * 0.6);
                        double grow = Math.min(1, since / 90);
                        for (int k = 0; k < 16 * grow; k++) {
                            double angle = -2.0 + k * 0.2, next = angle + 0.22;
                            double radius = 20 + since / 14;
                            int thick = Math.max(1, 6 - Math.abs(k - 8) / 2);
                            streak(graphics, x + Math.cos(angle) * radius * face, y - 10 + Math.sin(angle) * radius,
                                    x + Math.cos(next) * radius * face, y - 10 + Math.sin(next) * radius, thick,
                                    (alpha << 24) | 0xE8FFFF);
                        }
                        streak(graphics, x - 16, y + 2, x + 16, y - 22, 2, (alpha << 24) | 0xFF4040);
                    }
                }
            }
        }


        private void bossArena(GuiGraphicsExtractor graphics, double t, long elapsed) {
            arena(graphics, elapsed);
            bossGround(graphics, t, elapsed);
            double[] beast = bossAt(t);
            int bx = (int) beast[0], by = (int) beast[1];
            bossPos[0] = bx;
            bossPos[1] = by;
            List<Racer> order = new ArrayList<>(racers);
            order.sort((a, b) -> Integer.compare(prey(a, t)[1], prey(b, t)[1]));
            boolean bossDrawn = false;
            boolean rage = t > 0.6;
            double swing = swingAt(t);
            for (Racer r : order) {
                int[] at = prey(r, t);
                int x = at[0], y = at[1];
                if (!bossDrawn && y > by) {
                    giant(graphics, bx, by, elapsed, beast[2] > 0, rage, (int) beast[4], swing, (int) beast[3]);
                    bossDrawn = true;
                }
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    runner(graphics, r, x, y, since > -900, elapsed);
                    tag(graphics, r.name(), x, y + 2, 60, r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else {
                    if (since < 700) { // thrown through the air
                        double part = since / 700;
                        int away = x >= bx ? 1 : -1;
                        graphics.pose().pushMatrix();
                        graphics.pose().translate((float) (x + away * part * 60), (float) (y - 10 - Math.sin(part * Math.PI) * 46));
                        graphics.pose().rotate((float) (away * part * 11));
                        big(graphics, r.head(), -7, -7, (float) (0.9 - part * 0.4));
                        graphics.pose().popMatrix();
                    }
                    fallen(graphics, r, x, y);
                    tag(graphics, r.name(), x, y + 2, 60, 0xFFFF6666);
                }
            }
            if (!bossDrawn) giant(graphics, bx, by, elapsed, beast[2] > 0, rage, (int) beast[4], swing, (int) beast[3]);
            if (beast[2] > 0 && t > 0) { // dust kicked up as he walks
                for (int k = 0; k < 8; k++) {
                    int age = (int) ((elapsed + k * 70) % 560);
                    oval(graphics, bx - (int) beast[4] * (10 + age / 16), by - age / 40, 2 + age / 110, 2 + age / 140,
                            ((140 - age / 4) << 24) | 0xC09060);
                }
            }
            bossStrikes(graphics, t, elapsed, beast);
            for (Racer r : racers) {
                int[] at = prey(r, t);
                double since = (t - r.arrives()) * MILLIS;
                dust(graphics, at[0], at[1], since, 0xFF8A3D);
                soul(graphics, at[0], at[1], since);
            }
            bossShow(graphics, t, elapsed);
        }

        // ------------------------------------------- Lava Rising: parkour

        private static final int STEP_UP = 24;        // pixels between two platforms
        private static final double JUMPS = 30 * PACE;       // how many platforms the show climbs
        private static final String[] BLOCKS = {"cobblestone", "stone_bricks", "oak_planks", "blue_ice", "slime_block",
                "netherrack", "obsidian", "gold_block"};

        /** Room on the right for the list of who is out. */
        private int feedRoom() {
            return width >= 360 ? 84 : 14;
        }

        private int lane() {
            return Math.max(1, Math.min(48, (width - 20 - feedRoom()) / Math.max(1, racers.size())));
        }

        /** Each lane sits a bit higher or lower, so the course doesn't look like a grid. */
        private int raised(int i) {
            return Math.floorMod(i * 11, 17);
        }

        private int laneX(int i) {
            return (width - feedRoom()) / 2 - lane() * racers.size() / 2 + lane() / 2 + i * lane();
        }

        /** Sideways position of platform k in lane i: left, right, middle and so on. */
        private int ledgeX(int i, int k) {
            int swing = Math.max(3, lane() / 4);
            return laneX(i) + (Math.floorMod(k * 7 + i * 3, 3) - 1) * swing;
        }

        private double spread = 1; // how far apart in height the climbers may be

        /** How high racer number i has climbed, counted in platforms. */
        private double climbed(Racer r, double t) {
            return Math.max(0, t * JUMPS + spread * (Math.sin(t * 17 * PACE + r.phase()) * 0.9 * Math.min(1, t * 8 * PACE)
                    + Math.sin(r.phase() * 5) * 0.8 * Math.min(1, t * 4 * PACE)));
        }

        /** Where the feet are: {x, height above the start, 1 if in the air}. */
        private double[] leap(Racer r, int i, double t) {
            double c = climbed(r, t);
            int k = (int) c;
            double part = c - k;
            if (part < 0.3 || t <= 0) return new double[]{ledgeX(i, k), k * STEP_UP, 0};
            double go = (part - 0.3) / 0.7;
            double x = ledgeX(i, k) + (ledgeX(i, k + 1) - ledgeX(i, k)) * go;
            double arc = Math.sin(go * Math.PI) * (Math.floorMod(k + i, 5) == 4 ? 20 : 11); // some are big jumps
            return new double[]{x, k * STEP_UP + go * STEP_UP + arc, 1};
        }

        /** A climber: legs tucked in the air, arms up. */
        private void climber(GuiGraphicsExtractor graphics, Racer r, int x, int feet, boolean air, boolean scared,
                             long elapsed) {
            int team = color(r);
            if (x != 0) where.put(r.name(), new int[]{x, feet}); // 0 = drawn spinning, on its way down
            int arm = air || scared ? -5 : 0;
            sprite(graphics, team, x, feet, air ? 2 : 0, air ? 4 : 0, arm, arm);
            big(graphics, r.head(), x - 6, feet - 22, 0.75f);
            if (scared && elapsed / 120 % 2 == 0) graphics.text(font, "!", x + 6, feet - 22, 0xFFFF3333);
        }

        private void lavaRising(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            double camera = t * JUMPS * STEP_UP;
            int base = Math.max(bottom - 52 - (bottom - 24) / 6, Math.min(bottom - 44, 84)); // screen height of an average climber
            spread = Math.max(0.2, Math.min(1, (base - 74) / 50.0));
            graphics.fillGradient(0, 24, width, bottom, 0xFF140907, 0xFF5A1A06);
            caveDepth(graphics, camera, bottom, elapsed);
            // Cave walls that scroll past slowly, then quickly near the edges
            for (int i = 0; i < 46; i++) {
                int x = Math.floorMod(i * 137 + 11, width);
                int y = 24 + Math.floorMod(i * 71 + (int) (camera * 0.3), bottom - 24);
                graphics.fill(x, y, x + 10 + i % 4 * 7, y + 6 + i % 3 * 4, 0x40000000);
            }
            for (int i = 0; i < 4; i++) { // lava falls in the background
                int x = 20 + i * (width - 40) / 3;
                graphics.fill(x, 24, x + 5, bottom, 0x50FF6A0A);
                for (int y = 24 + (int) ((elapsed / 14 + i * 23) % 22); y < bottom - 6; y += 22)
                    graphics.fill(x + 1, y, x + 4, y + 8, 0x80FFC030);
            }
            int scroll = (int) Math.floorMod((long) camera, 16L);
            for (int y = 24 + scroll - 16; y < bottom; y += 16) {
                int top = Math.max(24, y), tall = Math.min(bottom, y + 16) - top;
                if (tall <= 0) continue;
                tile(graphics, "blackstone", 0, top, 7, tall, 0, 16);
                tile(graphics, "blackstone", width - 7, top, 7, tall, 0, 16);
            }

            int surfaceBase = bottom - 14 - (int) (t * 16);
            // Platforms
            int ledge = Math.max(12, Math.min(20, lane() - 8));
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                int standing = (int) climbed(r, Math.min(t, r.arrives()));
                boolean doomed = (r.arrives() - t) * MILLIS < 1100 && t < r.arrives();
                int lowest = Math.max(0, (int) ((camera - (bottom - base)) / STEP_UP) - 1);
                for (int k = lowest; k < lowest + (bottom - 24) / STEP_UP + 4; k++) {
                    int y = base - (int) (k * STEP_UP + raised(i) - camera);
                    if (y < 30 || y > surfaceBase + 4) continue;
                    int x = ledgeX(i, k) - ledge / 2;
                    if (doomed && k == standing) x += (int) Math.round(Math.sin(elapsed / 22.0) * 2);
                    tile(graphics, BLOCKS[Math.floorMod(k / 4 + i, BLOCKS.length)], x, y, ledge, 6, 0, 16);
                    graphics.fill(x, y, x + ledge, y + 1, 0x80FFFFFF);
                    graphics.fill(x, y + 6, x + ledge, y + 8, 0x70000000);
                    if (doomed && k == standing) {
                        for (int c = 0; c < 5; c++) graphics.fill(x + 2 + c * ledge / 5, y + c % 2 * 3,
                                x + 4 + c * ledge / 5, y + 3 + c % 2 * 3, 0xFF1A0A04);
                    }
                }
            }
            geysers(graphics, t, elapsed);

            // Climbers
            int[] px = new int[racers.size()], py = new int[racers.size()];
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    double[] at = leap(r, i, t);
                    px[i] = (int) at[0];
                    py[i] = base - (int) (at[1] + raised(i) - camera);
                    boolean air = at[2] > 0;
                    if (air) { // dust behind a jump
                        for (int k = 1; k < 4; k++) {
                            double[] before = leap(r, i, Math.max(0, t - k * 0.0022));
                            int x = (int) before[0], y = base - (int) (before[1] + raised(i) - camera);
                            graphics.fill(x - 1, y - 4, x + 1, y - 2, ((150 - k * 40) << 24) | 0xFFFFFF);
                        }
                    }
                    climber(graphics, r, px[i], py[i], air, since > -1100, elapsed);
                    tag(graphics, r.name(), px[i], py[i] + 9, lane() + 16,
                            r.place() < winners && t > late(0.96) ? 0xFFFFD700 : 0xFFFFFFFF);
                } else {
                    // Missed the jump: fly off the ledge, spin and fall into the lava
                    double[] at = leap(r, i, r.arrives());
                    int from = base - (int) (at[1] + raised(i) - r.arrives() * JUMPS * STEP_UP);
                    int x = (int) at[0] + (int) (Math.min(since, 600) / 60) * (i % 2 == 0 ? 1 : -1);
                    int y = from - (int) (since / 9) + (int) (since * since / 1900);
                    px[i] = x;
                    py[i] = Math.min(y, surfaceBase);
                    if (y < surfaceBase) {
                        graphics.pose().pushMatrix();
                        graphics.pose().translate(x, y - 8);
                        graphics.pose().rotate((float) (since / 110) * (i % 2 == 0 ? 1 : -1));
                        climber(graphics, r, 0, 8, true, false, elapsed);
                        graphics.pose().popMatrix();
                    }
                }
            }

            // The lava
            int frameNumber = (int) (elapsed / 100 % 20);
            graphics.fillGradient(0, surfaceBase - 22, width, surfaceBase, 0x00FF7A00, 0x90FF7A00);
            tile(graphics, "lava_still", 0, surfaceBase, width, bottom - surfaceBase, frameNumber, 320);
            for (int x = 0; x < width; x += 3) {
                int wave = (int) Math.round(Math.sin(x / 9.0 + elapsed / 180.0) * 2.4);
                graphics.fill(x, surfaceBase + wave - 2, x + 3, surfaceBase + wave + 1, 0xFFFFD24A);
            }
            lavaShine(graphics, surfaceBase, bottom, elapsed);
            // Splashes, smoke and the names floating in the lava
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0 || py[i] < surfaceBase) continue;
                double[] at = leap(r, i, r.arrives());
                int from = base - (int) (at[1] + raised(i) - r.arrives() * JUMPS * STEP_UP);
                double hit = 80 + Math.sqrt(Math.max(0, (surfaceBase - from) * 1900.0 + 11000)) - 0;
                double age = since - hit;
                if (age >= 0 && age < 900) {
                    for (int k = 0; k < 14; k++) {
                        double angle = Math.PI * (0.1 + 0.8 * k / 13.0);
                        int x = px[i] + (int) (Math.cos(angle) * age / 20);
                        int y = surfaceBase - (int) (Math.sin(angle) * age / 8) + (int) (age * age / 7000);
                        if (y < surfaceBase + 2) graphics.fill(x, y, x + 3, y + 3, k % 2 == 0 ? 0xFFFFB02A : 0xFFFF5A12);
                    }
                }
                soul(graphics, px[i], surfaceBase + 10, since - 500);
                if (age < 2200) tag(graphics, r.name(), px[i], surfaceBase + 4 + (int) Math.round(Math.sin(elapsed / 200.0 + i)),
                        lane() - 2, 0xFFFF9999);
            }
            for (int i = 0; i < 40; i++) {
                int x = Math.floorMod(i * 97 + (int) (Math.sin(elapsed / 500.0 + i) * 8), width);
                int y = bottom - Math.floorMod((int) (elapsed / (18 + i % 4 * 9)) + i * 41, bottom - 30);
                graphics.fill(x, y, x + 1 + i % 2, y + 1 + i % 2, 0xCCFFB040);
            }
            ghast(graphics, t, elapsed, px, py);
            // Someone about to miss shouts, and the height meter
            for (int i = 0; i < racers.size(); i++) {
                double since = (t - racers.get(i).arrives()) * MILLIS;
                if (since < 0 && since > -1100) bubble(graphics, i % 3 == 0 ? "HELP!" : i % 3 == 1 ? "NOOO!" : "HOT!",
                        px[i], py[i] - 38);
            }
            graphics.text(font, "HEIGHT " + (int) (t * JUMPS * 4) + "m", 11, 30, 0xFFFFE066);
            if ((t > 0.3 && t < 0.33) || (t > 0.55 && t < 0.58)) huge(graphics, "LAVA SURGE!", width / 2, 70, 2f, 0xFFFFB02A);
            int pulse = (int) (t * (60 + 40 * Math.sin(elapsed / 160.0)));
            if (pulse > 0) graphics.fillGradient(0, bottom - 26, width, bottom, 0x00FF2000, (pulse << 24) | 0xFF2000);
        }

        private void say(String text, long elapsed) {
            news = text;
            newsAt = elapsed;
        }

        private double position(Racer r, double t) {
            double progress = t / r.arrives();
            if (r.place() < 2 && t > late(0.6) && progress < 1) { // the top two keep passing each other
                double part = (t - late(0.6)) / (r.arrives() - late(0.6));
                progress += 0.015 * Math.sin(t * 55 * PACE + r.place() * Math.PI) * Math.sin(Math.PI * part);
            }
            return progress >= 1 ? 1 : Math.max(0, Math.min(0.99,
                    progress + 0.08 * Math.sin(t * 12 * PACE + r.phase()) * Math.sin(Math.PI * progress)));
        }

        /** Commentary, sounds, top three or players left, and the final seconds. */
        /** The three leading boats, each with face and medal colour. */
        private void podiumChips(GuiGraphicsExtractor graphics, double t) {
            List<Racer> order = new ArrayList<>(racers);
            order.sort((a, b) -> {
                double one = position(a, t), two = position(b, t);
                return one == two ? Integer.compare(a.place(), b.place()) : Double.compare(two, one);
            });
            int[] medals = {0xFFFFD700, 0xFFD8D8E0, 0xFFCD7F32};
            int count = Math.min(3, order.size()), w = Math.min(110, (width - 16) / 3);
            for (int i = 0; i < count; i++) {
                Racer r = order.get(i);
                int x = width / 2 - count * w / 2 + i * w, y = height - 43;
                graphics.fill(x + 2, y, x + w - 2, y + 12, 0xC0000000);
                graphics.fill(x + 2, y, x + 4, y + 12, medals[i]);
                big(graphics, r.head(), x + 4, y - 2, 1f);
                graphics.text(font, font.plainSubstrByWidth(r.name(), w - 24), x + 20, y + 2, medals[i]);
            }
        }

        private void live(GuiGraphicsExtractor graphics, double t, long elapsed) {
            String status;
            if (racing()) {
                List<Racer> order = new ArrayList<>(racers);
                order.sort((a, b) -> {
                    double one = position(a, t), two = position(b, t);
                    return one == two ? Integer.compare(a.place(), b.place()) : Double.compare(two, one);
                });
                StringBuilder top = new StringBuilder();
                for (int i = 0; i < Math.min(3, order.size()); i++) top.append(i + 1).append(". ").append(order.get(i).name()).append("    ");
                status = top.toString().trim();
                String first = order.get(0).name();
                if (t > 0.05 && t < 0.76 && !first.equals(leading) && elapsed - newsAt > 1100) {
                    leading = first;
                    say(first + " takes the lead!", elapsed);
                    sound(SoundEvents.FIREWORK_ROCKET_LAUNCH, 0.7f, 1.2f);
                }
                if (game == 0 && t < 1 && elapsed - lastTick > 380) { // paddles on the ice
                    lastTick = elapsed;
                    sound(SoundEvents.BOAT_PADDLE_LAND, 0.5f, 0.9f + (float) Math.random() * 0.3f);
                }
                if (!finished && position(order.get(0), t) >= 1) {
                    finished = true;
                    say(first + " crosses the finish line!", elapsed);
                    AuktionMod.Sfx.fanfare(0);
                    sound(SoundEvents.FIREWORK_ROCKET_TWINKLE, 1f, 1f);
                }
            } else {
                for (Racer r : racers) {
                    double left = (r.arrives() - t) * MILLIS;
                    if (left > 0 && left < 1300 && warned.add(r.name())) {
                        if (game == 5) sound(SoundEvents.WARDEN_ROAR, 0.6f, 1f);
                    }
                    if (t >= r.arrives() && !gone.contains(r.name())) {
                        gone.add(r.name());
                        int[] spot = where.get(r.name());
                        if (spot != null) bursts.add(new Burst(spot[0], spot[1], elapsed, r));
                        AuktionMod.Sfx.knockout();
                        if (game == 5 || game == 3 || game == 8) {
                            String[] moves = game == 3 ? BOSS_MOVES : game == 8 ? SHARK_MOVES : MOVES;
                            for (Strike strike : strikes) {
                                if (!strike.victims().contains(r)) continue;
                                say(names(strike.victims()) + (strike.victims().size() > 1 ? " were" : " was") + " caught by the "
                                        + moves[strike.attack()] + "!", elapsed);
                            }
                        } else if (game == 6 || game == 7) {
                            for (Strike strike : strikes) {
                                if (!strike.victims().contains(r)) continue;
                                say(names(strike.victims()) + (game == 6 ? " picked the wrong colour!"
                                        : strike.victims().size() > 1 ? " were abducted!" : " was abducted!"), elapsed);
                            }
                        } else say(r.name() + (game == 1 ? " was flattened!" : game == 2 ? " fell into the lava!"
                                : game == 9 ? " was pushed out of the ring!" : game == 10 ? " was picked by the wheel!"
                                : " fell through the floor!"), elapsed);
                        if (game == 6) sound(SoundEvents.STONE_BREAK, 1f, 0.8f);
                        if (game == 7) sound(SoundEvents.BEACON_ACTIVATE, 0.8f, 1.6f);
                        if (game == 8) sound(SoundEvents.PLAYER_SPLASH, 1f, 0.7f);
                        if (game == 9) sound(SoundEvents.PLAYER_ATTACK_CRIT, 1f, 0.7f);
                        if (game == 10) sound(SoundEvents.AMETHYST_BLOCK_CHIME, 1f, 0.6f);
                        if (game == 1) {
                            sound(SoundEvents.ANVIL_LAND, 0.8f, 0.9f);
                            sound(SoundEvents.STONE_BREAK, 1f, 0.7f);
                        } else if (game == 3) {
                            sound(SoundEvents.PLAYER_ATTACK_SWEEP, 1f, 0.8f);
                            sound(SoundEvents.PLAYER_ATTACK_CRIT, 1f, 0.9f);
                            for (Strike strike : strikes) {
                                if (strike.victims().get(0) != r) continue;
                                if (strike.attack() == 3) sound(SoundEvents.LIGHTNING_BOLT_THUNDER, 0.8f, 1f);
                                if (strike.attack() == 4) sound(SoundEvents.FIRECHARGE_USE, 1f, 0.7f);
                            }
                        } else if (game == 5) {
                            sound(SoundEvents.WARDEN_SONIC_BOOM, 0.9f, 1f);
                        } else if (game == 4) {
                            sound(SoundEvents.TNT_PRIMED, 0.8f, 1.4f);
                            sound(SoundEvents.STONE_BREAK, 1f, 0.6f);
                        } else if (game == 2) {
                            sound(SoundEvents.PLAYER_SPLASH, 0.7f, 0.6f);
                            sound(SoundEvents.LAVA_EXTINGUISH, 0.6f, 1f);
                        }
                    }
                }
                while (game == 1 && missesHeard < misses.size() && misses.get(missesHeard).at() <= t) {
                    missesHeard++;
                    sound(SoundEvents.ANVIL_LAND, 0.25f, 1.3f);
                }
                if (game == 3 && !finished && t > 0.02) {
                    finished = true;
                    say(boss + " enters the arena!", elapsed);
                    sound(SoundEvents.WITHER_SPAWN, 0.5f, 1f);
                }
                if (game == 2 && elapsed - lastTick > 450) {
                    lastTick = elapsed;
                    sound(SoundEvents.LAVA_POP, 0.8f, 0.8f + (float) Math.random() * 0.4f);
                }
                status = "STILL STANDING: " + (racers.size() - gone.size());
            }
            if (ranking.size() > racers.size()) status += "   (+" + (ranking.size() - racers.size()) + " more)";
            graphics.fill(0, playBottom(), width, height - 30, 0xFF080810);
            graphics.fillGradient(0, playBottom(), width, height - 30, 0xFF232046, 0xFF0A0A16);
            graphics.fill(0, playBottom(), width, playBottom() + 2, 0xFFFFD700);
            graphics.fill(0, playBottom() + 2, width, playBottom() + 3, 0x80806000);
            if (!news.isEmpty() && elapsed - newsAt < 2500) graphics.centeredText(font, news, width / 2, height - 52, 0xFFFFE066);
            if (racing()) podiumChips(graphics, t);
            else graphics.centeredText(font, status, width / 2, height - 41, 0xFFFFFFFF);
            if (t > late(0.75) && t < 1) {
                int color = elapsed / 300 % 2 == 0 ? 0xFFFF3333 : 0x80FF3333;
                graphics.fill(0, 24, width, 26, color);
                graphics.fill(0, 24, 2, playBottom(), color);
                graphics.fill(width - 2, 24, width, playBottom(), color);
                if (t < slowFrom() + 0.02 && finalists(t).isEmpty()) huge(graphics, "FINAL STRETCH!", width / 2, 56, 1.8f, 0xFFFF5555);
            }
        }

        /** How far the camera has to zoom out so that every player has room on the map. 1 = not at all. */
        private double zoom() {
            int n = racers.size();
            double z;
            if (game == 11) z = (10.0 * n / 0.75 + 26) / Math.max(1, height - 56);
            else if (game == 2) z = (104 + 18.0 * n) / Math.max(1, width);
            else z = Math.sqrt(n / 16.0);
            if (game == 4) z = Math.max(z, Math.max((COLUMNS * 7 + 40.0) / width, (ROWS * 7 + 74.0) / Math.max(1, height - 56)));
            return Math.max(1, Math.min(4, z));
        }

        /** Draws something on the bigger map, shrunk to fit the screen. The status bar stays where it is. */
        private void zoomed(GuiGraphicsExtractor graphics, Runnable draw) {
            int realWidth = width, realHeight = height;
            double z = zoom();
            width = (int) Math.round(realWidth * z);
            height = (int) Math.round((realHeight - 56) * z) + 56;
            graphics.pose().pushMatrix();
            graphics.pose().scale((float) (1 / z), (float) (1 / z));
            draw.run();
            graphics.pose().popMatrix();
            width = realWidth;
            height = realHeight;
        }

        private void scene(GuiGraphicsExtractor graphics, double t, long elapsed) {
            if (game == 0) iceRace(graphics, t, elapsed);
            else if (game == 1) anvilDrop(graphics, t, elapsed);
            else if (game == 3) bossArena(graphics, t, elapsed);
            else if (game == 4) tntRun(graphics, t, elapsed);
            else if (game == 5) wardenGame(graphics, t, elapsed);
            else if (game == 6) blockParty(graphics, t, elapsed);
            else if (game == 7) ufoInvasion(graphics, t, elapsed);
            else if (game == 8) sharkAttack(graphics, t, elapsed);
            else if (game == 9) sumo(graphics, t, elapsed);
            else if (game == 10) wheel(graphics, t, elapsed);
            else if (game == 11) elytraRace(graphics, t, elapsed);
            else lavaRising(graphics, t, elapsed);
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            show(graphics);
            super.extractRenderState(graphics, mouseX, mouseY, delta); // last, so the button stays on top
        }

        private double camX, camY, camZoom = 1;

        /** Slowly zooms in on the two finalists. Scaling around a point on screen never leaves a gap. */
        private void camera(double t) {
            List<Racer> two = game == 10 ? new ArrayList<>() : finalists(t);
            double want = 1, x = width / 2.0, y = playBottom() / 2.0;
            if (two.size() == 2) {
                int[] a = where.get(two.get(0).name()), b = where.get(two.get(1).name());
                if (a != null && b != null) {
                    double z = zoom();
                    x = Math.max(0, Math.min(width, (a[0] + b[0]) / 2 / z));
                    y = Math.max(24, Math.min(playBottom(), (a[1] + b[1]) / 2 / z));
                    double apartX = Math.abs(a[0] - b[0]) / z + 1, apartY = Math.abs(a[1] - b[1]) / z + 1;
                    want = Math.max(1, Math.min(1.4, Math.min(width * 0.6 / apartX, (playBottom() - 24) * 0.4 / apartY)));
                    // never push a head up behind the name cards, or feet under the panel
                    double top = Math.min(a[1], b[1]) / z - 20, low = Math.max(a[1], b[1]) / z + 8;
                    if (top < y) want = Math.min(want, Math.max(1, (y - 52) / (y - top)));
                    if (low > y) want = Math.min(want, Math.max(1, (playBottom() - 6 - y) / (low - y)));
                }
            }
            if (camZoom == 1) {
                camX = x;
                camY = y;
            }
            camX += (x - camX) * 0.05;
            camY += (y - camY) * 0.05;
            camZoom += (want - camZoom) * 0.04;
            if (Math.abs(camZoom - 1) < 0.002) camZoom = 1;
        }

        private void aim(GuiGraphicsExtractor graphics) {
            graphics.pose().translate((float) camX, (float) camY);
            graphics.pose().scale((float) camZoom, (float) camZoom);
            graphics.pose().translate((float) -camX, (float) -camY);
        }

        private void show(GuiGraphicsExtractor graphics) {
            long elapsed = System.currentTimeMillis() - startedAt;
            graphics.fill(0, 0, width, height - 30, 0xFF0A0E1C);
            if (elapsed < INTRO) {
                zoomed(graphics, () -> scene(graphics, 0, elapsed)); // the arena waits behind the countdown
                graphics.fill(0, 0, width, height - 30, 0xB0000010);
                intro(graphics, elapsed);
                return;
            }
            long running = elapsed - INTRO;
            if (running > SHOW + HOLD) {
                graphics.fillGradient(0, 0, width, height - 30, 0xFF0B0A24, 0xFF2A1450);
                stars(graphics, elapsed, height / 2);
                fireworks(graphics, running - SHOW - HOLD);
                ceremony(graphics, running - SHOW - HOLD);
                graphics.fill(0, height - 30, width, height, 0xFF0A0E1C);
                return;
            }
            double from = slowFrom();
            double t = running < FAST ? from * running / FAST : Math.min(1, from + (1 - from) * (running - FAST) / SLOW);
            int shake = shake(t);
            camera(t);
            moveCall = "";
            heardCall = "";
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) (Math.sin(elapsed / 17.0) * shake), (float) (Math.cos(elapsed / 13.0) * shake));
            aim(graphics);
            zoomed(graphics, () -> {
                holdTags = true;
                scene(graphics, t, elapsed);
                scenery(graphics, t, elapsed);
                placeTags(graphics, t);
            });
            graphics.pose().popMatrix();
            atmosphere(graphics, elapsed);
            spectacle(graphics, t, elapsed);
            vignette(graphics);
            graphics.pose().pushMatrix();
            aim(graphics);
            zoomed(graphics, () -> {
                extras(graphics, t, elapsed);
                duelStage(graphics, t, elapsed);
                drawBursts(graphics, elapsed);
                cinema(graphics, t, elapsed);
            });
            graphics.pose().popMatrix();
            graphics.fill(0, height - 30, width, height, 0xFF0A0E1C);
            slowFrame(graphics, t, elapsed);
            live(graphics, t, elapsed);
            moments(graphics, t, elapsed);
            broadcast(graphics, t, elapsed);
            if (!moveCall.isEmpty()) huge(graphics, moveCall, width / 2, game == 8 ? 42 : playBottom() - 30, moveSize, game == 3 ? 0xFFFFB040 : game >= 6 ? callColor : 0xFFBFFCFF);
            if (!heardCall.isEmpty()) huge(graphics, heardCall, width / 2, playBottom() - 12, heardCall.length() > 34 ? 1f : 1.3f, game == 3 ? 0xFFFF7060 : 0xFF7FF4FA);
            hype(graphics, t, elapsed);
            duelCards(graphics, t, elapsed);
            banner(graphics, Giveaway.GAMES[game] + " - " + ranking.size() + " entries");
            if (running >= SHOW) winnerReveal(graphics, running - SHOW);
            if (running < 800) huge(graphics, "GO!", width / 2, height / 2, 6 + running / 200f, 0xFF55FF55);
            if (step == 0) {
                step = 1;
                sound(SoundEvents.TOTEM_USE, 0.5f, 1.3f);
            }
        }

        private void fireworks(GuiGraphicsExtractor graphics, long time) {
            if (time < 3200) return;
            for (int rocket = 0; rocket < 4; rocket++) { // rockets going up
                double up = (time + rocket * 410L) % 900 / 900.0;
                long round = (time + rocket * 410L) / 900;
                int x = (int) Math.floorMod(round * 229 + rocket * 137, (long) width);
                int y = height - 30 - (int) (up * (height - 70));
                for (int k = 0; k < 6; k++) graphics.fill(x, y + k * 5, x + 2, y + k * 5 + 3, ((230 - k * 38) << 24) | 0xFFD060);
            }
            for (int burst = 0; burst < 9; burst++) {
                long age = (time + burst * 317L) % 1600;
                long round = (time + burst * 317L) / 1600;
                int cx = (int) Math.floorMod(round * 173 + burst * 101, (long) width);
                int cy = 30 + (int) Math.floorMod(round * 61 + burst * 43, (long) height / 2);
                double radius = 46 * Math.sin(Math.min(1, age / 900.0) * Math.PI / 2);
                int color = CONFETTI[(int) ((round + burst) % CONFETTI.length)];
                if (age > 1200) continue;
                for (int k = 0; k < 20; k++) {
                    int px = cx + (int) (Math.cos(k * Math.PI / 10) * radius);
                    int py = cy + (int) (Math.sin(k * Math.PI / 10) * radius + age * age / 70000.0);
                    int size = age < 700 ? 3 : 1;
                    graphics.fill(px, py, px + size, py + size, color);
                }
            }
            if (time < 6200 && time - lastTick > 900) { // a few bangs, then only the pictures
                lastTick = time;
                sound(SoundEvents.FIREWORK_ROCKET_BLAST, 0.6f, 0.8f + (float) Math.random() * 0.5f);
            }
        }

        private static final int[] RAINBOW = {0xFFFF5555, 0xFFFFAA00, 0xFFFFFF55, 0xFF55FF55, 0xFF55FFFF, 0xFFFF55FF};

        /** The winner: extra big, with a crown, a glow and the name in changing colours. */
        private void champion(GuiGraphicsExtractor graphics, long since, int x, int top, int hop) {
            int y = top - 58 - hop;
            oval(graphics, x, y + 30, 36 + (int) (since / 90 % 5), 38, 0x40FFE066);
            int wave = since / 220 % 2 == 0 ? -7 : -5;
            statue(graphics, TEAM[0], x, top - hop, 2.4f, wave, wave);
            big(graphics, podium.computeIfAbsent(ranking.get(0), RaceScreen::head), x - 18, y, 2.3f);
            graphics.fill(x - 15, y - 3, x + 15, y + 2, 0xFFFFD700);
            for (int k = -15; k <= 9; k += 12) graphics.fill(x + k, y - 9, x + k + 6, y - 3, 0xFFFFD700);
            graphics.fill(x - 2, y - 2, x + 2, y + 1, 0xFFFF3355);
            for (int k = 0; k < 8; k++) {
                double angle = since / 500.0 + k * Math.PI / 4;
                int px = x + (int) (Math.cos(angle) * 40), py = y + 24 + (int) (Math.sin(angle) * 28);
                int size = (int) ((since / 120 + k) % 3) + 1;
                graphics.fill(px - size, py, px + size + 1, py + 1, 0xFFFFFFCC);
                graphics.fill(px, py - size, px + 1, py + size + 1, 0xFFFFFFCC);
            }
            float scale = (float) (2 + Math.max(0, 500 - since) / 150.0 + Math.sin(since / 180.0) * 0.12);
            int plate = (int) (font.width(ranking.get(0)) * 1.1) + 12;
            graphics.fill(x - plate - 8, 29, x - plate, 41, 0xFF8A6A10);
            graphics.fill(x + plate, 29, x + plate + 8, 41, 0xFF8A6A10);
            graphics.fill(x - plate - 1, 23, x + plate + 1, 45, 0xFFFFD700);
            graphics.fill(x - plate + 1, 25, x + plate - 1, 43, 0xF0180C30);
            huge(graphics, ranking.get(0), x, 34, Math.min(scale, 2.2f), RAINBOW[(int) (since / 130 % RAINBOW.length)]);
        }

        private void trophy(GuiGraphicsExtractor graphics, int x, int floor, long time) {
            if (x < 18 || x > width - 18) return;
            int y = floor - 46 - (int) (Math.abs(Math.sin(time / 260.0)) * 8);
            graphics.fill(x - 16, y + 3, x - 10, y + 6, 0xFFC89A10);
            graphics.fill(x + 10, y + 3, x + 16, y + 6, 0xFFC89A10);
            graphics.fill(x - 16, y + 3, x - 13, y + 14, 0xFFC89A10);
            graphics.fill(x + 13, y + 3, x + 16, y + 14, 0xFFC89A10);
            graphics.fill(x - 11, y, x + 11, y + 16, 0xFFFFD700);
            graphics.fill(x - 8, y + 16, x + 8, y + 21, 0xFFFFD700);
            graphics.fill(x - 3, y + 21, x + 3, y + 28, 0xFFC89A10);
            graphics.fill(x - 10, y + 28, x + 10, y + 33, 0xFF8A6A10);
            graphics.fill(x - 7, y + 2, x - 4, y + 14, 0xFFFFF4B0);
        }

        private void coins(GuiGraphicsExtractor graphics, long time) {
            for (int i = 0; i < 24; i++) {
                int x = Math.floorMod(i * 173 + 29, width);
                int y = Math.floorMod((int) (time / (5 + i % 4)) + i * 61, height - 30);
                int half = 1 + (int) Math.abs(Math.sin(time / 130.0 + i) * 3); // spinning
                graphics.fill(x - half, y, x + half, y + 7, 0xFFF5C21B);
                graphics.fill(x - 1, y + 2, x, y + 5, 0xFFFFF4B0);
            }
        }

        private void spotlights(GuiGraphicsExtractor graphics, long time, int mid, int floor) {
            for (int side = -1; side <= 1; side += 2) {
                int from = mid + side * (width / 2 - 10);
                int to = mid + (int) (Math.sin(time / 520.0 + side) * 70);
                for (int y = 22; y < floor; y += 4) {
                    double part = (y - 22) / (double) (floor - 22);
                    int x = from + (int) ((to - from) * part), half = 3 + (int) (part * 26);
                    graphics.fill(x - half, y, x + half, y + 4, 0x16FFFFE0);
                }
            }
        }

        /** The podium: third, then second, then the champion. */
        private void statue(GuiGraphicsExtractor graphics, int team, int x, int feet, float scale, int armLeft, int armRight) {
            graphics.pose().pushMatrix();
            graphics.pose().translate(x, feet);
            graphics.pose().scale(scale, scale);
            sprite(graphics, team, 0, 0, 0, 0, armLeft, armRight);
            graphics.pose().popMatrix();
        }

        /** Stage floor, red carpet and a silhouette crowd that cheers. */
        private void stage(GuiGraphicsExtractor graphics, long time, int mid, int floor, boolean cheer) {
            for (int i = -1; i <= width / 14; i++) { // the crowd behind the stage
                int x = i * 14 + Math.floorMod(i * 37, 7);
                int jump = cheer ? (int) (Math.abs(Math.sin(time / 170.0 + i * 1.7)) * 5) : 0;
                int y = floor - 16 - Math.floorMod(i * 53, 9) - jump;
                graphics.fill(x, y, x + 9, y + 9, 0xFF17102E);
                graphics.fill(x - 2, y + 9, x + 11, floor, 0xFF17102E);
                if (cheer && i % 3 == 0) {
                    graphics.fill(x - 3, y + 1, x - 1, y + 11, 0xFF17102E);
                    graphics.fill(x + 10, y + 1, x + 12, y + 11, 0xFF17102E);
                }
            }
            graphics.fillGradient(0, floor, width, height - 30, 0xFF3A2466, 0xFF0C0818);
            graphics.fill(0, floor, width, floor + 2, 0xFFFFD700);
            for (int row = floor + 2; row < height - 30; row++) { // red carpet coming towards you
                int half = 128 + (row - floor) * 2;
                graphics.fill(mid - half, row, mid + half, row + 1, 0xFF8E1230);
                graphics.fill(mid - half, row, mid - half + 3, row + 1, 0xFFE8B422);
                graphics.fill(mid + half - 3, row, mid + half, row + 1, 0xFFE8B422);
            }
            for (int x = 6; x < width; x += 16) { // stage lamps
                boolean on = (time / 260 + x / 16) % 3 != 0;
                graphics.fill(x, floor + 3, x + 4, floor + 5, on ? 0xFFFFF2B0 : 0xFF6A5A30);
            }
        }

        private void curtains(GuiGraphicsExtractor graphics, long time) {
            double open = Math.min(1, time / 900.0); // they open when the ceremony starts
            int edge = Math.max(18, width / 13);
            int wide = edge + (int) ((width / 2 - edge) * (1 - open * open * (3 - 2 * open)));
            for (int side = 0; side < 2; side++) {
                for (int x = 0; x < wide; x += 2) {
                    int shade = (int) (Math.sin(x / 4.5) * 34);
                    int color = 0xFF000000 | (128 + shade) << 16 | (14 + shade / 4) << 8 | (38 + shade / 3);
                    int left = side == 0 ? x : width - x - 2;
                    graphics.fill(left, 0, left + 2, height - 30, color);
                }
                int hem = side == 0 ? wide : width - wide - 2;
                graphics.fill(hem, 0, hem + 2, height - 30, 0xFFE8B422);
            }
            for (int x = 0; x < width; x += 24) { // the valance along the top
                graphics.fill(x, 0, x + 24, 5, 0xFF8E1230);
                graphics.fill(x + 3, 5, x + 21, 8, 0xFF8E1230);
                graphics.fill(x + 7, 8, x + 17, 10, 0xFFE8B422);
            }
        }

        /** A shiny podium step with a lit front and darker sides. */
        private void step(GuiGraphicsExtractor graphics, long time, int x, int top, int floor, int color) {
            if (floor - top < 3) return;
            int dark = 0xFF000000 | ((color >> 1) & 0x7F7F7F);
            int darker = 0xFF000000 | ((color >> 2) & 0x3F3F3F);
            graphics.fill(x - 40, top, x + 40, floor, darker);
            graphics.fillGradient(x - 36, top + 3, x + 36, floor, dark, darker);
            graphics.fill(x - 40, top, x + 40, top + 4, color);
            graphics.fill(x - 40, top, x + 40, top + 1, 0xFFFFFFFF);
            int shine = x - 36 + (int) (time / 14 % 130);
            if (shine < x + 30) graphics.fill(shine, top + 4, shine + 6, floor, 0x30FFFFFF);
        }

        private void ceremony(GuiGraphicsExtractor graphics, long time) {
            int mid = width / 2;
            int floor = height - 76;
            boolean champion = time >= 3200;
            if (lastTick > time + 1000) lastTick = 0;
            banner(graphics, champion ? TITLES[game] + "!" : "AND THE WINNER IS...");
            if (champion) {
                rays(graphics, time, mid, floor - 80, 0x22FFD700);
                oval(graphics, mid, floor - 80, 74, 62, 0x20FFE066);
                coins(graphics, time - 3200);
            }
            stage(graphics, time, mid, floor, champion);
            spotlights(graphics, time, mid, floor);

            long[] shows = {3200, 1600, 300};
            int[] offset = {0, -84, 84};
            int[] tall = {48, 36, 26};
            int[] medals = {0xFFFFD700, 0xFFD8D8E0, 0xFFCD7F32};
            for (int i = 0; i < Math.min(3, ranking.size()); i++) {
                int x = mid + offset[i];
                double up = Math.max(0, Math.min(1, (time - shows[i]) / 500.0));
                int top = floor - (int) (tall[i] * up);
                step(graphics, time, x, top, floor, medals[i]);
                if (up > 0.6) huge(graphics, String.valueOf(i + 1), x, top + 15, 2.2f, 0xFFFFFFFF);
                if (time >= shows[i]) {
                    int hop = i == 0 ? (int) (Math.abs(Math.sin(time / 200.0)) * 6) : 0;
                    if (i == 0) {
                        champion(graphics, time - 3200, x, top, hop);
                    } else {
                        int dance = champion ? (int) (Math.abs(Math.sin(time / 160.0 + i)) * 5) : 0;
                        boolean cheer = champion && time / 300 % 2 == i % 2;
                        statue(graphics, TEAM[i], x, top - dance, 2f, cheer ? -6 : 0, champion ? -6 : 0);
                        big(graphics, podium.computeIfAbsent(ranking.get(i), RaceScreen::head), x - 13, top - 44 - dance, 1.6f);
                        int wide = font.width(ranking.get(i)) / 2 + 4;
                        graphics.fill(x - wide, top - 56 - dance, x + wide, top - 45 - dance, 0xD0100820);
                        graphics.fill(x - wide, top - 46 - dance, x + wide, top - 45 - dance, medals[i]);
                        graphics.centeredText(font, ranking.get(i), x, top - 54 - dance, i < winners ? medals[i] : 0xFFFFFFFF);
                    }
                } else {
                    huge(graphics, "?", x, floor - 20, 3f, 0xFF888888);
                }
            }
            // Places four to ten
            for (int i = 3; i < Math.min(10, ranking.size()); i++) {
                int column = (i - 3) % 4, row = (i - 3) / 4;
                int x = mid - 156 + column * 78;
                int y = floor + 4 + row * 11;
                String line = (i + 1) + ". " + ranking.get(i);
                graphics.fill(x, y, x + 76, y + 10, i < winners ? 0xDD3A2E05 : 0xB0101018);
                graphics.text(font, font.plainSubstrByWidth(line, 74), x + 2, y + 1, i < winners ? 0xFFFFD700 : 0xFFBBBBBB);
            }

            curtains(graphics, time);
            banner(graphics, champion ? TITLES[game] + "!" : "AND THE WINNER IS...");

            // Drum roll, getting faster, before the champion
            if (step == 1 && time >= 300) { step = 2; AuktionMod.Sfx.chord(0); }
            if (step == 2 && time >= 1600) { step = 3; AuktionMod.Sfx.chord(4); }
            if (time > 1900 && !champion) {
                int tick = (int) Math.pow((time - 1900) / 130.0, 1.5);
                if (tick > beeps - 4) {
                    beeps = tick + 4;
                    sound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.4f, 0.5f + tick * 0.05f);
                }
            }
            if (champion) {
                confetti(graphics, time, 130);
                trophy(graphics, mid - 148, floor, time);
                trophy(graphics, mid + 148, floor, time);
                int flash = 220 - (int) ((time - 3200) / 2);
                if (flash > 0) graphics.fill(0, 0, width, height - 30, (flash << 24) | 0xFFFFFF);
                if (step == 3) {
                    step = 4;
                    sound(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
                    AuktionMod.Sfx.fanfare(150);
                    AuktionMod.Sfx.sparkle(900, 16);
                    sound(SoundEvents.TOTEM_USE, 0.8f, 1f);
                    announce();
                }
            }
        }

        private void announce() {
            if (announced) return;
            announced = true;
            for (int i = 0; i < winners; i++) AuktionMod.tell((i + 1) + ". " + ranking.get(i) + " won!");
        }

        @Override
        public void onClose() {
            announce(); // closing early must not lose the winners
            super.onClose();
        }
    }

    /** Pick the giveaway game from a wall of little moving pictures. */
    static class GamePicker extends Screen {
        private static final String[] ABOUT = {"Race downhill on a winding ice track.",
                "Anvils rain on the arena. Dodge or go flat.", "Parkour upwards while the lava rises.",
                "You are the king with a sword. Nobody is safe.", "The TNT floor vanishes under their feet.",
                "Hide in the dark. It hears everything.", "Run to the called colour or fall.",
                "A flying saucer beams players away.", "Rafts on a hungry sea.", "Shove each other out of a shrinking ring.",
                "The wheel spins and picks who goes out.", "Fly through golden rings to the finish."};
        private static final int[][] SKY = {{0xFF0E1A40, 0xFF8FD0FF}, {0xFF101830, 0xFF8A7A50}, {0xFF200A04, 0xFFC0400A},
                {0xFF2A0408, 0xFF8A1820}, {0xFF4E9BE8, 0xFFFF8A4A}, {0xFF02080C, 0xFF0E3A44}, {0xFF1A0838, 0xFF5A1880},
                {0xFF050818, 0xFF1F4A24}, {0xFFFF9A50, 0xFF0A3A68}, {0xFF5AB0FF, 0xFFD8F0FF}, {0xFF3A0A50, 0xFF10061E},
                {0xFF2A5AD0, 0xFFFFC080}};

        private final Screen parent;
        private final Giveaway giveaway;
        private final long opened = System.currentTimeMillis();
        private int columns, cardW, cardH, left, top;

        GamePicker(Screen parent, Giveaway giveaway) {
            super(Component.literal("Choose your game"));
            this.parent = parent;
            this.giveaway = giveaway;
        }

        @Override
        protected void init() {
            int count = Giveaway.GAMES.length;
            columns = width >= 300 ? 4 : 3;
            int rows = (count + columns - 1) / columns;
            cardW = Math.min(116, (width - 12) / columns - 4);
            cardH = Math.max(30, Math.min(64, (height - 24 - 42) / rows - 4));
            left = (width - columns * (cardW + 4) + 4) / 2;
            top = 22 + Math.max(0, (height - 24 - 42 - rows * (cardH + 4)) / 2);
            for (int i = 0; i < count; i++) { // the cards are painted on top of these buttons
                int game = i;
                addRenderableWidget(Button.builder(Component.literal(Giveaway.GAMES[i]), b -> choose(String.valueOf(game)))
                        .bounds(cardX(i), cardY(i), cardW, cardH).build());
            }
            addRenderableWidget(Button.builder(Component.literal("Surprise me (random)"), b -> choose("random"))
                    .bounds(width / 2 - 152, height - 24, 150, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose())
                    .bounds(width / 2 + 2, height - 24, 150, 20).build());
        }

        private void choose(String game) {
            giveaway.set("game", game);
            onClose();
        }

        @Override
        public void onClose() {
            minecraft.gui.setScreen(parent);
        }

        private int cardX(int i) {
            return left + i % columns * (cardW + 4);
        }

        private int cardY(int i) {
            return top + i / columns * (cardH + 4);
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            long time = System.currentTimeMillis() - opened;
            graphics.fill(0, 0, width, height - 28, 0xF00A0818);
            graphics.centeredText(font, "\u2605  CHOOSE YOUR GAME  \u2605", width / 2, 8, 0xFFFFD700);
            int hovered = -1;
            for (int i = 0; i < Giveaway.GAMES.length; i++) {
                int x = cardX(i), y = cardY(i);
                boolean over = mouseX >= x && mouseX < x + cardW && mouseY >= y && mouseY < y + cardH;
                boolean chosen = !giveaway.randomGame() && giveaway.game() == i;
                if (over) hovered = i;
                // cards slide in one after another
                int drop = (int) Math.max(0, 14 - (time - i * 35) / 10);
                if (time < i * 35) continue;
                y += drop - (over ? 2 : 0);
                graphics.fill(x - 1, y - 1, x + cardW + 1, y + cardH + 1,
                        chosen ? 0xFFFFD700 : over ? 0xFFFFFFFF : 0xFF3A3560);
                graphics.fillGradient(x, y, x + cardW, y + cardH, SKY[i][0], SKY[i][1]);
                graphics.enableScissor(x, y, x + cardW, y + cardH - 11);
                art(graphics, i, x, y, cardW, cardH - 11, over ? time * 2 : time);
                graphics.disableScissor();
                graphics.fill(x, y + cardH - 11, x + cardW, y + cardH, chosen ? 0xF05A4400 : 0xE0100C20);
                graphics.centeredText(font, Giveaway.GAMES[i], x + cardW / 2, y + cardH - 9, chosen ? 0xFFFFE066 : 0xFFFFFFFF);
                if (chosen) graphics.text(font, "\u2714", x + 3, y + 3, 0xFF55FF55);
            }
            int show = hovered >= 0 ? hovered : giveaway.randomGame() ? -1 : giveaway.game();
            String about = show < 0 ? "A different game every time." : ABOUT[show];
            graphics.fill(0, height - 39, width, height - 28, 0xFF151030);
            graphics.centeredText(font, about, width / 2, height - 37, 0xFF9FE8FF);
        }

        private static void circle(GuiGraphicsExtractor graphics, int x, int y, int rx, int ry, int color) {
            for (int row = -ry; row < ry; row++) {
                double part = (row + 0.5) / ry;
                int half = (int) (rx * Math.sqrt(Math.max(0, 1 - part * part)));
                graphics.fill(x - half, y + row, x + half, y + row + 1, color);
            }
        }

        private static void person(GuiGraphicsExtractor graphics, int x, int feet, int color) {
            graphics.fill(x - 2, feet - 4, x, feet, 0xFF35407A);
            graphics.fill(x + 1, feet - 4, x + 3, feet, 0xFF35407A);
            graphics.fill(x - 3, feet - 9, x + 4, feet - 4, color);
            graphics.fill(x - 2, feet - 14, x + 3, feet - 9, 0xFFD9A27A);
            graphics.fill(x - 2, feet - 14, x + 3, feet - 12, 0xFF4A2E18);
        }

        /** A tiny moving picture of each game. */
        private void art(GuiGraphicsExtractor graphics, int game, int x, int y, int w, int h, long time) {
            int cx = x + w / 2, floor = y + h - 4;
            int bob = (int) Math.round(Math.sin(time / 220.0) * 2);
            double loop = time % 1600 / 1600.0;
            if (game == 0) {
                graphics.fill(x, y, x + w, y + h, 0xFFEAF4FF);
                for (int row = y; row < y + h; row += 2) {
                    int c = cx + (int) (Math.sin((row - y + time / 30.0) / 11) * 14);
                    graphics.fill(c - 17, row, c + 17, row + 2, 0xFFE5484D);
                    graphics.fill(c - 15, row, c + 15, row + 2, 0xFF93C2F6);
                }
                int by = y + 4 + (int) (loop * (h - 10));
                int bx = cx + (int) (Math.sin((by - y + time / 30.0) / 11) * 14);
                graphics.fill(bx - 4, by - 7, bx + 5, by + 4, 0xFFC89058);
                graphics.fill(bx - 2, by + 4, bx + 3, by + 7, 0xFFC89058);
                graphics.fill(bx - 3, by - 4, bx + 4, by + 1, 0xFFE5484D);
                graphics.fill(bx - 2, by - 6, bx + 3, by - 2, 0xFFD9A27A);
            } else if (game == 1) {
                graphics.fill(x, floor - 3, x + w, y + h, 0xFFD8C080);
                person(graphics, cx, floor - 2, 0xFF3B82F6);
                int ay = y - 10 + (int) (loop * (h - 12));
                graphics.fill(cx - 9, ay, cx + 9, ay + 4, 0xFF6A6A74);
                graphics.fill(cx - 4, ay + 4, cx + 4, ay + 7, 0xFF45454E);
                graphics.fill(cx - 7, ay + 7, cx + 7, ay + 10, 0xFF6A6A74);
            } else if (game == 2) {
                int lava = floor - 4 - (int) (loop * 8);
                graphics.fill(cx - 24, floor - 14, cx - 6, floor - 11, 0xFF8A8A96);
                graphics.fill(cx + 6, floor - 22, cx + 24, floor - 19, 0xFF8A8A96);
                person(graphics, cx - 15 + (int) (loop * 30), floor - 14 - (int) (loop * 8 + Math.sin(loop * Math.PI) * 12), 0xFF35C46A);
                graphics.fill(x, lava, x + w, y + h, 0xFFFF7A10);
                graphics.fill(x, lava, x + w, lava + 2, 0xFFFFE060);
            } else if (game == 3) {
                graphics.fill(x, floor - 2, x + w, y + h, 0xFF4A1418);
                person(graphics, cx - 14, floor, 0xFFF5C21B);
                graphics.fill(cx - 17, floor - 20, cx - 8, floor - 17, 0xFFFFD700);
                graphics.pose().pushMatrix();
                graphics.pose().translate(cx - 6, floor - 8);
                graphics.pose().rotate((float) (-0.6 + Math.min(1, loop * 2.5) * 2.4));
                graphics.fill(-2, -20, 2, 0, 0xFF33EBCB);
                graphics.fill(-5, -2, 5, 1, 0xFF1B6E62);
                graphics.pose().popMatrix();
                person(graphics, cx + 18 + (int) (Math.max(0, loop - 0.4) * 30), floor, 0xFF3B82F6);
            } else if (game == 4) {
                for (int k = 0; k < 7; k++) {
                    if (k == (int) (loop * 7)) continue;
                    int bx = cx - 35 + k * 10;
                    graphics.fill(bx, floor - 8, bx + 9, floor, 0xFFD8342C);
                    graphics.fill(bx, floor - 5, bx + 9, floor - 2, 0xFFF2F2F2);
                }
                person(graphics, cx - 30 + (int) (loop * 70), floor - 8 - (int) (Math.abs(Math.sin(loop * 22)) * 5), 0xFF35C46A);
            } else if (game == 5) {
                graphics.fill(cx - 11, floor - 24, cx + 11, floor, 0xFF155262);
                graphics.fill(cx - 8, floor - 34, cx + 8, floor - 24, 0xFF1F7686);
                for (int side = -1; side <= 1; side += 2) graphics.fill(cx + side * 12 - 3, floor - 37, cx + side * 12 + 3, floor - 30, 0xFF4CF4FA);
                circle(graphics, cx, floor - 14, 4, 5, 0xFF4CF4FA);
                circle(graphics, cx, floor - 14, 8 + (int) (loop * 24), 6 + (int) (loop * 16), ((int) (90 * (1 - loop)) << 24) | 0x4CF4FA);
            } else if (game == 6) {
                int[] colors = {0xFFE5383B, 0xFF2F6BFF, 0xFF2FBF4F, 0xFFF5C518, 0xFFA03CE0};
                for (int k = 0; k < 12; k++) {
                    int bx = x + k * w / 12;
                    graphics.fill(bx, floor - 7, bx + w / 12 - 1, y + h, colors[(int) ((k + time / 500) % 5)]);
                }
                person(graphics, cx - 16, floor - 8 - Math.abs(bob) * 2, 0xFFFF6FB5);
                person(graphics, cx + 16, floor - 8 - (2 - Math.abs(bob)) * 2, 0xFF22D3EE);
                circle(graphics, cx, y + 9, 6, 6, 0xFFC8D0E4);
            } else if (game == 7) {
                graphics.fill(x, floor - 3, x + w, y + h, 0xFF1F4A24);
                for (int row = y + 14; row < floor; row += 3) {
                    int half = 3 + (row - y - 14) / 2;
                    graphics.fill(cx - half, row, cx + half, row + 3, 0x5060FF80);
                }
                person(graphics, cx, floor - (int) (loop * 22), 0xFFF5C21B);
                circle(graphics, cx, y + 11, 20, 5, 0xFFA8B4C8);
                circle(graphics, cx, y + 7, 7, 5, 0xFFA8F0FF);
            } else if (game == 8) {
                graphics.fill(x, floor - 5, x + w, y + h, 0xFF1E7CA8);
                graphics.fill(cx - 24, floor - 7, cx - 2, floor - 3, 0xFF8A5A2E);
                person(graphics, cx - 13, floor - 7 + bob / 2, 0xFFE5484D);
                int fx = x + w - (int) (loop * w * 0.6);
                for (int k = 0; k < 10; k++) graphics.fill(fx - k / 2, floor - 15 + k, fx + 2 + k / 2, floor - 14 + k, 0xFF5C6C82);
            } else if (game == 9) {
                circle(graphics, cx, floor - 2, 32, 7, 0xFFD8342C);
                circle(graphics, cx, floor - 3, 25, 5, 0xFFF0E0B0);
                person(graphics, cx - 8 + (int) (Math.min(0.5, loop) * 20), floor - 2, 0xFF30303A);
                person(graphics, cx + 8 + (int) (Math.max(0, loop - 0.45) * 70), floor - 2 - (int) (Math.max(0, loop - 0.45) * 26), 0xFF3B82F6);
            } else if (game == 10) {
                int cy = y + h / 2 + 1, r = h / 2 - 2;
                circle(graphics, cx, cy, r + 2, r + 2, 0xFFF5C21B);
                int[] colors = {0xFFE5484D, 0xFF3B82F6, 0xFF35C46A, 0xFFF5C21B, 0xFFB15CFF, 0xFFFF8A3D};
                for (int k = 0; k < 60; k++) {
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(cx, cy);
                    graphics.pose().rotate((float) (k * Math.PI / 30 + time / 500.0));
                    graphics.fill(0, -1, r, 1, colors[k / 10]);
                    graphics.pose().popMatrix();
                }
                circle(graphics, cx, cy, 3, 3, 0xFFFFFFFF);
                graphics.fill(cx - 3, cy - r - 3, cx + 3, cy - r + 3, 0xFFFF2A40);
            } else {
                int px = x - 16 + (int) (loop * (w + 30)), py = y + h / 2 + bob * 2;
                for (int k = 0; k < 28; k++) {
                    double angle = k * Math.PI / 14;
                    graphics.fill(cx + (int) (Math.cos(angle) * 5), py - bob * 2 + (int) (Math.sin(angle) * (h / 2 - 3)),
                            cx + (int) (Math.cos(angle) * 5) + 2, py - bob * 2 + (int) (Math.sin(angle) * (h / 2 - 3)) + 2, 0xFFF5C21B);
                }
                for (int k = 0; k < 10; k++) {
                    graphics.fill(px - k, py - 2 - k / 2, px + 5 - k, py - k / 2, 0xFF8C86B8);
                    graphics.fill(px - k, py + 2 + k / 2, px + 5 - k, py + 4 + k / 2, 0xFF6E6896);
                }
                graphics.fill(px - 6, py - 2, px + 7, py + 3, 0xFFE5484D);
                graphics.fill(px + 7, py - 3, px + 12, py + 2, 0xFFD9A27A);
            }
        }
    }
}
