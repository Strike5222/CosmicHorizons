package net.distant.cosmos.api.universe.render;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.joml.Matrix4f;
import org.joml.Vector3f;

// cosmos' terrain fog of the current frame, for renderers that have to redraw it themselves (a shader pack repaints
// everything cosmos draws into the scene, so a compat layer lays this fog over the finished frame instead).
// filled by the sky atmosphere every frame it draws its terrain fog, cleared at the start of each frame.
// read on the render thread only
@OnlyIn(Dist.CLIENT)
public final class TerrainFog {
    private static boolean drawn;
    private static int atmosphereTexture;
    // x = fog start squared, y = fog start, z = 1 / fog range (same as the terrain fog shader)
    private static final Vector3f params = new Vector3f();
    // inverse of projection * view without translation: ndc -> camera relative position
    private static final Matrix4f inverseProjectionView = new Matrix4f();

    private TerrainFog() {
    }

    public static void clear() {
        drawn = false;
    }

    public static void publish(int atmosphereTextureId, Vector3f fogParams, Matrix4f inverseProjView) {
        drawn = atmosphereTextureId != 0;
        atmosphereTexture = atmosphereTextureId;
        params.set(fogParams);
        inverseProjectionView.set(inverseProjView);
    }

    // true when cosmos drew terrain fog this frame
    public static boolean drawn() {
        return drawn;
    }

    // gl id of the screen-aligned atmosphere colour (the fog colour per pixel)
    public static int atmosphereTexture() {
        return atmosphereTexture;
    }

    public static Vector3f params(Vector3f dest) {
        return dest.set(params);
    }

    public static Matrix4f inverseProjectionView(Matrix4f dest) {
        return dest.set(inverseProjectionView);
    }
}
