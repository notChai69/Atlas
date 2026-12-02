package dev.xaeromapsync;

import dev.xaeromapsync.MapSync.ScanPhase;
import dev.xaeromapsync.MapSync.ScanStatus;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

public final class SyncProgress {
    private static final int PANEL = 0xe610171c;
    private static final int BORDER = 0xff303c43;
    private static final int TEXT = 0xfff0f3f4;
    private static final int MUTED = 0xffadc0c8;
    private static final int TRACK = 0xff303e45;

    private SyncProgress() {}

    public static void render(GuiGraphicsExtractor graphics, int x, int y, ScanStatus status) {
        var font = Minecraft.getInstance().font;
        int accent = switch (status.phase()) {
            case FAILED -> 0xfff2837d;
            case PARTIAL, WAITING, CANCELLED -> 0xfff0bf74;
            default -> 0xff68efda;
        };
        String titleKey = status.phase() == ScanPhase.DONE && status.added() == 0 ? "current"
                : status.phase().name().toLowerCase(Locale.ROOT);
        Component title = Component.translatable("xaeromapsync.progress." + titleKey);
        Component time = timeLabel(status);
        String checked = status.total() >= 0 && !status.complete()
                ? status.checked() + "/" + status.total() : String.valueOf(status.checked());
        Component count = Component.translatable("xaeromapsync.progress.checked", checked);
        Component added = Component.translatable("xaeromapsync.progress.added", status.added());

        int width = Math.max(132, Math.max(font.width(title) + font.width(time), font.width(count) + font.width(added)) + 23);
        int right = x + width;
        int bottom = y + 31;
        graphics.fill(x, y, right, bottom, BORDER);
        graphics.fill(x + 1, y + 1, right - 1, bottom - 1, PANEL);
        graphics.fill(x, y + 1, x + 2, bottom - 1, accent);
        graphics.text(font, title, x + 7, y + 5, TEXT);
        graphics.text(font, time, right - 6 - font.width(time), y + 5, MUTED);
        graphics.text(font, count, x + 7, y + 16, MUTED);
        graphics.text(font, added, right - 6 - font.width(added), y + 16, status.added() > 0 ? accent : MUTED);

        int trackX = x + 7;
        int trackWidth = width - 13;
        int trackY = bottom - 5;
        graphics.fill(trackX, trackY, trackX + trackWidth, trackY + 2, TRACK);
        if (status.total() > 0 || status.complete()) {
            boolean finished = status.phase() == ScanPhase.DONE || status.phase() == ScanPhase.EMPTY;
            double fraction = finished ? 1 : status.total() <= 0 ? 0
                    : Math.min(status.complete() ? 1 : 0.99, (double) status.checked() / status.total());
            int fill = (int) Math.round(trackWidth * fraction);
            if (fill > 0) graphics.fill(trackX, trackY, trackX + fill, trackY + 2, accent);
        } else {
            int length = trackWidth / 4;
            long step = System.nanoTime() / 20_000_000L;
            int travel = trackWidth - length;
            int offset = travel - Math.abs((int) (step % (travel * 2)) - travel);
            graphics.fill(trackX + offset, trackY, trackX + offset + length, trackY + 2, accent);
        }
    }

    private static Component timeLabel(ScanStatus status) {
        boolean estimated = !status.complete() && status.remaining() >= 0;
        long seconds = estimated ? status.remaining() : status.seconds();
        if (seconds >= 60) {
            return Component.translatable(estimated ? "xaeromapsync.progress.eta_minutes" : "xaeromapsync.progress.minutes",
                    estimated ? (seconds + 59) / 60 : seconds / 60);
        }
        return Component.translatable(estimated ? "xaeromapsync.progress.eta_seconds" : "xaeromapsync.progress.seconds", seconds);
    }
}
