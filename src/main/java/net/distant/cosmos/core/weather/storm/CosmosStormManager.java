package net.distant.cosmos.core.weather.storm;

import net.distant.cosmos.api.universe.Cosmos;
import net.distant.cosmos.api.universe.data.Body;
import net.distant.cosmos.api.universe.data.Defaults;
import net.distant.cosmos.api.universe.data.weather.Storm;
import net.distant.cosmos.core.entity.weather.storm.StormEntity;
import net.distant.cosmos.core.registry.CosmosEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Vector3f;

import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.Map;

// rolls for storms per dimension and spawns them around a random player now .
// made it so it now gets it from the json. and has 3 events now
@Mod.EventBusSubscriber
public final class CosmosStormManager {

    private static final int IDLE_RECHECK = 200;
    private static final int MAX_ACTIVE = 2; // max storms alive in one dimension at once
    private static final double NEAR_FRACTION = 0.45;
    private static final double FAR_FRACTION = 0.8;
    private static final int HOLD_INTERVAL = 20;
    private static final int MIN_RANGE_CHUNKS = 4; // the range never goes below this many chunks

    private static final Map<ResourceKey<Level>, Long> NEXT_ROLL = new HashMap<>();


    private CosmosStormManager() {}

    @SubscribeEvent
    public static void onLevelTick(TickEvent.LevelTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !(event.level instanceof ServerLevel level)) return;
        roll(level);
        if (level.getGameTime() % HOLD_INTERVAL == 0) hold(level);
    }

    // a watched storm keeps a small patch of chunks loaded so it lives on past the view distance (see StormRange)
    private static void hold(ServerLevel serverLevel) {
        double range = StormRange.hold(serverLevel);
        for (StormEntity storm : serverLevel.getEntities(CosmosEntities.STORM.get(), entity -> true)) {
            if(storm.ready() && storm.watched(serverLevel, range)) storm.hold(serverLevel);
        }
    }

    // thunder spawns right on the anchor, the rest spawn far away and drift towards it
    public static boolean start(ServerLevel serverLevel, BlockPos anchor, StormType type) {
        Storm storm = storm(serverLevel);
        Vector3f tint = storm != null ? storm.color : new Vector3f(Defaults.STORM_COLOR);
        RandomSource random=serverLevel.getRandom();
        double view = range(serverLevel);
        if (type == StormType.THUNDER) {

            double worldX = anchor.getX() + 0.5;
            double worldZ = anchor.getZ()+0.5;
            double yValue = serverLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Mth.floor(worldX), Mth.floor(worldZ));

            Vec3 heading = new Vec3(1.0, 0.0, 0.0).yRot((float) (random.nextDouble() * Math.PI * 2.0));
            serverLevel.addFreshEntity(StormEntity.create(serverLevel, new Vec3(worldX, yValue, worldZ), heading, type, tint));
            return true;
        }

        // tries a few spots in case the chunk isnt loaded
        for (int attempt = 0; attempt < 6; attempt++) {
            double azimuth  = random.nextDouble() * Math.PI * 2.0;
            double distance = Mth.lerp(random.nextDouble(), view * NEAR_FRACTION, view * FAR_FRACTION);

            double worldX = anchor.getX() + Math.cos(azimuth) * distance;
            double worldZ = anchor.getZ() + Math.sin(azimuth) * distance;
            if(!serverLevel.hasChunkAt(BlockPos.containing(worldX, anchor.getY(), worldZ))) continue;

            double yValue = serverLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Mth.floor(worldX), Mth.floor(worldZ));
            float drift = (float) ((random.nextDouble() - 0.5)*0.9);
            Vec3 heading = new Vec3(anchor.getX() - worldX, 0.0, anchor.getZ() - worldZ).normalize().yRot(drift);
            serverLevel.addFreshEntity(StormEntity.create(serverLevel, new Vec3(worldX, yValue, worldZ), heading, type, tint));
            return true;
        }
        return false;
    }
    public static double range(ServerLevel serverLevel) {
        int view = serverLevel.getServer().getPlayerList().getViewDistance();
        int simulation = serverLevel.getServer().getPlayerList().getSimulationDistance();
        return Math.max(MIN_RANGE_CHUNKS, Math.min(view, simulation) - 1) * 16.0;
    }

    // gone right away, the sky on the client fades back on its own
    public static int clear(ServerLevel serverLevel) {
        int cleared = 0;
        for(StormEntity storm : serverLevel.getEntities(CosmosEntities.STORM.get(), entity -> true)) {
            storm.discard();
            cleared++;
        }
        return cleared;
    }
    private static void roll(ServerLevel serverLevel) {
        long time = serverLevel.getGameTime();
        ResourceKey<Level> dimensionKey = serverLevel.dimension();
        Long due = NEXT_ROLL.get(dimensionKey);
        if (due != null && time < due) return;

        Storm storm = storm(serverLevel);
        boolean active = storm != null && storm.timer > 0;
        NEXT_ROLL.put(dimensionKey, time + (active ? storm.timer : IDLE_RECHECK));
        // first time a dimension shows up it only sets the timer, no storm right away
        if (due == null || !active || serverLevel.players().isEmpty()) return;
        if (serverLevel.getEntities(CosmosEntities.STORM.get(),entity -> true).size() >= MAX_ACTIVE) return;

        RandomSource random = serverLevel.getRandom();
        StormType type = pick(storm, random.nextFloat());
        if(type == null) return;
        ServerPlayer player = serverLevel.players().get(random.nextInt(serverLevel.players().size()));

        start(serverLevel, player.blockPosition(), type);
    }


    @Nullable
    // the chances stack in order - thunder then tornado then twister, anything left is no storm
    private static StormType pick(Storm storm, float roll) {
        if (roll < storm.thunder) return StormType.THUNDER;
        roll -= storm.thunder;
        if (roll < storm.tornado) return StormType.TORNADO;
        roll -= storm.tornado;

        return roll < storm.twister ? StormType.TWISTER : null;
    }

    @Nullable
    private static Storm storm(ServerLevel serverLevel) {
        Body body = Cosmos.findBodyByDimension(serverLevel.dimension().location().toString());
        return body != null && body.hasSky() && body.sky.hasWeather() ? body.sky.weather.storm : null;
    }
}
