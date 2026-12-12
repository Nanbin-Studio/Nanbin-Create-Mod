package com.Nanbin.uiHelper;

import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawableHelper;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.Text;

import javax.annotation.Nullable;
import java.util.function.Consumer;

/**
 * 文本框类型的配置项：样式与 {@link NanbinUIConfigItem} 一致
 * （常态 20% 不透明度 #000000，悬停或聚焦时淡入到 40% 不透明度 #FFFFFF），
 * 但内容是一个可以直接输入的内嵌文本框，而不是二级菜单。
 *
 * <p>文本框不在屏幕的自动渲染列表里（避免盖住行底色），而是由本组件在内容区里自己绘制；
 * 输入由 {@link NanbinUIScreen#registerInputChild} 登记的控件负责。
 *
 * <p>可选地在文本框右侧挂一个按钮（{@link #setButton(Text, Runnable)}）；不挂按钮时
 * 按钮宽度为 0，文本框自动占满整行右侧（配置界面的「全局覆写线路图」就是这种形态）。
 */
public class NanbinUITextFieldItem extends NanbinUIComponent {

	public static final int HEIGHT = 24;
	public static final int FIELD_HEIGHT = 20;
	private static final int TEXT_INSET = 4;
	private static final int LABEL_GAP = 8;
	private static final int MIN_FIELD_WIDTH = 40;
	/** 按钮与文本框之间的间距。 */
	private static final int BUTTON_GAP = 4;
	/** 按钮文字左右内边距。 */
	private static final int BUTTON_TEXT_INSET = 6;
	private static final int BUTTON_MIN_WIDTH = 24;
	private static final int BUTTON_COLOR = 0x66000000;
	private static final int BUTTON_BORDER_COLOR = 0x55FFFFFF;
	/** 悬停时叠在按钮上的白色，透明度上限（0x33 = 20%）。 */
	private static final int BUTTON_HOVER_ALPHA = 0x33;
	private static final int BUTTON_TEXT_COLOR = 0xFFFFFFFF;

	private final TextRenderer textRenderer;
	@Nullable
	private final Text label;
	private final TextFieldWidget textField;
	@Nullable
	private String suggestion;
	@Nullable
	private Text buttonLabel;
	@Nullable
	private Runnable onButtonClick;
	private float hoverAmount;
	private float buttonHoverAmount;
	private int buttonX;
	private int buttonY;
	private int buttonWidth;

	public NanbinUITextFieldItem(TextRenderer textRenderer, @Nullable Text label, String value, int maxLength) {
		this.textRenderer = textRenderer;
		this.label = label;
		this.textField = new TextFieldWidget(textRenderer, 0, 0, MIN_FIELD_WIDTH, FIELD_HEIGHT, label == null ? Text.empty() : label);
		this.textField.setMaxLength(maxLength);
		this.textField.setText(value == null ? "" : value);
		this.topMargin = 2;
	}

	@Override
	public int getHeight() {
		return HEIGHT;
	}

	/**
	 * 输入框为空时显示的灰色占位文本。
	 *
	 * <p>注意：原版 {@link TextFieldWidget#setSuggestion} 是"跟随光标"的补全提示，
	 * 输入内容后会紧跟在文字后面一起画出来，不能直接当占位符用；
	 * 这里只在内容为空时才把它交给控件。
	 */
	public NanbinUITextFieldItem setSuggestion(@Nullable String suggestion) {
		this.suggestion = suggestion;
		return this;
	}

	/** 文本变化时的回调。 */
	public NanbinUITextFieldItem setChangedListener(@Nullable Consumer<String> listener) {
		textField.setChangedListener(listener);
		return this;
	}

	/** 在文本框右侧挂一个按钮；label 传 null 表示去掉按钮。 */
	public NanbinUITextFieldItem setButton(@Nullable Text label, @Nullable Runnable onClick) {
		this.buttonLabel = label;
		this.onButtonClick = onClick;
		onLayout();
		return this;
	}

	public String getText() {
		return textField.getText();
	}

	public void setText(String text) {
		textField.setText(text == null ? "" : text);
	}

	public TextFieldWidget getTextField() {
		return textField;
	}

	@Override
	public void attach(NanbinUIScreen screen) {
		// 屏幕每次 init 都会清空控件列表，这里重新登记一次（只登记输入，绘制由本组件负责）
		textField.setTextFieldFocused(false);
		screen.registerInputChild(textField);
	}

	@Override
	protected void onLayout() {
		buttonWidth = measureButtonWidth();
		buttonX = x + width - TEXT_INSET - buttonWidth;
		buttonY = y + (HEIGHT - FIELD_HEIGHT) / 2;

		final int fieldX = x + TEXT_INSET + (label == null ? 0 : textRenderer.getWidth(label) + LABEL_GAP);
		final int trailing = buttonWidth > 0 ? buttonWidth + BUTTON_GAP : 0;
		textField.setX(fieldX);
		textField.y = y + (HEIGHT - FIELD_HEIGHT) / 2;
		textField.setWidth(Math.max(MIN_FIELD_WIDTH, x + width - TEXT_INSET - trailing - fieldX));
	}

	@Override
	public void render(MatrixStack matrices, TextRenderer textRenderer, int mouseX, int mouseY, float delta) {
		// 聚焦期间保持高亮，鼠标移开也不会闪回常态
		final boolean active = isMouseOver(mouseX, mouseY) || textField.isFocused();
		hoverAmount = approach(hoverAmount, active ? 1.0F : 0.0F, delta / FADE_TICKS);

		DrawableHelper.fill(matrices, x, y, x + width, y + HEIGHT, hoverColor(hoverAmount));
		if (label != null) {
			final String text = trim(textRenderer, label.getString(), textField.x - TEXT_INSET - LABEL_GAP - x);
			textRenderer.drawWithShadow(matrices, text, x + TEXT_INSET, y + (HEIGHT - 8) / 2.0F, 0xFFFFFFFF);
		}
		// 有内容时清掉建议文本，避免它跟在输入内容后面显示出来
		textField.setSuggestion(textField.getText().isEmpty() ? suggestion : null);
		textField.render(matrices, mouseX, mouseY, delta);
		if (buttonLabel != null && buttonWidth > 0) {
			drawButton(matrices, textRenderer, mouseX, mouseY, delta);
		}
	}

	@Override
	public boolean mouseClicked(double mouseX, double mouseY, int button) {
		if (button == 0 && isMouseOverButton(mouseX, mouseY) && onButtonClick != null) {
			onButtonClick.run();
			return true;
		}
		return false;
	}

	private int measureButtonWidth() {
		if (buttonLabel == null) {
			return 0;
		}
		return Math.max(BUTTON_MIN_WIDTH, textRenderer.getWidth(buttonLabel) + BUTTON_TEXT_INSET * 2);
	}

	private boolean isMouseOverButton(double mouseX, double mouseY) {
		return buttonLabel != null && buttonWidth > 0
				&& mouseX >= buttonX && mouseX < buttonX + buttonWidth
				&& mouseY >= buttonY && mouseY < buttonY + FIELD_HEIGHT;
	}

	private void drawButton(MatrixStack matrices, TextRenderer textRenderer, int mouseX, int mouseY, float delta) {
		final boolean hovered = isMouseOverButton(mouseX, mouseY);
		buttonHoverAmount = approach(buttonHoverAmount, hovered ? 1.0F : 0.0F, delta / FADE_TICKS);

		final int bottom = buttonY + FIELD_HEIGHT;
		final int overlay = (Math.round(BUTTON_HOVER_ALPHA * buttonHoverAmount) << 24) | 0xFFFFFF;
		DrawableHelper.fill(matrices, buttonX, buttonY, buttonX + buttonWidth, bottom, BUTTON_COLOR);
		if ((overlay >>> 24) > 0) {
			DrawableHelper.fill(matrices, buttonX, buttonY, buttonX + buttonWidth, bottom, overlay);
		}
		// 1 像素描边，和面板里其它控件的边界感保持一致
		DrawableHelper.fill(matrices, buttonX, buttonY, buttonX + buttonWidth, buttonY + 1, BUTTON_BORDER_COLOR);
		DrawableHelper.fill(matrices, buttonX, bottom - 1, buttonX + buttonWidth, bottom, BUTTON_BORDER_COLOR);
		DrawableHelper.fill(matrices, buttonX, buttonY, buttonX + 1, bottom, BUTTON_BORDER_COLOR);
		DrawableHelper.fill(matrices, buttonX + buttonWidth - 1, buttonY, buttonX + buttonWidth, bottom, BUTTON_BORDER_COLOR);

		final String text = buttonLabel.getString();
		final float textX = buttonX + (buttonWidth - textRenderer.getWidth(text)) / 2.0F;
		textRenderer.drawWithShadow(matrices, text, textX, buttonY + (FIELD_HEIGHT - 8) / 2.0F, BUTTON_TEXT_COLOR);
	}
}
