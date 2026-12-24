package se.auktion;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ResolvableProfile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Ice boat, anvil drop or lava rising. The placing is drawn before the game starts. */
class RaceScreen extends Screen {
    static final double MILLIS = 15000;

    private record Racer(String name, ItemStack head, int place, double arrives, double phase) {}

    private final List<String> ranking;
    private final int winners;
    private final int game;
    private final List<Racer> racers = new ArrayList<>();
    private final List<ItemStack> heads = new ArrayList<>();
    private long startedAt;
    private boolean announced;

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

        // Show the best placed players that fit on screen, in random positions
        int lanes = Math.max(2, (height - 66) / 20);
        int capacity = game == 0 ? lanes : columns() * Math.max(1, (height - 62) / 36);
        int count = Math.min(capacity, ranking.size());
        Random random = new Random();
        for (int place = 0; place < count; place++) {
            String name = ranking.get(place);
            // First place crosses the line first, last place at the very end
            double arrives = 0.8 + 0.2 * place / Math.max(1, count - 1);
            if (game != 0) {
                // Anvil and lava: the last place goes out first, winners never do
                arrives = place < winners ? 2
                        : 0.15 + 0.8 * (count - 1 - place) / Math.max(1, count - 1 - winners);
            }
            racers.add(new Racer(name, head(name), place, arrives, random.nextDouble() * Math.PI * 2));
        }
        Collections.shuffle(racers);
    }

    private int columns() {
        return Math.max(1, (width - 20) / 100);
    }

    private static ItemStack head(String name) {
        ItemStack head = new ItemStack(Items.PLAYER_HEAD);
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

    private void backdrop(GuiGraphicsExtractor graphics, long elapsed) {
        int top = game == 2 ? 0xFF1A0500 : 0xFF07122B;
        int bottom = game == 2 ? 0xFF5A1800 : 0xFF2D5C8F;
        graphics.fillGradient(0, 0, width, height - 30, top, bottom);
        // Snow falls on the ice race, embers rise over the lava
        for (int i = 0; i < 70; i++) {
            int x = Math.floorMod(i * 97 + (int) (Math.sin(elapsed / 700.0 + i) * 6), width);
            int fall = (int) (elapsed / (30 + i % 4 * 10) + i * 53);
            int y = Math.floorMod(game == 2 ? -fall : fall, height - 32);
            int size = 1 + i % 2;
            graphics.fill(x, y, x + size, y + size, game == 2 ? 0xCCFFAA33 : 0x99FFFFFF);
        }
    }

    private void banner(GuiGraphicsExtractor graphics, String text) {
        int w = font.width(text) + 24;
        int x = width / 2 - w / 2;
        graphics.fill(x, 4, x + w, 19, 0xDD101018);
        frame(graphics, x, 4, w, 15, 0xFFFFD700);
        graphics.centeredText(font, text, width / 2, 8, 0xFFFFE066);
    }

    private void iceRace(GuiGraphicsExtractor graphics, double t, long elapsed) {
        int left = 10;
        int track = Math.max(50, width - 150);
        int goal = left + track + 16;
        ItemStack boat = new ItemStack(Items.OAK_BOAT);

        for (int i = 0; i < racers.size(); i++) {
            Racer r = racers.get(i);
            int y = 24 + i * 20;
            double progress = t / r.arrives();
            // Boats surge back and forth, but cross the line in the drawn order
            double position = progress >= 1 ? 1 : Math.max(0, Math.min(0.99,
                    progress + 0.08 * Math.sin(t * 12 + r.phase()) * Math.sin(Math.PI * progress)));
            int x = left + (int) (position * track);

            tile(graphics, i % 2 == 0 ? "packed_ice" : "blue_ice", left, y, goal - left, 18, 0, 16);
            frame(graphics, left, y, goal - left + 6, 18, 0xFFEAF6FF);
            // Checkered finish line
            for (int c = 0; c < 6; c++) {
                for (int d = 0; d < 2; d++) {
                    graphics.fill(goal + d * 3, y + c * 3, goal + d * 3 + 3, y + c * 3 + 3,
                            (c + d) % 2 == 0 ? 0xFFFFFFFF : 0xFF111111);
                }
            }
            // Ice spray behind moving boats
            if (progress < 1 && t > 0) {
                for (int k = 1; k <= 6; k++) {
                    int px = x - k * 4;
                    int py = y + 11 + (int) (Math.sin(elapsed / 60.0 + k + i) * 4);
                    if (px > left) graphics.fill(px, py, px + 2, py + 2, ((200 - k * 28) << 24) | 0xFFFFFF);
                }
            }
            int bob = progress < 1 ? (int) Math.round(Math.sin(elapsed / 90.0 + r.phase())) : 0;
            big(graphics, boat, x - 2, y + bob, 1.25f);
            big(graphics, r.head(), x + 1, y - 4 + bob, 0.9f);
            graphics.fill(x + 20, y + 4, x + 24 + font.width(r.name()), y + 15, 0xAA000000);
            graphics.text(font, r.name(), x + 22, y + 6, 0xFFFFFFFF);
        }
    }

    /** Anvil Drop and Lava Rising: one arena per player. */
    private void survival(GuiGraphicsExtractor graphics, double t, long elapsed) {
        int columns = Math.min(columns(), racers.size());
        int start = width / 2 - columns * 50;
        ItemStack anvil = new ItemStack(Items.ANVIL);
        for (int i = 0; i < racers.size(); i++) {
            Racer r = racers.get(i);
            int x = start + (i % columns) * 100 + 2;
            int y = 24 + (i / columns) * 36;
            boolean out = t >= r.arrives();

            tile(graphics, game == 2 ? "blackstone" : "stone_bricks", x, y, 96, 34, 0, 16);
            graphics.fill(x, y, x + 96, y + 34, 0x66000000);

            int headX = x + 40;
            // Screen shakes for a moment after an anvil hits
            double since = (t - r.arrives()) * MILLIS;
            if (game == 1 && since >= 0 && since < 300) headX += (int) (Math.sin(since / 15) * 3);

            if (!(game == 1 && out)) big(graphics, r.head(), headX, y + 14, 1.1f);

            if (game == 1) {
                double fall = (t - (r.arrives() - 0.06)) / 0.06;
                if (fall > 0) {
                    double drop = Math.min(1, fall);
                    big(graphics, anvil, headX - 2, y - 4 + (int) (drop * drop * 16), 1.35f);
                } else if (fall > -2) {
                    // Warning shadow before the anvil appears
                    graphics.fill(headX + 2, y + 31, headX + 16, y + 33, 0xAA000000);
                }
                if (since >= 0 && since < 700) {
                    for (int k = 0; k < 10; k++) {
                        int px = headX + 8 + (int) (Math.cos(k * 0.63) * since / 18);
                        int py = y + 28 - (int) (Math.abs(Math.sin(k * 0.63)) * since / 30);
                        graphics.fill(px, py, px + 2, py + 2, 0xFFBBBBBB);
                    }
                }
            } else {
                double level = Math.min(1, t / r.arrives());
                // Winners stay above the lava
                if (r.place() < winners) level = Math.min(level, 0.3);
                int lava = (int) (level * 34);
                int frameNumber = (int) (elapsed / 100 % 20);
                tile(graphics, "lava_still", x, y + 34 - lava, 96, lava, frameNumber, 320);
                graphics.fillGradient(x, Math.max(y, y + 24 - lava), x + 96, y + 34 - lava, 0x00FF6A00, 0x99FF6A00);
            }

            graphics.fill(x, y, x + 96, y + 11, 0xAA000000);
            graphics.centeredText(font, r.name(), x + 48, y + 2, out ? 0xFFFF5555 : 0xFFFFFFFF);
            boolean safe = r.place() < winners && t >= 0.95;
            if (out) graphics.text(font, "OUT", x + 74, y + 20, 0xFFFF5555);
            if (safe) graphics.text(font, "SAFE", x + 70, y + 20, 0xFF55FF55);
            frame(graphics, x, y, 96, 34, out ? 0xFFAA2222 : safe ? 0xFFFFD700 : 0xFF777777);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        long elapsed = System.currentTimeMillis() - startedAt;
        double t = Math.min(1, elapsed / MILLIS);
        backdrop(graphics, elapsed);
        if (elapsed > MILLIS + 1500) {
            results(graphics, elapsed);
            return;
        }
        banner(graphics, Giveaway.GAMES[game] + " - " + ranking.size() + " entries");
        if (game == 0) iceRace(graphics, t, elapsed);
        else survival(graphics, t, elapsed);
    }

    /** The top 10, with gold, silver and bronze plates. */
    private void results(GuiGraphicsExtractor graphics, long elapsed) {
        if (heads.isEmpty()) {
            for (String name : ranking.subList(0, Math.min(10, ranking.size()))) heads.add(head(name));
        }
        banner(graphics, "RESULTS");
        int[] medals = {0xFFFFD700, 0xFFD8D8E0, 0xFFCD7F32};
        int x = width / 2 - 90;
        for (int i = 0; i < heads.size(); i++) {
            int y = 24 + i * 16;
            int color = i < 3 ? medals[i] : 0xFFBBBBBB;
            graphics.fill(x, y, x + 180, y + 15, i < winners ? 0xDD3A2E05 : 0xCC101018);
            graphics.fill(x, y, x + 4, y + 15, color);
            if (i < winners) frame(graphics, x, y, 180, 15, 0xFFFFD700);
            graphics.text(font, "#" + (i + 1), x + 8, y + 4, color);
            graphics.item(heads.get(i), x + 30, y);
            graphics.text(font, ranking.get(i), x + 52, y + 4, 0xFFFFFFFF);
            if (i < winners) graphics.text(font, "WINNER", x + 140, y + 4, 0xFFFFD700);
        }
        // Confetti
        int[] confetti = {0xFFFF5555, 0xFF55FF55, 0xFF5599FF, 0xFFFFFF55, 0xFFFF55FF};
        for (int i = 0; i < 60; i++) {
            int cx = Math.floorMod(i * 131 + (int) (Math.sin(elapsed / 300.0 + i) * 8), width);
            int cy = Math.floorMod((int) (elapsed / (12 + i % 5 * 4)) + i * 37, height - 32);
            // Kept to the sides so it never covers the names
            if (cx < x - 4 || cx > x + 184) graphics.fill(cx, cy, cx + 3, cy + 2, confetti[i % 5]);
        }
        if (!announced) {
            announced = true;
            for (int i = 0; i < winners; i++) AuktionMod.tell((i + 1) + ". " + ranking.get(i) + " won!");
        }
    }
}
