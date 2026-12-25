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
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.util.Util;

import java.io.IOException;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.text.Normalizer;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class AuktionMod implements ClientModInitializer {

    final Path file = FabricLoader.getInstance().getConfigDir().resolve("auktion.txt");
    final Giveaway giveaway = new Giveaway(FabricLoader.getInstance().getConfigDir().resolve("oxon-giveaway.properties"));
    final Spotify spotify = new Spotify(FabricLoader.getInstance().getConfigDir().resolve("oxon-spotify.properties"));
    boolean showSong = true;
    final Effects effects = new Effects(FabricLoader.getInstance().getConfigDir().resolve("oxon-effects.properties"));
    final Hud hud = new Hud(FabricLoader.getInstance().getConfigDir().resolve("oxon-hud.properties"));
    final Map<String, Double> bids = new LinkedHashMap<>();
    double earned, spent, highest;
    String leader, result = "";
    double minBid;
    // For finding the server's wording if a payment is not counted
    String unread = "";
    Money.Payment last;
    double lastTax;
    // Set by /sell. The next line that is only money is the sale.
    long sellUntil;
    boolean lastOverlay;
    long lastTime;
    Item selected = Items.DIAMOND;
    // Per player this session: [0] = received, [1] = sent
    final Map<String, double[]> players = new LinkedHashMap<>();
    int historyPage;
    double limit = 1e6; // 0 = off
    String warnCommand, warnText; // a large /pay waiting for yes or no
    boolean approved;
    int seconds = 60; // auction length, 10 to 180
    long endsAt;
    boolean running, showMoney = true, openMenu;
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
                client.gui.setScreen(new ConfirmScreen(yes -> {
                    client.gui.setScreen(null);
                    if (yes && client.player != null) {
                        approved = true;
                        client.player.connection.sendCommand(command);
                        approved = false;
                    }
                }, Component.literal("Large payment"), Component.literal(warnText)));
            }
            if (running && System.currentTimeMillis() >= endsAt) finish();
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            // Also reads the action bar. Players cannot write there.
            String text = Money.clean(message.getString());
            Money.Payment payment = Money.read(text);
            if (payment == null) {
                double sold = Money.sale(text);
                if (sold > 0 && System.currentTimeMillis() < sellUntil) {
                    sellUntil = 0; // once per /sell, even if it shows in both chat and action bar
                    earned += sold;
                    int tier = effects.tier(sold);
                    if (effects.is("on") && tier >= 0) effects.start(tier, sold, "+$" + format(sold) + " sold");
                    save();
                    return;
                }
                if ((text.contains("$") || text.toLowerCase().contains("paid")) && !text.startsWith("[Oxon]")) unread = text;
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
                    effects.start(tier, amount, "+$" + format(amount) + " from " + name);
                }
                players.computeIfAbsent(name, n -> new double[2])[0] += amount;
                save();
                if (running && System.currentTimeMillis() < endsAt) {
                    // Payments from the same player add up. On a tie the latest wins.
                    double total = bids.merge(name, amount, Double::sum);
                    if (total >= highest && total >= minBid) {
                        highest = total;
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
            if (parts[0].equalsIgnoreCase("sell")) sellUntil = System.currentTimeMillis() + 300_000;
            if (limit == 0 || parts.length != 3 || !parts[0].equalsIgnoreCase("pay")) return true;
            double amount;
            try {
                amount = number(parts[2]);
            } catch (RuntimeException e) {
                return true;
            }
            if (amount < limit) return true;
            warnCommand = command;
            warnText = "Pay $" + format(amount) + " to " + parts[1] + "?";
            return false;
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("auktion", "hud"), (graphics, delta) -> {
            if (Minecraft.getInstance().gui.screen() instanceof MoveScreen) return;
            effects.draw(graphics);
            var font = Minecraft.getInstance().font;
            String song = spotify.song;
            if (showSong && !song.isEmpty()) {
                String shown = font.plainSubstrByWidth(song, 180);
                if (!shown.equals(song)) shown += "...";
                hud.draw(graphics, font, Hud.SONG, Items.JUKEBOX, shown, spotify.playing ? 0xFF1DB954 : 0xFFAAAAAA);
            }
            if (showMoney) {
                int color = earned >= spent ? 0xFF55FF55 : 0xFFFF5555;
                hud.draw(graphics, font, Hud.MONEY, Items.EMERALD, "$" + format(earned - spent), color);
            }
            if (running) {
                String text = secondsLeft() + "s  " + (leader == null ? "No bids" : leader + " $" + format(highest));
                hud.draw(graphics, font, Hud.AUCTION, selected, text, 0xFFFFD700);
            }
        });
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
        bids.clear();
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
        } catch (IOException | RuntimeException e) {
            // No saved file yet
        }
    }

    void save() {
        try {
            Files.writeString(file, earned + "\n" + spent + "\n" + limit);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    class Menu extends Screen {
        final List<Item> found = new ArrayList<>();
        final List<Button> slots = new ArrayList<>();
        int page;
        boolean wasRunning;

        Menu() {
            super(Component.literal("Oxon Client"));
        }

        Button add(String text, int x, int y, int w, Runnable action) {
            return addRenderableWidget(Button.builder(Component.literal(text), b -> action.run())
                    .bounds(x, y, w, 20).build());
        }

        @Override
        protected void init() {
            slots.clear();
            wasRunning = running;
            int x = width / 2 - 150;
            String[] tabs = {"Money", "Auction", "History", "Giveaway", "Spotify", "Effects"};
            for (int i = 0; i < tabs.length; i++) {
                int t = i;
                add(tabs[i], x + i * 50, 8, 49, () -> { tab = t; rebuildWidgets(); }).active = tab != t;
            }
            add("Close", x, height - 26, 300, this::onClose);

            if (tab == 5) {
                toggle("Big money effects", "on", x + 50, 34, 200);
                for (int tier = 0; tier < 3; tier++) {
                    addRenderableWidget(new AmountBar(tier, x, 58 + tier * 22, 300));
                }
                add("Power: " + Effects.POWER[effects.power()], x, 124, 148, () -> {
                    effects.set("power", (effects.power() + 1) % Effects.POWER.length);
                    rebuildWidgets();
                });
                add("Duration: " + effects.seconds() + " sec", x + 152, 124, 148, () -> {
                    effects.set("seconds", effects.seconds() >= 10 ? 3 : effects.seconds() + 1);
                    rebuildWidgets();
                });
                toggle("Confetti", "confetti", x, 146, 98);
                toggle("Fireworks", "fireworks", x + 101, 146, 98);
                toggle("Gold rain", "gold", x + 202, 146, 98);
                toggle("Flash", "flash", x, 168, 148);
                toggle("Sound", "sound", x + 152, 168, 148);
                String[] tests = {"Test BIG", "Test MEGA", "Test LEGEND"};
                for (int i = 0; i < 3; i++) {
                    int tier = i;
                    add(tests[i], x + i * 101, height - 50, 98, () -> {
                        double amount = effects.testAmount(tier);
                        effects.start(tier, amount, "+$" + format(amount) + " from TestPlayer");
                    });
                }
            } else if (tab == 4) {
                EditBox id = new EditBox(font, x, 34, 300, 18, Component.literal("Spotify Client ID"));
                id.setMaxLength(64);
                id.setHint(Component.literal("Spotify Client ID"));
                id.setValue(spotify.get("client"));
                id.setResponder(text -> spotify.set("client", text));
                addRenderableWidget(id);
                add("Connect Spotify", x + 50, 58, 200, () -> {
                    if (spotify.get("client").isEmpty()) return;
                    URI page = spotify.login();
                    if (page != null) Util.getPlatform().openUri(page);
                });
                add("Move boxes on screen", x + 50, 166, 200, () -> minecraft.gui.setScreen(new MoveScreen(hud)));
                add("Previous", x, 118, 98, spotify::previous);
                add("Play / Pause", x + 101, 118, 98, spotify::playPause);
                add("Next", x + 202, 118, 98, spotify::next);
                add("Show song: " + (showSong ? "ON" : "OFF"), x + 50, 142, 200, () -> {
                    showSong = !showSong;
                    rebuildWidgets();
                });
            } else if (tab == 3) {
                field("twitch", "Twitch channel", x, 34, 50);
                field("video", "YouTube live video ID", x, 58, 50);
                EditBox key = new EditBox(font, x, 82, 300, 18, Component.literal("YouTube API key"));
                key.setMaxLength(100);
                // The saved key is never shown, so it can't leak on stream
                key.setHint(Component.literal(giveaway.get("apikey").isEmpty()
                        ? "YouTube API key" : "API key saved (paste to replace)"));
                key.setResponder(text -> { if (!text.isBlank()) giveaway.set("apikey", text); });
                addRenderableWidget(key);
                field("word", "Code word (chat: word + IGN)", x, 106, 50);
                add("Game: " + Giveaway.GAMES[giveaway.game()], x + 50, height - 74, 200, () -> {
                    giveaway.set("game", String.valueOf((giveaway.game() + 1) % Giveaway.GAMES.length));
                    rebuildWidgets();
                });
                add("Winners: " + giveaway.winners(), x, height - 50, 98, () -> {
                    giveaway.set("winners", String.valueOf(giveaway.winners() % 10 + 1));
                    rebuildWidgets();
                });
                add(giveaway.open ? "Stop entries" : "Start giveaway", x + 101, height - 50, 98, () -> {
                    if (giveaway.open) giveaway.stop(); else giveaway.start();
                    rebuildWidgets();
                });
                add("Start game", x + 202, height - 50, 98, () -> {
                    if (giveaway.entries.isEmpty()) return;
                    int winners = giveaway.winners();
                    minecraft.gui.setScreen(new RaceScreen(giveaway.race(), winners, giveaway.game()));
                });
            } else if (tab == 2) {
                add("<", x, height - 50, 40, () -> historyPage--);
                add(">", x + 260, height - 50, 40, () -> historyPage++);
            } else if (tab == 0) {
                add("Show money: " + (showMoney ? "ON" : "OFF"), x + 50, 80, 200, () -> {
                    showMoney = !showMoney;
                    rebuildWidgets();
                });
                add("Reset money", x + 50, 104, 200, () -> { earned = spent = 0; players.clear(); save(); });
                add("Move boxes on screen", x + 50, 166, 200, () -> minecraft.gui.setScreen(new MoveScreen(hud)));
                EditBox min = new EditBox(font, x + 50, 142, 200, 18, Component.literal("Confirm pay from"));
                min.setValue(String.valueOf((long) limit));
                min.setResponder(text -> {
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
                addRenderableWidget(min);
            } else if (running) {
                add("End now", x, height - 50, 148, () -> { finish(); rebuildWidgets(); });
                add("Cancel auction", x + 152, height - 50, 148, () -> {
                    running = false;
                    rebuildWidgets();
                });
            } else {
                EditBox search = new EditBox(font, x, 32, 300, 18, Component.literal("Search"));
                search.setHint(Component.literal("Search item or block..."));
                search.setResponder(this::search);
                addRenderableWidget(search);

                int rows = Math.max(1, (height - 156) / 22);
                for (int i = 0; i < rows * 2; i++) {
                    int index = i;
                    slots.add(add("", x + (i % 2) * 152, 54 + (i / 2) * 22, 148, () -> {
                        selected = found.get(page * slots.size() + index);
                    }));
                }
                add("<", x, height - 74, 40, () -> turn(-1));
                add(">", x + 260, height - 74, 40, () -> turn(1));
                EditBox min = new EditBox(font, x + 100, height - 96, 200, 18, Component.literal("Minimum bid"));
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
                addRenderableWidget(new TimeBar(x, height - 50, 148));
                add("Start auction", x + 152, height - 50, 148, () -> { start(); rebuildWidgets(); });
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

        // Draws our own flat style on top of the normal grey buttons and sliders
        void paintWidgets(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
            for (var child : children()) {
                if (!(child instanceof AbstractWidget widget) || !widget.visible) continue;
                boolean slider = widget instanceof AbstractSliderButton;
                if (!slider && !(widget instanceof Button)) continue;
                int x = widget.getX(), y = widget.getY(), w = widget.getWidth(), h = widget.getHeight();
                boolean hover = widget.isFocused()
                        || (mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h);
                String label = widget.getMessage().getString();
                boolean openTab = y == 8 && !widget.active;
                int back = hover ? 0xFF343456 : 0xFF222238;
                int edge = hover ? 0xFFFFD700 : 0xFF3C3C5C;
                int ink = 0xFFE8E8F0;
                if (openTab) {
                    back = edge = 0xFFFFD700;
                    ink = 0xFF14141F;
                } else if (label.startsWith("Start") || label.startsWith("Connect")) {
                    back = hover ? 0xFF2E9E57 : 0xFF227A43;
                } else if (label.startsWith("Reset") || label.startsWith("Cancel") || label.startsWith("Stop")) {
                    back = hover ? 0xFFB04048 : 0xFF86303A;
                }
                int slot = slots.indexOf(widget);
                if (slot >= 0) {
                    int n = page * slots.size() + slot;
                    if (n < found.size() && found.get(n) == selected) edge = 0xFFFFD700;
                }
                graphics.fill(x, y, x + w, y + h, back);
                if (slider) {
                    double at = widget instanceof AmountBar bar ? bar.at() : widget instanceof TimeBar time ? time.at() : 0;
                    int knob = x + (int) (at * (w - 4));
                    graphics.fill(x, y, knob + 2, y + h, 0x60FFD700);
                    graphics.fill(knob, y, knob + 4, y + h, 0xFFFFD700);
                }
                frame(graphics, x, y, w, h, edge);
                if (label.endsWith(": ON")) graphics.fill(x + 1, y + 1, x + 4, y + h - 1, 0xFF55FF55);
                if (label.endsWith(": OFF")) graphics.fill(x + 1, y + 1, x + 4, y + h - 1, 0xFFFF5555);
                // Item buttons keep room for the icon on the left
                int icon = slot >= 0 ? 18 : 0;
                String shown = font.plainSubstrByWidth(label, w - icon - 4);
                graphics.centeredText(font, shown, x + icon + (w - icon) / 2, y + (h - 8) / 2, ink);
            }
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            int mid = width / 2;
            int left = mid - 158;
            // Soft shadow, panel, darker tab bar and footer
            graphics.fill(left - 3, 0, left + 319, height, 0x60000000);
            graphics.fillGradient(left, 1, left + 316, height - 2, 0xF2161625, 0xF20A0A12);
            graphics.fill(left, 1, left + 316, 31, 0xFF0E0E19);
            graphics.fill(left, height - 29, left + 316, height - 2, 0xFF0E0E19);
            graphics.fill(left, 31, left + 316, 32, 0x50FFD700);
            graphics.fill(left, height - 30, left + 316, height - 29, 0x50FFD700);
            frame(graphics, left, 1, 316, height - 3, 0xA0FFD700);
            if (left > 90) {
                graphics.text(font, "OXON CLIENT", 8, 10, 0xFFFFD700);
                graphics.fill(8, 21, 8 + font.width("OXON CLIENT"), 22, 0x80FFD700);
            }
            if (tab == 0) {
                card(graphics, mid - 150, 34, 98, 38, 0xFF55FF55);
                card(graphics, mid - 49, 34, 98, 38, 0xFFFF5555);
                card(graphics, mid + 52, 34, 98, 38, 0xFFFFD700);
            } else if (tab == 1 && running) {
                card(graphics, mid - 130, 32, 260, 70, 0xFFFFD700);
            } else if (tab == 4) {
                card(graphics, mid - 150, 82, 300, 32, 0xFF1DB954);
            } else if (tab == 3) {
                card(graphics, mid - 130, 127, 260, 37, 0xFF9146FF);
            }
            super.extractRenderState(graphics, mouseX, mouseY, delta);
            paintWidgets(graphics, mouseX, mouseY);
            graphics.text(font, "v6", 4, height - 12, 0xFFAAAAAA);
            if (tab == 4) {
                String song = spotify.song.isEmpty() ? "No song" : font.plainSubstrByWidth(spotify.song, 290);
                graphics.centeredText(font, song, mid, 89, 0xFF1DB954);
                graphics.centeredText(font, spotify.status, mid, 101, 0xFFAAAAAA);
            } else if (tab == 3) {
                graphics.centeredText(font, "Twitch: " + giveaway.twitchStatus + " | YouTube: " + giveaway.youtubeStatus,
                        mid, 130, 0xFFAAAAAA);
                graphics.centeredText(font, "Entries: " + giveaway.entries.size(), mid, 142, 0xFFFFFFFF);
                if (!giveaway.get("word").isEmpty()) {
                    graphics.centeredText(font, "Join by typing: " + giveaway.get("word") + " YourIGN", mid, 154, 0xFF55FFFF);
                }
            } else if (tab == 2) {
                List<String> names = new ArrayList<>(players.keySet());
                int rows = Math.max(1, (height - 100) / 12);
                int pages = Math.max(1, (names.size() + rows - 1) / rows);
                historyPage = Math.floorMod(historyPage, pages);
                if (names.isEmpty()) graphics.centeredText(font, "No payments this session", mid, 40, 0xFFAAAAAA);
                for (int i = historyPage * rows; i < Math.min(names.size(), (historyPage + 1) * rows); i++) {
                    double[] p = players.get(names.get(i));
                    int rowY = 34 + (i - historyPage * rows) * 12;
                    graphics.fill(mid - 150, rowY, mid + 150, rowY + 11, i % 2 == 0 ? 0x40FFFFFF : 0x20FFFFFF);
                    graphics.centeredText(font, names.get(i) + "  in $" + format(p[0]) + "  out $" + format(p[1]),
                            mid, 36 + (i - historyPage * rows) * 12, 0xFFFFFFFF);
                }
            } else if (tab == 0) {
                graphics.centeredText(font, "Warn on /pay from (e.g. 500k, 0 = off):", mid, 130, 0xFFAAAAAA);
                if (!unread.isEmpty()) {
                    graphics.centeredText(font, "Not counted: " + font.plainSubstrByWidth(unread, 240), mid, 190, 0xFF888888);
                }
                graphics.centeredText(font, "EARNED", mid - 101, 41, 0xFFAAAAAA);
                graphics.centeredText(font, "$" + format(earned), mid - 101, 55, 0xFF55FF55);
                graphics.centeredText(font, "SPENT", mid, 41, 0xFFAAAAAA);
                graphics.centeredText(font, "$" + format(spent), mid, 55, 0xFFFF5555);
                graphics.centeredText(font, "PROFIT", mid + 101, 41, 0xFFAAAAAA);
                graphics.centeredText(font, "$" + format(earned - spent), mid + 101, 55,
                        earned >= spent ? 0xFF55FF55 : 0xFFFF5555);
            } else if (running) {
                graphics.item(new ItemStack(selected), mid - 8, 36);
                graphics.centeredText(font, itemName() + " - " + secondsLeft() + "s left", mid, 58, 0xFFFFFF55);
                graphics.centeredText(font, leader == null ? "No bids yet" + (minBid > 0 ? " (min $" + format(minBid) + ")" : "")
                        : "Leader: " + leader + " $" + format(highest), mid, 72, 0xFFFFFFFF);
                graphics.centeredText(font, "Players bid with /pay. Refund the losers!", mid, 90, 0xFFAAAAAA);
            } else {
                for (int i = 0; i < slots.size(); i++) {
                    int n = page * slots.size() + i;
                    if (n < found.size()) {
                        graphics.item(new ItemStack(found.get(n)), slots.get(i).getX() + 2, slots.get(i).getY() + 2);
                    }
                }
                graphics.text(font, "Minimum bid:", mid - 150, height - 91, 0xFFAAAAAA);
                graphics.centeredText(font, "Selected: " + itemName(), mid, height - 72, 0xFF55FFFF);
                graphics.centeredText(font, result, mid, height - 61, 0xFFFFFF55);
            }
            effects.draw(graphics);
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
            return m.matches() ? new Payment(false, "", amount(m.group("amount")), tax(m)) : null;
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
}
