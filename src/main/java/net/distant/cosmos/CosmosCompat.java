package net.distant.cosmos;

import net.minecraftforge.fml.ModList;

// mod check class for all the official addons and well ya thats it
// later will be used for dh,embeddium,oculus perhaps
public class CosmosCompat {

    public static final String COSMOS_ID = "cosmos";
    public static final String SPHEROMATIC_ID = "spheromatic";
    public static final String REALIO_ID = "realio";
    public static final String EMS_ID = "ems";

    public static final String TRAPPIST_ID = "trappist";
    public static final String MAYHEM_ID = "mayhem";

    public static final String VANILLITE_ID = "vanillite";
    public static final String MACHINE_WORLD_ID = "machine";
    public static final String DISTANT_HORIZONS_ID = "distanthorizons";
    public static final String VOXY_ID = "voxy";

    public static final boolean Cosmos = ModList.get().isLoaded(COSMOS_ID);
    public static final boolean Spheromatic = ModList.get().isLoaded(SPHEROMATIC_ID);
    public static final boolean Realio = ModList.get().isLoaded(REALIO_ID);
    public static final boolean EMS = ModList.get().isLoaded(EMS_ID);
    public static final boolean Trappist = ModList.get().isLoaded(TRAPPIST_ID);
    public static final boolean Mayhem = ModList.get().isLoaded(MAYHEM_ID);
    public static final boolean Vanillite = ModList.get().isLoaded(VANILLITE_ID);
    public static final boolean MachineWorld =ModList.get().isLoaded(MACHINE_WORLD_ID);
    public static final boolean DistantHorizons = ModList.get().isLoaded(DISTANT_HORIZONS_ID);
    public static final boolean Voxy = ModList.get().isLoaded(VOXY_ID);

    public static boolean isLoaded(String modId) {
        return modId != null && ModList.get().isLoaded(modId);
    }

    public static String getActiveNamespace(){
        if (Realio)
            return "realio";

        if (Spheromatic)
            return "spheromatic";

        if (Vanillite)
            return "vanillite";

        if(Cosmos)
            return "cosmos";

        return "minecraft";
    }
}