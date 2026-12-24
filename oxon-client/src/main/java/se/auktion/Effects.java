package se.auktion;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Big money effects: confetti, fireworks, raining gold and a huge title. */
class Effects {
    static final String[] POWER = {"Low", "Medium", "INSANE"};
    private static final int[] COLORS = {0xFFFF5555, 0xFF55FF55, 0xFF55AAFF, 0xFFFFFF55, 0xFFFF55FF, 0xFFFFAA00};

    private final Properties settings = new Properties();
    private final Path file;
    private long startedAt, endsAt;
    private String text = "";
    private int level;
    private double boost; // 0 at the tier's minimum, 1 when it reaches the next tier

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
        startedAt = now;
        endsAt = now + (seconds() + tier * 3) * 1000L + (long) (boost * 3000);
        var player = Minecraft.getInstance().player;
        if (!is("sound") || player == null) return;
        player.playSound(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
        if (tier >= 1) player.playSound(SoundEvents.TOTEM_USE, 0.8f, 1f);
        if (tier >= 2) player.playSound(SoundEvents.ENDER_DRAGON_DEATH, 0.6f, 1.2f);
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
        double strength = power() + 1 + level * 2 + boost * 2;
        var font = Minecraft.getInstance().font;

        // One soft flash that fades out, never a strobe
        if (is("flash") && time < 700) {
            int alpha = (int) Math.min(100, (700 - time) / 700.0 * 25 * strength);
            graphics.fill(0, 0, w, h, (alpha << 24) | 0xFFD700);
        }
        if (level >= 1) rays(graphics, time, w, h);
        if (is("fireworks")) {
            for (int burst = 0; burst < (int) (strength * 2); burst++) {
                long age = (time + burst * 397L) % 1400;
                long round = (time + burst * 397L) / 1400;
                int cx = (int) Math.floorMod(round * 131 + burst * 89, w);
                int cy = (int) Math.floorMod(round * 71 + burst * 53, h / 2) + 20;
                double radius = 70 * Math.sin(age / 1400.0 * Math.PI / 2);
                int color = COLORS[(int) ((round + burst) % COLORS.length)];
                for (int k = 0; k < 24; k++) {
                    int px = cx + (int) (Math.cos(k * Math.PI / 12) * radius);
                    int py = cy + (int) (Math.sin(k * Math.PI / 12) * radius + age * age / 60000.0);
                    int size = age < 900 ? 3 : 1;
                    graphics.fill(px, py, px + size, py + size, color);
                }
            }
        }
        if (is("confetti")) {
            for (int i = 0; i < (int) (strength * 80); i++) {
                int x = Math.floorMod(i * 137 + (int) (Math.sin(time / 250.0 + i) * 12), w);
                int y = Math.floorMod((int) (time / (4 + i % 5)) + i * 43, h);
                graphics.fill(x, y, x + 3, y + 2 + i % 3, COLORS[i % COLORS.length]);
            }
        }
        if (is("gold")) {
            ItemStack[] loot = {new ItemStack(Items.GOLD_INGOT), new ItemStack(Items.EMERALD), new ItemStack(Items.DIAMOND)};
            for (int i = 0; i < (int) (strength * 15); i++) {
                int x = Math.floorMod(i * 211, w);
                int y = Math.floorMod((int) (time / (5 + i % 4)) + i * 67, h);
                graphics.item(loot[i % 3], x, y);
            }
        }

        if (level == 2) legendary(graphics, time, w, h);

        // Huge bouncing title
        float scale = 2.8f + level * 0.8f + power() * 0.3f + (float) boost * 0.7f + (float) Math.sin(time / 120.0) * 0.25f;
        int color = COLORS[(int) (time / 250 % COLORS.length)];
        graphics.pose().pushMatrix();
        graphics.pose().translate(w / 2f, h / 3f);
        graphics.pose().scale(scale, scale);
        graphics.centeredText(font, TIERS[level], 0, -8, color);
        graphics.pose().popMatrix();
        graphics.pose().pushMatrix();
        graphics.pose().translate(w / 2f, h / 3f + 24);
        graphics.pose().scale(1.8f, 1.8f);
        graphics.centeredText(font, text, 0, 0, 0xFFFFFFFF);
        graphics.pose().popMatrix();
    }
}
