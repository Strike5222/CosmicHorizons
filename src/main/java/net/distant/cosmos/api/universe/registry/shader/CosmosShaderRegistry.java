package net.distant.cosmos.api.universe.registry.shader;


import net.distant.cosmos.CosmosMod;
import net.soul.shade.api.manager.SoulShaderManager;
import net.soul.shade.api.shader.config.SoulShaderConfig;
import net.soul.shade.api.shader.core.SoulShader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// loads and keeps the shaders - anything asked before soul is ready gets queued and loaded later
// shaders are now loaded in cosmosshaders in registry now
public final class CosmosShaderRegistry {

    private static final Map<String, SoulShader> SHADERS = new ConcurrentHashMap<>();
    private static final Map<String, PendingLoad> PENDING = new LinkedHashMap<>(); // asked for before the shader manager was ready
    private static final Map<String, SoulShaderConfig> CONFIGS = new ConcurrentHashMap<>(); // shaders built from code, kept so a reload can rebuild them
    private static final Object PENDING_LOCK = new Object();

    private CosmosShaderRegistry(){
    }

    public static SoulShader loadSingle(String namespace, String name) {
        flushPending();

        String shaderKey=key(namespace, name);
        SoulShader existing= SHADERS.get(shaderKey);
        if (existing != null) {
            return existing;
        }

        if (!SoulShaderManager.getInstance().isInitialized()) {
            queuePending(shaderKey, namespace, name, null);
            CosmosMod.LOGGER.info("Queued shader " + shaderKey);
            return null;
        }

        try {
            SoulShader shader= SoulShaderManager.getInstance().loadSingle(namespace, name);
            SHADERS.put(shaderKey, shader);
            return shader;
        } catch (Exception loadFailure) {
            CosmosMod.LOGGER.error("Failed to load shader " + shaderKey, loadFailure);
            return null;
        }
    }

    public static SoulShader loadFromConfig(String namespace, String name, SoulShaderConfig config) {
        flushPending();

        String shaderKey = key(namespace, name);
        CONFIGS.put(shaderKey, config);
        if(!SoulShaderManager.getInstance().isInitialized()) {
            queuePending(shaderKey, namespace, name, config);
            CosmosMod.LOGGER.info("Queued shader " + shaderKey);
            return null;
        }
        try {
            SoulShader shader=SoulShaderManager.getInstance().createShaderFromConfig(namespace, name, config);
            SHADERS.put(shaderKey, shader);
            return shader;
        } catch(Exception loadFailure){
            CosmosMod.LOGGER.error("Failed to load shader from config " + shaderKey, loadFailure);
            return null;
        }
    }

    public static SoulShader get(String namespace, String name){
        flushPending();
        return SHADERS.get(key(namespace, name));
    }

    public static void removeShader(String namespace, String name) {
        String shaderKey = key(namespace, name);
        CONFIGS.remove(shaderKey);
        SHADERS.remove(shaderKey);
        synchronized (PENDING_LOCK){
            PENDING.remove(shaderKey);
        }
        SoulShaderManager.removeShader(namespace, name);
    }
    // drops every loaded shader and queues it again, so the next get()/loadSingle() builds a fresh one.
    // must run AFTER soul shade has reloaded its shaders (PostShaderReloadEvent, see CosmosResourceListener):
    // building them earlier, in our own resource listener, let soul shade's later reload delete them again,
    // so every planet drew with a dead program after F3+T
    public static void reloadAll() {
        synchronized (PENDING_LOCK) {
            for (String shaderKey : SHADERS.keySet()) {
                int sep = shaderKey.indexOf(':');
                if (sep < 0) continue;
                PENDING.putIfAbsent(shaderKey, new PendingLoad(shaderKey, shaderKey.substring(0, sep), shaderKey.substring(sep + 1), CONFIGS.get(shaderKey)));
            }
            SHADERS.clear();
        }
        // the manager caches the shader objects it handed out, those are the old ones now
        CosmosShaderManager.clearResolved();
    }

    // loads the queued ones once soul is initalised
    public static void flushPending(){
        if(PENDING.isEmpty()) {
            return;
        }
        if (!SoulShaderManager.getInstance().isInitialized()){
            return;
        }
        // checked again inside the lock
        List<PendingLoad> toLoad;

        synchronized (PENDING_LOCK) {
            if (PENDING.isEmpty()) {
                return;
            }
            toLoad=new ArrayList<>(PENDING.values());
            PENDING.clear();
        }
        for (PendingLoad pending : toLoad) {
            try {
                SoulShader shader = pending.config != null
                        ? SoulShaderManager.getInstance().createShaderFromConfig(pending.namespace, pending.name, pending.config)
                        : SoulShaderManager.getInstance().loadSingle(pending.namespace, pending.name);
                SHADERS.put(pending.key, shader);

                CosmosMod.LOGGER.info("Loaded queued shader " + pending.key);
            } catch (Exception loadFailure) {
                CosmosMod.LOGGER.error("Failed to load queued shader " + pending.key, loadFailure);
            }
        }
    }

    public static Set<String> registeredKeys() {
        return Set.copyOf(SHADERS.keySet());
    }

    public static Set<String> pendingKeys() {
        synchronized (PENDING_LOCK) {
            return Set.copyOf(PENDING.keySet());
        }
    }
    private static void queuePending(String shaderKey, String namespace, String name, SoulShaderConfig config) {
        synchronized (PENDING_LOCK) {
            PENDING.put(shaderKey, new PendingLoad(shaderKey, namespace, name, config));
        }
    }
    private static String key(String namespace, String name){
        return namespace + ":" + name;
    }
    private static final class PendingLoad {
        final String key;
        final String namespace;
        final String name;
        final SoulShaderConfig config;

        PendingLoad(String shaderKey, String namespace, String name, SoulShaderConfig config){
            this.key = shaderKey;
            this.namespace = namespace;
            this.name = name;
            this.config = config;
        }
    }
}