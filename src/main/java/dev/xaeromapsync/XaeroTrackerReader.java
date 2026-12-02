package dev.xaeromapsync;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import xaero.common.HudMod;
import xaero.hud.minimap.player.tracker.system.IRenderedPlayerTracker;
import xaero.hud.minimap.player.tracker.system.ITrackedPlayerReader;

/** Loaded only with Xaero's Minimap present: reads every player Xaero's tracker knows about. */
final class XaeroTrackerReader {
    private XaeroTrackerReader() {}

    static void collect(Map<UUID, AtlasPlayers.Position> out) {
        if (HudMod.INSTANCE == null) return;
        var manager = HudMod.INSTANCE.getRenderedPlayerTrackerManager();
        if (manager == null) return;
        for (IRenderedPlayerTracker<?> system : manager.getAllSystems()) read(system, out);
    }

    private static <P> void read(IRenderedPlayerTracker<P> system, Map<UUID, AtlasPlayers.Position> out) {
        ITrackedPlayerReader<P> reader = system.getReader();
        Iterator<P> players = system.getTrackedPlayerIterator();
        if (reader == null || players == null) return;
        while (players.hasNext()) {
            P player = players.next();
            UUID id = reader.getId(player);
            var dimension = reader.getDimension(player);
            if (id == null || dimension == null) continue;
            out.putIfAbsent(id, new AtlasPlayers.Position(id, null, reader.getX(player), reader.getY(player),
                    reader.getZ(player), dimension.identifier().toString()));
        }
    }
}
