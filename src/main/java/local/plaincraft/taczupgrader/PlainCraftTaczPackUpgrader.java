package local.plaincraft.taczupgrader;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PlainCraftTaczPackUpgrader implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("plaincraft_tacz_pack_upgrader");

    @Override
    public void onInitialize() {
        PackUpgrader.run(FabricLoader.getInstance().getGameDir().resolve("tacz"), LOGGER);
    }
}
