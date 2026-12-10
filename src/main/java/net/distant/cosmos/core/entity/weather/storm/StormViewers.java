package net.distant.cosmos.core.entity.weather.storm;

import net.distant.cosmos.core.weather.storm.StormRange;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Mod.EventBusSubscriber
final class StormViewers {

    private final Set<UUID> vanilla = new HashSet<>();
    private final Set<UUID> assisted = new HashSet<>();

    @SubscribeEvent
    public static void onStartTracking(PlayerEvent.StartTracking event) {
        if (!(event.getTarget() instanceof StormEntity storm)) return;
        UUID playerUuid = event.getEntity().getUUID();
        storm.viewers().vanilla.add(playerUuid);
        storm.viewers().assisted.remove(playerUuid);
    }

    @SubscribeEvent
    public static void onStopTracking(PlayerEvent.StopTracking event) {
        if (!(event.getTarget() instanceof StormEntity storm)) return;
        storm.viewers().vanilla.remove(event.getEntity().getUUID());
    }

    void sync(ServerLevel serverLevel, StormEntity storm, boolean scan) {
        if (!scan && assisted.isEmpty()) return;
        double view = StormRange.sync(serverLevel);
        double limit = view * view;
        Set<UUID> wanted = new HashSet<>();

        for (ServerPlayer player : serverLevel.players()) {
            UUID playerUuid = player.getUUID();
            if (vanilla.contains(playerUuid)) continue;
            boolean known = assisted.contains(playerUuid);
            if (!known && !scan) continue;
            if (storm.nearestFunnelSqr(player.getX(), player.getZ()) > limit) continue;

            wanted.add(playerUuid);
            if (!known) {
                assisted.add(playerUuid);
                player.connection.send(storm.getAddEntityPacket());
            }
            if (!known || scan) {
                List<SynchedEntityData.DataValue<?>> values = storm.getEntityData().getNonDefaultValues();
                if(values != null) player.connection.send(new ClientboundSetEntityDataPacket(storm.getId(), values));
            }
            player.connection.send(new ClientboundTeleportEntityPacket(storm));
        }

        Iterator<UUID> iterator = assisted.iterator();
        while (iterator.hasNext()) {
            UUID playerUuid = iterator.next();
            if (wanted.contains(playerUuid) || vanilla.contains(playerUuid)){
                if (vanilla.contains(playerUuid)) iterator.remove();
                continue;
            }
            iterator.remove();
            if (serverLevel.getPlayerByUUID(playerUuid) instanceof ServerPlayer player) {
                player.connection.send(new ClientboundRemoveEntitiesPacket(storm.getId()));
            }
        }
    }

    void releaseAll(ServerLevel serverLevel, int entityId) {
        for (UUID viewerUuid : assisted) {
            if (serverLevel.getPlayerByUUID(viewerUuid) instanceof ServerPlayer player) {
                player.connection.send(new ClientboundRemoveEntitiesPacket(entityId));
            }
        }
        assisted.clear();
        vanilla.clear();
    }
}
