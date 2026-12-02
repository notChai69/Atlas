package dev.xaeromapsync;

import java.util.concurrent.CompletableFuture;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import xaero.map.gui.IRightClickableElement;
import xaero.map.gui.dropdown.rightclick.RightClickOption;

public final class AuthorOption extends RightClickOption {
    private static final String LANG = "xaeromapsync.author.";
    private final CompletableFuture<MapSync.Author> result;

    public AuthorOption(int index, IRightClickableElement target, CompletableFuture<MapSync.Author> result) {
        super(LANG + "loading", index, target);
        this.result = result;
        setActive(false);
    }

    public boolean ready() { return result.isDone(); }
    public int row() { return index; }

    @Override public Component getDisplayName() {
        if (!result.isDone()) return Component.translatable(LANG + "loading").withStyle(ChatFormatting.GRAY);
        if (result.isCompletedExceptionally()) return Component.translatable(LANG + "error").withStyle(ChatFormatting.GRAY);
        MapSync.Author entry = result.getNow(null);
        String author = entry == null ? null : entry.name();
        if (author == null) return Component.translatable(LANG + "missing").withStyle(ChatFormatting.GRAY);
        if (author.isEmpty()) return Component.translatable(LANG + "unknown").withStyle(ChatFormatting.GRAY);
        return Component.translatable(LANG + (entry.local() ? "local" : "name"), author).withStyle(ChatFormatting.AQUA);
    }

    @Override public void onAction(Screen screen) {}
}
