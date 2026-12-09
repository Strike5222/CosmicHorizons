package net.distant.cosmos.core.client.render.universe.sky.atmosphere;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

// how far the terrain fog reaches: the vanilla render distance, or further when a lod mod (distant horizons, voxy)
// draws terrain past it. takes the furthest one so the fog never goes solid in front of visible lod terrain
@OnlyIn(Dist.CLIENT)
public final class LodFogRange {

    private LodFogRange() {
    }

    public static float fogDistance(float vanillaRenderDistanceBlocks) {
        return Math.max(DistantHorizonsFogRange.fogDistance(vanillaRenderDistanceBlocks),
                VoxyFogRange.fogDistance(vanillaRenderDistanceBlocks));
    }
}
