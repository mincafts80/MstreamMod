package com.example.modname.gui;

import com.example.modname.compat.VersionCompat;
import com.example.modname.config.MStreamConfig;
import com.example.modname.listenbrainz.ListenBrainzClient;
import com.example.modname.listenbrainz.ListenBrainzScrobbler;
import com.example.modname.music.MusicPlayer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.net.URI;

/**
 * ListenBrainz connection/settings screen. Only a personal user token is
 * needed (from https://listenbrainz.org/settings/), which is validated
 * against the API before being saved.
 */
public class ListenBrainzScreen extends Screen {
	private static final String SETTINGS_URL = "https://listenbrainz.org/settings/";

	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_SUBTEXT = 0xFFAAAAAA;
	private static final int COLOR_OK = 0xFF55FF55;
	private static final int COLOR_WARN = 0xFFFFFF55;
	private static final int COLOR_ERROR = 0xFFFF5555;
	private static final int COLOR_BORDER = 0xFF808080;

	private final boolean returnToBrowser;
	private MStreamConfig config;

	private EditBox tokenField;
	private Button connectButton;
	private Button disconnectButton;
	private Button toggleButton;
	private Button getTokenButton;
	private Button backButton;

	private boolean busy = false;
	private boolean closed = false;
	private String statusMessage = "";
	private int statusColor = COLOR_SUBTEXT;

	public ListenBrainzScreen(boolean returnToBrowser) {
		super(Component.literal("ListenBrainz Scrobbling"));
		this.returnToBrowser = returnToBrowser;
		this.config = MStreamConfig.load();
	}

	private int panelWidth() {
		return Math.max(320, Math.min(560, width - 12));
	}

	private int panelHeight() {
		return Math.max(180, Math.min(220, height - 12));
	}

	private int panelX() {
		return (width - panelWidth()) / 2;
	}

	private int panelY() {
		return (height - panelHeight()) / 2;
	}

	@Override
	protected void init() {
		super.init();
		int px = panelX();
		int py = panelY();
		int pw = panelWidth();

		String tokenVal = tokenField != null ? tokenField.getValue() : config.listenBrainzToken;

		tokenField = new EditBox(font, px + 58, py + 41, pw - 70, 18, Component.literal("User Token"));
		tokenField.setMaxLength(512);
		tokenField.setValue(tokenVal == null ? "" : tokenVal);
		tokenField.setHint(Component.literal("Paste your ListenBrainz user token"));
		addRenderableWidget(tokenField);

		int row1Y = py + 110;
		connectButton = addRenderableWidget(Button.builder(Component.literal("Connect"), b -> connectAsync())
				.bounds(px + 12, row1Y, 80, 20).build());
		disconnectButton = addRenderableWidget(Button.builder(Component.literal("Disconnect"), b -> disconnect())
				.bounds(px + 97, row1Y, 82, 20).build());
		toggleButton = addRenderableWidget(Button.builder(Component.literal("Scrobbling: OFF"), b -> toggleScrobbling())
				.bounds(px + 184, row1Y, Math.max(80, pw - 196), 20).build());

		int row2Y = py + 136;
		getTokenButton = addRenderableWidget(Button.builder(Component.literal("Get Token"), b -> openSettings())
				.bounds(px + 12, row2Y, 90, 20).build());
		backButton = addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose())
				.bounds(px + pw - 72, row2Y, 60, 20).build());

		updateButtons();
	}

	@Override
	public void tick() {
		super.tick();
		updateButtons();
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (VersionCompat.isEnter(event)) {
			connectAsync();
			return true;
		}
		return super.keyPressed(event);
	}

	private void updateButtons() {
		boolean hasToken = config.listenBrainzToken != null && !config.listenBrainzToken.isBlank();
		boolean fieldHasToken = tokenField != null && !tokenField.getValue().trim().isEmpty();
		if (connectButton != null) connectButton.active = !busy && fieldHasToken;
		if (disconnectButton != null) disconnectButton.active = !busy && hasToken;
		if (toggleButton != null) {
			toggleButton.active = !busy && hasToken;
			toggleButton.setMessage(Component.literal(config.listenBrainzEnabled ? "Scrobbling: ON" : "Scrobbling: OFF"));
		}
		if (getTokenButton != null) getTokenButton.active = !busy;
		if (backButton != null) backButton.active = !busy;
	}

	private void setStatus(String message, int color) {
		statusMessage = message == null ? "" : message;
		statusColor = color;
	}

	private void connectAsync() {
		if (busy) {
			return;
		}
		final String entered = tokenField == null ? "" : tokenField.getValue().trim();
		if (entered.isEmpty()) {
			setStatus("Paste your ListenBrainz user token first.", COLOR_ERROR);
			return;
		}
		busy = true;
		setStatus("Checking ListenBrainz token...", COLOR_SUBTEXT);
		updateButtons();

		Thread thread = new Thread(() -> {
			try {
				ListenBrainzClient.TokenInfo info = ListenBrainzClient.validateToken(entered);
				Minecraft.getInstance().execute(() -> {
					if (closed) return;
					busy = false;
					if (!info.valid()) {
						setStatus("Invalid ListenBrainz token.", COLOR_ERROR);
						updateButtons();
						return;
					}
					config.listenBrainzToken = entered;
					config.listenBrainzUsername = info.username() == null ? "" : info.username().trim();
					config.listenBrainzEnabled = true;
					config.save();
					ListenBrainzScrobbler.configure(config);
					if (tokenField != null) tokenField.setValue(entered);
					setStatus("Connected as " + displayUsername() + " - scrobbling enabled.", COLOR_OK);
					updateButtons();
				});
			} catch (Exception e) {
				final String error = friendlyError(e);
				Minecraft.getInstance().execute(() -> {
					if (closed) return;
					busy = false;
					setStatus("Connection failed: " + error, COLOR_ERROR);
					updateButtons();
				});
			}
		}, "mstream-listenbrainz-auth");
		thread.setDaemon(true);
		thread.start();
	}

	private String displayUsername() {
		if (config.listenBrainzUsername != null && !config.listenBrainzUsername.isBlank()) {
			return config.listenBrainzUsername;
		}
		return "(connected)";
	}

	private void toggleScrobbling() {
		if (config.listenBrainzToken == null || config.listenBrainzToken.isBlank()) {
			setStatus("Connect a ListenBrainz account first.", COLOR_ERROR);
			return;
		}
		config.listenBrainzEnabled = !config.listenBrainzEnabled;
		config.save();
		ListenBrainzScrobbler.configure(config);
		setStatus(config.listenBrainzEnabled ? "Scrobbling enabled." : "Scrobbling disabled.", COLOR_OK);
		updateButtons();
	}

	private void disconnect() {
		config.listenBrainzToken = "";
		config.listenBrainzUsername = "";
		config.listenBrainzEnabled = false;
		config.save();
		ListenBrainzScrobbler.configure(config);
		if (tokenField != null) tokenField.setValue("");
		setStatus("Disconnected from ListenBrainz.", COLOR_OK);
		updateButtons();
	}

	private void openSettings() {
		try {
			URI uri = URI.create(SETTINGS_URL);
			if (!"https".equalsIgnoreCase(uri.getScheme())
					|| !"listenbrainz.org".equalsIgnoreCase(uri.getHost())) {
				setStatus("Unexpected ListenBrainz URL.", COLOR_ERROR);
				return;
			}
			VersionCompat.openUri(uri);
			setStatus("Opened ListenBrainz settings in your browser.", COLOR_SUBTEXT);
		} catch (Exception e) {
			setStatus("Could not open browser: " + friendlyError(e), COLOR_ERROR);
		}
	}

	@Override
	public void onClose() {
		closed = true;
		if (returnToBrowser && minecraft != null) {
			minecraft.gui.setScreen(new MusicScreen());
		} else {
			super.onClose();
			MusicPlayer.reassertPauseIfPaused();
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		int px = panelX();
		int py = panelY();
		int pw = panelWidth();
		int ph = panelHeight();

		graphics.fill(0, 0, width, height, 0xB0000000);
		graphics.fill(px, py, px + pw, py + ph, 0xF01A1A1A);
		graphics.fill(px, py, px + pw, py + 1, COLOR_BORDER);
		graphics.fill(px, py + ph - 1, px + pw, py + ph, COLOR_BORDER);
		graphics.fill(px, py, px + 1, py + ph, COLOR_BORDER);
		graphics.fill(px + pw - 1, py, px + pw, py + ph, COLOR_BORDER);

		graphics.centeredText(font, "ListenBrainz Scrobbling", px + pw / 2, py + 6, COLOR_TEXT);
		graphics.text(font, fit("Copy your user token from listenbrainz.org/settings (or press Get Token).",
				pw - 24), px + 12, py + 22, COLOR_SUBTEXT);

		graphics.text(font, "Token:", px + 12, py + 46, COLOR_SUBTEXT);

		boolean hasToken = config.listenBrainzToken != null && !config.listenBrainzToken.isBlank();
		String connection = hasToken
				? "Connected as " + displayUsername()
						+ "  |  Scrobbling: " + (config.listenBrainzEnabled ? "ON" : "OFF")
				: "Not connected to ListenBrainz";
		graphics.text(font, fit(connection, pw - 24), px + 12, py + 68,
				hasToken ? COLOR_OK : COLOR_SUBTEXT);

		String status = statusMessage;
		int pending = ListenBrainzScrobbler.pendingCount();
		if (pending > 0) {
			status = (status == null || status.isBlank() ? "" : status + "  ") + "Pending listens: " + pending;
		}
		if (status != null && !status.isBlank()) {
			graphics.text(font, fit(status, pw - 24), px + 12, py + 88, statusColor);
		}

		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
	}

	private String fit(String text, int maxWidth) {
		if (text == null) return "";
		if (font.width(text) <= maxWidth) return text;
		String ellipsis = "...";
		int available = maxWidth - font.width(ellipsis);
		if (available <= 0) return font.plainSubstrByWidth(text, maxWidth);
		return font.plainSubstrByWidth(text, available) + ellipsis;
	}

	private static String friendlyError(Throwable t) {
		String msg = t.getMessage();
		if (msg == null || msg.isBlank()) {
			return t.getClass().getSimpleName();
		}
		String out = msg.replaceAll("[\\p{Cntrl}]", " ").trim();
		if (out.length() > 200) {
			out = out.substring(0, 200) + "...";
		}
		return out;
	}
}
