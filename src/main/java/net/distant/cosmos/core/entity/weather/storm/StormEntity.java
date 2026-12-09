package net.distant.cosmos.core.entity.weather.storm;

import net.distant.cosmos.core.weather.storm.StormRange;
import net.distant.cosmos.core.weather.WeatherMath;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.distant.cosmos.core.registry.CosmosEntities;
import net.distant.cosmos.core.weather.storm.CosmosStormManager;
import net.distant.cosmos.core.weather.storm.StormLayout;
import net.distant.cosmos.core.weather.storm.StormLife;
import net.distant.cosmos.core.weather.storm.StormType;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkHooks;
import org.joml.Vector3f;

import java.util.Arrays;
import java.util.Comparator;

// the storm itself - the server moves it and rips the ground, the client only reads the synced data to render it
public class StormEntity extends Entity {

    private static final EntityDataAccessor<Integer> KIND = SynchedEntityData.defineId(StormEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Long> START = SynchedEntityData.defineId(StormEntity.class, EntityDataSerializers.LONG); // game time it started
    private static final EntityDataAccessor<Long> END = SynchedEntityData.defineId(StormEntity.class, EntityDataSerializers.LONG);
    private static final EntityDataAccessor<Vector3f> TINT = SynchedEntityData.defineId(StormEntity.class, EntityDataSerializers.VECTOR3);

    private static final EntityDataAccessor<Integer> VARIANT = SynchedEntityData.defineId(StormEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Vector3f> GROUND = SynchedEntityData.defineId(StormEntity.class, EntityDataSerializers.VECTOR3); // synced ground heights of funnel 0 to 2
    private static final EntityDataAccessor<Vector3f> GROUND_MORE = SynchedEntityData.defineId(StormEntity.class, EntityDataSerializers.VECTOR3);

    // steering: it is allowed to wander but gets leashed back towards the player once it passes
    // LEASH * DESPAWN_RANGE. TURN_* limit how fast the heading can change per tick, the rest
    // is chunk holding and how often the client gets synced
    private static final double DESPAWN_RANGE = StormRange.FAR_BLOCKS + 50.0;
    private static final double LEASH = 0.85; // fraction of the range after which it gets pulled back to the player
    private static final float TURN_LIMIT = 0.003f;
    private static final float TURN_EASE = 0.02f;
    private static final float BLOCKED_TURN=0.35f;
    private static final float GUIDE_PULL = 0.03f; // how hard it is pulled back when too far from the player
    private static final float SHOWN_EASE = 0.4f;
    private static final int LERP_STEPS = 3;
    private static final int CARVE_LIMIT = 40000;

    private static final TicketType<ChunkPos> HOLD = TicketType.create("cosmos_storm", Comparator.comparingLong(ChunkPos::toLong), 40);
    private static final int HOLD_RADIUS = 2;
    private static final int VIEW_SYNC_INTERVAL = 10;
    private static final int SAMPLE_INTERVAL = 4;

    private final StormViewers viewers = new StormViewers();
    private final double[] ground = new double[StormType.MAX_FUNNELS]; // server ground height per funnel
    private final double[] shown = new double[StormType.MAX_FUNNELS]; // client smoothed height per funnel
    private final double[] shownOld = new double[StormType.MAX_FUNNELS]; // last tick of shown, for partial ticks
    private final Long2IntOpenHashMap carved = new Long2IntOpenHashMap(); // how deep each column has been ripped already
    private final boolean[] touched = new boolean[StormType.MAX_FUNNELS]; // if the funnel already did its touchdown
    private double anchor = Double.NaN; // smoothed ground height under the storm center
    private double anchorTarget = Double.NaN; // last sampled height under the centre
    private final double[] groundTarget = new double[StormType.MAX_FUNNELS]; // last sampled height per funnel
    private Vec3 guide; // position of the nearest player it follows
    private Vec3 heading = new Vec3(1.0, 0.0, 0.0); // direction it moves in
    private float turn; // current turning per tick
    private float aim; // turning it is easing towards
    private double interpolatedPositionX;
    private double interpolatedPositionY;
    private double interpolatedPositionZ;
    private int lerpSteps;
    private long lastTickTime = Long.MIN_VALUE / 2;

    public StormEntity(EntityType<?> entityType, Level currentLevel) {
        super(entityType, currentLevel);
        noCulling = true;
        noPhysics = true;
        Arrays.fill(ground, Double.NaN);
        Arrays.fill(groundTarget, Double.NaN);
        Arrays.fill(shown, Double.NaN);
        Arrays.fill(shownOld, Double.NaN);
        carved.defaultReturnValue(Integer.MIN_VALUE);
    }

    public static StormEntity create(ServerLevel serverLevel,Vec3 position, Vec3 heading, StormType type, Vector3f tint) {
        StormEntity storm = new StormEntity(CosmosEntities.STORM.get(), serverLevel);
        long currentGameTime = serverLevel.getGameTime();
        storm.entityData.set(KIND, type.ordinal());
        storm.entityData.set(VARIANT, type == StormType.THUNDER ? StormType.rollVariant(serverLevel.getRandom().nextFloat()) : 0);
        storm.entityData.set(START, currentGameTime);
        storm.entityData.set(END, currentGameTime + StormLife.APPEAR + type.life() + StormLife.LEAVE);
        storm.entityData.set(TINT, new Vector3f(tint));
        storm.heading = new Vec3(heading.x, 0.0, heading.z).normalize();
        storm.setPos(position);
        return storm;
    }

    public StormType type() {
        return StormType.byOrdinal(entityData.get(KIND));
    }

    public int variant() {
        return entityData.get(VARIANT);
    }

    public int funnelCount() {
        return StormType.funnelCount(type(), variant());
    }


    public StormType funnelType(int funnelIndex) {
        return StormType.part(type(), variant(), funnelIndex);
    }
    public boolean ready() {
        return startTime() >= 0L;
    }

    StormViewers viewers() {
        return viewers;
    }

    public double nearestFunnelSqr(double worldX, double worldZ){
        int funnelTotal = funnelCount();
        float stormAgeTicks = level().getGameTime() - startTime();
        double best = Double.MAX_VALUE;
        for (int i = 0; i < funnelTotal; i++) {
            Vec3 offset = StormLayout.offset(funnelTotal, i, stormAgeTicks, getId());
            double deltaX = getX() + offset.x-worldX;
            double deltaZ = getZ() + offset.z - worldZ;
            best = Math.min(best, deltaX * deltaX + deltaZ * deltaZ);
        }
        return best;
    }

    public boolean watched(ServerLevel serverLevel, double range) {
        double limit = range * range;
        for (ServerPlayer player : serverLevel.players()) {
            if (nearestFunnelSqr(player.getX(), player.getZ()) <= limit) return true;
        }
        return false;
    }

    public void hold(ServerLevel serverLevel) {
        ChunkPos chunk = chunkPosition();
        serverLevel.getChunkSource().addRegionTicket(HOLD, chunk, HOLD_RADIUS, chunk);
    }


    @Override
    public void onRemovedFromWorld() {
        super.onRemovedFromWorld();
        if(level() instanceof ServerLevel server) viewers.releaseAll(server, getId());
    }


    public long startTime(){
        return entityData.get(START);
    }

    public long endTime() {
        return entityData.get(END);
    }

    public Vector3f tint() {
        return entityData.get(TINT);
    }

    public StormLife.State funnelState(int funnelIndex, float gameTimeWithPartial) {
        return StormLife.at(gameTimeWithPartial, startTime(), endTime(), getId(), funnelIndex, funnelCount());
    }

    public Vec3 funnelBase(int funnelIndex, float partialTick) {
        float stormAgeTicks = level().getGameTime() + partialTick - startTime();
        Vec3 offset = StormLayout.offset(funnelCount(), funnelIndex, stormAgeTicks, getId());
        double yValue = height(funnelIndex, partialTick);
        return new Vec3(Mth.lerp(partialTick, xo, getX())+offset.x, yValue, Mth.lerp(partialTick, zo, getZ())+offset.z);
    }

    private double height(int funnelIndex, float partialTick) {
        // the eased height only moves while ticking; a far storm uses the synced ground straight away
        if (!Double.isNaN(shown[funnelIndex]) && (!level().isClientSide || ticking())) return Mth.lerp(partialTick, shownOld[funnelIndex], shown[funnelIndex]);
        float height = syncedGround(funnelIndex);
        return Float.isNaN(height) ? Mth.lerp(partialTick, yo, getY()) : height;
    }

    private float syncedGround(int funnelIndex) {
        Vector3f synced = entityData.get(funnelIndex < 3 ? GROUND : GROUND_MORE);
        int slot = funnelIndex % 3;
        return slot == 0 ? synced.x : slot == 1 ? synced.y : synced.z;
    }

    @Override
    public void lerpTo(double worldX, double yValue, double worldZ, float yRot, float xRot, int steps, boolean teleport) {
        interpolatedPositionX = worldX;
        interpolatedPositionY = yValue;
        interpolatedPositionZ = worldZ;
        // ignores the steps param, same as the ship
        lerpSteps = LERP_STEPS;
        // past the client's loaded chunks the entity is not ticked, so glide() would never move it: place it
        // straight away instead, xo/zo keep the last spot so funnelBase still blends over the frame
        if (!ticking()) {
            xo = getX();
            yo = getY();
            zo = getZ();
            setPos(worldX, yValue, worldZ);
            lerpSteps = 0;
        }
    }

    // client side: false while the entity sits in chunks the client has not loaded (a far storm, see StormRange)
    private boolean ticking() {
        return level().getGameTime() - lastTickTime <= 2L;
    }

    @Override
    public boolean isInvulnerableTo(DamageSource source) {
        return true;
    }

    @Override
    public boolean shouldRenderAtSqrDistance(double distance) {
        return true;
    }


    @Override
    public void tick() {
        super.tick();
        lastTickTime = level().getGameTime();
        glide();
        if (level() instanceof ServerLevel level) {
            settle();
            serverTick(level);
        } else {
            follow();
        }
    }

    private void glide() {
        if (!level().isClientSide || lerpSteps <= 0) return;
        double worldX = getX() + (interpolatedPositionX-getX()) / lerpSteps;
        double yValue = getY() + (interpolatedPositionY - getY()) / lerpSteps;
        double worldZ = getZ() + (interpolatedPositionZ - getZ()) / lerpSteps;
        lerpSteps--;
        setPos(worldX, yValue, worldZ);
    }


    private void follow(){
        for(int i = 0; i < StormType.MAX_FUNNELS; i++) {
            float target = syncedGround(i);
            if (Float.isNaN(target)) continue;
            if (Double.isNaN(shown[i])) {
                shown[i] = target;
                shownOld[i] = target;
                continue;
            }
            shownOld[i] = shown[i];
            shown[i] += (target - shown[i]) * SHOWN_EASE;
        }
    }

    private void publish() {
        Vector3f first = new Vector3f(StormSurface.quantize(ground[0]), StormSurface.quantize(ground[1]), StormSurface.quantize(ground[2]));
        if (!first.equals(entityData.get(GROUND))) entityData.set(GROUND, first);
        Vector3f second = new Vector3f(StormSurface.quantize(ground[3]), StormSurface.quantize(ground[4]), Float.NaN);
        if (!second.equals(entityData.get(GROUND_MORE))) entityData.set(GROUND_MORE, second);
    }

    private void settle() {
        StormType type = type();
        int funnelTotal = funnelCount();
        float stormAgeTicks = level().getGameTime() - startTime();
        boolean resample = tickCount % SAMPLE_INTERVAL == 0 || Double.isNaN(anchorTarget);
        if (resample) anchorTarget = StormSurface.sample(level(), getX(), getZ(), type.foot());
        anchor = StormSurface.ease(anchor, anchorTarget);
        for (int i = 0; i < funnelTotal; i++) {
            if (resample) {
                Vec3 offset = StormLayout.offset(funnelTotal, i, stormAgeTicks, getId());
                groundTarget[i] = StormSurface.sample(level(), getX() + offset.x, getZ() + offset.z, funnelType(i).foot());
            }
            ground[i] = StormSurface.ease(ground[i], groundTarget[i]);
        }
        publish();
    }

    private void serverTick(ServerLevel serverLevel) {
        long time = serverLevel.getGameTime();
        StormType type = type();
        if (tickCount % 20 == 0) {
            Player near = nearestPlayer(serverLevel);
            guide = near == null ? null : near.position();
        }

        // no player around for a while = storm just goes away
        boolean abandoned = tickCount % 100 == 0 && guide == null;
        if(time >= endTime() || abandoned) {
            discard();
            return;
        }

        if (carved.size() > CARVE_LIMIT) carved.clear();
        int funnelTotal = funnelCount();
        steer(serverLevel, lead(time, funnelTotal));

        for (int i = 0; i < funnelTotal; i++) {
            StormType part = funnelType(i);
            StormLife.State funnelLifeState = funnelState(i, time);
            Vec3 funnelFootBase = funnelBase(i, 0f);
            if ((time + i) % StormImpact.PULL_EVERY == 0) StormImpact.pull(serverLevel, part, funnelFootBase, funnelLifeState);
            if ((time + i) % 10 == 0) StormImpact.hurt(serverLevel, part, funnelFootBase, funnelLifeState);
            if ((time + i) % 4 == 0) StormImpact.scour(serverLevel, part, funnelFootBase, funnelLifeState, carved);
            if(!touched[i] && funnelLifeState.grounded()) {
                touched[i] = true;
                StormImpact.touchdown(serverLevel, part, funnelFootBase, carved);
            }
        }

        StormImpact.bolt(serverLevel, this, time);
        viewers.sync(serverLevel, this, tickCount % VIEW_SYNC_INTERVAL == 0);
    }

    private Player nearestPlayer(ServerLevel serverLevel) {
        Player nearest = null;
        double best = DESPAWN_RANGE*DESPAWN_RANGE;
        for (ServerPlayer player : serverLevel.players()) {
            double distance = nearestFunnelSqr(player.getX(), player.getZ());
            if (distance >= best) continue;
            best = distance;
            nearest = player;
        }
        return nearest;
    }

    private StormLife.State lead(long time, int funnelTotal) {
        StormLife.State best = funnelState(0, time);
        for(int i = 1; i < funnelTotal; i++) {
            StormLife.State funnelLifeState = funnelState(i, time);
            if(funnelLifeState.reach() > best.reach()) best = funnelLifeState;
        }
        return best;
    }

    private void steer(ServerLevel serverLevel, StormLife.State leadFunnelState) {
        if (tickCount % 60 == 0) aim = (random.nextFloat() - 0.5f) * 2f * TURN_LIMIT;
        turn += (aim - turn) * TURN_EASE;
        heading = heading.yRot(turn);

        if (guide != null) {
            double deltaX = guide.x - getX();
            double deltaZ = guide.z - getZ();
            double distance = WeatherMath.horizontalDistance(deltaX, deltaZ);
            if(distance > CosmosStormManager.range(serverLevel) * LEASH) heading = heading.add(deltaX / distance*GUIDE_PULL, 0.0, deltaZ / distance*GUIDE_PULL);
        }
        heading = heading.lengthSqr() < 1.0E-6 ? new Vec3(1.0, 0.0, 0.0) : heading.normalize();

        // slower while the funnel is still coming down
        double descent = 0.25 + 0.75 * leadFunnelState.reach() * leadFunnelState.reach() * leadFunnelState.reach();
        double pace = type().speed() * descent*(0.35 + 0.65*leadFunnelState.thin());
        double worldX = getX() + heading.x*pace;
        double worldZ = getZ() + heading.z*pace;
        if (!serverLevel.isPositionEntityTicking(new BlockPos(Mth.floor(worldX), 0, Mth.floor(worldZ)))) {
            heading = heading.yRot(BLOCKED_TURN).normalize();
            return;
        }
        setPos(worldX, Double.isNaN(anchor) ? getY() : anchor, worldZ);
    }

    @Override
    protected void defineSynchedData() {
        entityData.define(KIND, 0);
        entityData.define(START, -1L);
        entityData.define(END, 0L);
        entityData.define(TINT, new Vector3f(1f, 1f, 1f));
        entityData.define(VARIANT, 0);
        entityData.define(GROUND, new Vector3f(Float.NaN, Float.NaN, Float.NaN));
        entityData.define(GROUND_MORE, new Vector3f(Float.NaN, Float.NaN, Float.NaN));
    }

    @Override
    protected void readAdditionalSaveData(CompoundTag stormSaveTag) {
        if (!stormSaveTag.contains("Start")) return;
        entityData.set(KIND, stormSaveTag.getInt("Kind"));
        entityData.set(VARIANT, stormSaveTag.getInt("Variant"));
        entityData.set(START, stormSaveTag.getLong("Start"));
        entityData.set(END, stormSaveTag.getLong("End"));
        entityData.set(TINT, new Vector3f(stormSaveTag.getFloat("TintR"), stormSaveTag.getFloat("TintG"), stormSaveTag.getFloat("TintB")));
        heading = new Vec3(stormSaveTag.getDouble("HeadX"), 0.0, stormSaveTag.getDouble("HeadZ"));
        // after a reload dont redo the touchdown crater
        Arrays.fill(touched, true);
    }

    @Override
    protected void addAdditionalSaveData(CompoundTag stormSaveTag) {
        stormSaveTag.putInt("Kind", entityData.get(KIND));
        stormSaveTag.putInt("Variant", entityData.get(VARIANT));
        stormSaveTag.putLong("Start", startTime());
        stormSaveTag.putLong("End", endTime());
        Vector3f tint = tint();
        stormSaveTag.putFloat("TintR", tint.x);
        stormSaveTag.putFloat("TintG", tint.y);
        stormSaveTag.putFloat("TintB", tint.z);
        stormSaveTag.putDouble("HeadX", heading.x);
        stormSaveTag.putDouble("HeadZ", heading.z);
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }
}