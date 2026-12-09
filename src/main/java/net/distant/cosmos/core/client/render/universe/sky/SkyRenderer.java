package net.distant.cosmos.core.client.render.universe.sky;

import com.mojang.blaze3d.systems.RenderSystem;
import net.distant.cosmos.api.universe.Cosmos;
import net.distant.cosmos.api.universe.data.Body;
import net.distant.cosmos.api.universe.data.Model;
import net.distant.cosmos.api.universe.data.StarScape;
import net.distant.cosmos.api.universe.data.object.Planet;
import net.distant.cosmos.api.universe.data.object.Star;
import net.distant.cosmos.api.universe.data.sky.Orbit;
import net.distant.cosmos.api.universe.data.sky.Sky;
import net.distant.cosmos.api.universe.data.sky.SkyBody;
import net.distant.cosmos.api.universe.data.sky.SkyboxSettings;
import net.distant.cosmos.api.universe.render.RenderData;
import net.distant.cosmos.api.universe.render.cull.CullBounds;
import net.distant.cosmos.api.universe.render.lod.LodSelector;
import net.distant.cosmos.core.client.render.universe.UniverseRenderers;
import net.distant.cosmos.core.client.render.universe.body.BodyRenderer;
import net.distant.cosmos.core.client.render.universe.body.BodyRenderers;
import net.distant.cosmos.core.client.render.universe.body.light.BodyLight;
import net.distant.cosmos.core.client.render.universe.math.ModelMatrices;
import net.distant.cosmos.core.client.render.universe.sky.atmosphere.SkyAtmosphereRenderer;
import net.distant.cosmos.core.client.render.universe.sky.flare.FlareBatch;
import net.distant.cosmos.core.client.render.universe.sky.motion.MotionChannel;
import net.distant.cosmos.core.client.render.universe.sky.motion.SkyMotion;
import net.distant.cosmos.core.client.render.universe.sky.motion.SkyPhase;
import net.distant.cosmos.core.client.render.universe.skybox.SkyboxRenderer;
import net.distant.cosmos.core.client.render.universe.sky.atmosphere.SkyPassTimer;
import net.distant.cosmos.core.ship.transfer.ShipHandoff;
import net.distant.cosmos.core.ship.transfer.ShipTransfer;
import net.distant.cosmos.core.universe.PlanetEntry;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.soul.shade.api.utils.ShaderUtils;
import net.soul.shade.impl.client.render.bloom.SoulBloomRenderer;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class SkyRenderer {

    private static final float NIGHT_SUN_HEIGHT = -0.28f;
    private static final float DAY_SUN_HEIGHT = 0.14f;

    private static final float HOST_MIN_HEIGHT = 0.05f;
    private static final float HOST_DISTANCE = 1.0f;
    private static final float HOST_MIN_REVEAL = 0.002f;
    private static final float EXTRA_DISTANCE = 1.9f;
    private static final float EXTRA_MIN_MIX = 0.01f;

    private static final Vector3f DEFAULT_LIGHT_DIRECTION = new Vector3f(-1f, 1f, 1f).normalize();

    // biggest orbit distance first so near bodies end up drawn over the far ones
    private static final Comparator<SkyBody> FAR_TO_NEAR = (a, b) -> Float.compare(b.orbit.distance, a.orbit.distance);

    private final SkyAtmosphereRenderer atmosphere;
    private final SkyMotion motion = new SkyMotion();
    private final SkyPhase phase = new SkyPhase(motion);
    private final Model placement = new Model();
    private final List<SkyBody> ordered = new ArrayList<>();
    private final SkyFade atmosphereSmooth = new SkyFade(2.5, 0.4);
    private final SkyFade spaceSmooth = new SkyFade(0.0, 1.0);
    private final Quaternionf entryFrame = new Quaternionf();
    private final Quaternionf exitFrame = new Quaternionf();
    private final Quaternionf frame = new Quaternionf();
    private final Quaternionf tq = new Quaternionf();
    private final Matrix4f boxMat =new Matrix4f();
    private final Vector3f euler = new Vector3f();
    private final Vector3f hostDir= new Vector3f();
    private final Vector3f hostPos = new Vector3f();
    private final Vector3f hostCol = new Vector3f();
    private final Vector3f tgtDir = new Vector3f();
    private final Model hostPlacement = new Model();
    private final Model extraPlacement = new Model();
    private final BodyLight extraLight = new BodyLight();
    private final List<Body> shown = new ArrayList<>();
    private final List<Body> extras = new ArrayList<>();
    private final Vector3f shipOrigin = new Vector3f();

    private final Vector3f shipUpAxis = new Vector3f();
    private final Vector3f towardTmp = new Vector3f();
    private final Vector3f trueSun = new Vector3f();
    private final Vector3f shipDir = new Vector3f();
    private final Vector3f bodyLightDirection = new Vector3f();
    private final BodyLight hostLight =new BodyLight();
    private FlareBatch flares;
    private boolean hasEntry;
    private final BodyLight light = new BodyLight();
    private final Vector3f lightTmp = new Vector3f();
    private final Vector3f sunTmp = new Vector3f();
    private final Vector3f phaseTmp = new Vector3f();

    public SkyRenderer(SkyAtmosphereRenderer atmosphere){
        this.atmosphere = atmosphere;
    }

    public void reset() {
        motion.reset();
        // came in on a ship: atmosphere fade starts at 0 and space at 1, otherwise NaN
        // so the fade just snaps to its first value (see SkyFade)
        boolean arrived = ShipHandoff.isArmed();
        Quaternionf carried = arrived ? ShipHandoff.carried() : null;

        atmosphereSmooth.reset(arrived ? 0f : Float.NaN);
        spaceSmooth.reset(arrived ? 1f : Float.NaN);
        hasEntry = carried != null;

        if (hasEntry) {
            entryFrame.set(carried);
        }
    }

    public void render(RenderData renderData, StarScape starScape, Sky sky, FlareBatch flares){
        this.flares = flares;

        float dayDegrees = ShaderUtils.getTimeOfDay() * 360f;
        Minecraft minecraft = Minecraft.getInstance();
        double dayTime = minecraft.level != null ? minecraft.level.getDayTime() + renderData.partialTick : 0.0;

        motion.update(dayDegrees, dayTime, sky);

        Body host = Cosmos.findBodyByDimension(renderData.dimensionId);
        float escapeRadius = host != null ? host.dimensionEscapeRadius : 0f;
        double height = renderData.cameraPositionD.y;
        float atmosphereFade = atmosphereSmooth.update(SkyAltitude.atmosphere(height, escapeRadius));
        float spaceBlend = spaceSmooth.update(SkyAltitude.space(height, escapeRadius));
        Vector3f systemSun = host != null ? ShipTransfer.sunDirection(starScape, host) : null;
        updateFrame(starScape, host, height, escapeRadius);
        atmosphere.setFade(atmosphereFade);

        Vector3f sunDir = resolveSunDirection(renderData, starScape, sky, dayDegrees);
        SkySun.set(sunDir);
        SkyPassTimer.SHARED.begin("skybox");
        renderSkybox(renderData, starScape, sky.skybox, dayDegrees, sunDir.y, atmosphereFade, spaceBlend);
        SkyPassTimer.SHARED.end("skybox");

        float m11= renderData.projMat.m11();
        float starMix = SkyAltitude.frame(height, escapeRadius);
        // system.out.println(starMix);

        updateOrigin(host,height, escapeRadius);
        updateLight(sunDir, systemSun, starMix);
        SkyPassTimer.SHARED.begin("extras");
        renderExtras(renderData,starScape, sky, host, systemSun, starMix, m11);
        SkyPassTimer.SHARED.end("extras");

        ordered.clear();
        ordered.addAll(sky.bodies);
        ordered.sort(FAR_TO_NEAR);

        SkyPassTimer.SHARED.begin("bodies");
        for(SkyBody skyBody : ordered) {
            Body body = starScape.get(skyBody.objectPath);
            if(body == null) continue;
            BodyRenderer<Body> renderer= BodyRenderers.of(body);
            if (renderer == null) continue;

            place(renderData, skyBody, skyBody.scale * renderData.renderDistance*renderer.skyScaleFactor(), dayDegrees);

            if(systemSun != null && starMix > 0f){
                if(body instanceof Star) {
                    easeStar(renderData, systemSun, starMix);
                } else {
                    easeBody(renderData, body, renderer, starMix);
                }
            }

            if(renderData.frustum != null && !renderData.frustum.isVisible(placement.position, CullBounds.bodyRadius(body, placement))) continue;
            renderData.lod = LodSelector.level(placement, renderData.cameraPositionD, m11);

            BodyLight bodyLight = renderer.isLit() ? lightFor(skyBody, renderData, sunDir, dayDegrees, dayTime) : BodyLight.DEFAULT;
            renderer.renderSky(body, placement, renderData, bodyLight);
            if (body instanceof Star star) flares.add(star, placement.position, placement.scale);

            SoulBloomRenderer.bind();
        }
        SkyPassTimer.SHARED.end("bodies");

        // the smoothed fade takes 2.5s to rise on the way down, so the planet below follows the raw altitude fade there
        float reveal = Mth.clamp(1f - Math.max(atmosphereFade, SkyAltitude.atmosphere(height, escapeRadius)), 0f, 1f);

        // smoothstep on reveal, written out
        SkyPassTimer.SHARED.begin("host");
        renderHost(renderData, host, systemSun, sunDir, height, escapeRadius, m11, reveal * reveal * (3f - 2f * reveal));
        SkyPassTimer.SHARED.end("host");

        if (sky.hasAtmosphere() && SkySettings.atmosphere()) atmosphere.renderSky(renderData, sky.atmosphere, sunDir);

        renderData.lod=1;
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
    }

    // bodys with phases (moons) get a light that goes round them, the rest just use the sun dir
    private BodyLight lightFor(SkyBody skyBody, RenderData renderData, Vector3f sunDir, float dayDegrees, double dayTime) {
        Vector3f bodyLightPosition = skyBody.hasPhases()
                ? phase.lightPosition(phaseTmp, placement.position, renderData.cameraPosition, skyBody.phases, orbitRoll(skyBody, dayDegrees), dayTime + motion.phaseOffset(skyBody), skyBody)
                : lightTmp.set(bodyLightDirection).mul(SkyPhase.LIGHT_DISTANCE).add(placement.position);
        return light.set(bodyLightPosition, BodyLight.DEFAULT.color());
    }

    // sun = the brightest star above the horizon (brightness = luminosity * sky scale squared, so glow times how big
    // it looks). none above the horizon = the brightest one anyway, so nights work like with one sun.
    // one star = that star, same as before. no star means the default light dir
    private Vector3f resolveSunDirection(RenderData renderData, StarScape starScape, Sky sky, float dayDegrees) {
        boolean found = false;
        boolean bestAbove = false;
        float bestBrightness = 0f;
        for(SkyBody skyBody : sky.bodies) {
            if(!(starScape.get(skyBody.objectPath) instanceof Star star)) continue;
            position(lightTmp, skyBody, renderData, dayDegrees).sub(renderData.cameraPosition).normalize();
            boolean above = lightTmp.y > 0f;
            float brightness = star.luminosity * skyBody.scale * skyBody.scale;
            // above the horizon always wins over below, then the brighter one
            if(!found || (above && !bestAbove) || (above == bestAbove && brightness > bestBrightness)) {
                sunTmp.set(lightTmp);
                bestAbove = above;
                bestBrightness = brightness;
                found = true;
            }
        }
        return found ? sunTmp : sunTmp.set(DEFAULT_LIGHT_DIRECTION);
    }

    private void renderSkybox(RenderData renderData, StarScape starScape, SkyboxSettings settings, float dayDegrees,float sunHeight,
                              float atmosphereFade, float spaceBlend) {
        Vec3 rotation = new Vec3(
                settings.rotation.x + dayDegrees * settings.speed.x + motion.skyboxOffset(MotionChannel.PITCH),
                settings.rotation.y + dayDegrees * settings.speed.y + motion.skyboxOffset(MotionChannel.YAW),
                settings.rotation.z + dayDegrees * settings.speed.z + motion.skyboxOffset(MotionChannel.ROLL));
        float alpha = Math.max(fadeAlpha(settings.fade, sunHeight), 1f - atmosphereFade);
        UniverseRenderers.SKYBOX.render(renderData, rotation, starScape, alpha, settings.meteors);
        if(spaceBlend > 0f && starScape.skybox != null) {
            boxMat.set(frame).mul(SkyboxRenderer.orientation(starScape));
            UniverseRenderers.SKYBOX.render(renderData, boxMat, starScape, alpha * spaceBlend);
        }
    }
    // frame turns from the entry frame to the exit one while climbing (slerp by the frame ramp)
    // no entry frame (didnt come from a ship) = just the exit one
    private void updateFrame(StarScape starScape, Body host, double height, float escapeRadius){
        if(host == null) {
            exitFrame.identity();
        }else {
            exitFrame.set(ShipTransfer.spaceAlignment(starScape, host)).invert();
        }
        if(hasEntry) {
            frame.set(entryFrame).slerp(exitFrame, SkyAltitude.frame(height, escapeRadius));
        }else {
            frame.set(exitFrame);
        }
    }

    private boolean renderHost(RenderData renderData, Body host, Vector3f systemSun, Vector3f sunDir, double height, float escapeRadius, float m11, float reveal) {
        if (!(host instanceof Planet planet) || systemSun == null || escapeRadius <= 0f || reveal <= HOST_MIN_REVEAL) return false;
        float fraction = SkyAltitude.height(height, escapeRadius);
        if(fraction < HOST_MIN_HEIGHT) return false;

        float surface = PlanetEntry.surfaceRadius(planet);
        // fake the real distance from the height fraction, scale is then real scale * shown / distance
        // so the planet gets the size it would have from that far away. max() keeps it off the surface
        float distance=Math.max(surface + (PlanetEntry.escapeRadius(planet) - surface) * fraction, surface * 1.0001f);
        float shown = renderData.renderDistance * HOST_DISTANCE;

        hostPlacement.position.set(renderData.cameraPosition.x,renderData.cameraPosition.y - shown, renderData.cameraPosition.z);
        hostPlacement.scale = planet.model.scale * shown / distance;

        turn(hostPlacement, planet.model.rotation);

        float mix= SkyAltitude.frame(height, escapeRadius);

        frame.transform(systemSun, hostDir);
        hostDir.lerp(sunDir, 1f - mix).normalize();
        hostPos.set(hostDir).mul(SkyPhase.LIGHT_DISTANCE).add(hostPlacement.position);
        hostLight.set(hostPos, hostCol.set(BodyLight.DEFAULT.color()).mul(reveal));

        if(renderData.frustum != null && !renderData.frustum.isVisible(hostPlacement.position, CullBounds.bodyRadius(planet, hostPlacement))) return false;
        renderData.lod = LodSelector.level(hostPlacement,renderData.cameraPositionD, m11);
        BodyRenderers.PLANET.renderSky(planet, hostPlacement, renderData,hostLight);
        SoulBloomRenderer.bind();
        return true;
    }

    private void turn(Model target, Vector3f rotation){
        tq.setFromUnnormalized(ModelMatrices.rotationMatrix(rotation)).premul(frame);
        // back to euler degrees, y and z get negated
        tq.getEulerAnglesYXZ(euler);
        target.rotation.set(
                (float) Math.toDegrees(euler.x),
                -(float)Math.toDegrees(euler.y),
                -(float)Math.toDegrees(euler.z));
    }

    private void updateOrigin(Body host,double height, float escapeRadius) {
        if (host == null) {
            shipOrigin.zero();
            return;
        }

        shipOrigin.set(host.model.position);
        if(!(host instanceof Planet planet) || escapeRadius <= 0f) return;

        float surface = PlanetEntry.surfaceRadius(planet);
        float distance = Math.max(surface + (PlanetEntry.escapeRadius(planet) - surface) * SkyAltitude.height(height, escapeRadius), surface * 1.0001f);

        tq.set(frame).invert();
        shipUpAxis.set(0f, 1f, 0f);
        tq.transform(shipUpAxis);
        shipOrigin.fma(distance, shipUpAxis);
    }

    private void updateLight(Vector3f sunDir,Vector3f systemSun, float starMix) {
        bodyLightDirection.set(sunDir);
        shipDir.set(sunDir);


        if(systemSun != null && starMix > 0f) {
            frame.transform(systemSun, trueSun);
            blend(bodyLightDirection, trueSun, starMix);
            blend(shipDir, trueSun, starMix);
        }

        SkyShipLight.set(shipDir);
    }

    private void blend(Vector3f dir, Vector3f target, float mix){
        // if the two dirs are about opposite the lerp gets close to zero and normalize would
        // give nan, so snap to target in that case
        dir.lerp(target, mix);
        if (dir.lengthSquared() < 1.0E-6f) {
            dir.set(target);
        }
        dir.normalize();
    }

    private void easeBody(RenderData renderData, Body body, BodyRenderer<Body> renderer, float mix) {
        towardTmp.set(body.model.position).sub(shipOrigin);

        float trueDist = towardTmp.length();

        if (trueDist < 1.0E-3f) return;

        frame.transform(towardTmp).normalize();


        float length = placement.position.distance(renderData.cameraPosition);
        Vector3f current = tgtDir.set(placement.position).sub(renderData.cameraPosition).normalize();

        blend(current, towardTmp, mix);
        placement.position.set(renderData.cameraPosition).fma(length,current);

        float target = body.model.scale * length / trueDist * renderer.skyScaleFactor();
        if (target > 0f && placement.scale > 0f) {
            // scale is eased with pow (geometric) not linear
            placement.scale= (float) (placement.scale * Math.pow(target / placement.scale, mix));
        }
    }

    private void renderExtras(RenderData renderData, StarScape starScape, Sky sky, Body host, Vector3f systemSun, float mix, float m11){
        if (host == null || systemSun == null || mix <= EXTRA_MIN_MIX) return;

        // smoothstep written out
        float reveal = mix*mix*(3f - 2f * mix);
        shown.clear();
        for(SkyBody skyBody : sky.bodies) {
            Body body = starScape.get(skyBody.objectPath);

            if (body != null) shown.add(body);
        }

        extras.clear();
        extras.addAll(starScape.planets());
        extras.addAll(starScape.stars());
        for(Body body : extras) {
            if (body == host || shown.contains(body)) continue;

            renderExtra(renderData, starScape, body, reveal, m11);
        }
    }


    private void renderExtra(RenderData renderData, StarScape starScape, Body body, float reveal, float m11) {
        BodyRenderer<Body> renderer = BodyRenderers.of(body);

        if(renderer == null) return;

        towardTmp.set(body.model.position).sub(shipOrigin);


        float trueDist = towardTmp.length();

        if (trueDist < 1.0E-3f) return;

        frame.transform(towardTmp).normalize();

        float distance = renderData.renderDistance * EXTRA_DISTANCE;
        extraPlacement.position.set(renderData.cameraPosition).fma(distance, towardTmp);
        extraPlacement.scale = body.model.scale * distance / trueDist * renderer.skyScaleFactor() * reveal;
        turn(extraPlacement, body.model.rotation);

        if (renderData.frustum != null && !renderData.frustum.isVisible(extraPlacement.position, CullBounds.bodyRadius(body, extraPlacement))) return;

        renderData.lod =LodSelector.level(extraPlacement, renderData.cameraPositionD, m11);

        BodyLight bodyLight = BodyLight.DEFAULT;

        if (renderer.isLit() && !starScape.stars().isEmpty()){
            hostDir.set(starScape.stars().get(0).model.position).sub(body.model.position);

            if (hostDir.lengthSquared() > 1.0E-6f) {
                frame.transform(hostDir).normalize();
                hostPos.set(hostDir).mul(SkyPhase.LIGHT_DISTANCE).add(extraPlacement.position);
                bodyLight= extraLight.set(hostPos, BodyLight.DEFAULT.color());
            }
        }
        renderer.renderSky(body, extraPlacement, renderData, bodyLight);
        if (body instanceof Star star) flares.add(star, extraPlacement.position, extraPlacement.scale);

        SoulBloomRenderer.bind();
    }

    private void easeStar(RenderData renderData, Vector3f systemSun, float mix) {
        float length =placement.position.distance(renderData.cameraPosition);
        Vector3f toward = tgtDir.set(placement.position).sub(renderData.cameraPosition).normalize();

        frame.transform(systemSun, hostDir);
        toward.lerp(hostDir, mix).normalize().mul(length);
        placement.position.set(renderData.cameraPosition).add(toward);
    }

    private float fadeAlpha(SkyboxSettings.Fade fade, float sunHeight){
        float dayT = Mth.clamp((sunHeight - NIGHT_SUN_HEIGHT) / (DAY_SUN_HEIGHT - NIGHT_SUN_HEIGHT), 0f, 1f);
        // 1 - smoothstep written out by hand
        float brightness = 1f - dayT * dayT * (3f - 2f * dayT);
        return switch (fade) {
            case DAY -> brightness;
            case NIGHT -> 1f - brightness;
            case NEVER -> 1f;
        };
    }

    private float orbitRoll(SkyBody skyBody, float dayDegrees) {
        Orbit orbit = skyBody.orbit;
        return dayDegrees * orbit.speed.z + orbit.rotation.z + motion.offset(skyBody, MotionChannel.ROLL);
    }

    private Vector3f position(Vector3f out, SkyBody skyBody, RenderData renderData, float dayDegrees) {
        Orbit orbit=skyBody.orbit;
        float yaw = dayDegrees * orbit.speed.y + orbit.rotation.y + motion.offset(skyBody, MotionChannel.YAW);
        float pitch = dayDegrees * orbit.speed.x + orbit.rotation.x + motion.offset(skyBody, MotionChannel.PITCH);
        float roll=dayDegrees * orbit.speed.z + orbit.rotation.z + motion.offset(skyBody, MotionChannel.ROLL);

        // starts pointing up, roll / pitch / yaw it, then pushes out to the orbit distance
        // (x2 render distance) around the camera
        return out.set(0f, 1f, 0f)
                .rotateZ(roll * Mth.DEG_TO_RAD)
                .rotateX(pitch * Mth.DEG_TO_RAD)
                .rotateY(yaw * Mth.DEG_TO_RAD)
                .mul(orbit.distance * renderData.renderDistance * 2f)
                .add(renderData.cameraPosition);
    }

    private void place(RenderData renderData, SkyBody skyBody, float scale, float dayDegrees) {
        position(placement.position,skyBody, renderData, dayDegrees);
        placement.rotation.set(skyBody.rotation);
        placement.scale = scale;
    }
}