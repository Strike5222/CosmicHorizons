package net.distant.cosmos.core.client.weather.storm;

import com.mojang.blaze3d.vertex.PoseStack;
import net.distant.cosmos.core.client.render.universe.sky.SkySettings;
import net.distant.cosmos.core.client.render.universe.sky.SkySun;
import net.distant.cosmos.core.client.render.weather.TornadoRenderer.Form;
import net.distant.cosmos.core.client.render.weather.TornadoRenderer.TornadoData;
import net.distant.cosmos.core.client.render.weather.TornadoRenderer;
import net.distant.cosmos.core.entity.weather.storm.StormEntity;
import net.distant.cosmos.core.client.render.universe.sky.atmosphere.LodFogRange;
import net.distant.cosmos.core.weather.storm.StormLife;
import net.distant.cosmos.core.weather.storm.StormRange;
import net.distant.cosmos.core.weather.storm.StormType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

@Mod.EventBusSubscriber(Dist.CLIENT)
// grabs the camera data and draws the funnels and their debris
public class StormRenderHandler {


    private static final double STRIKE_RANGE = 110.0; // lightning this close lights up the funnel

    // camera data captured at the particle stage, used when render() is called later
    private static final Matrix4f viewMatrix = new Matrix4f();
    private static final Matrix4f projection = new Matrix4f();
    private static Vec3 camera = Vec3.ZERO;
    private static float partialTick;
    private static boolean captured;

    @SubscribeEvent
    // the debris is drawn here, the funnels themselves later in render
    // two stage thign: this event only stores the camera and draws debris, the funnels get drawn in render() later from the universe renderer
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return;
        viewMatrix.set(event.getPoseStack().last().pose());
        projection.set(event.getProjectionMatrix());
        camera = event.getCamera().getPosition();
        partialTick = event.getPartialTick();
        captured = true;

        Minecraft minecraft = Minecraft.getInstance();
        if(minecraft.level == null) return;
        List<StormEntity> storms = StormVisual.active(minecraft.level);
        if (storms.isEmpty()) return;

        PoseStack poseEntry = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
        for (StormEntity storm : storms) StormDebris.render(storm, poseEntry, buffers, camera, partialTick);
        buffers.endBatch();
    }

    // draws all the funnels in one go unlike before
    public static void render(){
        if (!captured) return;

        Minecraft client = Minecraft.getInstance();
        ClientLevel clientLevel = client.level;
        if (clientLevel == null) return;

        StormSky.update(clientLevel,camera, partialTick);
        List<StormEntity> storms = StormVisual.active(clientLevel);
        if (storms.isEmpty()) return;
        float gameTimeWithPartial = clientLevel.getGameTime() + partialTick;
        Vector3f sunDir = lightDirection(clientLevel);
        List<LightningBolt> bolts  = bolts(clientLevel);
        Vector3f skyCol = skyColor(clientLevel);
        List<TornadoRenderer.Draw> draws = new ArrayList<>();
        // only as far as terrain is drawn (vanilla, or a lod mod past it), so a far storm never stands on empty sky
        // and inside the far clip plane (4x the render distance), past it the funnel would be cut off
        double reach = Math.min(Math.min(StormRange.FAR_BLOCKS, LodFogRange.fogDistance(client.options.getEffectiveRenderDistance() * 16f)),
                client.gameRenderer.getDepthFar() * 0.9);
        double farSqr = reach * reach;

        for (StormEntity storm : storms) {
            StormVisual visual = StormVisual.of(storm);

            for (int i = 0; i < storm.funnelCount(); i++) {
                StormType funnelPart = storm.funnelType(i);
                TornadoData tornadoData = TornadoData.of(storm.type(), funnelPart, storm.tint(), sunDir, skyCol);
                StormLife.State funnelLifeState = storm.funnelState(i, gameTimeWithPartial);
                if(funnelLifeState.fade() <= 0.002f || funnelLifeState.reach() <= 0.002f) continue;

                Vec3 funnelGroundPoint = storm.funnelBase(i, partialTick);
                if (funnelGroundPoint.distanceToSqr(camera) > farSqr) continue;

                // seed per funnel so they dont all wobble the same
                float seed = (storm.getId() * 1.37f + i * 3.1f) % 97f;
                Form funnelForm = new Form(funnelLifeState.reach(), funnelLifeState.thin(), funnelLifeState.fade(), strike(bolts, funnelGroundPoint), seed, visual.lean, visual.ground[i]);
                draws.add(new TornadoRenderer.Draw(funnelGroundPoint.subtract(camera), funnelPart, gameTimeWithPartial - storm.startTime(), tornadoData, funnelForm));
            }
        }
        TornadoRenderer.render(draws, new Matrix4f(viewMatrix), new Matrix4f(projection));
    }

    // the ripped block types from the server go into the debris palette
    public static void onRip(int[] states) {
        StormVisual.feed(states);
    }

    private static Vector3f skyColor(ClientLevel clientLevel) {
        Vec3 vanillaSky = clientLevel.getSkyColor(camera, partialTick);
        Vector3f color = new Vector3f((float) vanillaSky.x, (float) vanillaSky.y, (float) vanillaSky.z);
        return SkySettings.atmosphere() ? StormSky.tint(color) : color;
    }

    // light dir = sun direction negated. falls back to the vanilla sun angle if the custom sky isnt fresh
    private static Vector3f lightDirection(ClientLevel clientLevel){
        if (SkySun.fresh()) return new Vector3f(SkySun.toward()).negate();
        float angle = clientLevel.getSunAngle(partialTick);
        return new Vector3f(Mth.sin(angle), -Mth.cos(angle), 0f);
    }

    private static List<LightningBolt> bolts(ClientLevel clientLevel) {
        List<LightningBolt> bolts = new ArrayList<>();
        for (Entity entity : clientLevel.entitiesForRendering()) if(entity instanceof LightningBolt bolt) bolts.add(bolt);
        return bolts;
    }

    private static float strike(List<LightningBolt> bolts, Vec3 funnelGroundPoint) {
        float strike = 0f;
        for (LightningBolt bolt : bolts) {
            double distance = Math.sqrt(bolt.distanceToSqr(funnelGroundPoint));
            if(distance > STRIKE_RANGE) continue;
            float closeness = 1f - (float) (distance / STRIKE_RANGE);
            // 8 is FLASH_TICKS from StormSky, share it one day
            strike = Math.max(strike, (1f - bolt.tickCount / 8f) * closeness);
        }
        return Mth.clamp(strike, 0f, 1f);
    }
}
