package net.distant.cosmos.core.client.render.universe.sky.atmosphere;

import net.distant.cosmos.api.universe.data.sky.SkyAtmosphere;
import net.distant.cosmos.api.universe.data.weather.Aurora;
import net.distant.cosmos.api.universe.registry.post.CosmosPostEffect;
import net.distant.cosmos.api.universe.render.CosmosRenderer;
import net.distant.cosmos.api.universe.render.RenderData;
import net.distant.cosmos.api.universe.render.TerrainFog;
import net.distant.cosmos.core.client.render.universe.sky.SkySettings;
import net.distant.cosmos.core.client.render.weather.aurora.AuroraRenderer;
import net.distant.cosmos.core.client.weather.storm.StormSky;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.FogType;
import net.soul.shade.api.shader.effect.SoulPostEffect;
import net.soul.shade.api.storage.shader.post.effect.SoulPostEffectStorage;
import net.soul.shade.api.uniform.SoulUniformMap;
import org.joml.Matrix4f;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;

public class SkyAtmosphereRenderer implements CosmosRenderer {

    private static final float FOG_START = 0.875f;
    private static final float TILT_STRENGTH= 0.18f;
    private static final float AURORA_GLOW = 0.5f;
    private static final float FADE_OFF= 0.002f;
    private static final float FOG_END = 0.999f;
    private static final int SKY_REGION_GRID = 17;
    // extra room (in sin of the angle) under the line where the ground is guaranteed to cover the sky
    private static final float SKY_REGION_MARGIN = 0.03f;
    // below this sun height the lut is pure night colour (it is fully night under -0.28, the rest is room for the lut filtering)
    private static final float PURE_NIGHT_SUN_Y = -0.31f;

    private final Matrix4f invProjView = new Matrix4f();
    private final Matrix4f lastProjection = new Matrix4f();
    private final Matrix4f lastView = new Matrix4f();
    private boolean invProjViewValid;
    private final Vector3f unprojectX = new Vector3f();
    private final Vector3f unprojectY = new Vector3f();
    private final Vector3f unprojectZ = new Vector3f();
    private final Vector3f unprojectW = new Vector3f();
    private final Vector3f unprojectDenom = new Vector3f();
    private final Vector3f fogParams = new Vector3f();
    private final Vector3f depthCull = new Vector3f();
    private final Vector2f sunFlat = new Vector2f();
    private final Vector3f auroraLow = new Vector3f();
    private final Vector3f auroraHigh = new Vector3f();
    private final Vector2f auroraDirA = new Vector2f();
    private final Vector2f auroraDirB = new Vector2f();

    private final SoulUniformMap lutUniforms = new SoulUniformMap();
    private final SoulUniformMap atmosphereUniforms = new SoulUniformMap();
    private final SoulUniformMap terrainUniforms = new SoulUniformMap();
    private final SoulUniformMap ambientUniforms = new SoulUniformMap();


    private SoulPostEffect effect;
    private final SkyPassTimer passTimer = SkyPassTimer.SHARED;
    private SkyAtmosphere baked;
    private boolean rendered;
    private float fade = 1f;
    private float auroraBlend;
    // screen rect (framebuffer pixels) where the sky can still be seen, filled by findSkyRegion
    private int skyRegionX, skyRegionY, skyRegionWidth, skyRegionHeight;
    private final Vector4f regionNear = new Vector4f();
    private final Vector4f regionFar = new Vector4f();

    public void beginFrame(){
        rendered = false;
        TerrainFog.clear();
    }

    public void setFade(float fade) {
        this.fade = fade;
    }

    public void prepare(SkyAtmosphere atmosphere) {
        // only warms the lut up. the nearest planet is not always the host, so baking here every frame
        // fought renderSky over the lut and redid it twice per frame
        if (baked == null) bakeIfNeeded(atmosphere);
    }
    public void setAurora(Aurora aurora, float blend, float phase) {
        auroraBlend = aurora == null ? 0f : blend;
        if(aurora == null || blend <= 0f) {
            atmosphereUniforms.setFloat("AuroraBlend", 0f);
            return;
        }

        float strength= blend * AURORA_GLOW;

        atmosphereUniforms.setFloat("AuroraBlend", blend);
        atmosphereUniforms.setVec3("AuroraLow", auroraLow.set(aurora.bottom).mul(strength));
        atmosphereUniforms.setVec3("AuroraHigh", auroraHigh.set(aurora.top).mul(strength));
        atmosphereUniforms.setVec2("AuroraDirA", auroraDirA.set(Mth.cos(AuroraRenderer.HEADING_A),Mth.sin(AuroraRenderer.HEADING_A)));
        atmosphereUniforms.setVec2("AuroraDirB", auroraDirB.set(Mth.cos(AuroraRenderer.HEADING_B), Mth.sin(AuroraRenderer.HEADING_B)));
        atmosphereUniforms.setFloat("AuroraPhase", phase);
    }

    public void renderSky(RenderData skyFrameData, SkyAtmosphere atmosphere, Vector3f sunDirection) {
        if(!SkySettings.atmosphere() || submerged() || fade <= FADE_OFF) return;
        bakeIfNeeded(atmosphere);

        float flatLen = Mth.sqrt(sunDirection.x * sunDirection.x + sunDirection.z * sunDirection.z);
        if (flatLen > 1e-4f) sunFlat.set(sunDirection.x / flatLen, sunDirection.z / flatLen);
        else sunFlat.set(0f, 0f);

        atmosphereUniforms.setFloat("AtmosphereFade", 1f);
        atmosphereUniforms.setVec3("SunDir", sunDirection);
        atmosphereUniforms.setVec2("SunFlat", sunFlat);
        // tilt is strongest with the sun near the horizon
        atmosphereUniforms.setFloat("TiltFactor", Mth.clamp(1f - Math.abs(sunDirection.y) * 2f, 0f, 1f)*TILT_STRENGTH);
        unproject(skyFrameData, atmosphereUniforms);

        Minecraft minecraftClient=Minecraft.getInstance();
        if (minecraftClient.level != null) StormSky.update(minecraftClient.level, minecraftClient.gameRenderer.getMainCamera().getPosition(), skyFrameData.partialTick);
        atmosphereUniforms.setFloat("StormBlend", StormSky.blend());
        atmosphereUniforms.setFloat("StormFlash", StormSky.flash());
        atmosphereUniforms.setVec3("StormColor", StormSky.color());

        shade("atmosphere", atmosphereUniforms);

        // the atmosphere pass still runs (terrain fog reads it), but when the sky adds exactly nothing the full screen add is skipped
        if (!addsNothing(atmosphere, sunDirection) && findSkyRegion(skyFrameData)) {
            ambientUniforms.setFloat("AmbientFade", fade);
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(skyRegionX, skyRegionY, skyRegionWidth, skyRegionHeight);
            shade("fog_ambient", ambientUniforms);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }
        rendered = true;
    }

    @Override
    public void afterWeather(RenderData skyFrameData) {
        if(!rendered || !SkySettings.atmosphere()) return;
        unproject(skyFrameData, terrainUniforms);

        float terrainFogDistance = LodFogRange.fogDistance(skyFrameData.renderDistance);
        float fogStart = terrainFogDistance * Mth.lerp(1f-fade, FOG_START, FOG_END);
        // x = start squared, y = start, z = 1 / fog range
        fogParams.set(fogStart * fogStart, fogStart, 1f / (terrainFogDistance - fogStart));
        terrainUniforms.setVec3("FogParams", fogParams);
        terrainUniforms.setVec3("DepthCull", depthCullFor(skyFrameData.projMatNormal));
        shade("fog_terrain", terrainUniforms);
        publishFog();
    }

    // hands this frame's terrain fog to TerrainFog, for shader pack compat that redraws it over the finished frame
    private void publishFog() {
        var atmosphereFragment = effect().getFragment("atmosphere");
        if (atmosphereFragment == null || atmosphereFragment.getFBO() == null) return;
        TerrainFog.publish(atmosphereFragment.getFBO().getColorTexture(), fogParams, invProjView);
    }

    @Override
    public void onReload(RenderData skyFrameData) {
        baked= null;
        effect = null;
        invProjViewValid = false;
        rendered = false;
    }

    private void unproject(RenderData skyFrameData, SoulUniformMap uniforms) {
        // xyz of each column of the inverse go in X / Y / Z / W, the w row is Denom. cursed but the shader wants it split
        // renderSky and afterWeather ask in the same frame with the same matrices, invert once
        if (!invProjViewValid || !lastProjection.equals(skyFrameData.projMatNormal) || !lastView.equals(skyFrameData.viewMatNoTranslation)) {
            lastProjection.set(skyFrameData.projMatNormal);
            lastView.set(skyFrameData.viewMatNoTranslation);
            invProjView.set(lastProjection).mul(lastView).invert();
            invProjViewValid = true;
        }

        uniforms.setVec3("UnprojectX", unprojectX.set(invProjView.m00(), invProjView.m01(), invProjView.m02()));
        uniforms.setVec3("UnprojectY", unprojectY.set(invProjView.m10(), invProjView.m11(), invProjView.m12()));
        uniforms.setVec3("UnprojectZ", unprojectZ.set(invProjView.m20(), invProjView.m21(), invProjView.m22()));
        uniforms.setVec3("UnprojectW", unprojectW.set(invProjView.m30(), invProjView.m31(), invProjView.m32()));
        uniforms.setVec3("UnprojectDenom", unprojectDenom.set(invProjView.m03(), invProjView.m13(), invProjView.m23()));
        uniforms.setFloat("UnprojectDenomW", invProjView.m33());
    }

    // lets the fog shader skip near pixels from the depth alone. only valid for a plain perspective matrix, anything else turns it off (z = 0)
    private Vector3f depthCullFor(Matrix4f projection) {
        boolean plainPerspective = projection.m23() == -1f && projection.m33() == 0f && projection.m03() == 0f && projection.m13() == 0f
                && Math.abs(projection.m00()) > 1e-4f && Math.abs(projection.m11()) > 1e-4f;
        if (!plainPerspective) return depthCull.set(0f, 0f, 0f);

        // widest a ray can lean away from straight ahead, with a bit of room for jitter and rounding
        float tanX = (1f + Math.abs(projection.m20())) / Math.abs(projection.m00());
        float tanY = (1f + Math.abs(projection.m21())) / Math.abs(projection.m11());
        float rayScale = Mth.sqrt(1f + tanX * tanX + tanY * tanY) * 1.02f;
        return depthCull.set(projection.m22(), projection.m32(), rayScale);
    }

    // the ambient add is drawn before the terrain, so everything that ends up behind loaded ground is wasted work.
    // a ray that points further below the horizon than the camera height / fog distance allows hits the ground inside the fog range,
    // so only the part of the screen above that line needs the sky. looks at a grid of rays so roll and fov are free. false = no sky on screen at all
    private boolean findSkyRegion(RenderData skyFrameData) {
        Minecraft minecraftClient = Minecraft.getInstance();
        int screenWidth = minecraftClient.getMainRenderTarget().width;
        int screenHeight = minecraftClient.getMainRenderTarget().height;
        skyRegionX = 0;
        skyRegionY = 0;
        skyRegionWidth = screenWidth;
        skyRegionHeight = screenHeight;
        if (minecraftClient.level == null || !invProjViewValid) return true;

        // only distant horizons widens this: it generates terrain out to its range. voxy only shows chunks the player
        // has visited, so assuming terrain out to its fog end left the sky below the horizon unpainted (black) past the
        // visited area and in gaps. the fill is drawn before terrain, which covers it, so a bigger region is never wrong
        float fogRange = DistantHorizonsFogRange.fogDistance(skyFrameData.renderDistance);
        float heightAboveBottom = (float) Math.max(skyFrameData.cameraPositionD.y - minecraftClient.level.getMinBuildHeight(), 0.0);
        if (fogRange <= 0f) return true;
        float lowestSkyY = -(heightAboveBottom / Mth.sqrt(heightAboveBottom * heightAboveBottom + fogRange * fogRange) + SKY_REGION_MARGIN);
        if (lowestSkyY <= -1f) return true;

        int minPixelX = Integer.MAX_VALUE, minPixelY = Integer.MAX_VALUE, maxPixelX = -1, maxPixelY = -1;
        for (int row = 0; row < SKY_REGION_GRID; row++) {
            for (int column = 0; column < SKY_REGION_GRID; column++) {
                float ndcX = -1f + 2f * column / (SKY_REGION_GRID - 1);
                float ndcY = -1f + 2f * row / (SKY_REGION_GRID - 1);
                invProjView.transform(ndcX, ndcY, -1f, 1f, regionNear);
                invProjView.transform(ndcX, ndcY, 1f, 1f, regionFar);
                float dirX = regionFar.x / regionFar.w - regionNear.x / regionNear.w;
                float dirY = regionFar.y / regionFar.w - regionNear.y / regionNear.w;
                float dirZ = regionFar.z / regionFar.w - regionNear.z / regionNear.w;
                float dirLength = Mth.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
                if (!(dirLength > 0f)) return true;
                if (dirY / dirLength < lowestSkyY) continue;

                int pixelX = Math.round((ndcX * 0.5f + 0.5f) * screenWidth);
                int pixelY = Math.round((ndcY * 0.5f + 0.5f) * screenHeight);
                minPixelX = Math.min(minPixelX, pixelX);
                maxPixelX = Math.max(maxPixelX, pixelX);
                minPixelY = Math.min(minPixelY, pixelY);
                maxPixelY = Math.max(maxPixelY, pixelY);
            }
        }
        if (maxPixelX < 0) return false;

        // one grid cell of room on every side
        int cellWidth = screenWidth / (SKY_REGION_GRID - 1) + 1;
        int cellHeight = screenHeight / (SKY_REGION_GRID - 1) + 1;
        int left = Math.max(minPixelX - cellWidth, 0);
        int bottom = Math.max(minPixelY - cellHeight, 0);
        int right = Math.min(maxPixelX + cellWidth, screenWidth);
        int top = Math.min(maxPixelY + cellHeight, screenHeight);
        skyRegionX = left;
        skyRegionY = bottom;
        skyRegionWidth = right - left;
        skyRegionHeight = top - bottom;
        return skyRegionWidth > 0 && skyRegionHeight > 0;
    }

    // night with a black night colour and no aurora / storm: every pixel of the atmosphere is 0, adding it is a no-op
    private boolean addsNothing(SkyAtmosphere atmosphere, Vector3f sunDirection) {
        if (sunDirection.y > PURE_NIGHT_SUN_Y || auroraBlend > 0f) return false;
        if (StormSky.blend() > 0.001f || StormSky.flash() > 0f) return false;
        return atmosphere.nightColor.x <= 0f && atmosphere.nightColor.y <= 0f && atmosphere.nightColor.z <= 0f;
    }

    private boolean submerged(){
        return Minecraft.getInstance().gameRenderer.getMainCamera().getFluidInCamera() != FogType.NONE;
    }
    // todo reload, no idea if this one gets rebuilt
    private SoulPostEffect effect(){
        if (effect == null) effect = SoulPostEffectStorage.getEffect("cosmos", CosmosPostEffect.SKY_ATMOSPHERE.path());
        return effect;
    }
    private void bakeIfNeeded(SkyAtmosphere atmosphere) {
        if (baked == atmosphere) return;

        lutUniforms.setVec3("DayColor", atmosphere.dayColor);
        lutUniforms.setVec3("NightColor", atmosphere.nightColor);
        lutUniforms.setVec3("GlowColor", atmosphere.glowColor);
        lutUniforms.setVec3("HazeColor", atmosphere.hazeColor);
        lutUniforms.setFloat("Density", atmosphere.density);
        shade("lut", lutUniforms);
        baked= atmosphere;
    }
    private void shade(String name, SoulUniformMap uniforms) {
        SoulPostEffect skyEffect = effect();
        passTimer.time(name, () -> skyEffect.getFragment(name).setUniformMap(uniforms).shade(skyEffect.getFragmentRegistry()));
    }
}