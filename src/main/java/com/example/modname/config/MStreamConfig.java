package com.example.modname.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Persistent settings for the MStream Music mod, stored under
 * {@code config/mstreammusic.json} in the Minecraft instance directory.
 */
public class MStreamConfig {
	private static final Logger LOGGER = LoggerFactory.getLogger("mstreammusic");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path CONFIG_PATH =
			FabricLoader.getInstance().getConfigDir().resolve("mstreammusic.json");
	private static final long MAX_CONFIG_BYTES = 1024 * 1024;
	private static final Set<PosixFilePermission> OWNER_ONLY =
			PosixFilePermissions.fromString("rw-------");

	public String serverUrl = "http://localhost:3000";
	public String username = "";
	public String password = "";
	public boolean useTranscode = true;
	public String transcodeBitrate = "192k";
	public int volume = 70;
	/** Repeat the current song when it reaches the end. */
	public boolean repeat = false;
	public int recentLimit = 2000;
	/** True once a connection has succeeded; controls auto-reconnect on open. */
	public boolean configured = false;

	// ListenBrainz scrobbling (only a personal user token is stored).
	public String listenBrainzToken = "";
	public String listenBrainzUsername = "";
	public boolean listenBrainzEnabled = false;

	public static MStreamConfig load() {
		try {
			if (Files.exists(CONFIG_PATH)) {
				if (Files.size(CONFIG_PATH) <= MAX_CONFIG_BYTES) {
					String json = Files.readString(CONFIG_PATH, StandardCharsets.UTF_8);
					MStreamConfig loaded = GSON.fromJson(json, MStreamConfig.class);
					if (loaded != null) {
						loaded.sanitize();
						return loaded;
					}
				} else {
					LOGGER.warn("Ignoring oversized MStream config at {}", CONFIG_PATH);
				}
			}
		} catch (Exception e) {
			LOGGER.warn("Failed to load MStream config from {}: {}", CONFIG_PATH, e.toString());
		}

		MStreamConfig fresh = new MStreamConfig();
		fresh.save();
		return fresh;
	}

	public void save() {
		Path temp = null;
		try {
			Files.createDirectories(CONFIG_PATH.getParent());
			temp = CONFIG_PATH.resolveSibling(CONFIG_PATH.getFileName() + ".tmp");
			Files.writeString(temp, GSON.toJson(this), StandardCharsets.UTF_8);
			restrictPermissions(temp);
			try {
				Files.move(temp, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING,
						StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING);
			}
			temp = null;
			restrictPermissions(CONFIG_PATH);
		} catch (Exception e) {
			LOGGER.warn("Failed to save MStream config to {}: {}", CONFIG_PATH, e.toString());
		} finally {
			if (temp != null) {
				try {
					Files.deleteIfExists(temp);
				} catch (Exception ignored) {
				}
			}
		}
	}

	/** The config contains the mStream password, so keep it owner-readable only. */
	private static void restrictPermissions(Path path) {
		try {
			if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
				Files.setPosixFilePermissions(path, OWNER_ONLY);
			}
		} catch (Exception ignored) {
			// Best effort on non-POSIX filesystems.
		}
	}

	public void sanitize() {
		if (serverUrl == null || serverUrl.isBlank()) {
			serverUrl = "http://localhost:3000";
		}
		serverUrl = limit(serverUrl, 1024);
		if (username == null) username = "";
		username = limit(username, 256);
		if (password == null) password = "";
		password = limit(password, 256);
		if (transcodeBitrate == null || transcodeBitrate.isBlank()) transcodeBitrate = "192k";
		transcodeBitrate = limit(transcodeBitrate, 16);
		volume = Math.max(0, Math.min(100, volume));
		recentLimit = Math.max(50, Math.min(10000, recentLimit));
		if (listenBrainzToken == null) listenBrainzToken = "";
		listenBrainzToken = limit(listenBrainzToken, 512).trim();
		if (listenBrainzUsername == null) listenBrainzUsername = "";
		listenBrainzUsername = limit(listenBrainzUsername, 128).trim();
		if (listenBrainzToken.isEmpty()) {
			listenBrainzEnabled = false;
		}
	}

	private static String limit(String value, int maxLength) {
		if (value == null || value.length() <= maxLength) {
			return value;
		}
		return value.substring(0, maxLength);
	}
}
