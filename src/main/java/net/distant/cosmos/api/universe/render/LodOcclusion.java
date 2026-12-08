package net.distant.cosmos.api.universe.render;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

// lets a far-terrain (lod) mod tell cosmos where its terrain is when that terrain is not in minecraft's depth buffer
// (for example voxy or distant horizons under a shader pack keep their depth in their own buffer).
// the lens flare checks this depth too, so a star behind far terrain gets no flare.
// cosmos itself has no dependency on any lod mod: with no source set, only minecraft's depth is used
@OnlyIn(Dist.CLIENT)
public final class LodOcclusion {

    public interface Source {
        // gl id of a screen-sized depth texture holding the far terrain this frame, 0 when there is none
        int depthTexture();

        // the value that texture holds where there is no far terrain (its clear depth)
        float clearDepth();
    }

    private static volatile Source source;

    private LodOcclusion() {
    }

    public static void setSource(Source newSource) {
        source = newSource;
    }

    public static Source source() {
        return source;
    }
}
