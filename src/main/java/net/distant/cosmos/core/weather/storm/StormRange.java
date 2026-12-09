package net.distant.cosmos.core.weather.storm;

import net.minecraft.server.level.ServerLevel;

// how far out a storm stays alive and is sent to players. far terrain mods (voxy, distant horizons) show land
// well past the render distance, so a storm the player walked away from should still stand on the horizon.
// the client only draws it as far as its own terrain reaches (see StormRenderHandler), so without a lod mod
// nothing changes on screen
public final class StormRange {
    public static final double FAR_BLOCKS = 600.0;

    private StormRange() {}

    // never less than the vanilla view distance
    public static double far(ServerLevel serverLevel) {
        return Math.max(serverLevel.getServer().getPlayerList().getViewDistance() * 16.0, FAR_BLOCKS);
    }
}
