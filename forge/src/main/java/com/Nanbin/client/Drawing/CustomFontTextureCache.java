package com.Nanbin.client.Drawing;

import org.mtr.mapping.holder.Identifier;
import org.mtr.mapping.holder.MinecraftClient;
import org.mtr.mapping.holder.NativeImage;
import org.mtr.mapping.holder.NativeImageBackedTexture;
import org.mtr.mapping.mapper.ResourceManagerHelper;
import org.mtr.mod.client.DynamicTextureCache;

import javax.annotation.Nullable;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.List;

import static com.Nanbin.InitClient.LOGGER;

public class CustomFontTextureCache {

	public static final CustomFontTextureCache instance = new CustomFontTextureCache();

	public enum FontType {
		SOURCE_HAN_REGULAR("Source Han Sans HW SC Regular", "font/sourcehansanshwsc_regular.otf"),
		SOURCE_HAN_BOLD("Source Han Sans SC Bold", "font/sourcehansanssc_bold.otf"),
		SOURCE_SANS_REGULAR("Source Sans 3 Regular", "font/sourcesans3_regular.ttf"),
		SOURCE_SANS_SEMIBOLD("Source Sans 3 SemiBold", "font/sourcesans3_semibold.ttf"),
		// Legacy aliases retained for source compatibility with older MTR4 drawing call sites.
		ALIBABA(SOURCE_HAN_REGULAR),
		SOURCE_HAN(SOURCE_HAN_BOLD),
		SOURCE_SANS_3(SOURCE_SANS_SEMIBOLD);

		public final String displayName;
		public final String resourcePath;
		public final String path;
		private final FontType canonical;

		FontType(String displayName, String resourcePath) {
			this.displayName = displayName;
			this.resourcePath = resourcePath;
			this.path = "/assets/nanbin/" + resourcePath;
			this.canonical = this;
		}

		FontType(FontType canonical) {
			this.displayName = canonical.displayName;
			this.resourcePath = canonical.resourcePath;
			this.path = canonical.path;
			this.canonical = canonical;
		}

		public FontType canonical() {
			return canonical;
		}

		public org.mtr.mapping.holder.Identifier resourceId() {
			return new org.mtr.mapping.holder.Identifier("nanbin", resourcePath);
		}

		public boolean isBoldWeight() {
			return canonical == SOURCE_HAN_BOLD || canonical == SOURCE_SANS_SEMIBOLD;
		}

		public boolean isCjkFont() {
			return canonical == SOURCE_HAN_REGULAR || canonical == SOURCE_HAN_BOLD;
		}

		public static FontType forText(@Nullable String text, boolean bold) {
			if (text != null && !text.isEmpty() && FontRenderUtils.containsCjk(text)) {
				return bold ? SOURCE_HAN_BOLD : SOURCE_HAN_REGULAR;
			}
			return bold ? SOURCE_SANS_SEMIBOLD : SOURCE_SANS_REGULAR;
		}

		public static FontType resolve(@Nullable FontType requested, @Nullable String text) {
			return forText(text, requested != null && requested.isBoldWeight());
		}
	}

	private final Map<FontType, Font> rawFonts = new HashMap<>();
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
		final Iterator<Map.Entry<String, CachedTexture>> iterator = textureCache.entrySet().iterator();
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
		final Iterator<Map.Entry<Identifier, Long>> iterator = pendingDestroy.entrySet().iterator();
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

	public Identifier getTextTexture(String text, float maxWidth, FontType fontType, int fontSize, Color textColor) {
		// Apply MTR pipe rules: "||" or more hides everything after it
		final String displayText = extractVisibleText(text);
		if (displayText.isEmpty()) {
			return DynamicTextureCache.instance.getStationName(text, maxWidth).identifier;
		}

		final int resolution = org.mtr.mod.config.Config.getClient().getDynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|" + fontType.name() + "|" + displayText + "|" + maxWidth + "|" + fontSize + "|" + textColor.getRGB();
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font rawFont = getRawFont(fontType);

		if (rawFont == null) {
			return DynamicTextureCache.instance.getStationName(text, maxWidth).identifier;
		}
		final NativeImage nativeImage = TextRenderer.render(displayText, maxWidth, rawFont, fontSize, textColor);
		if (nativeImage == null) {
			return DynamicTextureCache.instance.getStationName(text, maxWidth).identifier;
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
			return new FittedTextTexture(DynamicTextureCache.instance.getStationName(text, 1.0F).identifier, 0, 0);
		}

		final int resolution = org.mtr.mod.config.Config.getClient().getDynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|fit|" + fontType.name() + "|" + displayText + "|" + fontSize + "|" + textColor.getRGB() + "|" + bold;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null && cached.fitted != null) {
			return cached.fitted;
		}

		final Font rawFont = getRawFont(fontType);

		// 字体加载失败或渲染失败时不缓存
		if (rawFont == null) {
			return new FittedTextTexture(DynamicTextureCache.instance.getStationName(text, 1.0F).identifier, 0, 0);
		}

		final NativeImage nativeImage = FittedTextRenderer.render(displayText, rawFont, fontSize, textColor, bold);
		if (nativeImage == null) {
			return new FittedTextTexture(DynamicTextureCache.instance.getStationName(text, 1.0F).identifier, 0, 0);
		}

		final FittedTextTexture result = new FittedTextTexture(registerTexture(nativeImage, "f"), nativeImage.getWidth(), nativeImage.getHeight(), nativeImage);

		remember(cacheKey, result.identifier, imageBytes(nativeImage), result);
		return result;
	}

	public FittedTextTexture getBilingualFittedTexture(String text, FontType fontType, int fontSize, float latinFontRatio, int maxWidth, Color textColor) {
		return getBilingualFittedTexture(text, fontType, fontSize, latinFontRatio, maxWidth, textColor, 0.04F);
	}

	public FittedTextTexture getBilingualFittedTexture(String text, FontType fontType, int fontSize, float latinFontRatio, int maxWidth, Color textColor, float gapRatio) {
		final String displayText = extractVisibleText(text);
		if (displayText.isEmpty()) {
			return new FittedTextTexture(DynamicTextureCache.instance.getStationName(text, 1.0F).identifier, 0, 0);
		}

		final int resolution = org.mtr.mod.config.Config.getClient().getDynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|bil|" + fontType.name() + "|" + displayText + "|" + fontSize + "|" + latinFontRatio + "|" + maxWidth + "|" + textColor.getRGB() + "|" + gapRatio;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null && cached.fitted != null) {
			return cached.fitted;
		}

		final boolean boldWeight = fontType != null && fontType.isBoldWeight();
		final FontType cjkFontType = boldWeight ? FontType.SOURCE_HAN_BOLD : FontType.SOURCE_HAN_REGULAR;
		final FontType latinFontType = boldWeight ? FontType.SOURCE_SANS_SEMIBOLD : FontType.SOURCE_SANS_REGULAR;
		final Font rawFont = getRawFont(cjkFontType);
		final Font latinRawFont = getRawFont(latinFontType);

		// 字体加载失败或渲染失败时不缓存
		if (rawFont == null) {
			return new FittedTextTexture(DynamicTextureCache.instance.getStationName(text, 1.0F).identifier, 0, 0);
		}

		final NativeImage nativeImage = BilingualFittedRenderer.render(displayText, rawFont, latinRawFont, fontSize, latinFontRatio, maxWidth, textColor, gapRatio);
		if (nativeImage == null) {
			return new FittedTextTexture(DynamicTextureCache.instance.getStationName(text, 1.0F).identifier, 0, 0);
		}

		final FittedTextTexture result = new FittedTextTexture(registerTexture(nativeImage, "bil"), nativeImage.getWidth(), nativeImage.getHeight(), nativeImage);

		remember(cacheKey, result.identifier, imageBytes(nativeImage), result);
		return result;
	}

	public Identifier getSignTexture(String stationName, int stationColor, int routeColor, String routeNumber, String platformNumber, float aspect, FontType fontType, int fontSize, FontType circleFontType, float topBarEnd, float textEnd, float middleBarStart, float middleBarEnd, float middleBarWidth, float bottomBarStart, float latinFontRatio, float gapRatio, float verticalBias, float extraOffsetRatio, float textMarginDefault, float textMarginMedium, float textMarginShort, float circleCenterYOffset, float circleRadiusHRatio, float circleRadiusWRatio, float strokeHRatio, float circleFontRatio, boolean invertedCircle, boolean whiteBackground) {
		final String displayText = extractVisibleText(stationName);
		if (displayText.isEmpty()) {
			return DynamicTextureCache.instance.getStationName(stationName, aspect).identifier;
		}

		final int resolution = org.mtr.mod.config.Config.getClient().getDynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|sign|" + fontType.name() + "|" + fontSize + "|" + circleFontType.name() + "|" + topBarEnd + "|" + textEnd + "|" + middleBarStart + "|" + middleBarEnd + "|" + middleBarWidth + "|" + bottomBarStart + "|" + latinFontRatio + "|" + gapRatio + "|" + verticalBias + "|" + extraOffsetRatio + "|" + textMarginDefault + "|" + textMarginMedium + "|" + textMarginShort + "|" + circleCenterYOffset + "|" + circleRadiusHRatio + "|" + circleRadiusWRatio + "|" + strokeHRatio + "|" + circleFontRatio + "|" + invertedCircle + "|" + whiteBackground + "|" + displayText + "|" + stationColor + "|" + routeColor + "|" + routeNumber + "|" + platformNumber + "|" + aspect;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font rawFont = getRawFont(fontType);
		final Font circleRawFont = getRawFont(circleFontType);

		if (rawFont == null) {
			return DynamicTextureCache.instance.getStationName(stationName, aspect).identifier;
		}
		final NativeImage nativeImage = CRTSignRenderer.render(displayText, stationColor, routeColor, routeNumber, platformNumber, aspect, rawFont, fontSize, circleRawFont, topBarEnd, textEnd, middleBarStart, middleBarEnd, middleBarWidth, bottomBarStart, latinFontRatio, gapRatio, verticalBias, extraOffsetRatio, textMarginDefault, textMarginMedium, textMarginShort, circleCenterYOffset, circleRadiusHRatio, circleRadiusWRatio, strokeHRatio, circleFontRatio, invertedCircle, whiteBackground);
		if (nativeImage == null) {
			return DynamicTextureCache.instance.getStationName(stationName, aspect).identifier;
		}
		final Identifier id = registerTexture(nativeImage, "s");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	public Identifier getStationInfoBandTexture(String stationName, String prevStationName, String nextStationName, int lineColor, boolean flip, FontType fontType, int fontSize, float latinFontRatio, float gapRatio, int textColor, int rectColor, float bandWidth, float bandHeight, float rectLeft, float rectLength, float rectHeight, float rightGap, float margin, int prevFontSize, float prevMaxWidth, float prevMaxHeight) {
		final String displayText = extractVisibleText(stationName);
		final String prevText = extractVisibleText(prevStationName);
		final String nextText = extractVisibleText(nextStationName);
		final int resolution = org.mtr.mod.config.Config.getClient().getDynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|sib|" + fontType.name() + "|" + displayText + "|" + prevText + "|" + nextText + "|" + lineColor + "|" + flip + "|" + fontSize + "|" + latinFontRatio + "|" + gapRatio + "|" + textColor + "|" + rectColor + "|" + bandWidth + "|" + bandHeight + "|" + rectLeft + "|" + rectLength + "|" + rectHeight + "|" + rightGap + "|" + margin + "|" + prevFontSize + "|" + prevMaxWidth + "|" + prevMaxHeight;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font rawFont = getRawFont(fontType);
		final Font latinRawFont = getRawFont(fontType != null && fontType.isBoldWeight() ? FontType.SOURCE_SANS_SEMIBOLD : FontType.SOURCE_SANS_REGULAR);
		if (rawFont == null) {
			return DynamicTextureCache.instance.getStationName(stationName, bandWidth / bandHeight).identifier;
		}
		final NativeImage nativeImage = CRTStationInfoBandRenderer.render(displayText, prevText, nextText, lineColor, flip, bandWidth, bandHeight, rawFont, latinRawFont, fontSize, latinFontRatio, gapRatio, textColor, rectColor, rectLeft, rectLength, rectHeight, rightGap, margin, prevFontSize, prevMaxWidth, prevMaxHeight);
		if (nativeImage == null) {
			return DynamicTextureCache.instance.getStationName(stationName, bandWidth / bandHeight).identifier;
		}
		final Identifier id = registerTexture(nativeImage, "sib");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	public Identifier getPSDStationSignTexture(String stationName, String prevStationName, String nextStationName, String routeNumber, String stationNumber,
			int lineColor, int textColor, float groupWidth, float bandHeight,
			FontType fontType, FontType circleFontType, int fontSize, int prevFontSize, int badgeFontSize,
			float latinFontRatio, float gapRatio, boolean reverse) {
		final String displayText = extractVisibleText(stationName);
		if (displayText.isEmpty()) {
			return DynamicTextureCache.instance.getStationName(stationName, groupWidth / bandHeight).identifier;
		}

		final int resolution = org.mtr.mod.config.Config.getClient().getDynamicTextureResolution();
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
			return DynamicTextureCache.instance.getStationName(stationName, groupWidth / bandHeight).identifier;
		}
			final NativeImage nativeImage = PSDCRTStationSignRenderer.render(displayText, prevText, nextText, routeNumber, stationNumber,
				lineColor, textColor, groupWidth, bandHeight, rawFont, circleRawFont, fontSize, prevFontSize, badgeFontSize, latinFontRatio, gapRatio, reverse);
		if (nativeImage == null) {
			return DynamicTextureCache.instance.getStationName(stationName, groupWidth / bandHeight).identifier;
		}
		final Identifier id = registerTexture(nativeImage, "psd");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	public Identifier getFasciaLineMapTexture(LineMapData data, float groupBlocks, float bandHeight,
			FontType nameFontType, FontType numberFontType, int nameFontSize, int numberFontSize,
			float latinFontRatio, float gapRatio, int textColor, boolean reverse) {
		final StringBuilder keyBuilder = new StringBuilder();
		keyBuilder.append("res").append(org.mtr.mod.config.Config.getClient().getDynamicTextureResolution())
				.append("|map|").append(nameFontType.name()).append('|').append(numberFontType.name())
				.append('|').append(groupBlocks).append('|').append(bandHeight)
				.append('|').append(nameFontSize).append('|').append(numberFontSize)
				.append('|').append(latinFontRatio).append('|').append(gapRatio).append('|').append(textColor)
				.append('|').append(reverse)
				.append("|loop").append(data.loop())
				.append('|').append(data.lineColor()).append('|').append(data.lineNumber()).append('|').append(data.currentIndex());
		for (final LineMapData.Station station : data.stations()) {
			keyBuilder.append('|').append(station.name()).append('~').append(station.number());
			for (final LineMapData.Interchange interchange : station.interchanges()) {
				keyBuilder.append('~').append(interchange.color()).append(':').append(interchange.number());
			}
		}
		for (final LineMapData.Branch branch : data.branches()) {
			keyBuilder.append("|B").append(branch.forkIndex()).append('@').append(branch.lineColor()).append('/').append(branch.lineNumber());
			for (final List<LineMapData.Station> branchStations : Arrays.asList(branch.afterStations(), branch.beforeStations())) {
				keyBuilder.append('#');
				for (final LineMapData.Station station : branchStations) {
					keyBuilder.append('|').append(station.name()).append('~').append(station.number());
					for (final LineMapData.Interchange interchange : station.interchanges()) {
						keyBuilder.append('~').append(interchange.color()).append(':').append(interchange.number());
					}
				}
			}
		}
		final String cacheKey = keyBuilder.toString();

		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final Font nameFont = getRawFont(nameFontType);
		final Font numberFont = getRawFont(numberFontType);
		if (nameFont == null || numberFont == null) {
			return DynamicTextureCache.instance.getStationName(data.stations().get(0).name(), groupBlocks / bandHeight).identifier;
		}
		final NativeImage nativeImage = FasciaCRTRouteMapRenderer.render(data, groupBlocks, bandHeight, nameFont, nameFontSize, numberFont, numberFontSize, latinFontRatio, gapRatio, textColor, reverse);
		if (nativeImage == null) {
			return DynamicTextureCache.instance.getStationName(data.stations().get(0).name(), groupBlocks / bandHeight).identifier;
		}
		final Identifier id = registerTexture(nativeImage, "map");
		remember(cacheKey, id, imageBytes(nativeImage), null);
		return id;
	}

	public Identifier getDoorNumberPlateTexture(int number, int lineColor) {
		final int resolution = org.mtr.mod.config.Config.getClient().getDynamicTextureResolution();
		final String cacheKey = "res" + resolution + "|dnp|" + number + "|" + lineColor;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}

		final float resolutionScale = Math.min((float) Math.pow(2, resolution + 5), 1024.0F) / 60.0F;
		final int sidePx = Math.max(8, Math.round(0.3F * 120.0F * resolutionScale));

		final Font rawFont = getRawFont(FontType.SOURCE_SANS_3);
		final Identifier id;
		if (rawFont == null) {
			id = createSolidPlateTexture(lineColor, sidePx);
		} else {
			final NativeImage nativeImage = DoorNumberPlateRenderer.render(number, lineColor, rawFont, sidePx, 0.45F, 0.12F);
			if (nativeImage == null) {
				id = createSolidPlateTexture(lineColor, sidePx);
			} else {
				id = registerTexture(nativeImage, "dnp");
			}
		}

		remember(cacheKey, id, (long) sidePx * (long) sidePx * 4L, null);
		return id;
	}

	private Identifier createSolidPlateTexture(int lineColor, int sidePx) {
		final int S = Math.max(1, sidePx);
		final BufferedImage img = new BufferedImage(S, S, BufferedImage.TYPE_INT_ARGB);
		final Graphics2D g = img.createGraphics();
		g.setColor(new Color(lineColor | 0xFF000000, true));
		g.fillRect(0, 0, S, S);
		g.dispose();
		return registerTexture(FontRenderUtils.toNativeImage(img), "dnp");
	}

	private static String extractVisibleText(String text) {
		if (text == null || text.isEmpty()) {
			return "";
		}
		final int idx = text.indexOf("||");
		if (idx >= 0) {
			return text.substring(0, idx);
		}
		return text;
	}

	/**
	 * 对外暴露已加载的 java.awt.Font（供 CRTSignTextMetrics / CRTSignLayoutPainter 做
	 * 墨区测量与文字烘焙）。字体尚未加载成功时返回 null，调用方需自行回退近似度量。
	 */
	@Nullable
	public Font getJavaFont(@Nullable FontType fontType) {
		return fontType == null ? null : getRawFont(fontType);
	}

	/** 供 UI（编辑器界面）复用的原始 AWT 字体；字体文件缺失时返回 null。 */
	@javax.annotation.Nullable
	public Font getRawFontForUi(FontType fontType) {
		return getRawFont(fontType);
	}

	private Font getRawFont(FontType fontType) {
		if (fontType == null) return null;
		final FontType canonical = fontType.canonical();
		Font rawFont = rawFonts.get(canonical);
		if (rawFont == null) {
			rawFont = loadFont(canonical);
			rawFonts.put(canonical, rawFont);
		}
		return rawFont;
	}

	private Font loadFont(FontType fontType) {
		// Resource packs take precedence and are read through MTR's resource helper.
		try {
			final byte[][] holder = new byte[1][];
			ResourceManagerHelper.readResource(fontType.resourceId(), stream -> {
				try {
					// Java 8 compatible read (1.16.5 is compiled with Java 8).
					final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
					final byte[] chunk = new byte[8192];
					int read;
					while ((read = stream.read(chunk)) > 0) {
						buffer.write(chunk, 0, read);
					}
					holder[0] = buffer.toByteArray();
				} catch (IOException ignored) {
				}
			});
			if (holder[0] != null && holder[0].length > 0) {
				final Font font = Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(holder[0]));
				LOGGER.info("Font [{}] loaded from resource pack: {}", fontType.name(), fontType.resourceId());
				return font;
			}
		} catch (Throwable t) {
			LOGGER.warn("Font [{}] resource-pack load failed: {}", fontType.name(), t.toString());
		}
		// Bundled classpath fallback.
		try (InputStream is = getClass().getResourceAsStream(fontType.path)) {
			if (is != null) {
				return Font.createFont(Font.TRUETYPE_FONT, is);
			}
			LOGGER.error("Font file not found: {} ({})", fontType.path, fontType.displayName);
		} catch (Exception e) {
			LOGGER.error("Failed to load font [{}] from {}", fontType.name(), fontType.path, e);
		}
		// Last-resort fallback: never return null, preserving readable text.
		final Font fallback = new Font(Font.SANS_SERIF, Font.PLAIN, 12);
		LOGGER.error("Font [{}] unavailable; using system logical font '{}'", fontType.name(), fallback.getFamily());
		return fallback;
	}

	private Identifier registerTexture(NativeImage nativeImage, String prefix) {
		final NativeImageBackedTexture texture = new NativeImageBackedTexture(nativeImage);
		final String name = textureIdPrefix + prefix + (textureCounter++);
		return MinecraftClient.getInstance().getTextureManager().registerDynamicTexture(name, texture);
	}

	public Identifier registerWebTexture(NativeImage nativeImage) {
		return registerTexture(nativeImage, "web");
	}

	public Identifier getSolidColorTexture(int color) {
		final String cacheKey = "solid|" + color;
		final CachedTexture cached = lookup(cacheKey);
		if (cached != null) {
			return cached.identifier;
		}
		final NativeImage nativeImage = new NativeImage(1, 1, false);
		// NativeImage.setPixelColor 期望 ABGR（见 FontRenderUtils.toNativeImage），而 color 为 ARGB，需重排字节
		final int abgr = ((color >>> 24) & 0xFF) << 24 | (color & 0xFF) << 16 | ((color >>> 8) & 0xFF) << 8 | ((color >>> 16) & 0xFF);
		nativeImage.setPixelColor(0, 0, abgr);
		final Identifier id = registerTexture(nativeImage, "solid");
		remember(cacheKey, id, 64L, null);
		return id;
	}

	public void clearCache() {
		for (final CachedTexture entry : textureCache.values()) {
			queueDestroy(entry.identifier);
		}
		textureCache.clear();
		cachedBytes = 0L;
		rawFonts.clear();
	}
}
