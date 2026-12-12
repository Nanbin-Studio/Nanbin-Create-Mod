package com.Nanbin;

import com.Nanbin.Blocks.Blocks;
import com.Nanbin.Items.Items;
import com.Nanbin.ItemsGroup.ItemsGroup;
import com.Nanbin.Registry.SoundEvents;
import com.Nanbin.entity.BlockEntityTypes;
import com.Nanbin.mapping.Registry;
import com.Nanbin.packet.PacketHandler;
import mtr.Keys;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

public final class Init {
    public static final String MOD_ID = "nanbin";
    public static final String MOD_NAME = "Nanbin Create Mod";
    public static final Logger LOGGER = LogManager.getLogger("Nanbin Create Mod");
    public static final String BUILD_VERSION = readBuildVersion();
    public static final String VERSION = versionPart(BUILD_VERSION, 2);
    public static final String VERSION_DATA = versionPart(BUILD_VERSION, 3);
    public static boolean IS_TEST_VERSION = true;   //未发布版本特殊标记
    public static final String DESIGNED_MTR_VERSION = Keys.MOD_VERSION;
    public static final String FINAL_VERSION = BUILD_VERSION + "+MTR" + DESIGNED_MTR_VERSION;

    // 读取构建脚本写入的版本号
    private static String readBuildVersion() {
        try (InputStream stream = Init.class.getResourceAsStream("/nanbin_version.properties")) {
            if (stream != null) {
                final Properties properties = new Properties();
                properties.load(stream);
                final String version = properties.getProperty("version", "").trim();
                if (!version.isEmpty()) {
                    return version;
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to read nanbin_version.properties", e);
        }
        return "unknown";
    }

    private static String versionPart(String version, int count) {
        final String[] parts = version.split("\\+", 2)[0].split("\\.");
        final StringBuilder builder = new StringBuilder();
        for (int i = 0; i < count && i < parts.length; i++) {
            String part = parts[i];
            if (i == count - 1) {
                final int dash = part.indexOf('-');
                if (dash > 0) {
                    part = part.substring(0, dash);
                }
            }
            if (builder.length() > 0) {
                builder.append('.');
            }
            builder.append(part);
        }
        return builder.toString();
    }

    public static void init() {
        LOGGER.info("Hello Nanbin!");

        PacketHandler.registerServerReceivers();

        long startTime = System.currentTimeMillis();
        Map<String, Runnable> initSteps = new LinkedHashMap<>();

        initSteps.put("ItemsGroup", ItemsGroup::init);
        initSteps.put("SoundEvents", SoundEvents::init);
        initSteps.put("Blocks", Blocks::init);
        initSteps.put("BlockEntityTypes", BlockEntityTypes::init);
        initSteps.put("Items", Items::init);

        int currentStep = 1;
        for (Map.Entry<String, Runnable> step : initSteps.entrySet()) {
            LOGGER.info("Nanbin Create Mod is registering , Please wait... {} ({}/{})", step.getKey(), currentStep, initSteps.size());
            step.getValue().run();
            currentStep++;
        }

        long endTime = System.currentTimeMillis();
        long duration = endTime - startTime;
        LOGGER.info("Nanbin Create Mod has successfully registered in {} ms.", duration);
    }
}
