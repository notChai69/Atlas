package dev.xaeromapsync;

import net.fabricmc.loader.api.FabricLoader;

public final class AtlasIntegrations {
    public static final boolean WORLD_MAP = compatible("xaeroworldmap", "1.47.2");
    public static final boolean MINIMAP = WORLD_MAP && compatible("xaerominimap", "26.6.2");
    public static final boolean VOXY = compatible("voxy", "0.2.20-beta");

    private AtlasIntegrations() {}

    private static boolean compatible(String mod, String version) {
        return FabricLoader.getInstance().getModContainer(mod)
                .map(found -> found.getMetadata().getVersion().getFriendlyString().equals(version)).orElse(false);
    }
}
