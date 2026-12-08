package net.distant.cosmos.core.client.render.universe.sky.atmosphere;

import net.distant.cosmos.CosmosCompat;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

// same idea as DistantHorizonsFogRange but for voxy: past the vanilla render distance there is voxy lod terrain,
// so the terrain fog has to reach out further instead of ending (and going solid) at the vanilla distance.
// unlike distant horizons, voxy does not generate terrain: it only shows chunks the player has visited, so its lod
// render distance (up to 32768 blocks) says nothing about where terrain really is. using it made the fog almost
// invisible and left the sky below the horizon unpainted (black) past the edge of the visited area.
// so this uses voxy's own fog end instead (sky fog distance x fog distance %, set in voxy's menu): voxy fades its lods
// out there too, so both fogs end in the same place. only when voxy's fog is switched off does it fall back to the
// lod render distance. read by name so cosmos has no dependency on voxy, anything missing falls back to vanilla
@OnlyIn(Dist.CLIENT)
final class VoxyFogRange {

    private static final String VOXY_CONFIG = "me.cortex.voxy.client.config.VoxyConfig";
    private static final long REFRESH_NANOS = 500_000_000L;
    private static final float MIN_FOG_END_BLOCKS = 16f;

    private static long lastReadNanos;
    private static float cachedLodDistanceBlocks;
    private static boolean apiBroken;
    private static Field configField;
    private static Method renderingEnabled;
    private static Method lodDistanceBlocks;
    private static Field useEnvironmentalFog;
    private static Field fogIntensity;
    private static Field skyFogDistanceChunks;
    private static Field fogDistancePercent;

    private VoxyFogRange() {
    }

    static float fogDistance(float vanillaRenderDistanceBlocks) {
        if (!CosmosCompat.Voxy || apiBroken) return vanillaRenderDistanceBlocks;

        long nowNanos = System.nanoTime();
        if (nowNanos - lastReadNanos > REFRESH_NANOS) {
            lastReadNanos = nowNanos;
            cachedLodDistanceBlocks = readLodDistanceBlocks();
        }
        return Math.max(vanillaRenderDistanceBlocks, cachedLodDistanceBlocks);
    }

    // 0 when voxy has no config yet or has rendering switched off
    private static float readLodDistanceBlocks() {
        try {
            if (configField == null) {
                Class<?> configClass = Class.forName(VOXY_CONFIG);
                configField = configClass.getField("CONFIG");
                renderingEnabled = configClass.getMethod("isRenderingEnabled");
                lodDistanceBlocks = configClass.getMethod("getLodRenderDistanceBlocks");
                useEnvironmentalFog = configClass.getField("useEnvironmentalFog");
                fogIntensity = configClass.getField("fogIntensity");
                skyFogDistanceChunks = configClass.getField("skyFogDistance");
                fogDistancePercent = configClass.getField("fogDistancePercent");
            }
            Object config = configField.get(null);
            if (config == null) return 0f;
            if (!Boolean.TRUE.equals(renderingEnabled.invoke(config))) return 0f;

            // same formula as voxy's NormalRenderPipeline uses for its own lod fog end
            if (useEnvironmentalFog.getBoolean(config) && fogIntensity.getFloat(config) > 0f) {
                float fogEnd = skyFogDistanceChunks.getInt(config) * 16f * (fogDistancePercent.getInt(config) / 100f);
                return Math.max(MIN_FOG_END_BLOCKS, fogEnd);
            }
            Object blocks = lodDistanceBlocks.invoke(config);
            return blocks instanceof Number distance ? distance.floatValue() : 0f;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError wrongShape) {
            apiBroken = true;
            return 0f;
        }
    }
}
