package net.distant.cosmos.core.client.render.universe.sky.flare;

import net.distant.cosmos.CosmosMod;
import net.distant.cosmos.api.universe.data.object.Star;
import net.distant.cosmos.api.universe.registry.CosmosShape;
import net.distant.cosmos.api.universe.registry.CosmosTexture;
import net.distant.cosmos.api.universe.registry.post.CosmosPostEffect;
import net.distant.cosmos.api.universe.registry.post.CosmosPostShader;
import net.distant.cosmos.api.universe.registry.shader.CosmosShader;
import net.distant.cosmos.api.universe.render.CosmosRenderer;
import net.distant.cosmos.api.universe.render.LodOcclusion;
import net.distant.cosmos.api.universe.render.RenderData;
import net.soul.shade.api.context.SoulRenderContext;
import net.soul.shade.api.frame.buffer.SoulFBO;
import net.soul.shade.api.render.soul.SoulRenderer;
import net.soul.shade.api.sampler.SoulSampler;
import net.soul.shade.api.sampler.SoulSamplerMap;
import net.soul.shade.api.sampler.SoulSamplerParameter;
import net.soul.shade.api.shader.effect.SoulPostEffect;
import net.soul.shade.api.shader.post.Fragment;
import net.soul.shade.api.shader.post.SoulPostShader;
import net.soul.shade.api.shard.Shard;
import net.soul.shade.api.state.SoulBlendMode;
import net.soul.shade.api.storage.buffer.frame.SoulFBOStorage;
import net.soul.shade.api.storage.shader.core.SoulShaderStorage;
import net.soul.shade.api.storage.shader.post.SoulPostShaderStorage;
import net.soul.shade.api.storage.shader.post.effect.SoulPostEffectStorage;
import net.soul.shade.api.uniform.SoulUniformArray;
import net.soul.shade.api.uniform.SoulUniformMap;
import net.soul.shade.api.uniform.SoulUniformType;
import net.soul.shade.impl.client.setting.ShadeGraphicsStorage;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

import java.util.ArrayList;
import java.util.List;

public class LensFlareRenderer implements CosmosRenderer {

    private static final int MAX_STARS = 8;

    // copies the vectors because callers keep reusing theirs, endFrame compares these with last frames ones
    private record FlareSource(Vector3f position, Vector3f bloomColor, float temperatureK, boolean useTemp, float radius) {
        FlareSource {
            position = new Vector3f(position);
            bloomColor = new Vector3f(bloomColor);
        }

        static FlareSource bloom(Vector3f position, Vector3f bloomColor, float radius) {
            return new FlareSource(position, bloomColor, 0f, false, radius);
        }

        static FlareSource temperature(Vector3f position, float temperatureK, float radius) {
            return new FlareSource(position, new Vector3f(), temperatureK, true, radius);
        }
    }

    private final Shard flareShard = new Shard();
    private Fragment flareFragment;
    // star visibility pass (depth taps). a plain fragment instead of the effect one so it can also read a far-terrain
    // depth from another mod (LodOcclusion), which the effect json can not point at
    private Fragment dataPosFragment;
    private SoulSampler mainDepthSampler;
    private SoulSampler lodDepthSampler;
    private int lastMainDepth = -1;
    private int lastLodDepth = -1;

    private final List<FlareSource> sources = new ArrayList<>(MAX_STARS);
    // only colour gets compared, positions dont matter here
    private List<FlareSource> lastSources = List.of();
    private int starCount;
    private boolean anyStarOnScreen;
    private boolean colorPassDirty = true;
    private int framesSinceColorPass;

    // same range the vertex shader fades out at (edgeFade hits 0 at 1.6 ndc)
    private static final float ON_SCREEN_NDC_LIMIT = 1.6f;
    private static final int COLOR_REFRESH_FRAMES = 240;

    // only rebuilt when the fbo textures changed (reload)
    private int lastDataTexture = -1;
    private int lastFlareTexture = -1;
    private SoulSamplerMap flareSamplerMap;
    private SoulSampler compositeSampler;

    // ndc box the flare can touch this frame
    private float boundsMinX, boundsMinY, boundsMaxX, boundsMaxY;
    private static final float SCISSOR_PAD_NDC = 0.03f;
    // one box per bloom / ghost so 3 per star. drawn seperate after merging the touching ones, otherwise the far away
    // ghosts drag a screen sized scissor along. merged boxes never overlap so additive blend is still right
    private static final int MAX_RECTS = MAX_STARS * 3;
    private final float[] rectMinNdcX = new float[MAX_RECTS];
    private final float[] rectMinNdcY = new float[MAX_RECTS];
    private final float[] rectMaxNdcX = new float[MAX_RECTS];
    private final float[] rectMaxNdcY = new float[MAX_RECTS];
    private int rectCount;
    private static final float SEPARATE_RECTS_MAX_SHARE = 0.75f;
    private final int[] viewportScratch = new int[4];

    // gpu timing per stage, needs -Dcosmos.flareProfile=true. result is read a frame late so it doesnt stall
    private static final boolean PROFILE = Boolean.getBoolean("cosmos.flareProfile");
    private static final String[] STAGE_NAMES = {"data passes (depth taps)", "flare quads (256x144)", "composite (full res)"};
    private final int[] stageQueries = new int[3];
    private final boolean[] stageQueryPending = new boolean[3];
    private final long[] stageNanosTotal = new long[3];
    private int profiledFrames;

    private void stageBegin(int stage) {
        if (!PROFILE) return;
        if (stageQueries[stage] == 0) stageQueries[stage] = GL15.glGenQueries();
        if (stageQueryPending[stage]) {
            if (GL15.glGetQueryObjecti(stageQueries[stage], GL15.GL_QUERY_RESULT_AVAILABLE) == 0) return;
            stageNanosTotal[stage] += GL33.glGetQueryObjecti64(stageQueries[stage], GL15.GL_QUERY_RESULT);
            stageQueryPending[stage] = false;
        }
        GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, stageQueries[stage]);
    }

    private void stageEnd(int stage) {
        if (!PROFILE || stageQueries[stage] == 0 || stageQueryPending[stage]) return;
        GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
        stageQueryPending[stage] = true;
        if (stage == 2 && ++profiledFrames % 300 == 0) {
            StringBuilder report = new StringBuilder("[flare gpu ms/frame, avg of last 300]");
            for (int i = 0; i < 3; i++) {
                report.append("  ").append(STAGE_NAMES[i]).append(": ").append(String.format("%.3f", stageNanosTotal[i] / 300.0 / 1.0e6));
                stageNanosTotal[i] = 0;
            }
            System.out.println(report);
        }
    }

    private final Matrix4f viewProj = new Matrix4f();
    private final Vector4f starClip = new Vector4f();

    private final SoulUniformMap dataColor = new SoulUniformMap();
    private final SoulUniformMap dataPos = new SoulUniformMap();
    // positions and radii get poked in place each frame, same as StarUniformUploader
    private final SoulUniformArray starPositions = new SoulUniformArray(SoulUniformType.VEC3, MAX_STARS);
    private final SoulUniformArray starRadii = new SoulUniformArray(SoulUniformType.FLOAT, MAX_STARS);
    private int lastColorCount = -1;
    private final SoulUniformMap flareUniforms = new SoulUniformMap();

    public LensFlareRenderer() {
        flareShard.setName("flare")
                .setDepthTest(false)
                .setDepthMask(false)
                .setCull(true)
                .setBlend(true)
                .setBlendMode(SoulBlendMode.ADD);
    }

    @Override
    public void onInit(RenderData frameData) {
        flareFragment = new Fragment();
        flareFragment.setBlend(true).setBlendMode(SoulBlendMode.ADD_ALPHA);
        flareFragment.setFBOMode(false);
        // same as soul shade's effect loader for "blendMode": "NONE": blending stays enabled with a replace mode.
        // setBlend(false) must not be used: Fragment.shade then turns GL blending off directly but back on through
        // minecraft's cached RenderSystem, which still thinks it is on and skips it, so the flare drawn right after
        // loses its additive blending and the glow disappears
        dataPosFragment = new Fragment();
        dataPosFragment.setBlendMode(SoulBlendMode.NONE);
    }

    public void beginFrame() {
        sources.clear();
    }

    public void addSource(Star star) {
        addSource(star, star.model.position, star.model.scale);
    }

    public void addSource(Star star, Vector3f position, float radius) {
        if (sources.size() >= MAX_STARS) return;
        if (star.colorMode == Star.ColorMode.TEMP) {
            sources.add(FlareSource.temperature(position, star.temperatureK, radius));
        } else {
            sources.add(FlareSource.bloom(position, star.bloom != null ? star.bloom : new Vector3f(), radius));
        }
    }

    public void endFrame(Matrix4f projMat, Matrix4f viewMat) {
        starCount = sources.size();

        // no stars, dataPos still needs the matrices or the next frame has old ones
        if (starCount == 0) {
            lastSources = List.of();
            lastColorCount = -1;
        } else {
            uploadPositions();
            if (colorsChanged()) rebuildColorUniforms();
        }

        dataPos.setMat4("ProjMat", projMat);
        dataPos.setMat4("ViewMat", viewMat);

        anyStarOnScreen = starCount > 0 && computeFlareBounds(projMat, viewMat);
    }

    // star_position.fsh and lens_flare.vsh maths again but on the cpu. behind us or past the fade range
    // means nothing drawn, the rest get bloom + both ghosts unioned (no occlusion info here)
    private boolean computeFlareBounds(Matrix4f projMat, Matrix4f viewMat) {
        Vector2f screenDims = SoulRenderContext.getScreenDimensions();
        float aspect = screenDims.x / screenDims.y;
        viewProj.set(projMat).mul(viewMat);

        boundsMinX = Float.MAX_VALUE;
        boundsMinY = Float.MAX_VALUE;
        boundsMaxX = -Float.MAX_VALUE;
        boundsMaxY = -Float.MAX_VALUE;
        boolean anyVisible = false;
        rectCount = 0;

        for (FlareSource source : sources) {
            Vector3f position = source.position();
            starClip.set(position.x, position.y, position.z, 1f);
            viewProj.transform(starClip);
            if (starClip.w <= 0f) continue;
            float sunNdcX = starClip.x / starClip.w;
            float sunNdcY = starClip.y / starClip.w;
            if (Math.max(Math.abs(sunNdcX), Math.abs(sunNdcY)) >= ON_SCREEN_NDC_LIMIT) continue;
            anyVisible = true;

            float sunX = sunNdcX * aspect * 0.75f;
            float sunY = sunNdcY * 0.75f;

            // bloom: quad is +-1.3 * 0.6 around the sun
            growFlareBounds(sunX, sunY, 0.78f, 0.78f, aspect);

            float sunDistance = (float) Math.sqrt(sunX * sunX + sunY * sunY);
            float awayX = sunDistance > 1e-6f ? -sunX / sunDistance : 0f;
            float awayY = sunDistance > 1e-6f ? -sunY / sunDistance : 0f;
            for (int ghostIndex = 0; ghostIndex < 2; ghostIndex++) {
                float ghostSpread = ghostIndex == 0 ? 0.30f : 0.40f;
                float pull = (float) Math.pow(ghostSpread * sunDistance, 0.9);
                float centerX = awayX * pull;
                float centerY = awayY * pull;

                float rawRadius = (float) Math.sqrt(centerX * centerX + centerY * centerY);
                float ghostRadius = Math.max(rawRadius, 0.23f);
                float radialX = rawRadius > 0.23f ? centerX / ghostRadius : 1f;
                float radialY = rawRadius > 0.23f ? centerY / ghostRadius : 0f;
                float tangentX = -radialY;
                float tangentY = radialX;
                float stepTarget = 1.6225f * (0.7f + ghostSpread);
                float radialStep = Math.min(Math.max(stepTarget / (2f * ghostRadius), 0.35f), 1.435f);
                float tangentStep = Math.min(Math.max(stepTarget / ghostRadius, 0.35f), 1.435f);

                // the visible part is the ellipse inside the quad (edgeFadeGhost hits 0 at local radius 1)
                float radialHalf = radialStep * 0.725f;
                float tangentHalf = tangentStep * 0.725f;
                float halfX = (float) Math.sqrt(radialHalf * radialX * radialHalf * radialX + tangentHalf * tangentX * tangentHalf * tangentX);
                float halfY = (float) Math.sqrt(radialHalf * radialY * radialHalf * radialY + tangentHalf * tangentY * tangentHalf * tangentY);
                growFlareBounds(centerX, centerY, halfX, halfY, aspect);
            }
        }
        return anyVisible;
    }

    // screenUV box to ndc, same as the end of lens_flare.vsh ((uv / 1.5) / (aspect, 1) * 2)
    private void growFlareBounds(float centerX, float centerY, float halfX, float halfY, float aspect) {
        float minX = (centerX - halfX) / 1.5f / aspect * 2f;
        float maxX = (centerX + halfX) / 1.5f / aspect * 2f;
        float minY = (centerY - halfY) / 1.5f * 2f;
        float maxY = (centerY + halfY) / 1.5f * 2f;
        boundsMinX = Math.min(boundsMinX, minX);
        boundsMaxX = Math.max(boundsMaxX, maxX);
        boundsMinY = Math.min(boundsMinY, minY);
        boundsMaxY = Math.max(boundsMaxY, maxY);
        if (rectCount < MAX_RECTS) {
            rectMinNdcX[rectCount] = minX - SCISSOR_PAD_NDC;
            rectMaxNdcX[rectCount] = maxX + SCISSOR_PAD_NDC;
            rectMinNdcY[rectCount] = minY - SCISSOR_PAD_NDC;
            rectMaxNdcY[rectCount] = maxY + SCISSOR_PAD_NDC;
            rectCount++;
        }
    }

    // clamps a box to the screen and returns its area in ndc units, 0 when nothing is left
    private static float clampedRectArea(float minX, float minY, float maxX, float maxY) {
        float width = Math.min(maxX, 1f) - Math.max(minX, -1f);
        float height = Math.min(maxY, 1f) - Math.max(minY, -1f);
        return width > 0f && height > 0f ? width * height : 0f;
    }

    // touching or overlapping boxes get folded into one until nothing overlaps, then the leftovers are drawn one by one
    private int mergeOverlappingRects() {
        int count = rectCount;
        boolean mergedAny = true;
        while (mergedAny) {
            mergedAny = false;
            for (int firstRect = 0; firstRect < count && !mergedAny; firstRect++) {
                for (int secondRect = firstRect + 1; secondRect < count; secondRect++) {
                    if (rectMinNdcX[firstRect] > rectMaxNdcX[secondRect] || rectMaxNdcX[firstRect] < rectMinNdcX[secondRect]
                            || rectMinNdcY[firstRect] > rectMaxNdcY[secondRect] || rectMaxNdcY[firstRect] < rectMinNdcY[secondRect]) continue;
                    rectMinNdcX[firstRect] = Math.min(rectMinNdcX[firstRect], rectMinNdcX[secondRect]);
                    rectMinNdcY[firstRect] = Math.min(rectMinNdcY[firstRect], rectMinNdcY[secondRect]);
                    rectMaxNdcX[firstRect] = Math.max(rectMaxNdcX[firstRect], rectMaxNdcX[secondRect]);
                    rectMaxNdcY[firstRect] = Math.max(rectMaxNdcY[firstRect], rectMaxNdcY[secondRect]);
                    count--;
                    rectMinNdcX[secondRect] = rectMinNdcX[count];
                    rectMinNdcY[secondRect] = rectMinNdcY[count];
                    rectMaxNdcX[secondRect] = rectMaxNdcX[count];
                    rectMaxNdcY[secondRect] = rectMaxNdcY[count];
                    mergedAny = true;
                    break;
                }
            }
        }
        return count;
    }

    private boolean scissorNdcBox(float minX, float minY, float maxX, float maxY) {
        minX = Math.max(minX, -1f);
        maxX = Math.min(maxX, 1f);
        minY = Math.max(minY, -1f);
        maxY = Math.min(maxY, 1f);
        if (maxX <= minX || maxY <= minY) return false;

        int viewportX = viewportScratch[0];
        int viewportY = viewportScratch[1];
        int viewportWidth = viewportScratch[2];
        int viewportHeight = viewportScratch[3];

        int pixelMinX = viewportX + (int) Math.floor((minX * 0.5f + 0.5f) * viewportWidth);
        int pixelMaxX = viewportX + (int) Math.ceil((maxX * 0.5f + 0.5f) * viewportWidth);
        int pixelMinY = viewportY + (int) Math.floor((minY * 0.5f + 0.5f) * viewportHeight);
        int pixelMaxY = viewportY + (int) Math.ceil((maxY * 0.5f + 0.5f) * viewportHeight);
        GL11.glScissor(pixelMinX, pixelMinY, pixelMaxX - pixelMinX, pixelMaxY - pixelMinY);
        return true;
    }

    // composite is the only full res cost of the flare so it only touches what a quad reaches.
    // plain full draw if someone else already has scissor on
    private void compositeFlare() {
        if (GL11.glIsEnabled(GL11.GL_SCISSOR_TEST)) {
            flareFragment.shade();
            return;
        }
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewportScratch);
        if (viewportScratch[2] <= 0 || viewportScratch[3] <= 0) {
            flareFragment.shade();
            return;
        }

        float unionArea = clampedRectArea(boundsMinX - SCISSOR_PAD_NDC, boundsMinY - SCISSOR_PAD_NDC,
                boundsMaxX + SCISSOR_PAD_NDC, boundsMaxY + SCISSOR_PAD_NDC);
        if (unionArea <= 0f) return;

        int boxCount = 0;
        float separateArea = 0f;
        if (rectCount > 0) {
            boxCount = mergeOverlappingRects();
            for (int boxIndex = 0; boxIndex < boxCount; boxIndex++) {
                separateArea += clampedRectArea(rectMinNdcX[boxIndex], rectMinNdcY[boxIndex], rectMaxNdcX[boxIndex], rectMaxNdcY[boxIndex]);
            }
        }

        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        if (boxCount > 1 && separateArea < unionArea * SEPARATE_RECTS_MAX_SHARE) {
            for (int boxIndex = 0; boxIndex < boxCount; boxIndex++) {
                if (scissorNdcBox(rectMinNdcX[boxIndex], rectMinNdcY[boxIndex], rectMaxNdcX[boxIndex], rectMaxNdcY[boxIndex])) {
                    flareFragment.shade();
                }
            }
        } else if (scissorNdcBox(boundsMinX - SCISSOR_PAD_NDC, boundsMinY - SCISSOR_PAD_NDC,
                boundsMaxX + SCISSOR_PAD_NDC, boundsMaxY + SCISSOR_PAD_NDC)) {
            flareFragment.shade();
        }
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
    }

    // positions move every frame (orbits, ship rotation) so they go in place. before a moving star rebuilt both uniform
    // maps and forced the colour pass every frame, thats where the random hitches came from
    private void uploadPositions() {
        for (int i = 0; i < starCount; i++) {
            FlareSource source = sources.get(i);
            starPositions.set(i, source.position());
            starRadii.set(i, source.radius());
        }
        dataPos.setVec3Array("StarWorldPos", starPositions);
        dataPos.setFloatArray("StarRadius", starRadii);
        dataPos.setInt("StarCount", starCount);
    }

    // a moving star is not a colour change, only rgb / temperature count
    private boolean colorsChanged() {
        if (starCount != lastColorCount || lastSources.size() != starCount) return true;
        for (int i = 0; i < starCount; i++) {
            FlareSource now = sources.get(i);
            FlareSource before = lastSources.get(i);
            if (now.useTemp() != before.useTemp() || now.temperatureK() != before.temperatureK()
                    || !now.bloomColor().equals(before.bloomColor())) return true;
        }
        return false;
    }

    // only runs when a colour really changed
    private void rebuildColorUniforms() {
        lastSources = new ArrayList<>(sources);
        lastColorCount = starCount;

        List<Vector4f> colorTemp = new ArrayList<>(starCount);
        for (FlareSource source : lastSources) {
            if (source.useTemp()) {
                colorTemp.add(new Vector4f(0f, 0f, 0f, source.temperatureK()));
            } else {
                Vector3f bloom = source.bloomColor();
                colorTemp.add(new Vector4f(bloom.x, bloom.y, bloom.z, 0f));
            }
        }

        colorPassDirty = true;
        dataColor.setVec4Array("StarColor_Temp", new SoulUniformArray(SoulUniformType.VEC4, colorTemp));
        dataColor.setInt("StarCount", starCount);
    }

    public void render() {
        if (starCount <= 0 || !anyStarOnScreen) return;
        // needs the Lens Flare option on in the Cosmic Horizons tab
        if (!Boolean.TRUE.equals(ShadeGraphicsStorage.tab("Cosmic Horizons").get("Lens Flare"))) return;
        renderRaw();
    }

    // taps minecraft's depth around every star, and the far-terrain depth when a lod mod hands one over
    private void shadeStarVisibility(SoulFBO dataFBO) {
        int mainDepth = Minecraft.getInstance().getMainRenderTarget().getDepthTextureId();
        if (mainDepthSampler == null || mainDepth != lastMainDepth) {
            lastMainDepth = mainDepth;
            mainDepthSampler = new SoulSampler(mainDepth);
        }

        LodOcclusion.Source lodSource = LodOcclusion.source();
        int lodDepth = lodSource == null ? 0 : lodSource.depthTexture();
        // the sampler always needs a texture, main depth stands in when there is no far terrain
        int lodTexture = lodDepth != 0 ? lodDepth : mainDepth;
        if (lodDepthSampler == null || lodTexture != lastLodDepth) {
            lastLodDepth = lodTexture;
            lodDepthSampler = new SoulSampler(lodTexture);
        }
        dataPos.setInt("HasLodDepth", lodDepth != 0 ? 1 : 0);
        dataPos.setFloat("LodClear", lodDepth != 0 ? lodSource.clearDepth() : 1f);

        // shader and fbo only change on a reload. linking the fbo also makes the fragment draw into it
        SoulPostShader positionShader = SoulPostShaderStorage.get(CosmosMod.MODID, CosmosPostShader.LENS_FLARE_STAR_POSITION.path());
        if (positionShader != dataPosFragment.getShader()) dataPosFragment.setShader(positionShader);
        if (dataFBO != dataPosFragment.getLinkedFBO()) dataPosFragment.setLinkedFBO(dataFBO);
        dataPosFragment.setSampler("Depth", mainDepthSampler);
        dataPosFragment.setSampler("LodDepth", lodDepthSampler);
        dataPosFragment.setUniformMap(dataPos).shade();
    }

    public void renderRaw() {
        if (starCount <= 0 || !anyStarOnScreen) return;
        SoulPostEffect effect = SoulPostEffectStorage.getEffect(CosmosMod.MODID, CosmosPostEffect.LENS_FLARE.path());

        // visual_data never clears so old cells stay, refresh every now and then
        stageBegin(0);
        framesSinceColorPass++;
        if (colorPassDirty || framesSinceColorPass >= COLOR_REFRESH_FRAMES) {
            effect.getFragment("data_color").setUniformMap(dataColor).shade(effect.getFragmentRegistry());
            colorPassDirty = false;
            framesSinceColorPass = 0;
        }
        SoulFBO dataFBO = SoulFBOStorage.get(CosmosMod.MODID, "visual_data");
        shadeStarVisibility(dataFBO);
        stageEnd(0);

        Vector2f screenDims = SoulRenderContext.getScreenDimensions();
        SoulFBO flareFBO = SoulFBOStorage.get(CosmosMod.MODID, "flare");
        SoulPostShader shader = SoulPostShaderStorage.get(CosmosMod.MODID, CosmosPostShader.LENS_FLARE_COMPOSITE.path());

        CosmosShape.FLARE.bind(flareShard);
        flareShard.setShader(SoulShaderStorage.getShader(CosmosMod.MODID, CosmosShader.LENS_FLARE.path()));
        flareUniforms.setFloat("AspectRatio", screenDims.x / screenDims.y);
        flareShard.setUniformMap(flareUniforms);
        var dataTexture = dataFBO.getColorTexture();
        if (flareSamplerMap == null || dataTexture != lastDataTexture) {
            lastDataTexture = dataTexture;
            flareSamplerMap = new SoulSamplerMap()
                    .set("Data", new SoulSampler(dataTexture))
                    .set("FlareAtlas", CosmosTexture.FLARE_ATLAS.sampler()
                            .setMagFilter(SoulSamplerParameter.Linear)
                            .setMinFilter(SoulSamplerParameter.Linear));
        }
        flareShard.setSamplerMap(flareSamplerMap);

        stageBegin(1);
        flareFBO.bind();
        // 3 quads per star, lens_flare.vsh splits the instance id again
        SoulRenderer.renderInstanced(flareShard, starCount * 3);
        flareFBO.unbind();
        stageEnd(1);

        flareFragment.setShader(shader);
        var flareTexture = flareFBO.getColorTexture();
        if (compositeSampler == null || flareTexture != lastFlareTexture) {
            lastFlareTexture = flareTexture;
            compositeSampler = new SoulSampler(flareTexture);
        }
        flareFragment.setSampler("Composite", compositeSampler);

        stageBegin(2);
        compositeFlare();
        stageEnd(2);
    }
}