package net.distant.cosmos.core.weather.storm;

import net.distant.cosmos.CosmosCompat;
import net.minecraft.server.level.ServerLevel;

// how far out a storm stays alive and is sent to players. far terrain mods (voxy, distant horizons) show land
// well past the render distance, so a storm the player walked away from should still stand on the horizon.
// without one of those mods nothing past the render distance is drawn, so the original (vanilla) ranges are kept
// and the server does no extra work. the client only draws a storm as far as its own terrain reaches
// (see StormRenderHandler)
public final class StormRange {
    public static final double FAR_BLOCKS = 600.0;
    // in singleplayer the client's mods are in the same mod list; on a dedicated server only server-side lod mods count
    private static final boolean LOD_TERRAIN = CosmosCompat.Voxy || CosmosCompat.DistantHorizons;
    private static final double VANILLA_DESPAWN_BLOCKS = 450.0;

    private StormRange() {}

    // players this close get the storm sent to them
    public static double sync(ServerLevel serverLevel) {
        double view = serverLevel.getServer().getPlayerList().getViewDistance() * 16.0;
        return LOD_TERRAIN ? Math.max(view, FAR_BLOCKS) : view;
    }

    // a storm watched from this close keeps its chunks loaded
    public static double hold(ServerLevel serverLevel) {
        return LOD_TERRAIN ? sync(serverLevel) : CosmosStormManager.range(serverLevel);
    }

    // a storm with no player this close despawns
    public static double despawn() {
        return LOD_TERRAIN ? FAR_BLOCKS + 50.0 : VANILLA_DESPAWN_BLOCKS;
    }
}
