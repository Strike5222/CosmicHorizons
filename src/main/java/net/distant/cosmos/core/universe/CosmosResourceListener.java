package net.distant.cosmos.core.universe;

import net.distant.cosmos.api.universe.registry.post.CosmosPostShaderRegistry;
import net.distant.cosmos.api.universe.registry.shader.CosmosShaderRegistry;
import net.distant.cosmos.api.universe.render.CosmosEngine;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.soul.shade.api.events.reload.PostShaderReloadEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Mod.EventBusSubscriber(
        modid = "cosmos",
        bus  = Mod.EventBusSubscriber.Bus.MOD,
        value = Dist.CLIENT
)
public class CosmosResourceListener implements PreparableReloadListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(CosmosResourceListener.class);

    @SubscribeEvent
    public static void onRegisterReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener(new CosmosResourceListener());
        LOGGER.info("[CosmosResourceListener] Registered");
    }

    @Override
    public CompletableFuture<Void> reload(
            PreparationBarrier barrier,
            ResourceManager resourceManager,
            ProfilerFiller preparationsProfiler,
            ProfilerFiller reloadProfiler,
            Executor backgroundExecutor,
            Executor gameExecutor
    ) {
        // usual reload listener pattern, wait on the barrier befor touching anything
        return CompletableFuture
                .supplyAsync(() -> null,backgroundExecutor)
                .thenCompose(barrier::wait)
                .thenRunAsync(() -> {
                    try {
                        LOGGER.info("[CosmosResourceListener] Reloading shader registries...");

                        CosmosShaderRegistry.reloadAll();
                        CosmosPostShaderRegistry.reloadAll();
                        CosmosEngine.fireReload();
                        LOGGER.info("[CosmosResourceListener] Reload completed successfully.");
                    } catch (Exception reloadFailure) {
                        // dont let a shader failure kill the whole reload
                        LOGGER.error("[CosmosResourceListener] Reload failed!", reloadFailure);
                    }
                }, gameExecutor);
    }

    // soul shade reloads its own shaders in a later reload listener than this one and deletes every program it
    // had handed out, including the ones our registries hold. so drop ours again once soul shade says it is done;
    // the next use loads fresh ones. fires once after its shaders and once after its post shaders, both are cheap
    @Mod.EventBusSubscriber(modid = "cosmos", bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
    public static final class AfterSoulShadeReload {
        private AfterSoulShadeReload() {
        }

        @SubscribeEvent
        public static void onSoulShaderReload(PostShaderReloadEvent event) {
            CosmosShaderRegistry.reloadAll();
            CosmosPostShaderRegistry.reloadAll();
        }
    }
}