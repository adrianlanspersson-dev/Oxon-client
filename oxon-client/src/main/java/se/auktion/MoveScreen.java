package se.auktion;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** Drag the boxes to where you want them. */
class MoveScreen extends Screen {
    private static final String[] NAMES = {"$ Money", "Auction", "Spotify song"};
    private static final Item[] ICONS = {Items.EMERALD, Items.DIAMOND, Items.JUKEBOX};
    private static final int[] COLORS = {0xFF55FF55, 0xFFFFD700, 0xFF1DB954};

    private final Hud hud;
    private int dragged = -1;
    private double grabX, grabY;

    MoveScreen(Hud hud) {
        super(Component.literal("Move boxes"));
        this.hud = hud;
    }

    @Override
    protected void init() {
        addRenderableWidget(Button.builder(Component.literal("Reset positions"), b -> hud.reset())
                .bounds(width / 2 - 102, height / 2, 100, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose())
                .bounds(width / 2 + 2, height / 2, 100, 20).build());
    }

    private int boxX(int box) {
        return (int) Math.round(hud.positions[box][0] * (width - Hud.width(font, NAMES[box])));
    }

    private int boxY(int box) {
        return (int) Math.round(hud.positions[box][1] * (height - Hud.HEIGHT));
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        for (int box = NAMES.length - 1; box >= 0; box--) {
            int x = boxX(box);
            int y = boxY(box);
            if (event.x() >= x && event.x() < x + Hud.width(font, NAMES[box])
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
        int w = Hud.width(font, NAMES[dragged]);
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
        for (int box = 0; box < NAMES.length; box++) {
            hud.draw(graphics, font, box, ICONS[box], NAMES[box], COLORS[box]);
        }
    }
}
