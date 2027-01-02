package com.example.modname.listenbrainz;

import com.example.modname.config.MStreamConfig;
import com.example.modname.music.MusicPlayer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Watches playback and submits ListenBrainz "playing now" notifications and
 * listens. Submissions happen on a background thread and are stored in a
 * small persistent queue when ListenBrainz is unreachable, so they are
 * retried later. The user token is never logged or written to the queue file.
 */
public final class ListenBrainzScrobbler {
	private static final Logger LOGGER = LoggerFactory.getLogger("mstreammusic-listenbrainz");
	private static final Object LOCK = new Object();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path QUEUE_PATH =
			FabricLoader.getInstance().getConfigDir().resolve("mstreammusic-listenbrainz-queue.json");
	private static final long MAX_QUEUE_FILE_BYTES = 1024 * 1024;
	private static final int MAX_QUEUE_ENTRIES = 500;
	private static final Set<PosixFilePermission> OWNER_ONLY =
			PosixFilePermissions.fromString("rw-------");

	private static final List<QueueEntry> QUEUE = new ArrayList<>();
	private static boolean queueLoaded = false;

	private static volatile String token = "";
	private static volatile boolean enabled = false;

	private static ScheduledExecutorService worker;

	// Playback state for the current play token (client thread only).
	private static long trackToken = -1;
	private static long scrobbledToken = -1;
	private static long startEpochSeconds = 0;
	private static double thresholdSeconds = -1;
	private static String trackArtist = "";
	private static String trackTitle = "";
	private static String trackAlbum = "";
	private static long trackDurationSeconds = 0;

	private ListenBrainzScrobbler() {
	}

	private static final class QueueEntry {
		String artist;
		String track;
		String album;
		long durationSeconds;
		long timestamp;

		QueueEntry() {
		}

		QueueEntry(String artist, String track, String album, long durationSeconds, long timestamp) {
			this.artist = clip(artist, 512);
			this.track = clip(track, 512);
			this.album = clip(album, 512);
			this.durationSeconds = Math.max(0, durationSeconds);
			this.timestamp = timestamp;
		}
	}

	/** Reloads scrobbling settings from the saved config. */
	public static void configure(MStreamConfig config) {
		synchronized (LOCK) {
			String value = config == null ? "" : trim(config.listenBrainzToken);
			token = value;
			enabled = config != null && config.listenBrainzEnabled && !value.isEmpty();
			ensureQueueLoadedLocked();
		}
		if (isActive()) {
			ensureWorker();
			submit(ListenBrainzScrobbler::safeFlush);
		}
	}

	public static boolean isActive() {
		return enabled && !token.isEmpty();
	}

	public static boolean isEnabled() {
		return enabled;
	}

	public static int pendingCount() {
		synchronized (LOCK) {
			ensureQueueLoadedLocked();
			return QUEUE.size();
		}
	}

	/**
	 * Called once per client tick. Detects new playback sessions, sends
	 * "playing now", and submits a listen once the listening threshold has
	 * been reached.
	 */
	public static void tick() {
		if (!isActive()) {
			return;
		}
		MusicPlayer.Status status = MusicPlayer.getStatus();
		long playToken = MusicPlayer.getPlayToken();
		if (playToken <= 0) {
			return;
		}

		if (status == MusicPlayer.Status.PLAYING && playToken != trackToken) {
			String artist = trim(MusicPlayer.getCurrentArtist());
			String title = trim(MusicPlayer.getCurrentTitle());
			String album = trim(MusicPlayer.getCurrentAlbum());
			double duration = Math.max(0, MusicPlayer.getDurationSeconds());

			trackToken = playToken;
			trackArtist = artist;
			trackTitle = title;
			trackAlbum = album;
			trackDurationSeconds = Math.round(duration);
			startEpochSeconds = System.currentTimeMillis() / 1000L;
			thresholdSeconds = scrobbleThreshold(duration);
			scrobbledToken = -1;

			if (!artist.isEmpty() && !title.isEmpty()) {
				final String nowArtist = artist;
				final String nowTitle = title;
				final String nowAlbum = album;
				final long nowDuration = trackDurationSeconds;
				final String nowToken = token;
				submit(() -> {
					try {
						ListenBrainzClient.playingNow(nowToken, nowArtist, nowTitle, nowAlbum, nowDuration);
					} catch (Exception e) {
						LOGGER.debug("ListenBrainz playing-now update failed: {}", sanitize(e.getMessage()));
					}
				});
			}
		}

		if (playToken != trackToken || scrobbledToken == playToken) {
			return;
		}
		if (trackArtist.isEmpty() || trackTitle.isEmpty() || thresholdSeconds <= 0) {
			return;
		}
		double position = MusicPlayer.getPositionSeconds();
		if (position >= thresholdSeconds) {
			scrobbledToken = playToken;
			QueueEntry entry = new QueueEntry(trackArtist, trackTitle, trackAlbum,
					trackDurationSeconds, startEpochSeconds);
			enqueue(entry);
		}
	}

	/**
	 * ListenBrainz rule (same as Last.fm): track must be longer than 30
	 * seconds and must be played for at least half its duration or 4 minutes,
	 * whichever comes first. For unknown durations, wait for 4 minutes.
	 */
	private static double scrobbleThreshold(double durationSeconds) {
		if (durationSeconds > 0) {
			if (durationSeconds <= 30.0) {
				return -1.0;
			}
			return Math.min(durationSeconds / 2.0, 240.0);
		}
		return 240.0;
	}

	private static void enqueue(QueueEntry entry) {
		ensureQueueLoaded();
		synchronized (LOCK) {
			QUEUE.add(entry);
			while (QUEUE.size() > MAX_QUEUE_ENTRIES) {
				QUEUE.remove(0);
			}
			saveQueueLocked();
		}
		if (isActive()) {
			ensureWorker();
			submit(ListenBrainzScrobbler::safeFlush);
		}
	}

	private static void safeFlush() {
		try {
			flushPending();
		} catch (Throwable t) {
			LOGGER.warn("ListenBrainz scrobble worker error: {}", sanitize(t.getMessage()));
		}
	}

	private static void flushPending() {
		if (!isActive()) {
			return;
		}
		final String currentToken = token;
		ensureQueueLoaded();

		while (true) {
			QueueEntry entry;
			synchronized (LOCK) {
				if (QUEUE.isEmpty()) {
					return;
				}
				entry = QUEUE.get(0);
			}
			try {
				ListenBrainzClient.submitSingle(currentToken, entry.artist, entry.track,
						entry.album, entry.durationSeconds, entry.timestamp);
			} catch (IOException e) {
				LOGGER.warn("ListenBrainz listen failed (will retry): {}", sanitize(e.getMessage()));
				return;
			} catch (Exception e) {
				LOGGER.warn("ListenBrainz listen failed (will retry): {}", sanitize(e.getMessage()));
				return;
			}
			synchronized (LOCK) {
				if (!QUEUE.isEmpty() && QUEUE.get(0) == entry) {
					QUEUE.remove(0);
					saveQueueLocked();
				} else {
					QUEUE.remove(entry);
					saveQueueLocked();
				}
			}
		}
	}

	private static ScheduledExecutorService ensureWorker() {
		synchronized (LOCK) {
			if (worker == null) {
				worker = Executors.newSingleThreadScheduledExecutor(r -> {
					Thread thread = new Thread(r, "mstream-listenbrainz");
					thread.setDaemon(true);
					return thread;
				});
				worker.scheduleWithFixedDelay(ListenBrainzScrobbler::safeFlush, 30, 60, TimeUnit.SECONDS);
			}
			return worker;
		}
	}

	private static void submit(Runnable task) {
		try {
			ensureWorker().execute(task);
		} catch (Throwable ignored) {
		}
	}

	// ── Persistent pending queue ──────────────────────────────────────────

	private static void ensureQueueLoaded() {
		synchronized (LOCK) {
			ensureQueueLoadedLocked();
		}
	}

	private static void ensureQueueLoadedLocked() {
		if (queueLoaded) {
			return;
		}
		queueLoaded = true;
		try {
			if (!Files.exists(QUEUE_PATH)) {
				return;
			}
			if (Files.size(QUEUE_PATH) > MAX_QUEUE_FILE_BYTES) {
				LOGGER.warn("Ignoring oversized ListenBrainz listen queue file");
				return;
			}
			String json = Files.readString(QUEUE_PATH, StandardCharsets.UTF_8);
			QueueEntry[] entries = GSON.fromJson(json, QueueEntry[].class);
			if (entries == null) {
				return;
			}
			for (QueueEntry entry : entries) {
				if (entry == null) continue;
				String artist = trim(entry.artist);
				String track = trim(entry.track);
				if (artist.isEmpty() || track.isEmpty() || entry.timestamp <= 0) {
					continue;
				}
				QUEUE.add(new QueueEntry(artist, track, trim(entry.album),
						Math.max(0, entry.durationSeconds), entry.timestamp));
			}
			while (QUEUE.size() > MAX_QUEUE_ENTRIES) {
				QUEUE.remove(0);
			}
		} catch (Exception e) {
			LOGGER.warn("Could not load ListenBrainz listen queue: {}", e.toString());
		}
	}

	private static void saveQueueLocked() {
		Path temp = null;
		try {
			Files.createDirectories(QUEUE_PATH.getParent());
			temp = QUEUE_PATH.resolveSibling(QUEUE_PATH.getFileName() + ".tmp");
			Files.writeString(temp, GSON.toJson(QUEUE), StandardCharsets.UTF_8);
			restrictPermissions(temp);
			try {
				Files.move(temp, QUEUE_PATH, StandardCopyOption.REPLACE_EXISTING,
						StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, QUEUE_PATH, StandardCopyOption.REPLACE_EXISTING);
			}
			temp = null;
			restrictPermissions(QUEUE_PATH);
		} catch (Exception e) {
			LOGGER.warn("Could not save ListenBrainz listen queue: {}", e.toString());
		} finally {
			if (temp != null) {
				try {
					Files.deleteIfExists(temp);
				} catch (Exception ignored) {
				}
			}
		}
	}

	private static void restrictPermissions(Path path) {
		try {
			if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
				Files.setPosixFilePermissions(path, OWNER_ONLY);
			}
		} catch (Exception ignored) {
		}
	}

	private static String trim(String value) {
		return value == null ? "" : value.trim();
	}

	private static String clip(String value, int maxLength) {
		String out = trim(value);
		return out.length() <= maxLength ? out : out.substring(0, maxLength);
	}

	private static String sanitize(String text) {
		if (text == null) return "";
		String out = text.replaceAll("[\\p{Cntrl}]", " ").trim();
		if (out.length() > 240) {
			out = out.substring(0, 240) + "...";
		}
		return out;
	}
}
