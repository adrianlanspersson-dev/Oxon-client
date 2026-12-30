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
                }))));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (menuKey.consumeClick()) openMenu = true;
            if (openMenu) {
                openMenu = false;
                client.gui.setScreen(new Menu());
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
            effects.draw(graphics);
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
            play(0, SoundEvents.ANVIL_LAND, 0.25f, 0.6f);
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
            add("Close", x, bottom - 26, 300, this::onClose);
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
                add("Move", x + 249, top + 170, 51, () -> minecraft.gui.setScreen(new MoveScreen(hud, todayText())));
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
                add("Game: " + Giveaway.GAMES[giveaway.game()], x + 50, bottom - 74, 200, () -> {
                    giveaway.set("game", String.valueOf((giveaway.game() + 1) % Giveaway.GAMES.length));
                    rebuildWidgets();
                });
                add("Winners: " + giveaway.winners(), x, bottom - 50, 98, () -> {
                    giveaway.set("winners", String.valueOf(giveaway.winners() % 10 + 1));
                    rebuildWidgets();
                });
                add(giveaway.open ? "Stop entries" : "Start giveaway", x + 101, bottom - 50, 98, () -> {
                    if (giveaway.open) giveaway.stop(); else giveaway.start();
                    rebuildWidgets();
                });
                add("Start the show!", x + 202, bottom - 50, 98, () -> {
                    if (giveaway.entries.isEmpty()) return;
                    int winners = giveaway.winners();
                    minecraft.gui.setScreen(new RaceScreen(giveaway.race(), winners, giveaway.game()));
                });
            } else if (tab == 2) {
                add("<", x, bottom - 50, 40, () -> historyPage--);
                add(">", x + 260, bottom - 50, 40, () -> historyPage++);
                add("Reset history", x + 76, bottom - 50, 148, () -> { players.clear(); save(); });
            } else if (running) {
                add("Move popup", x + 76, top + 132, 148, () -> minecraft.gui.setScreen(new MoveScreen(hud, todayText())));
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
                add("Move popup", x + 100, top + 56 + rows * 22, 100, () -> minecraft.gui.setScreen(new MoveScreen(hud, todayText())));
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
                graphics.text(font, "v21", left + 100 - font.width("v18"), top + 20, 0xFF6A6A88);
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
            String state = giveaway.open ? "LIVE - ENTRIES OPEN" : "ENTRIES CLOSED";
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
            graphics.centeredText(font, font.plainSubstrByWidth(join, 210), cx + 30, top + 134, 0xFF55FFFF);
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
            if (!sidebar) graphics.text(font, "v21", cx - 144, bottom - 20, 0xFF8A8AA6);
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
            effects.draw(graphics);
        }
    }

    /** Draws the boxes on screen and remembers where the player put them. */
    static class Hud {
        static final int MONEY = 0, AUCTION = 1, SONG = 2;
        static final int HEIGHT = 32;
        // Position as a share of the free space, so it works with any window size
        private static final double[][] DEFAULTS = {{1, 0.02}, {1, 0.13}, {0, 0.02}};

        final double[][] positions = new double[3][2];
        private final Path file;

        Hud(Path file) {
            this.file = file;
            Properties saved = new Properties();
            try (Reader in = Files.newBufferedReader(file)) {
                saved.load(in);
            } catch (IOException e) {
                // Nothing saved yet
            }
            for (int i = 0; i < 3; i++) {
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
            for (int i = 0; i < 3; i++) positions[i] = DEFAULTS[i].clone();
            save();
        }

        void save() {
            Properties saved = new Properties();
            for (int i = 0; i < 3; i++) {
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
        private String text = "";
        private int level;
        private double boost; // 0 at the tier's minimum, 1 when it reaches the next tier
        private double amount, wild = 1; // wild grows with the size of the money, not just the tier
        private final java.util.List<Integer> shows = new java.util.ArrayList<>();
        private int lastShow = -1;
        private long seed;

        private static final String[] SHOWS = {"GOLD TSUNAMI", "FIREWORK FINALE", "DIAMOND EXPLOSION",
                "METEOR JACKPOT", "MONEY TORNADO", "DISCO PARTY"};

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
            long percent = Math.round(Math.max(0, amount / floor - 1) * 100);
            text = message + " (+" + percent + "% over min)";
            this.amount = amount;
            // 1 for the smallest big payment, up to 4 for one that is 1000 times bigger
            wild = 1 + Math.max(0, Math.min(3, Math.log10(Math.max(1, amount / Math.max(1, minimum(0) > 0 ? minimum(0) : AMOUNTS[0])))));
            startedAt = now;
            seed = (long) (Math.random() * 100000);
            endsAt = now + (seconds() + tier * 3) * 1000L + (long) (boost * 3000);
            choose(tier + 1);
            var player = Minecraft.getInstance().player;
            if (!is("sound") || player == null) return;
            AuktionMod.Sfx.fanfare(0);
            AuktionMod.Sfx.sparkle(600, (int) (10 * wild));
            AuktionMod.Sfx.play(0, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
            if (tier >= 1) {
                AuktionMod.Sfx.play(300, SoundEvents.TOTEM_USE, 0.8f, 1f);
                AuktionMod.Sfx.play(900, SoundEvents.BEACON_ACTIVATE, 1f, 1.2f);
            }
            if (tier >= 2) {
                AuktionMod.Sfx.play(200, SoundEvents.LIGHTNING_BOLT_THUNDER, 0.4f, 1f);
                AuktionMod.Sfx.play(1200, SoundEvents.ENDER_DRAGON_DEATH, 0.5f, 1.2f);
                AuktionMod.Sfx.fanfare(1800);
            }
            // Each kind of show brings its own noise
            for (int show : shows) {
                for (int i = 0; i < 6; i++) {
                    int when = 500 + i * 550 + show * 40;
                    if (show == 1) AuktionMod.Sfx.play(when, SoundEvents.FIREWORK_ROCKET_BLAST, 0.8f, 0.8f + i * 0.08f);
                    if (show == 2) AuktionMod.Sfx.play(when, SoundEvents.AMETHYST_BLOCK_CHIME, 1f, 0.8f + i * 0.2f);
                    if (show == 3) AuktionMod.Sfx.play(when, SoundEvents.FIRECHARGE_USE, 0.6f, 0.7f + i * 0.08f);
                    if (show == 4) AuktionMod.Sfx.play(when, SoundEvents.FIREWORK_ROCKET_LAUNCH, 0.8f, 0.6f + i * 0.2f);
                    if (show == 5) AuktionMod.Sfx.play(when, SoundEvents.FIREWORK_ROCKET_TWINKLE, 0.7f, 1f);
                }
            }
        }

        /** Picks which shows to run: one for BIG, two for MEGA, three for LEGENDARY. */
        private void choose(int count) {
            String[] needs = {"gold", "fireworks", "gold", "fireworks", "gold", "confetti"};
            java.util.List<Integer> possible = new java.util.ArrayList<>();
            for (int i = 0; i < SHOWS.length; i++) if (is(needs[i])) possible.add(i);
            java.util.Collections.shuffle(possible);
            // Never start with the same one twice in a row
            if (possible.size() > 1 && possible.get(0) == lastShow) java.util.Collections.swap(possible, 0, 1);
            shows.clear();
            shows.addAll(possible.subList(0, Math.min(count, possible.size())));
            if (!shows.isEmpty()) lastShow = shows.get(0);
        }

        private static void item(GuiGraphicsExtractor graphics, ItemStack stack, double x, double y, float scale) {
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) x, (float) y);
            graphics.pose().scale(scale, scale);
            graphics.item(stack, -8, -8);
            graphics.pose().popMatrix();
        }

        private static void ring(GuiGraphicsExtractor graphics, double cx, double cy, double radius, int color) {
            for (int k = 0; k < 72; k++) {
                int px = (int) (cx + Math.cos(k * Math.PI / 36) * radius);
                int py = (int) (cy + Math.sin(k * Math.PI / 36) * radius);
                graphics.fill(px - 1, py - 1, px + 2, py + 2, color);
            }
        }

        private void tsunami(GuiGraphicsExtractor graphics, long time, int w, int h) {
            double rise = Math.min(1, time / 1500.0);
            int tall = (int) (h * (0.1 + 0.05 * wild) * rise);
            for (int x = 0; x < w; x += 4) {
                int wave = (int) (Math.sin(x / 22.0 + time / 180.0) * 8 + Math.sin(x / 9.0 - time / 130.0) * 3);
                graphics.fill(x, h - tall + wave, x + 4, h, 0xB0F5B80B);
                graphics.fill(x, h - tall + wave, x + 4, h - tall + wave + 3, 0xFFFFF0A0);
            }
            ItemStack gold = new ItemStack(Items.GOLD_INGOT), block = new ItemStack(Items.GOLD_BLOCK);
            for (int i = 0; i < (int) (18 * wild); i++) {
                double x = Math.floorMod(i * 97 + seed + time / 9, w);
                double y = h - tall - 6 + Math.sin(time / 200.0 + i) * 14;
                item(graphics, i % 4 == 0 ? block : gold, x, y, 1.2f + i % 3 * 0.3f);
            }
        }

        private void finale(GuiGraphicsExtractor graphics, long time, int w, int h) {
            for (int burst = 0; burst < (int) (6 * wild); burst++) {
                long age = (time + burst * 397L) % 1300;
                long round = (time + burst * 397L) / 1300;
                int cx = (int) Math.floorMod(seed + round * 131 + burst * 89, (long) w);
                int cy = (int) Math.floorMod(round * 71 + burst * 53, (long) h * 2 / 3) + 20;
                double radius = (50 + burst % 4 * 22) * Math.sin(age / 1300.0 * Math.PI / 2);
                int color = COLORS[(int) ((round + burst) % COLORS.length)];
                int size = age < 800 ? 3 : 1;
                for (int k = 0; k < 28; k++) {
                    for (int tail = 0; tail < 3; tail++) {
                        double r = radius * (1 - tail * 0.13);
                        int px = cx + (int) (Math.cos(k * Math.PI / 14) * r);
                        int py = cy + (int) (Math.sin(k * Math.PI / 14) * r + age * age / 60000.0);
                        graphics.fill(px, py, px + size, py + size, tail == 0 ? 0xFFFFFFFF : color);
                    }
                }
            }
        }

        private void explosion(GuiGraphicsExtractor graphics, long time, int w, int h) {
            ItemStack[] gems = {new ItemStack(Items.DIAMOND), new ItemStack(Items.EMERALD),
                    new ItemStack(Items.DIAMOND_BLOCK), new ItemStack(Items.NETHERITE_INGOT)};
            for (int wave = 0; wave < 3; wave++) {
                long age = (time + wave * 600L) % 1800;
                ring(graphics, w / 2.0, h / 3.0, age / 4.0, ((int) (220 * (1 - age / 1800.0)) << 24) | 0x55FFFF);
                for (int i = 0; i < (int) (14 * wild); i++) {
                    double angle = i * 2.39996 + wave + seed;
                    double speed = 0.12 + (i % 5) * 0.035;
                    double x = w / 2.0 + Math.cos(angle) * speed * age;
                    double y = h / 3.0 + Math.sin(angle) * speed * age + age * age / 16000.0;
                    if (x > -10 && x < w + 10 && y < h + 10) item(graphics, gems[i % 4], x, y, 1f + i % 4 * 0.35f);
                }
            }
        }

        private void meteors(GuiGraphicsExtractor graphics, long time, int w, int h) {
            ItemStack[] loot = {new ItemStack(Items.GOLD_BLOCK), new ItemStack(Items.NETHER_STAR),
                    new ItemStack(Items.EMERALD_BLOCK)};
            for (int i = 0; i < (int) (7 * wild); i++) {
                long age = (time + i * 293L) % 1100;
                long round = (time + i * 293L) / 1100;
                int land = (int) Math.floorMod(seed + round * 211 + i * 157, (long) w);
                if (age < 800) {
                    double part = age / 800.0;
                    double x = land - (1 - part) * 120, y = -20 + part * (h - 20);
                    for (int k = 8; k >= 1; k--) {
                        int size = 10 - k;
                        int px = (int) (x - k * 5), py = (int) (y - k * 8);
                        graphics.fill(px - size, py - size, px + size, py + size, k < 4 ? 0xD0FFB020 : 0x80FF3A0A);
                    }
                    item(graphics, loot[i % 3], x, y, 2f);
                } else { // impact
                    double hit = (age - 800) / 300.0;
                    ring(graphics, land, h - 30, 8 + hit * 40, ((int) (255 * (1 - hit)) << 24) | 0xFFAA20);
                    for (int k = 0; k < 10; k++) {
                        int px = land + (int) (Math.cos(Math.PI * k / 9) * hit * 50);
                        int py = h - 30 - (int) (Math.sin(Math.PI * k / 9) * hit * 40);
                        graphics.fill(px, py, px + 4, py + 4, 0xFFFFD040);
                    }
                }
            }
        }

        private void tornado(GuiGraphicsExtractor graphics, long time, int w, int h) {
            ItemStack[] money = {new ItemStack(Items.EMERALD), new ItemStack(Items.GOLD_INGOT), new ItemStack(Items.PAPER)};
            int count = (int) (40 * wild);
            for (int side = 0; side < 2; side++) {
                double middle = (side == 0 ? w * 0.18 : w * 0.82) + Math.sin(time / 500.0 + side * 3) * w * 0.07;
                for (int i = 0; i < count / 2; i++) {
                    double part = i / (count / 2.0);
                    double angle = time / 140.0 + i * 0.9;
                    double x = middle + Math.cos(angle) * (10 + part * 60);
                    double y = h - 20 - part * (h - 40) + Math.sin(angle) * 8;
                    item(graphics, money[i % 3], x, y, 0.8f + (float) part * 0.9f);
                }
            }
        }

        private void disco(GuiGraphicsExtractor graphics, long time, int w, int h) {
            for (int i = 0; i < (int) (4 + wild * 2); i++) {
                graphics.pose().pushMatrix();
                graphics.pose().translate(i % 2 == 0 ? 0 : w, i % 4 < 2 ? 0 : h);
                graphics.pose().rotate((float) Math.atan2((i % 4 < 2 ? 1 : -1) * (0.5 + 0.4 * Math.sin(time / 420.0 + i)),
                        i % 2 == 0 ? 1 : -1));
                graphics.fill(0, -3, w + h, 3, 0x50000000 | (COLORS[i % COLORS.length] & 0xFFFFFF));
                graphics.fill(0, -1, w + h, 1, 0xA0FFFFFF);
                graphics.pose().popMatrix();
            }
            // Dance floor and balloons
            for (int x = 0; x < w; x += 20) {
                int color = COLORS[Math.floorMod(x / 20 + (int) (time / 400), COLORS.length)] & 0xFFFFFF;
                graphics.fill(x, h - 12, x + 19, h, 0x90000000 | color);
            }
            for (int i = 0; i < (int) (8 * wild); i++) {
                int x = Math.floorMod((int) (i * 83 + seed + Math.sin(time / 300.0 + i) * 14), w);
                int y = h - Math.floorMod((int) (time / (7 + i % 4)) + i * 59, h + 40);
                int color = COLORS[i % COLORS.length];
                graphics.fill(x - 5, y - 6, x + 5, y + 6, color);
                graphics.fill(x - 7, y - 3, x + 7, y + 3, color);
                graphics.fill(x - 3, y - 4, x - 1, y - 1, 0xC0FFFFFF);
                graphics.fill(x, y + 6, x + 1, y + 18, 0xA0FFFFFF);
            }
        }

        /** Slowly turning beams of light behind the title, for MEGA and LEGENDARY. */
        private void rays(GuiGraphicsExtractor graphics, long time, int w, int h) {
            int count = level * 10 + (int) (boost * 8);
            for (int i = 0; i < count; i++) {
                int color = level == 2 ? COLORS[i % COLORS.length] : 0xFFFFD700;
                graphics.pose().pushMatrix();
                graphics.pose().translate(w / 2f, h / 3f);
                graphics.pose().rotate((float) (i * Math.PI * 2 / count + time / 1500.0));
                graphics.fill(30, -3, w, 3, 0x38000000 | (color & 0xFFFFFF));
                graphics.pose().popMatrix();
            }
        }

        /** Giant items circling the title, and a glowing rainbow border, only for LEGENDARY. */
        private void legendary(GuiGraphicsExtractor graphics, long time, int w, int h) {
            int color = COLORS[(int) (time / 500 % COLORS.length)] & 0xFFFFFF;
            for (int i = 0; i < 6; i++) {
                int alpha = (120 - i * 20) << 24;
                graphics.fill(i * 3, i * 3, w - i * 3, i * 3 + 3, alpha | color);
                graphics.fill(i * 3, h - i * 3 - 3, w - i * 3, h - i * 3, alpha | color);
                graphics.fill(i * 3, i * 3 + 3, i * 3 + 3, h - i * 3 - 3, alpha | color);
                graphics.fill(w - i * 3 - 3, i * 3 + 3, w - i * 3, h - i * 3 - 3, alpha | color);
            }
            ItemStack[] trophies = {new ItemStack(Items.NETHER_STAR), new ItemStack(Items.TOTEM_OF_UNDYING),
                    new ItemStack(Items.DIAMOND_BLOCK), new ItemStack(Items.DRAGON_HEAD)};
            for (int i = 0; i < 8; i++) {
                double angle = time / 700.0 + i * Math.PI / 4;
                graphics.pose().pushMatrix();
                graphics.pose().translate((float) (w / 2 + Math.cos(angle) * w / 3 - 20),
                        (float) (h / 3 + Math.sin(angle) * h / 4 - 20));
                graphics.pose().scale(2.5f, 2.5f);
                graphics.item(trophies[i % 4], 0, 0);
                graphics.pose().popMatrix();
            }
        }

        void draw(GuiGraphicsExtractor graphics) {
            long now = System.currentTimeMillis();
            if (now >= endsAt) return;
            long time = now - startedAt;
            int w = graphics.guiWidth();
            int h = graphics.guiHeight();
            double strength = (power() + 1 + level * 2 + boost * 2) * (0.7 + wild * 0.3);
            var font = Minecraft.getInstance().font;

            // One soft flash that fades out, never a strobe
            if (is("flash") && time < 700) {
                int alpha = (int) Math.min(110, (700 - time) / 700.0 * 20 * strength);
                graphics.fill(0, 0, w, h, (alpha << 24) | 0xFFD700);
            }
            if (level >= 1) rays(graphics, time, w, h);
            for (int show : shows) {
                if (show == 0) tsunami(graphics, time, w, h);
                else if (show == 1) finale(graphics, time, w, h);
                else if (show == 2) explosion(graphics, time, w, h);
                else if (show == 3) meteors(graphics, time, w, h);
                else if (show == 4) tornado(graphics, time, w, h);
                else disco(graphics, time, w, h);
            }
            if (is("confetti")) {
                for (int i = 0; i < Math.min(900, (int) (strength * 45)); i++) {
                    int x = Math.floorMod(i * 137 + (int) (Math.sin(time / 250.0 + i) * 12), w);
                    int y = Math.floorMod((int) (time / (4 + i % 5)) + i * 43, h);
                    graphics.fill(x, y, x + 3, y + 2 + i % 3, COLORS[i % COLORS.length]);
                }
            }

            if (level == 2) legendary(graphics, time, w, h);

            // Huge bouncing title
            float scale = 2.8f + level * 0.8f + power() * 0.3f + (float) boost * 0.7f + (float) Math.sin(time / 120.0) * 0.25f;
            int color = COLORS[(int) (time / 250 % COLORS.length)];
            graphics.pose().pushMatrix();
            graphics.pose().translate(w / 2f, h / 3f);
            scale = Math.min(scale, (w - 12f) / font.width(TIERS[level])); // never wider than the screen
            graphics.pose().scale(scale, scale);
            graphics.centeredText(font, TIERS[level], 0, -8, color);
            graphics.pose().popMatrix();
            graphics.pose().pushMatrix();
            graphics.pose().translate(w / 2f, h / 3f + 24);
            float small = Math.min(1.8f, (w - 8f) / font.width(text));
            graphics.pose().scale(small, small);
            graphics.centeredText(font, text, 0, 0, 0xFFFFFFFF);
            graphics.pose().popMatrix();
            graphics.pose().pushMatrix();
            graphics.pose().translate(w / 2f, h / 3f + 56);
            double counted = Math.floor(amount * Math.min(1, time / 1800.0));
            float grow = (float) (2.5 + wild * 0.5 + (time < 1800 ? 0 : Math.sin(time / 140.0) * 0.2));
            graphics.pose().scale(grow, grow);
            graphics.centeredText(font, "$" + AuktionMod.format(time < 1800 ? counted : amount), 0, 0, 0xFF66FF66);
            graphics.pose().popMatrix();
            if (!shows.isEmpty()) {
                String name = SHOWS[shows.get((int) (time / 1500 % shows.size()))];
                graphics.centeredText(font, "* " + name + " *", w / 2, 6, COLORS[(int) (time / 300 % COLORS.length)]);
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

        static final String[] GAMES = {"Ice Boat", "Anvil Drop", "Lava Rising", "Boss Arena", "TNT Run", "Warden"};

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
            return super.mouseClicked(event, doubleClick);
        }

        @Override
        public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
            if (dragged < 0) return super.mouseDragged(event, dx, dy);
            int w = Hud.width(font, NAMES[dragged], VALUES[dragged]);
            hud.positions[dragged][0] = Math.max(0, Math.min(1, (event.x() - grabX) / (width - w)));
            hud.positions[dragged][1] = Math.max(0, Math.min(1, (event.y() - grabY) / (height - Hud.HEIGHT)));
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
            graphics.centeredText(font, "Drag the boxes where you want them", width / 2, height / 2 - 16, 0xFFFFFFFF);
            for (int box = Hud.MONEY; box <= Hud.AUCTION; box++) {
                hud.draw(graphics, font, box, ICONS[box], NAMES[box], VALUES[box], COLORS[box], -1, false);
            }
        }
    }

    /** Ice boat, anvil drop or lava rising. The placing is drawn before the game starts. */
    static class RaceScreen extends Screen {
        static final double MILLIS = 18000;
        // The show runs longer than MILLIS: the end is played in slow motion
        private double slowFrom() {
            return game == 0 ? 0.76 : 0.82; // the boats must still be racing when it starts
        }
        private static final long FAST = 15000, SLOW = 12000, SHOW = FAST + SLOW;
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
        private String boss = "Host";
        private final List<Miss> misses = new ArrayList<>();
        private int missesHeard;
        private long lastBeat;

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
                double arrives = game == 0 ? finishTime(place, count) : outTime(place, count);
                racers.add(new Racer(name, head(name), place, arrives, random.nextDouble() * Math.PI * 2));
            }
            Collections.shuffle(racers);
            var player = net.minecraft.client.Minecraft.getInstance().player;
            boss = player == null ? "Host" : player.getName().getString();
            misses.clear();
            if (game == 1) planMisses(random);
            if (game == 4) planTnt(random);
        }

        /** Ice boat: the leader and the runner-up fight to the line, the rest trail behind. */
        private double finishTime(int place, int count) {
            if (place < winners) return 0.955 + 0.035 * place / Math.max(1, winners);
            if (winners == 1 && place == 1) return 0.975;
            return 1.06 + 0.25 * place / Math.max(1, count);
        }

        /** Elimination games: everybody else goes out early enough to leave a long final between two. */
        private double outTime(int place, int count) {
            if (place < winners) return 2; // winners never go out
            int losers = count - winners, order = count - 1 - place;
            if (order == losers - 1) return 0.955;
            if (losers == 2) return 0.45;
            return 0.12 + 0.50 * order / Math.max(1, losers - 2);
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

        private void pines(GuiGraphicsExtractor graphics, double scroll, int base) {
            for (int i = -1; i < width / 34 + 2; i++) {
                int index = (int) Math.floor(scroll / 34) + i;
                int x = (int) (index * 34 - scroll) + Math.floorMod(index * 17, 14);
                int size = 12 + Math.floorMod(index * 29, 9);
                graphics.fill(x - 1, base - 3, x + 2, base, 0xFF3A2616);
                for (int row = 0; row < size; row++) {
                    int half = 1 + row * 5 / size + row % 4;
                    int y = base - 3 - size + row;
                    graphics.fill(x - half, y, x + half + 1, y + 1, row % 4 == 0 ? 0xFFDCEBF5 : 0xFF10352E);
                }
            }
        }

        /** A boat seen from the side, with a moving paddle and the player's head. */
        private void boat(GuiGraphicsExtractor graphics, Racer r, int x, int y, long elapsed, boolean moving) {
            int team = color(r);
            graphics.fill(x + 1, y + 10, x + 27, y + 12, 0x50103050); // shadow on the ice
            graphics.fill(x + 3, y + 12, x + 25, y + 14, 0x46000000 | team & 0xFFFFFF); // mirrored in the ice
            graphics.fill(x + 5, y + 14, x + 23, y + 15, 0x306E4621);
            graphics.fill(x + 10, y + 15, x + 18, y + 17, 0x28D9A27A);
            big(graphics, r.head(), x + 7, y - 7, 0.8f);
            graphics.fill(x, y + 3, x + 28, y + 5, 0xFF5B3A1A);      // rim
            graphics.fill(x + 1, y + 5, x + 27, y + 7, 0xFFB9854A);  // planks
            graphics.fill(x + 2, y + 7, x + 26, y + 9, team);        // team stripe
            graphics.fill(x + 4, y + 9, x + 24, y + 11, 0xFF6E4621); // keel
            graphics.fill(x + 26, y + 1, x + 29, y + 4, 0xFF8A5A2B); // bow
            graphics.fill(x, y + 1, x + 2, y + 4, 0xFF8A5A2B);       // stern
            graphics.fill(x + 3, y + 5, x + 5, y + 6, 0xFFE8C79A);
            double swing = moving ? Math.sin(elapsed / 70.0 + r.phase()) : 0.4;
            for (int k = 0; k < 8; k++) {
                int px = x + 12 + (int) (swing * k);
                int py = y + 3 + k;
                graphics.fill(px, py, px + 2, py + 1, k > 5 ? 0xFFE0B37A : 0xFF4A2E12);
            }
        }

        private void iceRace(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int top = trackTop();
            int bottom = playBottom();
            double length = width * 2.6;
            double lead = 0;
            for (Racer r : racers) lead = Math.max(lead, position(r, t));
            // The camera follows the leader and stops when the finish is in view
            double camera = Math.max(0, Math.min(30 + lead * length - width * 0.62, 30 + length - width * 0.74));

            graphics.fillGradient(0, 24, width, top, 0xFF060B22, 0xFF2A4C80);
            stars(graphics, elapsed, top - 20);
            aurora(graphics, elapsed, 44);
            nightSky(graphics, elapsed, top);
            mountains(graphics, camera * 0.12, top, 110, top - 34, 0xFF3A5680);
            mountains(graphics, camera * 0.25 + 60, top, 74, (top - 34) * 2 / 3, 0xFF27406A);
            pines(graphics, camera * 0.55, top);

            shore(graphics, camera, top, elapsed);
            // The ice itself, scrolling with the camera
            int offset = (int) Math.floorMod((long) camera, 16L);
            tile(graphics, "packed_ice", -offset, top, width + 16, bottom - top, 0, 16);
            graphics.fillGradient(0, top, width, bottom, 0x30FFFFFF, 0x50104080);
            graphics.fill(0, top, width, top + 2, 0xFFFFFFFF);
            int lane = Math.min(22, (bottom - top - 22) / Math.max(1, racers.size()));
            int first = top + 2 + (bottom - top - 12 - lane * racers.size()) / 2;
            for (int i = 0; i <= racers.size(); i++) {
                int y = first + i * lane;
                for (int x = -(int) Math.floorMod((long) camera, 24L); x < width; x += 24) {
                    graphics.fill(x, y, x + 12, y + 1, 0xB0FFFFFF);
                }
            }
            iceSparkle(graphics, camera, top, bottom, elapsed);
            // Red and white marker poles
            for (int x = -(int) Math.floorMod((long) camera, 96L); x < width; x += 96) {
                for (int k = 0; k < 5; k++) graphics.fill(x, top - 15 + k * 3, x + 3, top - 12 + k * 3, k % 2 == 0 ? 0xFFE5484D : 0xFFFFFFFF);
            }
            // Finish: checkered strip and a banner
            int goal = (int) (30 + length - camera) + 28;
            if (goal < width + 40) {
                for (int y = top; y < bottom; y += 4) {
                    for (int c = 0; c < 2; c++) {
                        graphics.fill(goal + c * 4, y, goal + c * 4 + 4, Math.min(bottom, y + 4),
                                ((y - top) / 4 + c) % 2 == 0 ? 0xFFFFFFFF : 0xFF14141C);
                    }
                }
                graphics.fill(goal - 2, top - 22, goal, top, 0xFF8A8A96);
                graphics.fill(goal + 9, top - 22, goal + 11, top, 0xFF8A8A96);
                graphics.fill(goal - 22, top - 32, goal + 31, top - 19, 0xFFE5484D);
                graphics.centeredText(font, "FINISH", goal + 4, top - 29, 0xFFFFFFFF);
            }

            for (double ramp : new double[]{0.24, 0.5, 0.74}) {
                int x = (int) (30 + ramp * length - camera) + 14;
                if (x < -30 || x > width + 30) continue;
                for (int k = 0; k < 18; k++) graphics.fill(x + k, top + 4, x + k + 1, bottom, k < 3 ? 0x30FFFFFF : ((40 + k * 8) << 24) | 0x3A78D8);
                graphics.fill(x + 17, top + 4, x + 19, bottom, 0x90CFF4FF);
                for (int y = top + 12; y < bottom - 6; y += 18) graphics.text(font, ">", x + 6, y, elapsed / 150 % 2 == 0 ? 0xFFFFE066 : 0xFFFFFFFF);
            }
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                double progress = t / r.arrives();
                int x = (int) (30 + position(r, t) * length - camera);
                boolean moving = progress < 1;
                int y = first + i * lane + lane - 13 + (moving ? (int) Math.round(Math.sin(elapsed / 80.0 + r.phase()) * 0.8) : 0);
                if (moving) {
                    for (int k = 0; k < 14; k++) {
                        int age = (int) ((elapsed / 25 + k * 5 + i * 11) % 30);
                        int px = x - age;
                        int py = y + 10 - (int) (Math.abs(Math.sin(k * 2.1)) * age / 3);
                        int size = age < 10 ? 2 : 1;
                        graphics.fill(px, py, px + size, py + size, ((230 - age * 7) << 24) | 0xFFFFFF);
                    }
                    graphics.fill(x - 40, y + 6, x - 24, y + 7, 0x50FFFFFF); // speed line
                }
                // Ramps along the course send the boats flying
                double travelled = position(r, t) * length;
                double air = 0;
                for (double ramp : new double[]{0.24, 0.5, 0.74}) {
                    double past = travelled - ramp * length;
                    if (past >= 0 && past < 70) air = Math.sin(past / 70 * Math.PI);
                }
                int lift = (int) (air * 16);
                if (lift > 0) {
                    graphics.fill(x + 4, y + 11, x + 24, y + 13, 0x40102040);
                    y -= lift;
                    if (air > 0.6 && i % 4 == 0) graphics.text(font, i % 2 == 0 ? "WOOO!" : "AIR TIME!", x + 2, y - 16, 0xFFFFFFFF);
                }
                boost(graphics, r, t, x, y, elapsed);
                where.put(r.name(), new int[]{x + 14, y + 10});
                boat(graphics, r, x, y, elapsed, moving);
                tag(graphics, r.name(), x + 56, y + 2, 66, 0xFFFFFFFF);
                if (!moving) graphics.text(font, "\u2714", x + 92, y + 1, 0xFF55FF55);
            }
            // A crown over whoever is in front
            for (int i = 0; i < racers.size(); i++) {
                Racer r = racers.get(i);
                if (t > 0.03 && position(r, t) >= lead) {
                    int x = (int) (30 + position(r, t) * length - camera) + 8, y = first + i * lane + lane - 26;
                    graphics.fill(x, y + 4, x + 11, y + 7, 0xFFFFD700);
                    for (int k = 0; k < 3; k++) graphics.fill(x + k * 4, y, x + k * 4 + 3, y + 4, 0xFFFFD700);
                    break;
                }
            }
            // Falling snow in front of everything
            for (int i = 0; i < 70; i++) {
                int x = Math.floorMod(i * 97 - (int) (camera * 1.3) - (int) (elapsed / 40), width);
                int y = 24 + Math.floorMod((int) (elapsed / (22 + i % 4 * 9)) + i * 53, bottom - 24);
                int size = 1 + (i % 7 == 0 ? 1 : 0);
                graphics.fill(x, y, x + size, y + size, 0x90FFFFFF);
            }
            // Little map at the top: where every boat is
            graphics.fill(10, 22, width - 10, 24, 0x60FFFFFF);
            for (Racer r : racers) {
                int x = 10 + (int) ((width - 24) * position(r, t));
                graphics.fill(x, 21, x + 4, 25, color(r));
            }
        }

        // ---------------------------------------------------- Anvil drop and lava

        /** A small standing player: the head on a body in the team colour. */
        /** A player's body with outline, shaded armour, belt, hands and shoes. The head is drawn on top by the caller. */
        private void sprite(GuiGraphicsExtractor graphics, int team, int x, int feet, int liftLeft, int liftRight,
                            int armLeft, int armRight) {
            int edge = 0xFF101018, pants = 0xFF35407A, skin = 0xFFD9A27A;
            graphics.fill(x - 4, feet - 6, x, feet - liftLeft + 1, edge);
            graphics.fill(x, feet - 6, x + 4, feet - liftRight + 1, edge);
            graphics.fill(x - 4, feet - 12, x + 4, feet - 4, edge);
            graphics.fill(x - 6, feet - 12 + armLeft, x - 3, feet - 4 + armLeft, edge);
            graphics.fill(x + 3, feet - 12 + armRight, x + 6, feet - 4 + armRight, edge);
            graphics.fill(x - 3, feet - 5, x - 1, feet - liftLeft, pants);
            graphics.fill(x + 1, feet - 5, x + 3, feet - liftRight, shade(pants, 0.75));
            graphics.fill(x - 3, feet - liftLeft - 1, x - 1, feet - liftLeft, 0xFF6B6B78);
            graphics.fill(x + 1, feet - liftRight - 1, x + 3, feet - liftRight, 0xFF6B6B78);
            graphics.fill(x - 3, feet - 11, x + 3, feet - 5, team);
            graphics.fill(x - 3, feet - 11, x - 1, feet - 6, shade(team, 1.3));
            graphics.fill(x + 2, feet - 11, x + 3, feet - 5, shade(team, 0.65));
            graphics.fill(x - 1, feet - 10, x + 1, feet - 8, 0xC0FFFFFF); // shine on the chest plate
            graphics.fill(x - 3, feet - 6, x + 3, feet - 5, 0xFF3A2A14);
            graphics.fill(x - 1, feet - 6, x + 1, feet - 5, 0xFFFFD700);
            for (int side = 0; side < 2; side++) {
                int left = side == 0 ? x - 5 : x + 3, arm = side == 0 ? armLeft : armRight;
                graphics.fill(left, feet - 11 + arm, left + 2, feet - 8 + arm, shade(team, side == 0 ? 1.15 : 0.8));
                graphics.fill(left, feet - 8 + arm, left + 2, feet - 5 + arm, side == 0 ? skin : shade(skin, 0.8));
            }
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
                if (game == 0 ? r.place() == 0 : r.arrives() <= 1 && (last == null || r.arrives() > last.arrives())) last = r;
            }
            return last;
        }

        /** Slow motion look, heartbeats and the special finishing move of each game. */
        private void cinema(GuiGraphicsExtractor graphics, double t, long elapsed) {
            Racer last = finisher();
            if (last != null && game != 0 && racers.indexOf(last) >= 0) {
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
                    int bx = arenaX(), by = arenaY() - 40;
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
            int bar = (int) Math.min(6, (t - slowFrom()) * 400);
            graphics.fill(0, 24, width, 24 + bar, 0xFF000000);
            graphics.fill(0, playBottom() - bar, width, playBottom(), 0xFF000000);
            int beat = (int) (elapsed % 900);
            int red = beat < 250 ? 90 - beat / 3 : 10;
            for (int i = 0; i < 6; i++) {
                int color = ((red * (6 - i) / 6) << 24) | 0xFF0000;
                graphics.fill(i * 4, 24, i * 4 + 4, playBottom(), color);
                graphics.fill(width - i * 4 - 4, 24, width - i * 4, playBottom(), color);
            }
            graphics.text(font, "SLOW MOTION", 8, playBottom() - 20, elapsed / 250 % 2 == 0 ? 0xFFFFFFFF : 0x90FFFFFF);
            if (elapsed - lastBeat > 900 || lastBeat > elapsed) {
                lastBeat = elapsed;
                sound(SoundEvents.WARDEN_HEARTBEAT, 1f, 1f);
            }
        }

        /** Kill feed, how many are left, the final duel and the photo finish. */
        private void moments(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int mid = width / 2;
            if (game == 0) {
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

        // ------------------------------------------------------- Effects and the final duel

        private final java.util.Map<String, int[]> where = new java.util.HashMap<>();
        private record Burst(int x, int y, long at, Racer racer) {}
        private final List<Burst> bursts = new ArrayList<>();
        private long stageAt = -1;
        private int impacts;

        /** A round, soft light made of rings. */
        private void glow(GuiGraphicsExtractor graphics, int x, int y, int radius, int rgb, int strength) {
            for (int k = 4; k >= 1; k--) {
                oval(graphics, x, y, radius * k / 4, radius * k / 4, (strength / 4 << 24) | rgb);
            }
        }

        /** Flash, shock rings, sparks and a head flying off when somebody goes out. */
        private void drawBursts(GuiGraphicsExtractor graphics, long elapsed) {
            for (Burst b : bursts) {
                long age = elapsed - b.at();
                if (age < 0 || age > 1500) continue;
                int x = b.x(), y = b.y() - 8, team = color(b.racer()) & 0xFFFFFF;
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

        /** The two who are left, or nothing when it is not yet a duel. */
        private List<Racer> finalists(double t) {
            List<Racer> two = new ArrayList<>();
            if (winners != 1 || racers.size() < 2 || t >= 1) return two;
            for (Racer r : racers) {
                if (game == 0 ? t > 0.62 && r.place() < 2 : !gone.contains(r.name())) two.add(r);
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
            long age = elapsed - stageAt;
            List<int[]> lights = new ArrayList<>();
            for (Racer r : two) {
                int[] at = where.get(r.name());
                if (at != null) lights.add(new int[]{at[0], at[1] - 10, 62});
            }
            if (lights.size() < 2) return;
            double last = 0;
            for (Racer r : two) last = Math.max(last, game == 0 ? 0 : Math.min(1, r.arrives()));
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
            if (age < 1700 || (game != 0 && (last - t) * MILLIS < 1300)) return;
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
                    sound(SoundEvents.WARDEN_HEARTBEAT, 0.8f, 1.3f);
                }
            }
        }

        /** At the top of the screen: the two finalists face to face. */
        private void duelCards(GuiGraphicsExtractor graphics, double t, long elapsed) {
            List<Racer> two = finalists(t);
            if (two.isEmpty() || stageAt < 0 || elapsed - stageAt < (game == 0 ? 0 : 1900)) return;
            int w = Math.min(130, width / 2 - 26), y = 25;
            double slide = Math.max(0, 1 - (elapsed - stageAt - (game == 0 ? 0 : 1900)) / 300.0);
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

        private void iceSparkle(GuiGraphicsExtractor graphics, double camera, int top, int bottom, long elapsed) {
            for (int i = 0; i < 46; i++) {
                long phase = (elapsed + i * 173L) % 1300;
                if (phase > 420) continue;
                int x = (int) Math.floorMod(noise(i, 1000) - (long) camera, (long) width + 20) - 10;
                int y = top + 6 + noise(i + 17, bottom - top - 12);
                int size = phase < 210 ? 2 : 1;
                graphics.fill(x - size, y, x + size + 1, y + 1, 0xE0FFFFFF);
                graphics.fill(x, y - size, x + 1, y + size + 1, 0xE0FFFFFF);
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
            int sx = 54, sy = 50;
            for (int i = 0; i < 10; i++) {
                graphics.pose().pushMatrix();
                graphics.pose().translate(sx, sy);
                graphics.pose().rotate((float) (i * Math.PI / 5 + elapsed / 3000.0));
                graphics.fill(12, -2, 34, 2, 0x30FFF0A0);
                graphics.pose().popMatrix();
            }
            glow(graphics, sx, sy, 24, 0xFFF0A0, 150);
            graphics.fill(sx - 8, sy - 8, sx + 8, sy + 8, 0xFFFFF4B0);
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

        private static final int TICKS = 56;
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
            REBUILD = Math.max(3, Math.min(15, COLUMNS * ROWS * 2 / 5 / Math.max(1, racers.size())));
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

        private void tntRun(GuiGraphicsExtractor graphics, double t, long elapsed) {
            int bottom = playBottom();
            graphics.fillGradient(0, 24, width, bottom, 0xFF4E9BE8, 0xFF0C1230);
            for (int i = 0; i < 9; i++) {
                int x = Math.floorMod(i * 113 + (int) (elapsed / (30 + i % 3 * 20)), width + 80) - 60;
                int y = 30 + Math.floorMod(i * 61, Math.max(1, bottom - 50));
                graphics.fill(x, y, x + 44, y + 7, 0x40FFFFFF);
                graphics.fill(x + 8, y - 5, x + 32, y, 0x40FFFFFF);
            }
            graphics.fillGradient(0, bottom - 30, width, bottom, 0x00FF5A12, 0xC0FF5A12); // lava far below
            skyIslands(graphics, bottom, elapsed);
            if (path == null) return;
            int tile = Math.max(7, Math.min(18, Math.min((width - 40) / COLUMNS, (bottom - 74) / ROWS)));
            int left = width / 2 - COLUMNS * tile / 2, top = 24 + (bottom - 24 - ROWS * tile) / 2 + 14;
            double tick = t * TICKS;
            for (int r = 0; r < ROWS; r++) {
                for (int c = 0; c < COLUMNS; c++) {
                    if (!inside(c, r)) continue;
                    int x = left + c * tile, y = top + r * tile;
                    double gone = -1, back = 99;
                    for (int when : blown.get(r * COLUMNS + c)) {
                        double since = tick - when;
                        if (since >= 0 && since < REBUILD) gone = since;
                        else if (since >= REBUILD && since < REBUILD + 1.5) back = since - REBUILD;
                    }
                    if (gone >= 0) {
                        if (gone < 1.2) { // the block flashes, shrinks and drops
                            int shrink = (int) (gone / 1.2 * tile / 2);
                            int drop = (int) (gone * gone * 7);
                            graphics.fill(x + shrink, y + shrink + drop, x + tile - 1 - shrink, y + tile - 1 - shrink + drop,
                                    gone < 0.3 ? 0xFFFFFFFF : 0xFFD8342C);
                        }
                        continue;
                    }
                    int rise = back < 1.5 ? (int) ((1.5 - back) * 5) : 0; // new blocks float up
                    block(graphics, x, y + rise, tile);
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
                double hop = moved && t > 0 ? Math.sin(part * Math.PI) * (4 + Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1])) * 3) : 0;
                order.add(new double[]{x, y, hop, i});
            }
            order.sort((a, b) -> Double.compare(a[1], b[1]));
            for (double[] p : order) {
                Racer r = racers.get((int) p[3]);
                int x = (int) p[0], y = (int) p[1];
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    runner(graphics, r, x, y - (int) p[2], since > -1100, elapsed);
                    if (p[2] > 8) graphics.text(font, "whoa!", x + 7, y - (int) p[2] - 24, 0xFFFFFF55);
                    tag(graphics, r.name(), x, y + 2, 54, r.place() < winners && t > 0.96 ? 0xFFFFD700 : 0xFFFFFFFF);
                } else if (since < 1100) {
                    float size = (float) Math.max(0.1, 0.9 * (1 - since / 1100));
                    graphics.pose().pushMatrix();
                    graphics.pose().translate(x, (float) (y - 8 + since / 9));
                    graphics.pose().rotate((float) (since / 120));
                    big(graphics, r.head(), (int) (-8 * size), (int) (-8 * size), size);
                    graphics.pose().popMatrix();
                    for (int k = 0; k < 10; k++) { // TNT pieces
                        int px = x + (int) (Math.cos(k * 0.63) * since / 25);
                        int py = y + (int) (Math.sin(k * 0.63) * since / 40 + since * since / 9000);
                        graphics.fill(px, py, px + 3, py + 3, k % 3 == 0 ? 0xFFEDE6DA : 0xFFD8342C);
                    }
                    soul(graphics, x, y, since);
                }
            }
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

        /** The warden walks from one victim to the next. Returns {x, y, 1 if walking}. */
        private double[] wardenAt(double t) {
            double x = arenaX(), y = arenaY(), from = 0.02;
            List<Racer> victims = new ArrayList<>(racers);
            victims.removeIf(r -> r.arrives() > 1);
            victims.sort((a, b) -> Double.compare(a.arrives(), b.arrives()));
            for (Racer r : victims) {
                int[] to = hider(r, r.arrives());
                double side = to[0] > width / 2 ? -34 : 34; // stops beside the victim, not on top
                if (t < r.arrives()) {
                    double go = Math.max(0, Math.min(1, (t - from) / Math.max(0.001, r.arrives() - 700 / MILLIS - from)));
                    go = go * go * (3 - 2 * go);
                    return new double[]{x + (to[0] + side - x) * go, y + (to[1] - y) * go, go > 0 && go < 1 ? 1 : 0};
                }
                x = to[0] + side;
                y = to[1];
                from = r.arrives() + 300 / MILLIS;
            }
            return new double[]{x, y, 0};
        }

        private void wardenBody(GuiGraphicsExtractor graphics, int x, int feet, long elapsed, boolean walking,
                                boolean roaring) {
            int step = walking ? (int) Math.round(Math.sin(elapsed / 140.0) * 4) : 0;
            int breathe = (int) Math.round(Math.sin(elapsed / 320.0) * 1.5);
            int y = feet - (roaring ? 2 : 0);
            oval(graphics, x, feet, 24, 7, 0x90000000);
            int skin = 0xFF17596A, dark = 0xFF0C303C, glow = 0xFF2CE0E6, bone = 0xFFCFD8C8;
            graphics.fill(x - 12, y - 16 - Math.max(0, step), x - 3, y - Math.max(0, step), dark);
            graphics.fill(x + 3, y - 16 - Math.max(0, -step), x + 12, y - Math.max(0, -step), dark);
            graphics.fill(x - 17, y - 46 + breathe, x + 17, y - 15, skin);
            for (int k = 0; k < 3; k++) { // ribs around the beating soul
                graphics.fill(x - 14, y - 40 + k * 7 + breathe, x - 5, y - 37 + k * 7 + breathe, bone);
                graphics.fill(x + 5, y - 40 + k * 7 + breathe, x + 14, y - 37 + k * 7 + breathe, bone);
            }
            int beat = elapsed % 700 < 180 ? 6 : 4;
            oval(graphics, x, y - 30 + breathe, beat + 3, beat + 4, 0x502CE0E6);
            oval(graphics, x, y - 30 + breathe, beat, beat + 1, glow);
            int arm = roaring ? -16 : step;
            graphics.fill(x - 26, y - 45 + breathe + arm, x - 17, y - 14 + breathe + arm, skin);
            graphics.fill(x + 17, y - 45 + breathe - (roaring ? 16 : step), x + 26, y - 14 + breathe - (roaring ? 16 : step), skin);
            graphics.fill(x - 13, y - 68 + breathe, x + 13, y - 46 + breathe, skin);       // head
            graphics.fill(x - 9, y - 55 + breathe, x + 9, y - (roaring ? 46 : 50) + breathe, dark);
            for (int k = -8; k < 8; k += 4) graphics.fill(x + k + 1, y - 55 + breathe, x + k + 3, y - 53 + breathe, bone);
            int flick = (int) (elapsed / 120 % 2);
            for (int side = -1; side <= 1; side += 2) { // the "ears"
                for (int k = 0; k < 4; k++) {
                    int px = x + side * (15 + k * 4), py = y - 66 + breathe - (k == 3 ? 4 : 0) - flick * (k / 2);
                    graphics.fill(px - 2, py - 3, px + 3, py + 3, k < 2 ? 0xFF14505C : glow);
                }
            }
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
            int wx = (int) beast[0], wy = Math.max(108, (int) beast[1] + 14);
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
            double thump = elapsed % 1100 / 700.0; // its heartbeat rolls across the floor
            if (thump < 1) shockwave(graphics, wx, wy, 20 + thump * 90, ((int) (130 * (1 - thump)) << 24) | 0x2CE0E6);
            for (Racer r : order) {
                int[] at = hider(r, t);
                if (!drawn && at[1] > wy) {
                    wardenBody(graphics, wx, wy, elapsed, beast[2] > 0, roaring);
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
            if (!drawn) wardenBody(graphics, wx, wy, elapsed, beast[2] > 0, roaring);

            // Darkness everywhere except around the lights. It closes in as the game goes on.
            double shrink = 1 - 0.3 * t + (elapsed % 1100 < 200 ? -0.08 : 0);
            int cell = Math.max(CELL, (int) Math.round(CELL * zoom()));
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
                        dark = (int) (176 * (1 - Math.min(1, lit * 2.2))) / 22 * 22;
                    }
                    if (dark != runDark) {
                        if (runDark > 0) graphics.fill(runFrom, y, Math.min(width, x), Math.min(bottom, y + cell), runDark << 24);
                        runFrom = x;
                        runDark = dark;
                    }
                }
            }

            // Names, floating souls and glowing things stay visible in the dark
            for (Racer r : racers) {
                int[] at = hider(r, t);
                double since = (t - r.arrives()) * MILLIS;
                tag(graphics, r.name(), at[0], at[1] + 2, 60, since >= 0 ? 0xFF5FA8B0
                        : r.place() < winners && t > 0.96 ? 0xFFFFD700 : 0xFFFFFFFF);
                soul(graphics, at[0], at[1], since);
                if (since < 0 && since > -900) bubble(graphics, "shh...", at[0], at[1] - 40);
            }
            for (int i = 0; i < 30; i++) { // drifting sculk souls
                int x = Math.floorMod(i * 131 + (int) (Math.sin(elapsed / 600.0 + i) * 14), width);
                int y = bottom - Math.floorMod((int) (elapsed / (30 + i % 4 * 12)) + i * 47, bottom - 30);
                graphics.fill(x, y, x + 2, y + 2, 0x902CE0E6);
            }
            // Eyes of the beast
            graphics.fill(wx - 9, wy - 63, wx - 4, wy - 61, 0xFF9FFBFF);
            graphics.fill(wx + 4, wy - 63, wx + 9, wy - 61, 0xFF9FFBFF);

            if (hunted != null) {
                int[] at = hider(hunted, t);
                double left = (hunted.arrives() - t) * MILLIS;
                if (left < 900) { // it has heard someone: rings around the victim
                    for (int k = 0; k < 3; k++) {
                        double part = (elapsed / 500.0 + k / 3.0) % 1;
                        shockwave(graphics, at[0], at[1] - 8, 30 * (1 - part) + 4, ((int) (220 * part) << 24) | 0x2CE0E6);
                    }
                    huge(graphics, "IT HEARS " + hunted.name() + "...", width / 2, bottom - 12, 1.4f, 0xFF7FF4FA);
                }
            }
            // Sonic boom
            for (Racer r : racers) {
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0 || since > 450) continue;
                int[] at = hider(r, t);
                int fromX = wx, fromY = wy - 34;
                for (int k = 1; k <= 9; k++) {
                    double part = k / 9.0;
                    if (part > since / 120) break;
                    int x = fromX + (int) ((at[0] - fromX) * part), y = fromY + (int) ((at[1] - 8 - fromY) * part);
                    shockwave(graphics, x, y, 4 + k * 1.6 + since / 60, ((int) (250 - since / 2) << 24) | 0x8FF6FF);
                }
                if (since < 50) graphics.fill(0, 24, width, bottom, 0x182CE0E6);
            }
            // Noise meter
            double noise = hunted == null ? 0 : Math.max(0.1, 1 - (hunted.arrives() - t) * MILLIS / 1800);
            graphics.text(font, "NOISE", 8, 30, 0xFF7FF4FA);
            for (int k = 0; k < 12; k++) {
                boolean on = k < noise * 12 + Math.sin(elapsed / 90.0 + k);
                graphics.fill(40 + k * 5, 30, 44 + k * 5, 38, on ? k > 8 ? 0xFFFF4444 : 0xFF2CE0E6 : 0xFF14303A);
            }
        }

        // ------------------------------------------------- Show extras

        private static final String[] RULES = {"Fastest boat wins. Ramps and boosts ahead!",
                "Dodge the anvils. Beware the storms!", "Jump for your life. Don't look down!",
                "Survive the king of the arena!", "Keep moving, the floor won't wait!",
                "Stay quiet. It hunts by sound..."};
        private static final String[] TITLES = {"ICE BOAT CHAMPION", "ANVIL SURVIVOR", "PARKOUR CHAMPION",
                "BOSS SLAYER", "TNT RUN CHAMPION", "WARDEN SURVIVOR"};
        private static final String[][] HYPE = {
                {"Unbelievable speed!", "What a race!", "Neck and neck!"},
                {"So close!", "Did you SEE that?", "Keep your eyes up!"},
                {"What a jump!", "The lava is hungry!", "Don't look down!"},
                {"The king is angry!", "Nobody is safe!", "Run!"},
                {"The floor is vanishing!", "Tiptoe time!", "Just in time!"},
                {"Quiet...", "It is getting closer.", "Hold your breath!"}};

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

        private void shore(GuiGraphicsExtractor graphics, double camera, int top, long elapsed) {
            for (int x = -(int) Math.floorMod((long) (camera * 0.8), 9L); x < width; x += 9) {
                int who = (int) ((x + (long) (camera * 0.8)) / 9);
                int jump = (elapsed / 180 + who * 3) % 7 == 0 ? 3 : 0;
                graphics.fill(x + 1, top - 7 - jump, x + 6, top - jump, TEAM[Math.floorMod(who, TEAM.length)]);
                graphics.fill(x + 2, top - 11 - jump, x + 5, top - 7 - jump, 0xFFD9A27A);
                if (Math.floorMod(who, 8) == 3) {
                    graphics.fill(x + 7, top - 22, x + 8, top, 0xFF6E4621);
                    int wave = (int) (Math.sin(elapsed / 120.0 + who) * 2);
                    graphics.fill(x + 8, top - 22 + wave, x + 17, top - 16 + wave, TEAM[Math.floorMod(who / 8, TEAM.length)]);
                }
            }
        }

        private void boost(GuiGraphicsExtractor graphics, Racer r, double t, int x, int y, long elapsed) {
            if (t <= 0.02 || position(r, t) >= 0.98) return;
            double speed = (position(r, t + 0.004) - position(r, t)) / 0.004 * r.arrives();
            if (speed < 1.45) return;
            for (int k = 0; k < 4; k++) {
                int length = 8 + (int) ((elapsed / 40 + k * 5) % 11);
                graphics.fill(x - length, y + 2 + k * 2, x, y + 4 + k * 2, k % 2 == 0 ? 0xE0FF8A1A : 0xE0FFD040);
            }
            graphics.text(font, "BOOST!", x - 2, y - 14, elapsed / 100 % 2 == 0 ? 0xFFFFE066 : 0xFFFF8A1A);
        }

        // ------------------------------------------------------- Extra fun

        /** How hard the screen shakes, in pixels, after somebody is knocked out. */
        private int shake(double t) {
            double strongest = 0;
            for (Racer r : racers) {
                double since = (t - r.arrives()) * MILLIS;
                if (since >= 0 && since < 350) strongest = Math.max(strongest, 1 - since / 350);
            }
            return (int) Math.round(strongest * 5);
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
            int bx = arenaX(), by = arenaY() + 12;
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
                int left = Math.max(6, width / 2 - 90), right = width - left;
                graphics.fill(left - 1, 31, right + 1, 39, 0xFF000000);
                graphics.fill(left, 32, left + (int) ((right - left) * Math.min(1, t / 0.6)), 38, rage && elapsed / 150 % 2 == 0 ? 0xFFFF7A2A : 0xFFD81E1E);
                graphics.centeredText(font, rage ? "ENRAGED!!" : "BOSS RAGE", width / 2, 31, 0xFFFFFFFF);
                graphics.text(font, "KILLS: " + gone.size(), 6, 36, 0xFFFF6666);
            }
            int speak = (int) (elapsed / 2600);
            if (finalists(t).isEmpty() && t > 0.04 && t < 0.97 && (t < 0.6 || t > 0.84 || (t > 0.69 && t < 0.75)) && elapsed % 2600 < 1500)
                bubble(graphics, TAUNTS[speak % TAUNTS.length], bx + 72, by - 50);
            if (t > 0.6 && t < 0.68) huge(graphics, "THE BOSS IS ENRAGED!", width / 2, playBottom() - 16, 1.6f, 0xFFFF3333);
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
            for (double at = 0.07; at < 0.96 && !racers.isEmpty(); at += (at > 0.36 && at < 0.46) || (at > 0.64 && at < 0.74) ? 0.006 : 0.028) {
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
                    tag(graphics, r.name(), x, y + 2, 60, r.place() < winners && t > 0.96 ? 0xFFFFD700 : 0xFFFFFFFF);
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
        private void giant(GuiGraphicsExtractor graphics, int x, int feet, long elapsed, boolean attacking, boolean rage) {
            int breathe = (int) Math.round(Math.sin(elapsed / 250.0));
            oval(graphics, x, feet, 22, 6, 0x80000000);
            oval(graphics, x, feet, 28 + (int) (elapsed / 120 % 6), 8, 0x30FF2222);
            if (rage) { // a wall of fire behind the angry boss
                for (int k = -26; k <= 24; k += 5) {
                    int flame = 18 + (int) (Math.abs(Math.sin(elapsed / 110.0 + k)) * 30);
                    graphics.fill(x + k, feet - flame, x + k + 4, feet, 0x90FF3A0A);
                    graphics.fill(x + k + 1, feet - flame / 2, x + k + 3, feet, 0xC0FFB020);
                }
            }
            int y = feet;
            graphics.fill(x - 16, y - 34 + breathe, x + 16, y - 6, 0xFF7A1016);       // cape
            graphics.fill(x - 9, y - 14, x - 2, y, 0xFF1E1E26);
            graphics.fill(x + 2, y - 14, x + 9, y, 0xFF1E1E26);
            graphics.fill(x - 12, y - 34 + breathe, x + 12, y - 14, 0xFF2E2E3A);      // chest
            graphics.fill(x - 12, y - 34 + breathe, x + 12, y - 31 + breathe, 0xFF4A4A5C);
            graphics.fill(x - 3, y - 27 + breathe, x + 3, y - 21 + breathe, 0xFFFF3333);
            graphics.fill(x - 12, y - 17, x + 12, y - 14, 0xFFF5C21B);
            int arm = attacking ? -12 : 0;
            graphics.fill(x - 20, y - 34 + breathe, x - 12, y - 16 + breathe, 0xFF3A3A48);
            graphics.fill(x + 12, y - 34 + breathe + arm, x + 20, y - 16 + breathe + arm, 0xFF3A3A48);
            int hand = y - 20 + breathe + arm;                                         // sword
            graphics.fill(x + 17, hand - 30, x + 23, hand, 0xFF33EBCB);
            graphics.fill(x + 19, hand - 30, x + 21, hand, 0xFFB8FFF0);
            graphics.fill(x + 19, hand - 34, x + 21, hand - 30, 0xFF33EBCB);
            graphics.fill(x + 13, hand, x + 27, hand + 3, 0xFF1B6E62);
            big(graphics, podium.computeIfAbsent(boss, RaceScreen::head), x - 16, y - 62 + breathe, 2f);
            graphics.fill(x - 11, y - 62 + breathe, x + 11, y - 58 + breathe, 0xFFFFD700); // crown
            for (int k = -11; k <= 7; k += 9) graphics.fill(x + k, y - 67 + breathe, x + k + 4, y - 62 + breathe, 0xFFFFD700);
            if (rage) { // glowing eyes
                graphics.fill(x - 12, y - 48 + breathe, x - 4, y - 44 + breathe, 0xFFFF2020);
                graphics.fill(x + 4, y - 48 + breathe, x + 12, y - 44 + breathe, 0xFFFF2020);
            }
            tag(graphics, "BOSS " + boss, x, y + 3, 110, 0xFFFF5555);
        }

        private static final String[] ATTACKS = {" was fireballed by ", " was struck by lightning from ", " was blown up by "};

        private void bossArena(GuiGraphicsExtractor graphics, double t, long elapsed) {
            arena(graphics, elapsed);
            bossGround(graphics, t, elapsed);
            int bx = arenaX(), by = arenaY() + 12;
            boolean attacking = false;
            for (Racer r : racers) {
                double left = (r.arrives() - t) * MILLIS;
                if (left > 0 && left < 900) attacking = true;
            }
            List<Racer> order = new ArrayList<>(racers);
            order.sort((a, b) -> Double.compare(run(a, Math.min(t, a.arrives()))[1], run(b, Math.min(t, b.arrives()))[1]));
            boolean bossDrawn = false;
            boolean rage = t > 0.6;
            int hop = rage && t < 0.98 ? (int) (Math.abs(Math.sin(elapsed / 170.0)) * 5) : 0;
            for (Racer r : order) {
                double[] at = run(r, Math.min(t, r.arrives()));
                int x = screenX(at[0]), y = screenY(at[1]);
                if (!bossDrawn && y > by) {
                    giant(graphics, bx, by - hop, elapsed, attacking, rage);
                    bossDrawn = true;
                }
                double since = (t - r.arrives()) * MILLIS;
                if (since < 0) {
                    // Jump over the shockwave when the boss stomps
                    double reach = Math.hypot(at[0], at[1]);
                    double pass = elapsed % 2600 / 700.0 * 0.9 - reach;
                    int jump = t > 0.05 && Math.abs(pass) < 0.16 ? (int) (Math.cos(pass / 0.16 * Math.PI / 2) * 12) : 0;
                    runner(graphics, r, x, y - jump, since > -1100, elapsed);
                    tag(graphics, r.name(), x, y + 2, 60, r.place() < winners && t > 0.96 ? 0xFFFFD700 : 0xFFFFFFFF);
                } else {
                    fallen(graphics, r, x, y);
                    tag(graphics, r.name(), x, y + 2, 60, 0xFFFF6666);
                }
            }
            if (!bossDrawn) giant(graphics, bx, by - hop, elapsed, attacking, rage);
            // The attacks, on top of everything
            for (Racer r : racers) {
                double[] at = run(r, Math.min(t, r.arrives()));
                int x = screenX(at[0]), y = screenY(at[1]);
                double left = (r.arrives() - t) * MILLIS;
                int kind = r.place() % 3;
                if (left > 0 && left < 900) {
                    double go = 1 - left / 900;
                    int warn = elapsed / 100 % 2 == 0 ? 0x90FF2222 : 0x50FF2222;
                    oval(graphics, x, y, 11, 4, warn);
                    if (kind == 1) bolt(graphics, bx + 20, by - 62, x, y - 4, elapsed, 0x80BDE8FF);
                    if (kind == 0) {
                        for (int k = 6; k >= 0; k--) {
                            double back = Math.max(0, go - k * 0.035);
                            int px = bx + (int) ((x - bx) * back);
                            int py = by - 45 + (int) ((y - 6 - by + 45) * back);
                            int size = 7 - k;
                            graphics.fill(px - size / 2, py - size / 2, px + size / 2 + 1, py + size / 2 + 1,
                                    k == 0 ? 0xFFFFE066 : k < 3 ? 0xFFFF8A1A : 0x90D83A0A);
                        }
                    } else if (kind == 2) {
                        int px = bx + (int) ((x - bx) * go);
                        int py = by - 45 + (int) ((y - 6 - by + 45) * go - Math.sin(go * Math.PI) * 40);
                        graphics.fill(px - 4, py - 4, px + 4, py + 4, 0xFFD8342C);
                        graphics.fill(px - 4, py - 1, px + 4, py + 1, 0xFFF2F2F2);
                        graphics.fill(px - 1, py - 7, px, py - 4, elapsed / 80 % 2 == 0 ? 0xFFFFE066 : 0xFF222222);
                    }
                }
                double since = -left;
                if (since >= 0 && since < 500) {
                    if (kind == 1) {
                        int px = x;
                        for (int py = 24; py < y; py += 8) {
                            int next = x + (int) (Math.sin(py * 1.7 + r.phase() * 9) * 6);
                            graphics.fill(Math.min(px, next) - 1, py, Math.max(px, next) + 2, py + 2, 0xFFBDE8FF);
                            graphics.fill(next - 1, py, next + 2, Math.min(y, py + 8), 0xFFFFFFFF);
                            px = next;
                        }
                        if (since < 50) graphics.fill(0, 24, width, playBottom(), 0x30FFFFFF);
                    } else {
                        int size = 5 + (int) (since / 30);
                        oval(graphics, x, y - 5, size, size * 2 / 3, ((int) (230 - since / 3) << 24) | 0xFF7A1A);
                        oval(graphics, x, y - 5, size / 2, size / 3, ((int) (240 - since / 3) << 24) | 0xFFE066);
                    }
                }
                dust(graphics, x, y, since, 0xFF8A3D);
                soul(graphics, x, y, since);
            }
            bossShow(graphics, t, elapsed);
        }

        // ------------------------------------------- Lava Rising: parkour

        private static final int STEP_UP = 24;        // pixels between two platforms
        private static final double JUMPS = 30;       // how many platforms the show climbs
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
            return Math.max(0, t * JUMPS + spread * (Math.sin(t * 17 + r.phase()) * 0.9 * Math.min(1, t * 8)
                    + Math.sin(r.phase() * 5) * 0.8 * Math.min(1, t * 4)));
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
                            r.place() < winners && t > 0.96 ? 0xFFFFD700 : 0xFFFFFFFF);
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
            if ((t > 0.3 && t < 0.36) || (t > 0.55 && t < 0.61)) huge(graphics, "LAVA SURGE!", width / 2, 70, 2f, 0xFFFFB02A);
            int pulse = (int) (t * (60 + 40 * Math.sin(elapsed / 160.0)));
            if (pulse > 0) graphics.fillGradient(0, bottom - 26, width, bottom, 0x00FF2000, (pulse << 24) | 0xFF2000);
        }

        private void say(String text, long elapsed) {
            news = text;
            newsAt = elapsed;
        }

        private double position(Racer r, double t) {
            double progress = t / r.arrives();
            if (r.place() < 2 && t > 0.6 && progress < 1) { // the top two keep passing each other
                double part = (t - 0.6) / (r.arrives() - 0.6);
                progress += 0.015 * Math.sin(t * 55 + r.place() * Math.PI) * Math.sin(Math.PI * part);
            }
            return progress >= 1 ? 1 : Math.max(0, Math.min(0.99,
                    progress + 0.08 * Math.sin(t * 12 + r.phase()) * Math.sin(Math.PI * progress)));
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
            if (game == 0) {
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
                if (t < 1 && elapsed - lastTick > 380) { // paddles on the ice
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
                        sound(SoundEvents.WARDEN_HEARTBEAT, 1f, 1.2f);
                        if (game == 5) sound(SoundEvents.WARDEN_ROAR, 0.6f, 1f);
                        if (game == 3) {
                            sound(r.place() % 3 == 0 ? SoundEvents.FIRECHARGE_USE
                                    : r.place() % 3 == 2 ? SoundEvents.TNT_PRIMED : SoundEvents.ENDER_DRAGON_GROWL, 0.5f, 1f);
                        }
                    }
                    if (t >= r.arrives() && !gone.contains(r.name())) {
                        gone.add(r.name());
                        int[] spot = where.get(r.name());
                        if (spot != null) bursts.add(new Burst(spot[0], spot[1], elapsed, r));
                        AuktionMod.Sfx.knockout();
                        say(r.name() + (game == 1 ? " was flattened!" : game == 2 ? " fell into the lava!"
                                : game == 4 ? " fell through the floor!" : game == 5 ? " was heard by the Warden!" : ATTACKS[r.place() % 3] + boss + "!"), elapsed);
                        if (game == 1) {
                            sound(SoundEvents.ANVIL_LAND, 0.8f, 0.9f);
                            sound(SoundEvents.STONE_BREAK, 1f, 0.7f);
                        } else if (game == 3) {
                            sound(r.place() % 3 == 1 ? SoundEvents.LIGHTNING_BOLT_THUNDER
                                    : SoundEvents.FIREWORK_ROCKET_LARGE_BLAST, 1f, 0.8f);
                        } else if (game == 5) {
                            sound(SoundEvents.WARDEN_SONIC_BOOM, 0.9f, 1f);
                        } else if (game == 4) {
                            sound(SoundEvents.TNT_PRIMED, 0.8f, 1.4f);
                            sound(SoundEvents.STONE_BREAK, 1f, 0.6f);
                        } else {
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
            if (game != 0) {
                graphics.fill(10, 21, width - 10, 23, 0x60FFFFFF);
                graphics.fill(10, 21, 10 + (int) ((width - 20) * t), 23, 0xFFFFD700);
            }
            graphics.fill(0, playBottom(), width, height - 30, 0xFF080810);
            graphics.fillGradient(0, playBottom(), width, height - 30, 0xFF232046, 0xFF0A0A16);
            graphics.fill(0, playBottom(), width, playBottom() + 2, 0xFFFFD700);
            graphics.fill(0, playBottom() + 2, width, playBottom() + 3, 0x80806000);
            if (!news.isEmpty() && elapsed - newsAt < 2500) graphics.centeredText(font, news, width / 2, height - 52, 0xFFFFE066);
            if (game == 0) podiumChips(graphics, t);
            else graphics.centeredText(font, status, width / 2, height - 41, 0xFFFFFFFF);
            if (t > 0.75 && t < 1) {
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
            if (game == 0) z = (10.0 * n / 0.75 + 26) / Math.max(1, height - 56);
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
            List<Racer> two = finalists(t);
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
            if (running > SHOW + 1500) {
                graphics.fillGradient(0, 0, width, height - 30, 0xFF0B0A24, 0xFF2A1450);
                stars(graphics, elapsed, height / 2);
                fireworks(graphics, running - SHOW - 1500);
                ceremony(graphics, running - SHOW - 1500);
                return;
            }
            double from = slowFrom();
            double t = running < FAST ? from * running / FAST : Math.min(1, from + (1 - from) * (running - FAST) / SLOW);
            int shake = shake(t);
            camera(t);
            graphics.pose().pushMatrix();
            graphics.pose().translate((float) (Math.sin(elapsed / 17.0) * shake), (float) (Math.cos(elapsed / 13.0) * shake));
            aim(graphics);
            zoomed(graphics, () -> {
                holdTags = true;
                scene(graphics, t, elapsed);
                placeTags(graphics, t);
            });
            graphics.pose().popMatrix();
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
            hype(graphics, t, elapsed);
            duelCards(graphics, t, elapsed);
            banner(graphics, Giveaway.GAMES[game] + " - " + ranking.size() + " entries");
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
            if (time - lastTick > 520) {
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
            huge(graphics, ranking.get(0), x, 34, scale, RAINBOW[(int) (since / 130 % RAINBOW.length)]);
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
            for (int i = 0; i < 60; i++) {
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

        private void ceremony(GuiGraphicsExtractor graphics, long time) {
            int mid = width / 2;
            int floor = height - 76;
            boolean champion = time >= 3200;
            if (lastTick > time + 1000) lastTick = 0;
            banner(graphics, champion ? TITLES[game] + "!" : "AND THE WINNER IS...");
            if (champion) {
                rays(graphics, time, mid, floor - 80, 0x30FFD700);
                coins(graphics, time - 3200);
            }
            spotlights(graphics, time, mid, floor);

            long[] shows = {3200, 1600, 300};
            int[] offset = {0, -84, 84};
            int[] tall = {56, 40, 28};
            int[] medals = {0xFFFFD700, 0xFFD8D8E0, 0xFFCD7F32};
            for (int i = 0; i < Math.min(3, ranking.size()); i++) {
                int x = mid + offset[i];
                double up = Math.max(0, Math.min(1, (time - shows[i]) / 500.0));
                int top = floor - (int) (tall[i] * up);
                graphics.fill(x - 38, top, x + 38, floor, 0xFF222238);
                graphics.fill(x - 38, top, x + 38, top + 3, medals[i]);
                if (up > 0.3) huge(graphics, String.valueOf(i + 1), x, top + 14, 2f, medals[i]);
                if (time >= shows[i]) {
                    int hop = i == 0 ? (int) (Math.abs(Math.sin(time / 200.0)) * 6) : 0;
                    if (i == 0) {
                        champion(graphics, time - 3200, x, top, hop);
                    } else {
                        int dance = champion ? (int) (Math.abs(Math.sin(time / 160.0 + i)) * 5) : 0;
                        boolean cheer = champion && time / 300 % 2 == i % 2;
                        statue(graphics, TEAM[i], x, top - dance, 2f, cheer ? -6 : 0, champion ? -6 : 0);
                        big(graphics, podium.computeIfAbsent(ranking.get(i), RaceScreen::head), x - 13, top - 44 - dance, 1.6f);
                        graphics.centeredText(font, ranking.get(i), x, top - 53 - dance, i < winners ? medals[i] : 0xFFFFFFFF);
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
                confetti(graphics, time, 320);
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
}
