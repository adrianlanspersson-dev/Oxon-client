package se.auktion;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Draws the boxes on screen and remembers where the player put them. */
class Hud {
    static final int MONEY = 0, AUCTION = 1, SONG = 2;
    static final int HEIGHT = 20;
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

    static int width(Font font, String text) {
        return font.width(text) + 30;
    }

    int x(GuiGraphicsExtractor graphics, int box, int width) {
        return (int) Math.round(positions[box][0] * Math.max(0, graphics.guiWidth() - width));
    }

    int y(GuiGraphicsExtractor graphics, int box) {
        return (int) Math.round(positions[box][1] * Math.max(0, graphics.guiHeight() - HEIGHT));
    }

    void draw(GuiGraphicsExtractor graphics, Font font, int box, Item icon, String text, int color) {
        int w = width(font, text);
        int x = x(graphics, box, w);
        int y = y(graphics, box);
        graphics.fill(x, y, x + w, y + HEIGHT, 0xB0101018);
        graphics.fill(x, y, x + 2, y + HEIGHT, color);
        graphics.item(new ItemStack(icon), x + 5, y + 2);
        graphics.text(font, text, x + 25, y + 6, color);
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
