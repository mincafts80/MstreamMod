package com.example.modname.gui;

import com.example.modname.compat.VersionCompat;
import com.example.modname.config.MStreamConfig;
import com.example.modname.mstream.MStreamAlbum;
import com.example.modname.mstream.MStreamClient;
import com.example.modname.mstream.MStreamTrack;
import com.example.modname.music.MusicPlayer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * The in-game MStream music browser/player GUI.
 *
 * <p>The server URL, username and password are editable text fields and are
 * persisted to {@code config/mstreammusic.json}. The GUI talks to the real
 * mStream API (login, ping, albums, album songs, search, recent) and streams
 * audio from mStream's {@code /transcode/} or {@code /media/} endpoints.
 */
public class MusicScreen extends Screen {
	private enum ViewMode { ALBUMS, TRACKS }

	private static final int COLOR_INFO = 0xFFCCCCCC;
	private static final int COLOR_OK = 0xFF55FF55;
	private static final int COLOR_WARN = 0xFFFFFF55;
	private static final int COLOR_ERROR = 0xFFFF5555;
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_SUBTEXT = 0xFFAAAAAA;
	private static final int COLOR_ACCENT = 0xFF55FFFF;
	private static final int COLOR_SELECTED = 0xFFFFFF55;
	private static final int COLOR_PLAYING = 0xFF55FF55;

	private static final int ENTRY_HEIGHT = 20;
	private static final Logger LOGGER = LoggerFactory.getLogger("mstreammusic");

	private final MStreamConfig config;

	private EditBox serverField;
	private EditBox usernameField;
	private EditBox passwordField;
	private EditBox searchField;
	private Button connectButton;
	private Button albumsButton;
	private Button recentButton;
	private Button webButton;
	private Button scrobbleButton;
	private Button searchButton;
	private Button playPauseButton;
	private Button stopButton;
	private Button openButton;
	private Button nowPlayingButton;
	private VolumeSlider volumeSlider;

	private volatile String token = null;
	private volatile boolean transcodeAvailable = false;

	private final List<MStreamAlbum> albums = new ArrayList<>();
	private final List<MStreamTrack> tracks = new ArrayList<>();
	private ViewMode viewMode = ViewMode.ALBUMS;
	private String listTitle = "Albums";
	private MStreamAlbum openedAlbum = null;
	private MStreamTrack selectedTrack = null;

	private int scrollOffset = 0;
	private String statusMessage;
	private int statusColor = COLOR_INFO;
	private boolean loading = false;
	private int requestSeq = 0;
	private boolean autoConnectAttempted = false;
	private boolean closed = false;

	private MStreamTrack lastPlayedTrack = null;
	private boolean lastPlayUsedTranscode = false;
	private boolean retriedDirect = false;
	private MusicPlayer.Status lastSeenStatus = null;

	public MusicScreen() {
		super(Component.literal("MStream Music"));
		this.config = MStreamConfig.load();
		this.statusMessage = "Enter your mStream server URL and press Connect.";
		MusicPlayer.setVolume(config.volume);
		MusicPlayer.setRepeat(config.repeat);
	}

	// ── Layout ────────────────────────────────────────────────────────────

	private int panelWidth() {
		return Math.max(320, Math.min(620, width - 16));
	}

	private int panelHeight() {
		return Math.max(200, height - 12);
	}

	private int panelX() {
		return (width - panelWidth()) / 2;
	}

	private int panelY() {
		return (height - panelHeight()) / 2;
	}

	private int listTop() {
		return panelY() + 108;
	}

	private int listBottom() {
		return panelY() + panelHeight() - 48;
	}

	private int visibleEntries() {
		return Math.max(0, (listBottom() - listTop()) / ENTRY_HEIGHT);
	}

	private int currentRowCount() {
		return viewMode == ViewMode.ALBUMS ? albums.size() : tracks.size();
	}

	private int maxScroll() {
		return Math.max(0, currentRowCount() - visibleEntries());
	}

	// ── Screen lifecycle ──────────────────────────────────────────────────

	@Override
	protected void init() {
		super.init();

		String serverVal = serverField != null ? serverField.getValue() : config.serverUrl;
		String userVal = usernameField != null ? usernameField.getValue() : config.username;
		String passVal = passwordField != null ? passwordField.getValue() : config.password;
		String searchVal = searchField != null ? searchField.getValue() : "";

		int winX = panelX();
		int winY = panelY();
		int winW = panelWidth();
		int winH = panelHeight();

		int serverY = winY + 12;
		int credsY = winY + 32;
		int actionY = winY + 52;
		int searchY = winY + 75;
		int controlsY = winY + winH - 22;

		// Server URL
		serverField = new EditBox(font, winX + 54, serverY, winW - 64, 18, Component.literal("Server URL"));
		serverField.setMaxLength(512);
		serverField.setValue(serverVal);
		addRenderableWidget(serverField);

		// Username and Password share one row
		int innerX = winX + 8;
		int innerW = winW - 16;
		int halfW = (innerW - 8) / 2;
		usernameField = new EditBox(font, innerX + 34, credsY, halfW - 38, 18, Component.literal("Username"));
		usernameField.setMaxLength(128);
		usernameField.setValue(userVal);
		addRenderableWidget(usernameField);

		passwordField = new EditBox(font, innerX + halfW + 38, credsY, halfW - 38, 18, Component.literal("Password"));
		passwordField.setMaxLength(128);
		passwordField.setValue(passVal);
		addRenderableWidget(passwordField);

		// Action buttons, evenly spread across the panel
		int btnGap = 4;
		int btnW = (innerW - btnGap * 4) / 5;
		connectButton = addRenderableWidget(Button.builder(Component.literal("Connect"), b -> connectAsync())
				.bounds(innerX, actionY, btnW, 20).build());

		albumsButton = addRenderableWidget(Button.builder(Component.literal("Albums"), b -> showAlbums())
				.bounds(innerX + (btnW + btnGap), actionY, btnW, 20).build());

		recentButton = addRenderableWidget(Button.builder(Component.literal("Recent"), b -> loadRecentAsync())
				.bounds(innerX + (btnW + btnGap) * 2, actionY, btnW, 20).build());

		webButton = addRenderableWidget(Button.builder(Component.literal("Web UI"), b -> openWebUi())
				.bounds(innerX + (btnW + btnGap) * 3, actionY, btnW, 20).build());

		scrobbleButton = addRenderableWidget(Button.builder(Component.literal("Scrobble"), b -> openScrobble())
				.bounds(innerX + (btnW + btnGap) * 4, actionY, btnW, 20).build());

		// Search row
		int searchBtnW = 68;
		int searchFieldW = innerW - searchBtnW - 4;
		searchField = new EditBox(font, innerX, searchY, searchFieldW, 20, Component.literal("Search"));
		searchField.setMaxLength(256);
		searchField.setHint(Component.literal("Search songs, artists, albums..."));
		searchField.setValue(searchVal);
		addRenderableWidget(searchField);

		searchButton = addRenderableWidget(Button.builder(Component.literal("Search"), b -> searchAsync())
				.bounds(innerX + searchFieldW + 4, searchY, searchBtnW, 20).build());

		// Playback controls
		playPauseButton = addRenderableWidget(Button.builder(Component.literal("Play"), b -> onPlayPause())
				.bounds(innerX, controlsY, 60, 20).build());

		stopButton = addRenderableWidget(Button.builder(Component.literal("Stop"), b -> onStop())
				.bounds(innerX + 64, controlsY, 42, 20).build());

		openButton = addRenderableWidget(Button.builder(Component.literal("Open"), b -> openSelectedStream())
				.bounds(innerX + 110, controlsY, 40, 20).build());

		nowPlayingButton = addRenderableWidget(Button.builder(Component.literal("Now Playing"), b -> openNowPlaying())
				.bounds(innerX + 154, controlsY, 74, 20).build());

		volumeSlider = addRenderableWidget(new VolumeSlider(innerX + 232, controlsY, Math.max(40, innerW - 232), 20, config.volume));

		updateButtonStates();

		if (!autoConnectAttempted) {
			autoConnectAttempted = true;
			if (config.configured && config.serverUrl != null && !config.serverUrl.isBlank()) {
				connectAsync();
			}
		}
	}

	@Override
	public void tick() {
		super.tick();

		MusicPlayer.Status status = MusicPlayer.getStatus();
		if (status != lastSeenStatus) {
			lastSeenStatus = status;
			updateButtonStates();
		}

		// If mStream's transcode endpoint failed (e.g. ffmpeg unavailable),
		// automatically retry the current track through /media/.
		if (status == MusicPlayer.Status.ERROR && lastPlayedTrack != null && lastPlayUsedTranscode && !retriedDirect) {
			retriedDirect = true;
			String base = MStreamClient.normalizeBaseUrl(config.serverUrl);
			String directUrl = MStreamClient.buildStreamUrl(base, token, lastPlayedTrack, false, config.transcodeBitrate);
			boolean isMp3 = lastPlayedTrack.filepath.toLowerCase().endsWith(".mp3");
			statusMessage = "Transcode failed; trying direct stream...";
			statusColor = COLOR_WARN;
			String artUrl = MStreamClient.buildAlbumArtUrl(base, token, lastPlayedTrack.albumArt);
			MusicPlayer.play(directUrl, lastPlayedTrack.label(), lastPlayedTrack.filepath, isMp3,
					new MusicPlayer.PlaybackMeta(lastPlayedTrack.durationSeconds, artUrl,
							lastPlayedTrack.title, lastPlayedTrack.artist, lastPlayedTrack.album));
		}
	}

	@Override
	public void onClose() {
		closed = true;
		requestSeq++;
		saveFields();
		super.onClose();
		MusicPlayer.reassertPauseIfPaused();
	}

	private void saveFields() {
		if (config != null) {
			if (serverField != null) config.serverUrl = serverField.getValue().trim();
			if (usernameField != null) config.username = usernameField.getValue().trim();
			if (passwordField != null) config.password = passwordField.getValue();
			config.save();
		}
	}

	// ── Network actions ───────────────────────────────────────────────────

	private void connectAsync() {
		String server = serverField != null ? serverField.getValue().trim() : config.serverUrl;
		String user = usernameField != null ? usernameField.getValue().trim() : config.username;
		String pass = passwordField != null ? passwordField.getValue() : config.password;

		config.serverUrl = server;
		config.username = user;
		config.password = pass;
		config.save();

		final String base = MStreamClient.normalizeBaseUrl(server);
		final int seq = ++requestSeq;
		loading = true;
		statusMessage = "Connecting to " + base + "...";
		statusColor = COLOR_INFO;
		updateButtonStates();

		Thread thread = new Thread(() -> {
			try {
				String newToken = null;
				if (user != null && !user.isBlank()) {
					MStreamClient.LoginResult login = MStreamClient.login(base, user, pass);
					newToken = login.token;
				}
				MStreamClient.PingResult ping = MStreamClient.ping(base, newToken);
				boolean transcode = ping.transcodeAvailable;
				List<MStreamAlbum> fetchedAlbums = MStreamClient.fetchAlbums(base, newToken);
				final String finalToken = newToken;
				final boolean finalTranscode = transcode;

				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					token = finalToken;
					transcodeAvailable = finalTranscode;
					config.configured = true;
					config.save();
					albums.clear();
					albums.addAll(fetchedAlbums);
					tracks.clear();
					viewMode = ViewMode.ALBUMS;
					openedAlbum = null;
					selectedTrack = null;
					scrollOffset = 0;
					listTitle = "Albums (" + albums.size() + ")";
					loading = false;
					statusMessage = "Connected \u2022 " + albums.size() + " albums \u2022 Transcode: "
							+ (transcodeAvailable ? "on" : "off");
					statusColor = COLOR_OK;
					updateButtonStates();
				});
			} catch (Exception e) {
				final String error = friendlyError(e);
				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					loading = false;
					token = null;
					albums.clear();
					tracks.clear();
					viewMode = ViewMode.ALBUMS;
					openedAlbum = null;
					selectedTrack = null;
					scrollOffset = 0;
					listTitle = "Albums";
					statusMessage = "Connection failed: " + error;
					statusColor = COLOR_ERROR;
					updateButtonStates();
				});
			}
		}, "mstream-connect");
		thread.setDaemon(true);
		thread.start();
	}

	private void showAlbums() {
		if (albums.isEmpty() && !loading) {
			connectAsync();
			return;
		}
		viewMode = ViewMode.ALBUMS;
		openedAlbum = null;
		selectedTrack = null;
		scrollOffset = 0;
		listTitle = "Albums (" + albums.size() + ")";
		statusMessage = "Showing albums.";
		statusColor = COLOR_INFO;
		updateButtonStates();
	}

	private void loadAlbumTracksAsync(MStreamAlbum album) {
		if (album == null) return;
		final String base = MStreamClient.normalizeBaseUrl(config.serverUrl);
		final String tokenSnapshot = token;
		final int seq = ++requestSeq;

		viewMode = ViewMode.TRACKS;
		openedAlbum = album;
		selectedTrack = null;
		tracks.clear();
		scrollOffset = 0;
		listTitle = "Album: " + album.name;
		loading = true;
		statusMessage = "Loading tracks for " + album.name + "...";
		statusColor = COLOR_INFO;
		updateButtonStates();

		Thread thread = new Thread(() -> {
			try {
				List<MStreamTrack> fetched = MStreamClient.fetchAlbumTracks(base, tokenSnapshot, album);
				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					tracks.clear();
					tracks.addAll(fetched);
					loading = false;
					listTitle = album.name + " (" + tracks.size() + (tracks.size() == 1 ? " track)" : " tracks)");
					statusMessage = tracks.isEmpty() ? "This album has no playable tracks." : "Loaded " + tracks.size() + " tracks.";
					statusColor = tracks.isEmpty() ? COLOR_WARN : COLOR_OK;
					scrollOffset = 0;
					updateButtonStates();
				});
			} catch (Exception e) {
				final String error = friendlyError(e);
				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					loading = false;
					statusMessage = "Failed to load album: " + error;
					statusColor = COLOR_ERROR;
					updateButtonStates();
				});
			}
		}, "mstream-album");
		thread.setDaemon(true);
		thread.start();
	}

	private void searchAsync() {
		String query = searchField != null ? searchField.getValue().trim() : "";
		if (query.isEmpty()) {
			showAlbums();
			return;
		}

		final String base = MStreamClient.normalizeBaseUrl(config.serverUrl);
		final String tokenSnapshot = token;
		final int seq = ++requestSeq;

		viewMode = ViewMode.TRACKS;
		openedAlbum = null;
		selectedTrack = null;
		tracks.clear();
		scrollOffset = 0;
		listTitle = "Search: " + query;
		loading = true;
		statusMessage = "Searching for \"" + query + "\"...";
		statusColor = COLOR_INFO;
		updateButtonStates();

		Thread thread = new Thread(() -> {
			try {
				List<MStreamTrack> fetched = MStreamClient.searchTracks(base, tokenSnapshot, query);
				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					tracks.clear();
					tracks.addAll(fetched);
					loading = false;
					listTitle = "Search: " + query + " (" + tracks.size() + ")";
					statusMessage = tracks.isEmpty() ? "No tracks matched your search." : "Found " + tracks.size() + " tracks.";
					statusColor = tracks.isEmpty() ? COLOR_WARN : COLOR_OK;
					scrollOffset = 0;
					updateButtonStates();
				});
			} catch (Exception e) {
				final String error = friendlyError(e);
				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					loading = false;
					statusMessage = "Search failed: " + error;
					statusColor = COLOR_ERROR;
					updateButtonStates();
				});
			}
		}, "mstream-search");
		thread.setDaemon(true);
		thread.start();
	}

	private void loadRecentAsync() {
		final String base = MStreamClient.normalizeBaseUrl(config.serverUrl);
		final String tokenSnapshot = token;
		final int seq = ++requestSeq;

		viewMode = ViewMode.TRACKS;
		openedAlbum = null;
		selectedTrack = null;
		tracks.clear();
		scrollOffset = 0;
		listTitle = "Recent";
		loading = true;
		statusMessage = "Loading recently added tracks...";
		statusColor = COLOR_INFO;
		updateButtonStates();

		final int limit = config.recentLimit;
		Thread thread = new Thread(() -> {
			try {
				List<MStreamTrack> fetched = MStreamClient.fetchRecentAdded(base, tokenSnapshot, limit);
				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					tracks.clear();
					tracks.addAll(fetched);
					loading = false;
					listTitle = "Recent (" + tracks.size() + ")";
					statusMessage = tracks.isEmpty() ? "No recent tracks found." : "Loaded " + tracks.size() + " recent tracks.";
					statusColor = tracks.isEmpty() ? COLOR_WARN : COLOR_OK;
					scrollOffset = 0;
					updateButtonStates();
				});
			} catch (Exception e) {
				final String error = friendlyError(e);
				Minecraft.getInstance().execute(() -> {
					if (closed || seq != requestSeq) return;
					loading = false;
					statusMessage = "Failed to load recent tracks: " + error;
					statusColor = COLOR_ERROR;
					updateButtonStates();
				});
			}
		}, "mstream-recent");
		thread.setDaemon(true);
		thread.start();
	}

	// ── Playback actions ──────────────────────────────────────────────────

	private void playTrack(MStreamTrack track) {
		if (track == null) return;
		selectedTrack = track;
		String base = MStreamClient.normalizeBaseUrl(config.serverUrl);
		boolean useTranscode = config.useTranscode && transcodeAvailable;
		String url = MStreamClient.buildStreamUrl(base, token, track, useTranscode, config.transcodeBitrate);
		boolean isMp3 = useTranscode || track.filepath.toLowerCase().endsWith(".mp3");
		LOGGER.info("Track clicked: {} (transcode={}, mp3={})", track.label(), useTranscode, isMp3);

		String artUrl = MStreamClient.buildAlbumArtUrl(base, token, track.albumArt);
		MusicPlayer.setVolume(config.volume);
		MusicPlayer.play(url, track.label(), track.filepath, isMp3,
				new MusicPlayer.PlaybackMeta(track.durationSeconds, artUrl,
						track.title, track.artist, track.album));
		lastPlayedTrack = track;
		lastPlayUsedTranscode = useTranscode;
		retriedDirect = false;
		statusMessage = "Playing: " + track.label();
		statusColor = COLOR_OK;
		updateButtonStates();
	}

	private void onPlayPause() {
		MusicPlayer.Status status = MusicPlayer.getStatus();
		if (status == MusicPlayer.Status.PLAYING || status == MusicPlayer.Status.PAUSED) {
			MusicPlayer.togglePause();
			updateButtonStates();
			return;
		}

		MStreamTrack toPlay = selectedTrack;
		if (toPlay == null && !tracks.isEmpty()) {
			toPlay = tracks.get(0);
		}
		if (toPlay != null) {
			playTrack(toPlay);
		} else if (viewMode == ViewMode.ALBUMS) {
			statusMessage = "Open an album or search for a track first.";
			statusColor = COLOR_WARN;
		} else {
			statusMessage = "Select a track first.";
			statusColor = COLOR_WARN;
		}
		updateButtonStates();
	}

	private void onStop() {
		MusicPlayer.stop();
		lastPlayedTrack = null;
		statusMessage = "Stopped playback.";
		statusColor = COLOR_INFO;
		updateButtonStates();
	}

	private void openNowPlaying() {
		if (minecraft != null) {
			saveFields();
			minecraft.gui.setScreen(new NowPlayingScreen(true));
		}
	}

	private void openScrobble() {
		if (minecraft != null) {
			saveFields();
			minecraft.gui.setScreen(new ListenBrainzScreen(true));
		}
	}

	private void openSelectedStream() {
		// Never pass the authenticated stream URL (it contains the session
		// token) to the system browser/history; open the mStream web UI at the
		// server root instead. The web UI handles its own login.
		openWebUi();
	}

	private void openWebUi() {
		openUri(MStreamClient.normalizeBaseUrl(config.serverUrl));
	}

	private void openUri(String uri) {
		try {
			URI parsed = URI.create(uri);
			String scheme = parsed.getScheme();
			if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
				statusMessage = "Refusing to open a non-HTTP URL.";
				statusColor = COLOR_ERROR;
				return;
			}
			VersionCompat.openUri(parsed);
		} catch (Exception e) {
			statusMessage = "Could not open browser: " + friendlyError(e);
			statusColor = COLOR_ERROR;
		}
	}

	private void updateButtonStates() {
		if (playPauseButton != null) {
			MusicPlayer.Status s = MusicPlayer.getStatus();
			String label;
			if (s == MusicPlayer.Status.PLAYING) {
				label = "Pause";
			} else if (s == MusicPlayer.Status.PAUSED) {
				label = "Resume";
			} else if (s == MusicPlayer.Status.CONNECTING) {
				label = "Connecting";
			} else {
				label = "Play";
			}
			playPauseButton.setMessage(Component.literal(label));
			playPauseButton.active = s == MusicPlayer.Status.PLAYING
					|| s == MusicPlayer.Status.PAUSED
					|| selectedTrack != null
					|| !tracks.isEmpty();
		}
		if (stopButton != null) {
			MusicPlayer.Status s = MusicPlayer.getStatus();
			stopButton.active = s == MusicPlayer.Status.PLAYING
					|| s == MusicPlayer.Status.PAUSED
					|| s == MusicPlayer.Status.CONNECTING;
		}
		if (openButton != null) {
			openButton.active = selectedTrack != null
					|| !MusicPlayer.getCurrentKey().isEmpty()
					|| !tracks.isEmpty();
		}
		if (nowPlayingButton != null) nowPlayingButton.active = true;
		if (connectButton != null) connectButton.active = !loading;
		if (searchButton != null) searchButton.active = !loading;
		if (albumsButton != null) albumsButton.active = !loading && !albums.isEmpty();
		if (recentButton != null) recentButton.active = !loading;
		if (webButton != null) webButton.active = true;
		if (scrobbleButton != null) scrobbleButton.active = true;
	}

	// ── Input handling ────────────────────────────────────────────────────

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (event.button() == 0) {
			int listX = panelX() + 10;
			int listW = panelWidth() - 20;
			if (event.x() >= listX && event.x() <= listX + listW
					&& event.y() >= listTop() && event.y() < listBottom()) {
				int row = (int) ((event.y() - listTop()) / ENTRY_HEIGHT) + scrollOffset;
				if (viewMode == ViewMode.ALBUMS) {
					if (row >= 0 && row < albums.size()) {
						loadAlbumTracksAsync(albums.get(row));
						return true;
					}
				} else {
					if (row >= 0 && row < tracks.size()) {
						MStreamTrack track = tracks.get(row);
						selectedTrack = track;
						playTrack(track);
						return true;
					}
				}
				return true; // consume clicks in the empty part of the list
			}
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		int listX = panelX() + 10;
		int listW = panelWidth() - 20;
		if (mouseX >= listX && mouseX <= listX + listW
				&& mouseY >= listTop() && mouseY < listBottom()) {
			int delta = (int) Math.round(scrollY * 3);
			scrollOffset = Math.max(0, Math.min(maxScroll(), scrollOffset - delta));
			return true;
		}
		return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (VersionCompat.isEnter(event)) {
			if (searchField != null && searchField.isFocused()) {
				searchAsync();
				return true;
			}
			boolean formFocused = (serverField != null && serverField.isFocused())
					|| (usernameField != null && usernameField.isFocused())
					|| (passwordField != null && passwordField.isFocused());
			if (formFocused) {
				connectAsync();
				return true;
			}
		}
		return super.keyPressed(event);
	}

	// ── Rendering ─────────────────────────────────────────────────────────

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		int winX = panelX();
		int winY = panelY();
		int winW = panelWidth();
		int winH = panelHeight();

		// Darken the world behind the panel
		graphics.fill(0, 0, width, height, 0xB0000000);

		// Main panel
		graphics.fill(winX, winY, winX + winW, winY + winH, 0xF01A1A1A);
		graphics.fill(winX, winY, winX + winW, winY + 1, 0xFF808080);
		graphics.fill(winX, winY + winH - 1, winX + winW, winY + winH, 0xFF808080);
		graphics.fill(winX, winY, winX + 1, winY + winH, 0xFF808080);
		graphics.fill(winX + winW - 1, winY, winX + winW, winY + winH, 0xFF808080);

		// Title
		graphics.centeredText(font, "MStream Music", winX + winW / 2, winY + 2, COLOR_TEXT);

		// Field labels (next to the corresponding EditBoxes)
		graphics.text(font, "Server:", winX + 8, winY + 17, COLOR_SUBTEXT);
		int innerX = winX + 8;
		int halfW = (winW - 24) / 2;
		graphics.text(font, "User:", innerX, winY + 37, COLOR_SUBTEXT);
		graphics.text(font, "Pass:", innerX + halfW + 2, winY + 37, COLOR_SUBTEXT);

		// List header
		graphics.text(font, fit(listTitle, winW - 20), winX + 10, winY + 97, COLOR_ACCENT);

		// List panel
		int listX = winX + 10;
		int listW = winW - 20;
		int listTop = listTop();
		int listBottom = listBottom();
		graphics.fill(listX, listTop, listX + listW, listBottom, 0xFF101010);
		graphics.fill(listX, listTop, listX + listW, listTop + 1, 0xFF404040);
		graphics.fill(listX, listBottom - 1, listX + listW, listBottom, 0xFF404040);
		graphics.fill(listX, listTop, listX + 1, listBottom, 0xFF404040);
		graphics.fill(listX + listW - 1, listTop, listX + listW, listBottom, 0xFF404040);

		int total = currentRowCount();
		int visible = visibleEntries();
		scrollOffset = Math.max(0, Math.min(maxScroll(), scrollOffset));

		if (visible > 0 && total > 0) {
			graphics.enableScissor(listX + 1, listTop + 1, listX + listW - 1, listBottom - 1);
			for (int i = 0; i < visible; i++) {
				int idx = scrollOffset + i;
				if (idx >= total) break;
				int rowY = listTop + i * ENTRY_HEIGHT;
				boolean hovered = mouseX >= listX && mouseX <= listX + listW
						&& mouseY >= rowY && mouseY < rowY + ENTRY_HEIGHT
						&& mouseY < listBottom;

				if (viewMode == ViewMode.ALBUMS) {
					MStreamAlbum album = albums.get(idx);
					if (hovered) {
						graphics.fill(listX + 1, rowY, listX + listW - 1, rowY + ENTRY_HEIGHT - 1, 0x33FFFFFF);
					}
					graphics.text(font, fit(album.name, listW - 16), listX + 6, rowY + 1, COLOR_TEXT);
					graphics.text(font, fit(album.subtitle(), listW - 16), listX + 6, rowY + 10, COLOR_SUBTEXT);
				} else {
					MStreamTrack track = tracks.get(idx);
					boolean selected = track == selectedTrack;
					boolean playing = track.filepath.equals(MusicPlayer.getCurrentKey());
					if (hovered) {
						graphics.fill(listX + 1, rowY, listX + listW - 1, rowY + ENTRY_HEIGHT - 1, 0x33FFFFFF);
					}
					if (selected) {
						graphics.fill(listX + 1, rowY, listX + listW - 1, rowY + ENTRY_HEIGHT - 1, 0x44FFFF00);
					}
					String prefix = playing ? "\u25B6 " : (selected ? "\u2022 " : "  ");
					int mainColor = playing ? COLOR_PLAYING : (selected ? COLOR_SELECTED : COLOR_TEXT);
					graphics.text(font, fit(prefix + track.title, listW - 16), listX + 6, rowY + 1, mainColor);
					graphics.text(font, fit(track.subtitle(), listW - 16), listX + 6, rowY + 10, COLOR_SUBTEXT);
				}
			}
			graphics.disableScissor();
		} else if (loading) {
			graphics.centeredText(font, "Loading...", listX + listW / 2, listTop + (listBottom - listTop) / 2 - 4, COLOR_SUBTEXT);
		} else if (total == 0) {
			String empty = viewMode == ViewMode.ALBUMS
					? "No albums loaded. Press Connect or edit the server URL above."
					: "No tracks to show.";
			graphics.centeredText(font, fit(empty, listW - 20), listX + listW / 2, listTop + (listBottom - listTop) / 2 - 4, COLOR_SUBTEXT);
		}

		// Scrollbar
		if (total > visible && visible > 0) {
			int trackX = listX + listW - 5;
			int trackTop = listTop + 1;
			int trackHeight = listBottom - listTop - 2;
			graphics.fill(trackX, trackTop, trackX + 3, trackTop + trackHeight, 0x55000000);
			int thumbHeight = Math.max(12, trackHeight * visible / total);
			int thumbY = trackTop + (trackHeight - thumbHeight) * scrollOffset / Math.max(1, total - visible);
			graphics.fill(trackX, thumbY, trackX + 3, thumbY + thumbHeight, 0xFFAAAAAA);
		}

		// Connection status line
		graphics.text(font, fit(statusMessage, winW - 20), winX + 10, winY + winH - 45, statusColor);

		// Now playing line
		drawNowPlaying(graphics, winX + 10, winW - 20, winY + winH - 34);

		// Render widgets (text fields, buttons, volume slider) last
		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
	}

	private void drawNowPlaying(GuiGraphicsExtractor graphics, int x, int maxWidth, int y) {
		MusicPlayer.Status s = MusicPlayer.getStatus();
		String label = MusicPlayer.getCurrentLabel();
		String text;
		int color;
		if (s == MusicPlayer.Status.PLAYING) {
			text = "\u25B6 Now playing: " + label;
			color = COLOR_PLAYING;
		} else if (s == MusicPlayer.Status.PAUSED) {
			text = "\u23F8 Paused: " + label;
			color = COLOR_WARN;
		} else if (s == MusicPlayer.Status.CONNECTING) {
			text = "\u2026 Connecting: " + label;
			color = COLOR_INFO;
		} else if (s == MusicPlayer.Status.ERROR) {
			text = "Error: " + MusicPlayer.getErrorMessage();
			color = COLOR_ERROR;
		} else {
			text = label.isEmpty() ? "Nothing playing" : "Stopped: " + label;
			color = COLOR_SUBTEXT;
		}
		graphics.text(font, fit(text, maxWidth), x, y, color);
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
		if (msg.contains("401")) {
			return "authentication failed / login required (check username and password)";
		}
		if (msg.contains("404")) {
			return "mStream endpoint not found (check the server URL points to the mStream root)";
		}
		String sanitized = msg.replaceAll("(?i)(token=)[^&\\s]+", "$1***")
				.replaceAll("[\\p{Cntrl}]", " ").trim();
		if (sanitized.length() > 240) {
			sanitized = sanitized.substring(0, 240) + "...";
		}
		return sanitized;
	}

	// ── Volume slider ─────────────────────────────────────────────────────

	private class VolumeSlider extends AbstractSliderButton {
		VolumeSlider(int x, int y, int width, int height, int initialPercent) {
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
