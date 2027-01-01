package com.example.modname.gui;

import com.example.modname.config.MStreamConfig;
import com.example.modname.music.MusicPlayer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

/**
 * "Now Playing" menu: shows the current track's album art, playback position
 * (progress bar + elapsed/total time), repeat toggle, play/pause, stop and
 * volume controls.
 */
public class NowPlayingScreen extends Screen {
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_SUBTEXT = 0xFFAAAAAA;
	private static final int COLOR_ACCENT = 0xFF55FFFF;
	private static final int COLOR_OK = 0xFF55FF55;
	private static final int COLOR_WARN = 0xFFFFFF55;
	private static final int COLOR_ERROR = 0xFFFF5555;
	private static final int COLOR_BORDER = 0xFF808080;

	private final MStreamConfig config;
	private final boolean returnToBrowser;

	private Button playPauseButton;
	private Button stopButton;
	private Button repeatButton;
	private Button browserButton;
	private NowPlayingVolumeSlider volumeSlider;

	private MusicPlayer.Status lastSeenStatus = null;
	private String message = "";

	public NowPlayingScreen() {
		this(false);
	}

	public NowPlayingScreen(boolean returnToBrowser) {
		super(Component.literal("Now Playing"));
		this.returnToBrowser = returnToBrowser;
		this.config = MStreamConfig.load();
		MusicPlayer.setVolume(config.volume);
		MusicPlayer.setRepeat(config.repeat);
	}

	// ── Layout ────────────────────────────────────────────────────────────

	private int panelWidth() {
		return Math.max(260, Math.min(500, width - 12));
	}

	private int panelHeight() {
		return Math.max(200, Math.min(300, height - 12));
	}

	private int panelX() {
		return (width - panelWidth()) / 2;
	}

	private int panelY() {
		return (height - panelHeight()) / 2;
	}

	private int sliderY() {
		return panelY() + panelHeight() - 26;
	}

	private int buttonsY() {
		return sliderY() - 24;
	}

	private int progressBarY() {
		return buttonsY() - 22;
	}

	private int timeY() {
		return progressBarY() - 11;
	}

	private int artTop() {
		return panelY() + 24;
	}

	private int artBottom() {
		return timeY() - 8;
	}

	private int artSize() {
		int byHeight = Math.max(48, artBottom() - artTop());
		int byWidth = Math.max(64, panelWidth() * 2 / 5);
		return Math.max(48, Math.min(128, Math.min(byHeight, byWidth)));
	}

	// ── Screen lifecycle ──────────────────────────────────────────────────

	@Override
	protected void init() {
		super.init();

		int innerX = panelX() + 12;
		int innerW = panelWidth() - 24;
		int gap = 6;
		int btnY = buttonsY();

		int basePlay = 66;
		int baseStop = 46;
		int baseRepeat = 92;
		int baseBrowser = 72;
		int baseSum = basePlay + baseStop + baseRepeat + baseBrowser;
		int needed = baseSum + gap * 3;

		int wPlay;
		int wStop;
		int wRepeat;
		int wBrowser;
		int startX;
		if (needed <= innerW) {
			wPlay = basePlay;
			wStop = baseStop;
			wRepeat = baseRepeat;
			wBrowser = baseBrowser;
			startX = panelX() + (panelWidth() - needed) / 2;
		} else {
			int avail = Math.max(120, innerW - gap * 3);
			double scale = (double) avail / baseSum;
			wPlay = Math.max(36, (int) Math.floor(basePlay * scale));
			wStop = Math.max(30, (int) Math.floor(baseStop * scale));
			wRepeat = Math.max(56, (int) Math.floor(baseRepeat * scale));
			wBrowser = Math.max(48, innerW - (wPlay + wStop + wRepeat + gap * 3));
			int overflow = wPlay + wStop + wRepeat + wBrowser + gap * 3 - innerW;
			if (overflow > 0) {
				wRepeat = Math.max(40, wRepeat - overflow);
			}
			startX = innerX;
		}

		int x = startX;
		playPauseButton = addRenderableWidget(Button.builder(Component.literal("Play"), b -> onPlayPause())
				.bounds(x, btnY, wPlay, 20).build());
		x += wPlay + gap;

		stopButton = addRenderableWidget(Button.builder(Component.literal("Stop"), b -> onStop())
				.bounds(x, btnY, wStop, 20).build());
		x += wStop + gap;

		repeatButton = addRenderableWidget(Button.builder(Component.literal("Repeat: OFF"), b -> toggleRepeat())
				.bounds(x, btnY, wRepeat, 20).build());
		x += wRepeat + gap;

		browserButton = addRenderableWidget(Button.builder(Component.literal("Browser"), b -> openBrowser())
				.bounds(x, btnY, wBrowser, 20).build());

		volumeSlider = addRenderableWidget(new NowPlayingVolumeSlider(innerX, sliderY(), innerW, 20, config.volume));

		updateButtonStates();
	}

	@Override
	public void tick() {
		super.tick();
		MusicPlayer.Status status = MusicPlayer.getStatus();
		if (status != lastSeenStatus) {
			lastSeenStatus = status;
			updateButtonStates();
		}
	}

	@Override
	public void onClose() {
		config.save();
		if (returnToBrowser && minecraft != null) {
			minecraft.gui.setScreen(new MusicScreen());
		} else {
			super.onClose();
			MusicPlayer.reassertPauseIfPaused();
		}
	}

	// ── Actions ───────────────────────────────────────────────────────────

	private void onPlayPause() {
		MusicPlayer.Status status = MusicPlayer.getStatus();
		if (status == MusicPlayer.Status.PLAYING || status == MusicPlayer.Status.PAUSED) {
			MusicPlayer.togglePause();
			message = "";
		} else if (status == MusicPlayer.Status.CONNECTING) {
			return;
		} else if (MusicPlayer.togglePlayPauseOrResume()) {
			message = status == MusicPlayer.Status.ERROR ? "Retrying..." : "";
		} else {
			message = "Nothing selected yet - use Browser to pick a song.";
		}
		updateButtonStates();
	}

	private void onStop() {
		MusicPlayer.stop();
		message = "Playback stopped.";
		updateButtonStates();
	}

	private void toggleRepeat() {
		boolean enabled = MusicPlayer.toggleRepeat();
		config.repeat = enabled;
		config.save();
		message = enabled ? "Repeat song enabled." : "Repeat song disabled.";
		updateButtonStates();
	}

	private void openBrowser() {
		if (minecraft != null) {
			config.save();
			minecraft.gui.setScreen(new MusicScreen());
		}
	}

	private void updateButtonStates() {
		MusicPlayer.Status status = MusicPlayer.getStatus();
		if (playPauseButton != null) {
			String label;
			boolean active;
			switch (status) {
				case PLAYING -> {
					label = "Pause";
					active = true;
				}
				case PAUSED -> {
					label = "Resume";
					active = true;
				}
				case CONNECTING -> {
					label = "Connecting";
					active = false;
				}
				case ERROR -> {
					label = "Retry";
					active = MusicPlayer.hasLastTrack();
				}
				default -> {
					label = "Play";
					active = MusicPlayer.hasLastTrack();
				}
			}
			playPauseButton.setMessage(Component.literal(label));
			playPauseButton.active = active;
		}
		if (stopButton != null) {
			stopButton.active = status == MusicPlayer.Status.PLAYING
					|| status == MusicPlayer.Status.PAUSED
					|| status == MusicPlayer.Status.CONNECTING;
		}
		if (repeatButton != null) {
			repeatButton.setMessage(Component.literal(
					MusicPlayer.isRepeatEnabled() ? "Repeat: ON" : "Repeat: OFF"));
		}
		if (browserButton != null) {
			browserButton.active = true;
		}
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (event.key() == GLFW.GLFW_KEY_R) {
			toggleRepeat();
			return true;
		}
		return super.keyPressed(event);
	}

	// ── Rendering ─────────────────────────────────────────────────────────

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		int px = panelX();
		int py = panelY();
		int pw = panelWidth();
		int ph = panelHeight();

		// Darken the world behind the panel
		graphics.fill(0, 0, width, height, 0xB0000000);

		// Main panel
		graphics.fill(px, py, px + pw, py + ph, 0xF01A1A1A);
		graphics.fill(px, py, px + pw, py + 1, COLOR_BORDER);
		graphics.fill(px, py + ph - 1, px + pw, py + ph, COLOR_BORDER);
		graphics.fill(px, py, px + 1, py + ph, COLOR_BORDER);
		graphics.fill(px + pw - 1, py, px + pw, py + ph, COLOR_BORDER);

		graphics.centeredText(font, "Now Playing", px + pw / 2, py + 6, COLOR_TEXT);

		MusicPlayer.Status status = MusicPlayer.getStatus();

		// Album art (square on the left)
		int artX = px + 14;
		int artY = artTop();
		int artSize = artSize();
		String artUrl = MusicPlayer.getAlbumArtUrl();
		Identifier artId = AlbumArtManager.textureFor(artUrl);
		if (artId != null) {
			graphics.fill(artX - 1, artY - 1, artX + artSize + 1, artY + artSize + 1, COLOR_BORDER);
			graphics.blit(RenderPipelines.GUI_TEXTURED, artId, artX, artY, 0f, 0f,
					artSize, artSize, 1, 1, 1, 1, 0xFFFFFFFF);
		} else {
			graphics.fill(artX - 1, artY - 1, artX + artSize + 1, artY + artSize + 1, 0xFF404040);
			graphics.fill(artX, artY, artX + artSize, artY + artSize, 0xFF0E0E0E);
			String artMsg = artUrl == null || artUrl.isBlank() ? "No Album Art" : "Loading Art...";
			graphics.centeredText(font, fit(artMsg, artSize - 8), artX + artSize / 2,
					artY + artSize / 2 - 4, COLOR_SUBTEXT);
		}

		// Track information on the right of the art
		int infoX = artX + artSize + 14;
		int infoW = Math.max(30, px + pw - 14 - infoX);
		int infoBottom = artY + artSize;
		String label = MusicPlayer.getCurrentLabel();
		String title = MusicPlayer.getCurrentTitle();
		if (title == null || title.isBlank()) {
			title = label == null || label.isBlank() ? "Nothing playing" : label;
		}
		String artist = MusicPlayer.getCurrentArtist();
		String album = MusicPlayer.getCurrentAlbum();

		int lineY = artY;
		if (lineY + 9 <= infoBottom) {
			graphics.text(font, fit(title, infoW), infoX, lineY, COLOR_TEXT);
			lineY += 12;
		}
		if (artist != null && !artist.isBlank() && lineY + 9 <= infoBottom) {
			graphics.text(font, fit(artist, infoW), infoX, lineY, COLOR_TEXT);
			lineY += 10;
		}
		if (album != null && !album.isBlank() && lineY + 9 <= infoBottom) {
			graphics.text(font, fit(album, infoW), infoX, lineY, COLOR_ACCENT);
			lineY += 12;
		}
		if (lineY + 9 <= infoBottom) {
			String statusText;
			int statusColor;
			switch (status) {
				case PLAYING -> {
					statusText = "Playing";
					statusColor = COLOR_OK;
				}
				case PAUSED -> {
					statusText = "Paused";
					statusColor = COLOR_WARN;
				}
				case CONNECTING -> {
					statusText = "Connecting...";
					statusColor = COLOR_ACCENT;
				}
				case ERROR -> {
					String err = MusicPlayer.getErrorMessage();
					statusText = "Error: " + (err == null || err.isBlank() ? "playback failed" : err);
					statusColor = COLOR_ERROR;
				}
				default -> {
					statusText = label.isEmpty() ? "Stopped" : "Stopped";
					statusColor = COLOR_SUBTEXT;
				}
			}
			graphics.text(font, fit(statusText, infoW), infoX, lineY, statusColor);
			lineY += 10;
		}
		if (lineY + 9 <= infoBottom) {
			String extra;
			int extraColor;
			if (!message.isBlank()) {
				extra = message;
				extraColor = MusicPlayer.isRepeatEnabled() ? COLOR_OK : COLOR_SUBTEXT;
			} else if (MusicPlayer.isRepeatEnabled()) {
				extra = "Repeat song is ON";
				extraColor = COLOR_OK;
			} else {
				extra = "Press R to toggle repeat";
				extraColor = COLOR_SUBTEXT;
			}
			graphics.text(font, fit(extra, infoW), infoX, lineY, extraColor);
		}

		// Playback progress bar + elapsed/total time
		int barX = px + 14;
		int barW = pw - 28;
		int barY = progressBarY();
		int barH = 8;
		double duration = MusicPlayer.getDurationSeconds();
		double position = MusicPlayer.getPositionSeconds();
		double progress = MusicPlayer.getProgress();

		graphics.fill(barX - 1, barY - 1, barX + barW + 1, barY + barH + 1, 0xFF505050);
		graphics.fill(barX, barY, barX + barW, barY + barH, 0xFF101010);
		int filled = (int) Math.round(barW * progress);
		if (filled > 0) {
			int fillColor;
			switch (status) {
				case PAUSED -> fillColor = COLOR_WARN;
				case ERROR -> fillColor = COLOR_ERROR;
				default -> fillColor = COLOR_ACCENT;
			}
			graphics.fill(barX, barY, barX + Math.min(barW, filled), barY + barH, fillColor);
		}

		String elapsed = formatTime(position);
		String total = duration > 0 ? formatTime(duration) : "--:--";
		int ty = timeY();
		graphics.text(font, elapsed, barX, ty, COLOR_TEXT);
		graphics.text(font, total, barX + barW - font.width(total), ty, COLOR_SUBTEXT);

		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
	}

	private static String formatTime(double seconds) {
		long total = Math.max(0, (long) Math.floor(seconds));
		return String.format("%d:%02d", total / 60, total % 60);
	}

	private String fit(String text, int maxWidth) {
		if (text == null) return "";
		if (font.width(text) <= maxWidth) return text;
		String ellipsis = "...";
		int available = maxWidth - font.width(ellipsis);
		if (available <= 0) return font.plainSubstrByWidth(text, maxWidth);
		return font.plainSubstrByWidth(text, available) + ellipsis;
	}

	// ── Volume slider ─────────────────────────────────────────────────────

	private class NowPlayingVolumeSlider extends AbstractSliderButton {
		NowPlayingVolumeSlider(int x, int y, int width, int height, int initialPercent) {
			super(x, y, width, height,
					Component.literal("Volume: " + initialPercent + "%"),
					Math.max(0, Math.min(100, initialPercent)) / 100.0);
		}

		@Override
		protected void updateMessage() {
			int pct = (int) Math.round(this.value * 100.0);
			setMessage(Component.literal("Volume: " + pct + "%"));
		}

		@Override
		protected void applyValue() {
			int pct = (int) Math.round(this.value * 100.0);
			config.volume = Math.max(0, Math.min(100, pct));
			MusicPlayer.setVolume(config.volume);
		}

		@Override
		public void onRelease(MouseButtonEvent event) {
			super.onRelease(event);
			config.save();
		}
	}
}
