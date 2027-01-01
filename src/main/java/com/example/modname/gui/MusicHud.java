package com.example.modname.gui;

import com.example.modname.ModMain;
import com.example.modname.music.MusicPlayer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Small always-on gameplay HUD showing the current MStream track and playback
 * state, plus the keybind hints for play/pause and opening the music menu.
 */
public final class MusicHud implements HudElement {
	private static final int MARGIN = 6;
	private static final int PADDING = 4;
	private static final int LINE_HEIGHT = 10;
	private static final int ACCENT_WIDTH = 2;
	private static final int MAX_WIDTH = 270;

	private static final int COLOR_BG = 0xC0101010;
	private static final int COLOR_BORDER = 0x80FFFFFF;
	private static final int COLOR_TITLE = 0xFFFFFFFF;
	private static final int COLOR_HINT = 0xFFAAAAAA;
	private static final int COLOR_PLAYING = 0xFF55FF55;
	private static final int COLOR_PAUSED = 0xFFFFFF55;
	private static final int COLOR_CONNECTING = 0xFF55FFFF;
	private static final int COLOR_ERROR = 0xFFFF5555;

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || mc.font == null) {
			return;
		}
		// Keep the overlay out of the way while screens/menus are open or the
		// F3 debug screen occupies the top-left corner.
		if (mc.gui != null && mc.gui.screen() != null) {
			return;
		}
		if (mc.getDebugOverlay() != null && mc.getDebugOverlay().showDebugScreen()) {
			return;
		}

		MusicPlayer.Status status = MusicPlayer.getStatus();
		if (status == MusicPlayer.Status.STOPPED) {
			return;
		}

		Font font = mc.font;
		int guiWidth = graphics.guiWidth();
		int maxPanelWidth = Math.max(120, Math.min(MAX_WIDTH, guiWidth - MARGIN * 2));
		int maxContentWidth = Math.max(40, maxPanelWidth - ACCENT_WIDTH - PADDING * 2);

		String label = MusicPlayer.getCurrentLabel();
		String title = label == null || label.isBlank() ? "MStream Music" : "Now Playing: " + label;

		String statusText;
		int statusColor;
		switch (status) {
			case PLAYING -> {
				statusText = "Playing  |  Volume: " + MusicPlayer.getVolume() + "%"
						+ (MusicPlayer.isRepeatEnabled() ? "  |  Repeat: ON" : "");
				statusColor = COLOR_PLAYING;
			}
			case PAUSED -> {
				statusText = "Paused  |  Volume: " + MusicPlayer.getVolume() + "%"
						+ (MusicPlayer.isRepeatEnabled() ? "  |  Repeat: ON" : "");
				statusColor = COLOR_PAUSED;
			}
			case CONNECTING -> {
				statusText = "Connecting...";
				statusColor = COLOR_CONNECTING;
			}
			case ERROR -> {
				String err = MusicPlayer.getErrorMessage();
				statusText = err == null || err.isBlank() ? "Playback failed" : "Error: " + err;
				statusColor = COLOR_ERROR;
			}
			default -> {
				statusText = "Stopped";
				statusColor = COLOR_HINT;
			}
		}

		double duration = MusicPlayer.getDurationSeconds();
		double position = MusicPlayer.getPositionSeconds();
		String progressText = formatTime(position) + " / " + (duration > 0 ? formatTime(duration) : "--:--");

		String hint = "[" + ModMain.playPauseKeyLabel() + "] Play/Pause  ["
				+ ModMain.nowPlayingKeyLabel() + "] Now Playing  ["
				+ ModMain.openMenuKeyLabel() + "] Menu";

		title = fit(font, title, maxContentWidth);
		statusText = fit(font, statusText, maxContentWidth);
		progressText = fit(font, progressText, maxContentWidth);
		hint = fit(font, hint, maxContentWidth);

		int contentWidth = Math.max(Math.max(font.width(title), font.width(statusText)),
				Math.max(font.width(progressText), font.width(hint)));
		int panelWidth = contentWidth + ACCENT_WIDTH + PADDING * 2;
		int panelHeight = LINE_HEIGHT * 4 + PADDING * 2 - 2;
		int x = MARGIN;
		int y = MARGIN;

		graphics.fill(x, y, x + panelWidth, y + panelHeight, COLOR_BG);
		graphics.fill(x, y, x + panelWidth, y + 1, COLOR_BORDER);
		graphics.fill(x, y + panelHeight - 1, x + panelWidth, y + panelHeight, COLOR_BORDER);
		graphics.fill(x + panelWidth - 1, y, x + panelWidth, y + panelHeight, COLOR_BORDER);
		graphics.fill(x, y, x + ACCENT_WIDTH, y + panelHeight, statusColor);

		int textX = x + ACCENT_WIDTH + PADDING;
		graphics.text(font, title, textX, y + PADDING, COLOR_TITLE);
		graphics.text(font, statusText, textX, y + PADDING + LINE_HEIGHT, statusColor);
		graphics.text(font, progressText, textX, y + PADDING + LINE_HEIGHT * 2, COLOR_HINT);
		graphics.text(font, hint, textX, y + PADDING + LINE_HEIGHT * 3, COLOR_HINT);

		// Thin progress bar along the bottom edge of the panel
		if (duration > 0 && (status == MusicPlayer.Status.PLAYING || status == MusicPlayer.Status.PAUSED)) {
			int barLeft = x + ACCENT_WIDTH;
			int barRight = x + panelWidth - 1;
			int barWidth = barRight - barLeft;
			int filled = (int) Math.round(barWidth * MusicPlayer.getProgress());
			if (filled > 0) {
				int barColor = status == MusicPlayer.Status.PAUSED ? COLOR_PAUSED : COLOR_PLAYING;
				graphics.fill(barLeft, y + panelHeight - 1, barLeft + Math.min(barWidth, filled),
						y + panelHeight, barColor);
			}
		}
	}

	private static String formatTime(double seconds) {
		long total = Math.max(0, (long) Math.floor(seconds));
		return String.format("%d:%02d", total / 60, total % 60);
	}

	private static String fit(Font font, String text, int maxWidth) {
		if (text == null) return "";
		if (font.width(text) <= maxWidth) return text;
		String ellipsis = "...";
		int available = maxWidth - font.width(ellipsis);
		if (available <= 0) return font.plainSubstrByWidth(text, maxWidth);
		return font.plainSubstrByWidth(text, available) + ellipsis;
	}
}
