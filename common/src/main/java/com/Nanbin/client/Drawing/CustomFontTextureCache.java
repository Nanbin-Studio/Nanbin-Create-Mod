package com.Nanbin.client.Drawing;

import com.Nanbin.client.RouteMap.RouteMapGenerator.StationNameLayout;
import mtr.client.Config;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.resource.Resource;
import net.minecraft.resource.ResourceManager;
import net.minecraft.util.Identifier;

import java.awt.*;
import javax.annotation.Nullable;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.Nanbin.Init.LOGGER;

public class CustomFontTextureCache {
	public static final CustomFontTextureCache instance = new CustomFontTextureCache();

	public enum FontType {
		SOURCE_HAN("Source Han Sans SC Bold", "/assets/nanbin/font/sourcehansanssc_bold.otf"),
		SOURCE_SANS_3("Source Sans 3", "/assets/nanbin/font/sourcesans3_regular.ttf"),
		SOURCE_HAN_REGULAR("Source Han Sans HW SC Regular", "/assets/nanbin/font/sourcehansanshwsc_regular.otf"),
		SOURCE_HAN_BOLD("Source Han Sans SC Bold", "/assets/nanbin/font/sourcehansanssc_bold.otf"),
		SOURCE_SANS_REGULAR("Source Sans 3 Regular", "/assets/nanbin/font/sourcesans3_regular.ttf"),
		SOURCE_SANS_SEMIBOLD("Source Sans 3 SemiBold", "/assets/nanbin/font/sourcesans3_semibold.ttf");

		public final String displayName;
		public final String path;

		FontType(String displayName, String path) {
			this.displayName = displayName;
			this.path = path;
		}

		/** 资源包内的字体路径（assets/nanbin/<...>）。 */
		public Identifier resourceId() {
			final String relative = path.startsWith("/assets/nanbin/") ? path.substring("/assets/nanbin/".length()) : path;
			return new Identifier("nanbin", relative);
		}

		public boolean isBoldWeight() {
			return this == SOURCE_HAN_BOLD || this == SOURCE_SANS_SEMIBOLD;
		}

		/** 是否是中文字体（含 CJK 字形，可回退画拉丁）。 */
		public boolean isCjkFont() {
			return this == SOURCE_HAN_REGULAR || this == SOURCE_HAN_BOLD;
		}

		/**
		 * 按文本内容选字体：含 CJK → 中文字体（按 {@code bold} 选父级/粗体）；
		 * 纯英文/数字 → Source Sans 3（按 {@code bold} 选 Regular/SemiBold）。
		 */
		public static FontType forText(@Nullable String text, boolean bold) {
			if (text != null && !text.isEmpty() && FontRenderUtils.containsCjk(text)) {
				return bold ? SOURCE_HAN_BOLD : SOURCE_HAN_REGULAR;
			}
			return bold ? SOURCE_SANS_SEMIBOLD : SOURCE_SANS_REGULAR;
		}

		/** 在「调用方指定字重」的前提下按内容选字体。 */
		public static FontType resolve(@Nullable FontType requested, @Nullable String text) {
			return forText(text, requested != null && requested.isBoldWeight());
		}
	}

	public FontType selectedFont = FontType.SOURCE_HAN_REGULAR;
	public int fontSize = 48;

	private final Map<FontType, Font> rawFonts = new HashMap<>();
	private final java.util.Set<FontType> failedFonts = java.util.EnumSet.noneOf(FontType.class);
	private final String textureIdPrefix = "nanbin_font_" + UUID.randomUUID().toString().replace("-", "") + "_";
	private int textureCounter = 0;

	/** 所有字体/牌面纹理由同一个 LRU 管理，按估算字节数封顶（NativeImage + 显存各占一份）。 */
	private static final int MAX_CACHE_ENTRIES = 512;
	private static final long MAX_CACHE_BYTES = 64L * 1024L * 1024L;
	/** 仍在本帧使用的热贴图不淘汰：避免可见牌面超过字节预算时逐帧重烘（抖动）；空闲超过该时长的才移除。 */
	private static final long CACHE_IDLE_EVICT_MS = 5000L;
	/** 纹理可能仍被当前帧已录制的顶点引用，延迟销毁。 */
	private static final long TEXTURE_DESTROY_DELAY_MS = 3000L;

	private final LinkedHashMap<String, CachedTexture> textureCache = new LinkedHashMap<>(256, 0.75F, true);
	private final Map<Identifier, Long> pendingDestroy = new HashMap<>();
	private long cachedBytes = 0L;
	private long lastTrimCheck = 0L;

	private static final class CachedTexture {
		private final Identifier identifier;
		private final long bytes;
		@Nullable
		private final FittedTextTexture fitted;
		private long lastUsedAt;

		private CachedTexture(Identifier identifier, long bytes, @Nullable FittedTextTexture fitted) {
			this.identifier = identifier;
			this.bytes = bytes;
			this.fitted = fitted;
			this.lastUsedAt = System.currentTimeMillis();
		}
	}

	private static long imageBytes(NativeImage image) {
		return (long) image.getWidth() * (long) image.getHeight() * 4L;
	}

	@Nullable
	private CachedTexture lookup(String cacheKey) {
		processPendingDestroy();
		final CachedTexture entry = textureCache.get(cacheKey);
		final long now = System.currentTimeMillis();
		if (entry != null) {
			entry.lastUsedAt = now;
		}
		maybeTrimCache(now);
		return entry;
	}

	/** 缓存一条新贴图；超出条数或字节预算时按 LRU 淘汰并延迟销毁 GPU 纹理。 */
	private void remember(String cacheKey, Identifier identifier, long bytes, @Nullable FittedTextTexture fitted) {
		final CachedTexture previous = textureCache.put(cacheKey, new CachedTexture(identifier, bytes, fitted));
		if (previous != null) {
			cachedBytes -= previous.bytes;
			queueDestroy(previous.identifier);
		}
		cachedBytes += bytes;
		final long now = System.currentTimeMillis();
		if (textureCache.size() > MAX_CACHE_ENTRIES * 2 || cachedBytes > MAX_CACHE_BYTES * 2L) {
			// 越过硬上限时必须立即回收；软预算只按 1 秒节流扫描，避免一批热贴图反复全表扫描却淘汰不了任何条目。
			lastTrimCheck = now;
			trimCache();
		} else {
			maybeTrimCache(now);
		}
		processPendingDestroy();
	}

	private void maybeTrimCache(long now) {
		if ((textureCache.size() > MAX_CACHE_ENTRIES || cachedBytes > MAX_CACHE_BYTES) && now - lastTrimCheck >= 1000L) {
			lastTrimCheck = now;
			trimCache();
		}
	}

	private void trimCache() {
		final java.util.Iterator<Map.Entry<String, CachedTexture>> iterator = textureCache.entrySet().iterator();
		final long now = System.currentTimeMillis();
		final int hardEntries = MAX_CACHE_ENTRIES * 2;
		final long hardBytes = MAX_CACHE_BYTES * 2L;
		final boolean hardLimit = textureCache.size() > hardEntries || cachedBytes > hardBytes;
		// 硬上限只降到硬上限为止，而不是一路清到软预算，避免可见牌面较多时整批淘汰→逐帧重烘。
		final int targetEntries = hardLimit ? hardEntries : MAX_CACHE_ENTRIES;
		final long targetBytes = hardLimit ? hardBytes : MAX_CACHE_BYTES;
		while (iterator.hasNext() && textureCache.size() > 1
				&& (textureCache.size() > targetEntries || cachedBytes > targetBytes)) {
			final CachedTexture eldest = iterator.next().getValue();
			if (!hardLimit && now - eldest.lastUsedAt < CACHE_IDLE_EVICT_MS) {
				continue;
			}
			iterator.remove();
			cachedBytes -= eldest.bytes;
			queueDestroy(eldest.identifier);
		}
	}

	private void queueDestroy(@Nullable Identifier identifier) {
		if (identifier != null) {
			pendingDestroy.put(identifier, System.currentTimeMillis());
		}
	}

	private void processPendingDestroy() {
		if (pendingDestroy.isEmpty()) {
			return;
		}
		final long now = System.currentTimeMillis();
		final java.util.Iterator<Map.Entry<Identifier, Long>> iterator = pendingDestroy.entrySet().iterator();
		while (iterator.hasNext()) {
			final Map.Entry<Identifier, Long> entry = iterator.next();
			if (now - entry.getValue() < TEXTURE_DESTROY_DELAY_MS) {
				continue;
			}
			try {
				MinecraftClient.getInstance().getTextureManager().destroyTexture(entry.getKey());
			} catch (Throwable ignored) {
			}
			iterator.remove();
		}
	}

	/**
	 * 释放一张由本类注册、但不归 LRU 管理的纹理（例如 WebImageCache 淘汰网络图片时调用）。
	 * 实际销毁会延后，避免当前帧已录制的顶点采样到已删除的纹理。
	 */
	public void releaseTexture(@Nullable Identifier identifier) {
		queueDestroy(identifier);
		processPendingDestroy();
	}

	// 无MTR兜底，缺失字体返回空占位纹理（你可自行替换默认纯色图）
	private Identifier fallbackEmptyTex;

	private CustomFontTextureCache() {
		// 兜底纹理改为懒创建：类初始化可能早于 GL 上下文就绪，不能在构造函数里注册动态纹理
	}

	// region 对外API
	public Identifier getTextTexture(String text, float maxWidth) {
		return getTextTexture(text, maxWidth, selectedFont);
	}

	public Identifier getTextTexture(String text, float maxWidth, FontType fontType) {
		return getTextTexture(text, maxWidth, fontType, fontSize, Color.WHITE);
	}

	public Identifier getTextTexture(String text, float maxWidth, FontType fontType, int fontSize, Color textColor) {
		final String displayText = extractVisibleText(text);
		if (displayText.isEmpty()) {
			return fallbackTex();
		}

		final int resolution = Config.dynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|" + fontType.name() + "|" + displayText + "|" + maxWidth + "|" + fontSize + "|" + textColor.getRGB();
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font rawFont = getRawFont(fontType);
		if (rawFont == null) {
			return fallbackTex();
		}
		final NativeImage nativeImage = TextRenderer.render(displayText, maxWidth, rawFont, fontSize, textColor);
		if (nativeImage == null) {
			return fallbackTex();
		}
		final Identifier id = registerTexture(nativeImage, "");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	public static class FittedTextTexture {
		public final Identifier identifier;
		public final int width;
		public final int height;
		// 像素图：JS 指示牌烘焙贴图时直接拿它合成，避免回查纹理
		@Nullable
		public final NativeImage image;

		public FittedTextTexture(Identifier identifier, int width, int height) {
			this(identifier, width, height, null);
		}

		public FittedTextTexture(Identifier identifier, int width, int height, @Nullable NativeImage image) {
			this.identifier = identifier;
			this.width = width;
			this.height = height;
			this.image = image;
		}
	}

	public FittedTextTexture getFittedTextTexture(String text, FontType fontType, int fontSize, Color textColor) {
		return getFittedTextTexture(text, fontType, fontSize, textColor, false);
	}

	public FittedTextTexture getFittedTextTexture(String text, FontType fontType, int fontSize, Color textColor, boolean bold) {
		final String displayText = extractVisibleText(text);
		if (displayText.isEmpty()) {
			return new FittedTextTexture(fallbackTex(), 0, 0);
		}

		final int resolution = Config.dynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|fit|" + fontType.name() + "|" + displayText + "|" + fontSize + "|" + textColor.getRGB() + "|" + bold;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null && cached.fitted != null) {
			return cached.fitted;
		}

		final Font rawFont = getRawFont(fontType);
		if (rawFont == null) {
			return new FittedTextTexture(fallbackTex(), 0, 0);
		}

		final NativeImage nativeImage = FittedTextRenderer.render(displayText, rawFont, fontSize, textColor, bold);
		if (nativeImage == null) {
			return new FittedTextTexture(fallbackTex(), 0, 0);
		}

		final NativeImageBackedTexture texture = new NativeImageBackedTexture(nativeImage);
		final String name = textureIdPrefix + "f" + (textureCounter++);
		final FittedTextTexture result = new FittedTextTexture(
				MinecraftClient.getInstance().getTextureManager().registerDynamicTexture(name, texture),
				nativeImage.getWidth(),
				nativeImage.getHeight(),
				nativeImage
		);
		remember(cacheKey, result.identifier, imageBytes(nativeImage), result);
		return result;
	}

	public Identifier getSignTexture(String stationName, int stationColor, int routeColor, String routeNumber, String platformNumber, float aspect, FontType fontType) {
		return getSignTexture(stationName, stationColor, routeColor, routeNumber, platformNumber, aspect, fontType, fontSize, fontType,
				StationNameLayout.TOP_BAR_END, StationNameLayout.TEXT_END, 0F, 0F, 0F, StationNameLayout.BOTTOM_BAR_START,
				0.5F, 0.02F, StationNameLayout.TEXT_VERTICAL_ALIGN, StationNameLayout.TEXT_BASE_Y_OFFSET,
				0.04F, 0.12F, 0.20F,
				0F, StationNameLayout.CIRCLE_RADIUS_H, StationNameLayout.CIRCLE_RADIUS_W, StationNameLayout.CIRCLE_STROKE_H,
				StationNameLayout.CIRCLE_FONT_RATIO, false, false);
	}

	/**
	 * 全参数版站名牌纹理：布局/字号/圆参数全部由调用方传入（见 {@link SignRenderer}）。
	 * 数据暂缺时回退到空白纹理，不再跳过渲染。
	 */
	public Identifier getSignTexture(String stationName, int stationColor, int routeColor, String routeNumber, String platformNumber, float aspect, FontType fontType, int fontSize, FontType circleFontType, float topBarEnd, float textEnd, float middleBarStart, float middleBarEnd, float middleBarWidth, float bottomBarStart, float latinFontRatio, float gapRatio, float verticalBias, float extraOffsetRatio, float textMarginDefault, float textMarginMedium, float textMarginShort, float circleCenterYOffset, float circleRadiusHRatio, float circleRadiusWRatio, float strokeHRatio, float circleFontRatio, boolean invertedCircle, boolean whiteBackground) {
		final String displayText = extractVisibleText(stationName);
		if (displayText.isEmpty()) {
			return fallbackTex();
		}

		final int resolution = Config.dynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|sign|" + fontType.name() + "|" + fontSize + "|" + circleFontType.name() + "|" + topBarEnd + "|" + textEnd + "|" + middleBarStart + "|" + middleBarEnd + "|" + middleBarWidth + "|" + bottomBarStart + "|" + latinFontRatio + "|" + gapRatio + "|" + verticalBias + "|" + extraOffsetRatio + "|" + textMarginDefault + "|" + textMarginMedium + "|" + textMarginShort + "|" + circleCenterYOffset + "|" + circleRadiusHRatio + "|" + circleRadiusWRatio + "|" + strokeHRatio + "|" + circleFontRatio + "|" + invertedCircle + "|" + whiteBackground + "|" + displayText + "|" + stationColor + "|" + routeColor + "|" + routeNumber + "|" + platformNumber + "|" + aspect;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font rawFont = getRawFont(fontType);
		final Font circleRawFont = getRawFont(circleFontType);

		if (rawFont == null) {
			return fallbackTex();
		}
		final NativeImage nativeImage = SignRenderer.render(displayText, stationColor, routeColor, routeNumber, platformNumber, aspect, rawFont, fontSize, circleRawFont, topBarEnd, textEnd, middleBarStart, middleBarEnd, middleBarWidth, bottomBarStart, latinFontRatio, gapRatio, verticalBias, extraOffsetRatio, textMarginDefault, textMarginMedium, textMarginShort, circleCenterYOffset, circleRadiusHRatio, circleRadiusWRatio, strokeHRatio, circleFontRatio, invertedCircle, whiteBackground);
		if (nativeImage == null) {
			return fallbackTex();
		}
		final Identifier id = registerTexture(nativeImage, "s");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	private static String extractVisibleText(String text) {
		if (text == null || text.isEmpty()) return "";
		final int idx = text.indexOf("||");
		return idx >= 0 ? text.substring(0, idx) : text;
	}

	private Font getRawFont(FontType fontType) {
		final Font cached = rawFonts.get(fontType);
		if (cached != null) {
			return cached;
		}
		if (failedFonts.contains(fontType)) {
			return null;
		}
		Font rawFont = loadFont(fontType);
		if (rawFont == null) {
			// 字体文件缺失时的兜底：改用同族已随包提供的字体，避免整张贴图静默变成空白。
			final FontType fallback = fontType.isCjkFont() ? FontType.SOURCE_HAN_REGULAR : FontType.SOURCE_SANS_REGULAR;
			if (fallback != fontType) {
				rawFont = loadFont(fallback);
				if (rawFont != null) {
					LOGGER.warn("Font [{}] missing, falling back to {}", fontType.name(), fallback.name());
				}
			}
			if (rawFont == null) {
				// 连兜底都没有：记住失败，避免每帧重复读盘 + 刷屏日志
				failedFonts.add(fontType);
			}
		}
		if (rawFont != null) {
			rawFonts.put(fontType, rawFont);
		}
		return rawFont;
	}

	/**
	 * Load a font, preferring resource packs ({@code assets/nanbin/font/...}) and falling
	 * back to the copy bundled in the mod jar. This lets a resource pack replace the font
	 * by shipping a file with the same resource id; F3+T / applying resource packs clears
	 * the font cache and picks the new file up on the next frame.
	 */
	private Font loadFont(FontType fontType) {
		final Identifier resourceId = fontType.resourceId();
		try {
			final MinecraftClient client = MinecraftClient.getInstance();
			if (client != null) {
				final ResourceManager resourceManager = client.getResourceManager();
				if (resourceManager != null) {
					final Optional<Resource> resource = resourceManager.getResource(resourceId);
					if (resource.isPresent()) {
						try (InputStream is = resource.get().getInputStream()) {
							final Font font = Font.createFont(Font.TRUETYPE_FONT, is);
							LOGGER.info("Font [{}] loaded from resource pack: {} (family={})", fontType.name(), resourceId, font.getFamily());
							return font;
						}
					}
				}
			}
		} catch (Throwable t) {
			// Resource manager not ready or the resource-pack font is broken: use the bundled font.
			LOGGER.warn("Font [{}] from resource pack {} could not be used ({}), falling back to bundled font", fontType.name(), resourceId, t.toString());
		}
		try (InputStream is = getClass().getResourceAsStream(fontType.path)) {
			if (is == null) {
				LOGGER.error("Font file not found: {} ({})", fontType.path, fontType.displayName);
				return null;
			}
			final Font font = Font.createFont(Font.TRUETYPE_FONT, is);
			LOGGER.info("Font [{}] loaded from bundled jar: {} (family={})", fontType.name(), fontType.path, font.getFamily());
			return font;
		} catch (Exception e) {
			LOGGER.error("Failed to load font [{}] from {}", fontType.name(), fontType.path, e);
			return null;
		}
	}

	/**
	 * 获取一个纯色纹理（1×1 像素，拉伸绘制即实心矩形），按颜色缓存。
	 * 必须在渲染线程调用。
	 */
	public Identifier getSolidColorTexture(int color) {
		final String cacheKey = "solid|" + color;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}
		final NativeImage nativeImage = new NativeImage(1, 1, false);
		// NativeImage 期望 ABGR（见 FontRenderUtils.toNativeImage），而 color 为 ARGB，需重排字节
		final int abgr = ((color >>> 24) & 0xFF) << 24 | (color & 0xFF) << 16 | ((color >>> 8) & 0xFF) << 8 | ((color >>> 16) & 0xFF);
		nativeImage.setColor(0, 0, abgr);
		final Identifier id = registerTexture(nativeImage, "solid");
		remember(cacheKey, id, 64L, null);
		return id;
	}

	/** 注册一张外部（网络）加载的 NativeImage 为动态纹理，返回其 Identifier。必须在渲染线程调用。 */
	public Identifier registerWebTexture(NativeImage nativeImage) {
		final NativeImageBackedTexture texture = new NativeImageBackedTexture(nativeImage);
		return MinecraftClient.getInstance().getTextureManager().registerDynamicTexture(textureIdPrefix + "web" + (textureCounter++), texture);
	}

	/**
	 * 站台信息屏顶部条带贴图：灰色矩形 + 本站名 + 线路上一站名合成一张纹理，按参数缓存。
	 * 必须在渲染线程调用。
	 */
	public Identifier getStationInfoBandTexture(String stationName, String prevStationName, String nextStationName, int lineColor, boolean flip, FontType fontType, int fontSize, float latinFontRatio, float gapRatio, int textColor, int rectColor, float bandWidth, float bandHeight, float rectLeft, float rectLength, float rectHeight, float rightGap, float margin, int prevFontSize, float prevMaxWidth, float prevMaxHeight) {
		final String displayText = extractVisibleText(stationName);
		final String prevText = extractVisibleText(prevStationName);
		final String nextText = extractVisibleText(nextStationName);
		final int resolution = Config.dynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|sib|" + fontType.name() + "|" + displayText + "|" + prevText + "|" + nextText + "|" + lineColor + "|" + flip + "|" + fontSize + "|" + latinFontRatio + "|" + gapRatio + "|" + textColor + "|" + rectColor + "|" + bandWidth + "|" + bandHeight + "|" + rectLeft + "|" + rectLength + "|" + rectHeight + "|" + rightGap + "|" + margin + "|" + prevFontSize + "|" + prevMaxWidth + "|" + prevMaxHeight;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font rawFont = getRawFont(fontType);
		if (rawFont == null) {
			return fallbackTex();
		}
		final NativeImage nativeImage = StationInfoBandRenderer.render(displayText, prevText, nextText, lineColor, flip, bandWidth, bandHeight, rawFont, fontSize, latinFontRatio, gapRatio, textColor, rectColor, rectLeft, rectLength, rectHeight, rightGap, margin, prevFontSize, prevMaxWidth, prevMaxHeight);
		if (nativeImage == null) {
			return fallbackTex();
		}
		final Identifier id = registerTexture(nativeImage, "sib");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	public void clearCache() {
		for (final CachedTexture entry : textureCache.values()) {
			queueDestroy(entry.identifier);
		}
		textureCache.clear();
		cachedBytes = 0L;
		rawFonts.clear();
		failedFonts.clear();
	}

	/** 1.19.2 兼容：新方法里用的兜底空白纹理。 */
	private Identifier fallbackTex() {
		if (fallbackEmptyTex == null) {
			final NativeImage blankImg = new NativeImage(2, 2, false);
			blankImg.fillRect(0, 0, 2, 2, 0x00000000);
			final NativeImageBackedTexture blankTex = new NativeImageBackedTexture(blankImg);
			fallbackEmptyTex = MinecraftClient.getInstance().getTextureManager()
					.registerDynamicTexture("nanbin_empty_fallback", blankTex);
		}
		return fallbackEmptyTex;
	}

	public Font getJavaFont(@Nullable FontType fontType) {
		return fontType == null ? null : getRawFont(fontType);
	}

	/** 供 UI（编辑器界面）复用的原始 AWT 字体；字体文件缺失时返回 null。 */
	@Nullable
	public Font getRawFontForUi(FontType fontType) {
		return getRawFont(fontType);
	}

	public FittedTextTexture getBilingualFittedTexture(String text, FontType fontType, int fontSize, float latinFontRatio, int maxWidth, Color textColor) {
		return getBilingualFittedTexture(text, fontType, fontSize, latinFontRatio, maxWidth, textColor, 0.04F);
	}

	/** 同上，可指定中/拉两行间距（fontSize 的比例）。 */
	public FittedTextTexture getBilingualFittedTexture(String text, FontType fontType, int fontSize, float latinFontRatio, int maxWidth, Color textColor, float gapRatio) {
		final String displayText = extractVisibleText(text);
		if (displayText.isEmpty()) {
			return new FittedTextTexture(fallbackTex(), 0, 0);
		}

		// 中文行用中文字体、英文行用 Source Sans 3（全项目英文/数字统一）
		final boolean boldWeight = fontType != null && fontType.isBoldWeight();
		final FontType cjkFontType = boldWeight ? FontType.SOURCE_HAN_BOLD : FontType.SOURCE_HAN_REGULAR;
		final FontType latinFontType = boldWeight ? FontType.SOURCE_SANS_SEMIBOLD : FontType.SOURCE_SANS_REGULAR;
		final int resolution = Config.dynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|bil|" + cjkFontType.name() + "|" + latinFontType.name() + "|" + displayText + "|" + fontSize + "|" + latinFontRatio + "|" + maxWidth + "|" + textColor.getRGB() + "|" + gapRatio;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null && cached.fitted != null) {
			return cached.fitted;
		}

		final Font rawFont = getRawFont(cjkFontType);
		final Font latinRawFont = getRawFont(latinFontType);
		// 字体加载失败或渲染失败时不缓存
		if (rawFont == null) {
			return new FittedTextTexture(fallbackTex(), 0, 0);
		}

		final NativeImage nativeImage = BilingualFittedRenderer.render(displayText, rawFont, latinRawFont == null ? rawFont : latinRawFont, fontSize, latinFontRatio, maxWidth, textColor, gapRatio);
		if (nativeImage == null) {
			return new FittedTextTexture(fallbackTex(), 0, 0);
		}

		final FittedTextTexture result = new FittedTextTexture(registerTexture(nativeImage, "bil"), nativeImage.getWidth(), nativeImage.getHeight(), nativeImage);

		remember(cacheKey, result.identifier, imageBytes(nativeImage), result);
		return result;
	}

	/**
	 * PSD 屏蔽门吊板站名牌贴图（白底 + 线路色带 + 圆徽 + 前后站名），对应来源工程
	 * {@code getPSDStationSignTexture}。必须在渲染线程调用。
	 */
	public Identifier getPSDStationSignTexture(String stationName, String prevStationName, String nextStationName, String routeNumber, String stationNumber,
			int lineColor, int textColor, float groupWidth, float bandHeight,
			FontType fontType, FontType circleFontType, int fontSize, int prevFontSize, int badgeFontSize,
			float latinFontRatio, float gapRatio, boolean reverse) {
		final String displayText = extractVisibleText(stationName);
		if (displayText.isEmpty()) {
			return fallbackTex();
		}

		final int resolution = Config.dynamicTextureResolution();
		final String prevText = extractVisibleText(prevStationName);
		final String nextText = extractVisibleText(nextStationName);
		final String cacheKey = "res" + resolution + "|psd|" + fontType.name() + "|" + circleFontType.name() + "|" + displayText + "|" + prevText + "|" + nextText + "|" + routeNumber + "|" + stationNumber + "|" + lineColor + "|" + textColor + "|" + groupWidth + "|" + bandHeight + "|" + fontSize + "|" + prevFontSize + "|" + badgeFontSize + "|" + latinFontRatio + "|" + gapRatio + "|" + reverse;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font rawFont = getRawFont(fontType);
		final Font circleRawFont = getRawFont(circleFontType);
		if (rawFont == null || circleRawFont == null) {
			return fallbackTex();
		}
		final Font psdLatinRawFont = getRawFont(FontType.SOURCE_SANS_REGULAR);
		final NativeImage nativeImage = PSDCRTStationSignRenderer.render(displayText, prevText, nextText, routeNumber, stationNumber,
				lineColor, textColor, groupWidth, bandHeight, rawFont, psdLatinRawFont, circleRawFont, fontSize, prevFontSize, badgeFontSize, latinFontRatio, gapRatio, reverse);
		if (nativeImage == null) {
			return fallbackTex();
		}
		final Identifier id = registerTexture(nativeImage, "psd");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	/**
	 * 吊板线路图贴图：整条线路从首站到末站 + 支线 + 换乘圆徽，对应来源工程
	 * {@code getFasciaLineMapTexture}。必须在渲染线程调用。
	 */
	public Identifier getFasciaLineMapTexture(LineMapData data, float groupBlocks, float bandHeight,
			FontType nameFontType, FontType numberFontType, int nameFontSize, int numberFontSize,
			float latinFontRatio, float gapRatio, int textColor, boolean reverse) {
		if (data == null || data.stations().isEmpty()) {
			return fallbackTex();
		}
		final StringBuilder keyBuilder = new StringBuilder();
		keyBuilder.append("res").append(Config.dynamicTextureResolution())
				.append("|map|").append(nameFontType.name()).append('|').append(numberFontType.name())
				.append('|').append(groupBlocks).append('|').append(bandHeight)
				.append('|').append(nameFontSize).append('|').append(numberFontSize)
				.append('|').append(latinFontRatio).append('|').append(gapRatio).append('|').append(textColor)
				.append('|').append(reverse)
				.append("|loop").append(data.loop())
				.append('|').append(data.lineColor()).append('|').append(data.lineNumber()).append('|').append(data.currentIndex());
		appendLineMapStations(keyBuilder, data.stations());
		for (final LineMapData.Branch branch : data.branches()) {
			keyBuilder.append("|B").append(branch.forkIndex()).append('@').append(branch.lineColor()).append('/').append(branch.lineNumber());
			keyBuilder.append('#');
			appendLineMapStations(keyBuilder, branch.afterStations());
			keyBuilder.append('#');
			appendLineMapStations(keyBuilder, branch.beforeStations());
		}
		final String cacheKey = keyBuilder.toString();

		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font nameFont = getRawFont(nameFontType);
		final Font numberFont = getRawFont(numberFontType);
		if (nameFont == null || numberFont == null) {
			return fallbackTex();
		}
		final NativeImage nativeImage = FasciaCRTRouteMapRenderer.render(data, groupBlocks, bandHeight, nameFont, nameFontSize, numberFont, numberFontSize, latinFontRatio, gapRatio, textColor, reverse);
		if (nativeImage == null) {
			return fallbackTex();
		}
		final Identifier id = registerTexture(nativeImage, "map");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	private static void appendLineMapStations(StringBuilder builder, List<LineMapData.Station> stations) {
		for (final LineMapData.Station station : stations) {
			builder.append('|').append(station.name()).append('~').append(station.number());
			for (final LineMapData.Interchange interchange : station.interchanges()) {
				builder.append('~').append(interchange.color()).append(':').append(interchange.number());
			}
		}
	}

	/**
	 * 屏蔽门编号铭牌贴图（线路色正方形 + 居中白色编号），对应来源工程
	 * {@code getDoorNumberPlateTexture}。必须在渲染线程调用。
	 */
	public Identifier getDoorNumberPlateTexture(int number, int lineColor) {
		final int resolution = Config.dynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|dnp|" + number + "|" + lineColor;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final float resolutionScale = Math.min((float) Math.pow(2, resolution + 5), 1024.0F) / 60.0F;
		final int sidePx = Math.max(8, Math.round(0.3F * 120.0F * resolutionScale));

		final Font rawFont = getRawFont(FontType.SOURCE_SANS_SEMIBOLD);
		final Identifier id;
		if (rawFont == null) {
			id = createSolidPlateTexture(lineColor, sidePx);
		} else {
			final NativeImage nativeImage = DoorNumberPlateRenderer.render(number, lineColor, rawFont, sidePx, 0.45F, 0.12F);
			id = nativeImage == null ? createSolidPlateTexture(lineColor, sidePx) : registerTexture(nativeImage, "dnp");
		}

		remember(cacheKey, id, (long) sidePx * (long) sidePx * 4L, null);
		return id;
	}

	/** 字体缺失时的兜底铭牌：纯线路色正方形。 */
	private Identifier createSolidPlateTexture(int lineColor, int sidePx) {
		final int size = Math.max(1, sidePx);
		final BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
		final Graphics2D g = img.createGraphics();
		g.setColor(new Color(lineColor | 0xFF000000, true));
		g.fillRect(0, 0, size, size);
		g.dispose();
		return registerTexture(FontRenderUtils.toNativeImage(img), "dnp");
	}

	/** 注册一张 NativeImage 为动态纹理（带缓存前缀）。必须在渲染线程调用。 */
	private Identifier registerTexture(NativeImage nativeImage, String prefix) {
		final NativeImageBackedTexture texture = new NativeImageBackedTexture(nativeImage);
		return MinecraftClient.getInstance().getTextureManager().registerDynamicTexture(textureIdPrefix + prefix + (textureCounter++), texture);
	}


}
