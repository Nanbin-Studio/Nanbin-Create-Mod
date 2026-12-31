package com.Nanbin;

import com.Nanbin.client.ClientData.NanbinClientConfig;
import com.Nanbin.client.CRTRailwaySignEditor.legacy.CRTSignRegistry;
import com.Nanbin.client.Drawing.NanbinSignLoader;
import com.Nanbin.client.Drawing.RouteMapOverride;
import com.Nanbin.client.FiltersGroup.FiltersGroup;
import com.Nanbin.client.FiltersGroup.FiltersMenu;
import com.Nanbin.client.JavaScriptSupport.CRTJsSignLoader;
import com.Nanbin.client.Registry.BlockColor;
import com.Nanbin.client.Registry.BlockEntityRender;
import com.Nanbin.client.Registry.RenderLayerReg;
import com.Nanbin.packet.PacketOpenScreen;
import com.Nanbin.signage.crt.CRTSignPaddingConfig;
import dev.architectury.event.events.client.ClientTickEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.LinkedHashMap;
import java.util.Map;

public class InitClient {
    private static final Logger LOGGER = LogManager.getLogger("Nanbin Create Mod");

    public static void init() {
        initRendering();
        initMenuAndRenderLayers();
    }
    public static void initRendering() {
        // 客户端注册 S2C 包接收器

        Map<String, Runnable> ClientinitSteps = new LinkedHashMap<>();

        ClientinitSteps.put("PacketOpenScreen", PacketOpenScreen::registerClientReceivers);
        ClientinitSteps.put("BlockEntityRender", BlockEntityRender::init);
        ClientinitSteps.put("BlockColor", BlockColor::init);
        ClientinitSteps.put("NanbinSignLoader", NanbinSignLoader::register);
        // CRT sign presets (signs.json / crt_signs.json) for the CRT editor.
        ClientinitSteps.put("CRTSignRegistry", CRTSignRegistry::register);
        // CRT whole-sign JS style list (crt_js_signs_config.json).
        ClientinitSteps.put("CRTJsSignLoader", CRTJsSignLoader::register);
        // Resource-pack font overrides: clear font/text caches after every resource reload.
        ClientinitSteps.put("FontReload", InitClient::registerFontReloadListener);
        // CRT 元素默认内边距：与 NanbinSignLoader 共用 MTR 的资源重载回调
        ClientinitSteps.put("CRTSignPaddingConfig", CRTSignPaddingConfig::register);
        ClientinitSteps.put("RouteMapOverride", InitClient::initRouteMapOverride);

        runClientInitSteps(ClientinitSteps);
    }

    /**
     * Clear caches that hold rasterized or measured text when a resource pack changes.
     * The font objects themselves are cached in {@code CustomFontTextureCache}; clearing
     * them makes the resource-pack font effective on the next frame.
     */
    private static void registerFontReloadListener() {
        mtr.client.CustomResources.registerReloadListener(resourceManager -> {
            try {
                com.Nanbin.client.Drawing.CustomFontTextureCache.instance.clearCache();
                com.Nanbin.client.CRTRailwaySignEditor.render.CRTSignLayoutPainter.clearCaches();
                com.Nanbin.client.JavaScriptSupport.JSSignTextureBaker.clearCaches();
            } catch (Throwable t) {
                LOGGER.warn("Failed to clear font/text texture caches after resource reload", t);
            }
        });
    }

    /** 每次启动游戏后按配置拉取线路图并覆盖；同时挂上每 tick 的自动恢复。 */
    private static void initRouteMapOverride() {
        RouteMapOverride.apply(NanbinClientConfig.getRouteMapUrl());
        ClientTickEvent.CLIENT_POST.register(client -> RouteMapOverride.tick());
    }

    /**
     * Registers creative-tab filters and block render layers.
     * These access blocks directly, so they must run after blocks are registered.
     */
    public static void initMenuAndRenderLayers() {
        Map<String, Runnable> ClientinitSteps = new LinkedHashMap<>();

        ClientinitSteps.put("FiltersGroup", FiltersGroup::init);
        ClientinitSteps.put("FiltersMenu", FiltersMenu::init);
        ClientinitSteps.put("RenderLayer", RenderLayerReg::init);

        runClientInitSteps(ClientinitSteps);
    }

    private static void runClientInitSteps(Map<String, Runnable> ClientinitSteps) {
        int currentStep = 1;

        for (Map.Entry<String, Runnable> step : ClientinitSteps.entrySet()) {
            LOGGER.info("Nanbin Create Mod is registering , Please wait... {} ({}/{})", step.getKey(), currentStep, ClientinitSteps.size());
            step.getValue().run();
            currentStep++;
        }
    }
}
