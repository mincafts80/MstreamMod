package com.example.modname.music;

import com.mojang.blaze3d.audio.Channel;
import com.mojang.blaze3d.audio.Library;
import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.sounds.AudioStream;
import net.minecraft.client.sounds.ChannelAccess;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * In-game streaming audio player.
 *
 * <p>Audio is decoded from the mStream HTTP stream on a daemon thread (MP3 via
 * JLayer, WAV/AIFF/AU via Java Sound decoders) and then played through
 * Minecraft's own OpenAL sound engine using a streaming {@link Channel}. This
 * means no separate Java Sound output device is needed, so playback works in
 * sandboxed launchers (Flatpak/Snap) and uses the same audio device as the
 * game. The Minecraft "Master" volume slider is honoured so the mod is muted
 * when the game itself is muted, while the mod's own volume slider controls
 * music level independently of vanilla's Music slider.
 *
 * <p>When the game tears down its sound channels (switching worlds/lobbies/
 * servers or reloading server resource packs), the decoded PCM buffer is kept
 * alive and playback is automatically reattached to a fresh OpenAL channel as
 * soon as the sound engine is available again.
 */
public final class MusicPlayer {
	public enum Status {
		STOPPED, CONNECTING, PLAYING, PAUSED, ERROR
	}

	/**
	 * Extra display metadata for the currently playing track (everything except
	 * the stream URL and key), used by the Now Playing menu and preserved for
	 * repeat / P-key resume.
	 */
	public record PlaybackMeta(double durationSeconds, String albumArtUrl, String title, String artist, String album) {
		public static final PlaybackMeta EMPTY = new PlaybackMeta(0, "", "", "", "");

		public PlaybackMeta {
			durationSeconds = Math.max(0, durationSeconds);
			albumArtUrl = albumArtUrl == null ? "" : albumArtUrl;
			title = title == null ? "" : title;
			artist = artist == null ? "" : artist;
			album = album == null ? "" : album;
		}
	}

	private static final Logger LOGGER = LoggerFactory.getLogger("mstreammusic");
	private static final Object LOCK = new Object();

	private static final int PCM_BATCH_BYTES = 32768;
	private static final int CONNECT_TIMEOUT_MS = 15000;
	private static final int READ_TIMEOUT_MS = 30000;

	private static volatile long playToken = 0;
	private static volatile Status status = Status.STOPPED;
	private static volatile String statusDetail = "Stopped";
	private static volatile String currentLabel = "";
	private static volatile String currentKey = "";
	private static volatile String errorMessage = "";
	private static volatile int volume = 70;
	private static volatile boolean paused = false;
	private static volatile boolean repeatEnabled = false;
	private static volatile boolean repeatPending = false;
	private static volatile double currentDurationSeconds = 0;
	private static volatile String currentArtUrl = "";
	private static volatile String currentTitle = "";
	private static volatile String currentArtist = "";
	private static volatile String currentAlbum = "";

	private static volatile ChannelAccess channelAccess;
	private static volatile ChannelAccess.ChannelHandle channelHandle;
	private static volatile PcmAudioStream pcmStream;
	private static volatile Thread decoderThread;
	private static volatile HttpURLConnection currentConnection;
	private static volatile float lastAppliedVolume = -1f;
	private static volatile long reattachToken = -1;

	// Remember the last requested stream so the Play/Pause key can restart it
	// after a stop or after the track has finished (within this game session).
	private static volatile String lastUrl = "";
	private static volatile String lastLabel = "";
	private static volatile String lastKey = "";
	private static volatile boolean lastMp3 = false;
	private static volatile double lastDurationSeconds = 0;
	private static volatile String lastArtUrl = "";
	private static volatile String lastTitle = "";
	private static volatile String lastArtist = "";
	private static volatile String lastAlbum = "";

	// Playback position clock (guarded by LOCK). Time is accumulated only while
	// the OpenAL channel is actually playing (not while paused or reattaching).
	private static long positionBaseNanos = 0;
	private static long segmentStartNanos = 0;

	private MusicPlayer() {
	}

	public static void setVolume(int newVolume) {
		volume = Math.max(0, Math.min(100, newVolume));
		applyVolumeAsync();
	}

	public static int getVolume() {
		return volume;
	}

	public static boolean isRepeatEnabled() {
		return repeatEnabled;
	}

	public static void setRepeat(boolean enabled) {
		synchronized (LOCK) {
			repeatEnabled = enabled;
			if (!enabled) {
				repeatPending = false;
			}
		}
	}

	/** Toggles repeat-song and returns the new state. */
	public static boolean toggleRepeat() {
		synchronized (LOCK) {
			boolean next = !repeatEnabled;
			repeatEnabled = next;
			if (!next) {
				repeatPending = false;
			}
			return next;
		}
	}

	public static double getDurationSeconds() {
		return currentDurationSeconds;
	}

	public static double getPositionSeconds() {
		synchronized (LOCK) {
			long pos = positionBaseNanos;
			long segStart = segmentStartNanos;
			if (segStart != 0 && status == Status.PLAYING) {
				pos += Math.max(0L, System.nanoTime() - segStart);
			}
			double seconds = pos / 1_000_000_000.0;
			double duration = currentDurationSeconds;
			if (duration > 0) {
				seconds = Math.min(seconds, duration);
			}
			return Math.max(0, seconds);
		}
	}

	/** Progress from 0 to 1, or 0 when the track duration is unknown. */
	public static double getProgress() {
		double duration = currentDurationSeconds;
		if (duration <= 0) return 0;
		return Math.max(0, Math.min(1, getPositionSeconds() / duration));
	}

	public static String getAlbumArtUrl() {
		return currentArtUrl;
	}

	public static String getCurrentTitle() {
		return currentTitle;
	}

	public static String getCurrentArtist() {
		return currentArtist;
	}

	public static String getCurrentAlbum() {
		return currentAlbum;
	}

	public static Status getStatus() {
		return status;
	}

	public static String getStatusDetail() {
		return statusDetail;
	}

	public static String getCurrentLabel() {
		return currentLabel;
	}

	public static String getCurrentKey() {
		return currentKey;
	}

	public static String getErrorMessage() {
		return errorMessage;
	}

	/** True if a track has been requested this session and can be resumed. */
	public static boolean hasLastTrack() {
		String url = lastUrl;
		return url != null && !url.isBlank();
	}

	/** Unique id for the current/last playback request; changes on every play/stop. */
	public static long getPlayToken() {
		return playToken;
	}

	public static boolean isPlaying() {
		Status s = status;
		return s == Status.PLAYING || s == Status.PAUSED || s == Status.CONNECTING;
	}

	/**
	 * Starts playing a URL, stopping any previously playing track first.
	 *
	 * @param urlString the stream URL (may include mStream's token query param)
	 * @param label     text shown in the GUI, e.g. "Title - Artist"
	 * @param key       unique key for the track (mStream filepath)
	 * @param mp3       true if the stream is MP3 and should be decoded with JLayer
	 */
	public static void play(String urlString, String label, String key, boolean mp3) {
		play(urlString, label, key, mp3, PlaybackMeta.EMPTY);
	}

	public static void play(String urlString, String label, String key, boolean mp3, PlaybackMeta meta) {
		final long token;
		final ChannelAccess.ChannelHandle oldHandle;
		final PcmAudioStream oldStream;
		final Thread oldThread;
		final HttpURLConnection oldConnection;
		final float initialVolume;
		final String safeLabel = label == null ? "" : label;
		final PlaybackMeta safeMeta = meta == null ? PlaybackMeta.EMPTY : meta;
		final String resolvedTitle;
		final String resolvedArtist;
		{
			int dash = safeLabel.indexOf(" - ");
			String t = safeMeta.title();
			if (t.isBlank()) {
				t = dash > 0 ? safeLabel.substring(0, dash) : safeLabel;
			}
			String a = safeMeta.artist();
			if (a.isBlank() && dash > 0) {
				a = safeLabel.substring(dash + 3);
			}
			resolvedTitle = t;
			resolvedArtist = a;
		}

		synchronized (LOCK) {
			playToken++;
			token = playToken;
			oldHandle = channelHandle;
			channelHandle = null;
			oldStream = pcmStream;
			pcmStream = null;
			oldThread = decoderThread;
			decoderThread = null;
			oldConnection = currentConnection;
			currentConnection = null;
			paused = false;
			repeatPending = false;
			errorMessage = "";
			currentLabel = safeLabel;
			currentKey = key == null ? "" : key;
			currentDurationSeconds = safeMeta.durationSeconds();
			currentArtUrl = safeMeta.albumArtUrl();
			currentTitle = resolvedTitle;
			currentArtist = resolvedArtist;
			currentAlbum = safeMeta.album();
			positionBaseNanos = 0;
			segmentStartNanos = 0;
			lastUrl = urlString == null ? "" : urlString;
			lastLabel = currentLabel;
			lastKey = currentKey;
			lastMp3 = mp3;
			lastDurationSeconds = currentDurationSeconds;
			lastArtUrl = currentArtUrl;
			lastTitle = currentTitle;
			lastArtist = currentArtist;
			lastAlbum = currentAlbum;
			status = Status.CONNECTING;
			statusDetail = "Connecting...";
			initialVolume = computeEffectiveVolume();
			lastAppliedVolume = initialVolume;
		}

		stopResources(oldHandle, oldStream, oldThread, oldConnection);

		final ChannelAccess access;
		try {
			access = Minecraft.getInstance().getSoundManager().soundEngine.channelAccess;
		} catch (Throwable t) {
			fail(token, "Minecraft audio engine unavailable: " + describeError(t));
			return;
		}
		if (access == null) {
			fail(token, "Minecraft audio engine unavailable");
			return;
		}
		channelAccess = access;

		LOGGER.info("Starting playback: {} ({}) mp3={}", currentLabel, redact(urlString), mp3);

		Thread thread = new Thread(() -> runSession(access, urlString, mp3, token, initialVolume),
				"mstream-music-decoder");
		thread.setDaemon(true);
		synchronized (LOCK) {
			if (playToken == token) {
				decoderThread = thread;
			}
		}
		thread.start();
	}

	public static void togglePause() {
		final boolean nowPaused;
		ChannelAccess.ChannelHandle handle;
		synchronized (LOCK) {
			if (status == Status.PLAYING) {
				freezePositionLocked();
				paused = true;
				status = Status.PAUSED;
				statusDetail = "Paused";
				nowPaused = true;
			} else if (status == Status.PAUSED) {
				paused = false;
				status = Status.PLAYING;
				statusDetail = "Playing";
				nowPaused = false;
			} else {
				return;
			}
			handle = channelHandle;
		}
		if (handle != null) {
			if (nowPaused) {
				handle.execute(channel -> {
					if (paused && status == Status.PAUSED) {
						channel.pause();
						channel.setVolume(0f);
					}
				});
			} else {
				final float target = computeEffectiveVolume();
				lastAppliedVolume = target;
				handle.execute(channel -> {
					channel.setVolume(target);
					if (!paused) {
						channel.unpause();
					}
				});
			}
		}
		if (!nowPaused) {
			boolean channelLive = false;
			if (handle != null) {
				try {
					channelLive = !handle.isStopped();
				} catch (Throwable ignored) {
				}
			}
			if (channelLive) {
				synchronized (LOCK) {
					if (status == Status.PLAYING && !paused && segmentStartNanos == 0 && channelHandle == handle) {
						segmentStartNanos = System.nanoTime();
					}
				}
			}
		}
	}

	/**
	 * Keybind action: pauses/resumes the active track, or restarts the last
	 * requested track if playback is stopped/failed.
	 *
	 * @return false if there is no track to play yet (caller should open the GUI)
	 */
	public static boolean togglePlayPauseOrResume() {
		Status s = status;
		if (s == Status.PLAYING || s == Status.PAUSED) {
			togglePause();
			return true;
		}
		if (s == Status.CONNECTING) {
			return true;
		}
		String url = lastUrl;
		if (url != null && !url.isBlank()) {
			play(url, lastLabel, lastKey, lastMp3, lastMeta());
			return true;
		}
		return false;
	}

	public static void stop() {
		final ChannelAccess.ChannelHandle handle;
		final PcmAudioStream stream;
		final Thread thread;
		final HttpURLConnection connection;
		synchronized (LOCK) {
			playToken++;
			handle = channelHandle;
			channelHandle = null;
			stream = pcmStream;
			pcmStream = null;
			thread = decoderThread;
			decoderThread = null;
			connection = currentConnection;
			currentConnection = null;
			paused = false;
			repeatPending = false;
			freezePositionLocked();
			status = Status.STOPPED;
			statusDetail = "Stopped";
			errorMessage = "";
		}
		stopResources(handle, stream, thread, connection);
	}

	/**
	 * Called every client tick from {@code ModMain}. Handles end-of-track
	 * detection, reattaching after the game restarts its sound engine (world/
	 * server switches or resource reloads), and keeps the channel volume in
	 * sync with the game's volume sliders.
	 */
	public static void tick() {
		if (repeatPending) {
			startPendingRepeatIfCurrent();
			return;
		}
		Status s = status;
		ChannelAccess.ChannelHandle handle = channelHandle;
		if (handle == null || (s != Status.PLAYING && s != Status.PAUSED)) {
			return;
		}

		if (handle.isStopped()) {
			PcmAudioStream stream = pcmStream;
			ChannelAccess access = channelAccess;
			if (stream != null && access != null && !stream.isClosed()
					&& !(stream.isFinished() && stream.isDrained())) {
				// The game destroyed the channel (level/server switch, resource
				// reload, ...), not us. Keep the buffered PCM and reattach it.
				scheduleReattach(handle, access, stream);
			} else {
				markFinishedIfCurrent(handle);
			}
			return;
		}

		PcmAudioStream stream = pcmStream;
		ChannelAccess access = channelAccess;
		if (stream != null && stream.isDrained() && access != null) {
			// Once the decoder is done, poll the sound engine thread until the
			// queued OpenAL buffers finish and the handle is released.
			access.executeOnChannels(channels -> {
				if (handle.isStopped()) {
					markFinishedIfCurrent(handle);
				}
			});
		}

		if (paused) {
			// Minecraft's SoundManager.resume() is called whenever a screen is
			// closed and unpauses *every* OpenAL channel, including this custom
			// streaming channel. Keep re-asserting our own pause so pausing from
			// the menu (or with the P key) actually sticks after leaving a screen.
			// While paused the channel is also kept silent so a brief unpause
			// before the re-pause task runs cannot leak audio.
			reassertPauseIfPaused();
			return;
		}

		float target = computeEffectiveVolume();
		if (Math.abs(target - lastAppliedVolume) > 0.001f) {
			lastAppliedVolume = target;
			handle.execute(channel -> channel.setVolume(target));
		}
	}

	/**
	 * Re-applies the paused state to our channel if we are logically paused.
	 * Useful right after Minecraft reinstates all channels on screen close.
	 */
	public static void reassertPauseIfPaused() {
		if (!paused) {
			return;
		}
		ChannelAccess.ChannelHandle handle = channelHandle;
		if (handle == null) {
			return;
		}
		handle.execute(channel -> {
			if (paused && status == Status.PAUSED) {
				if (channel.playing()) {
					channel.pause();
				}
				channel.setVolume(0f);
			}
		});
	}

	private static void markFinishedIfCurrent(ChannelAccess.ChannelHandle handle) {
		final PcmAudioStream stream;
		final boolean shouldRepeat;
		synchronized (LOCK) {
			if (channelHandle != handle) {
				return;
			}
			channelHandle = null;
			stream = pcmStream;
			pcmStream = null;
			paused = false;
			freezePositionLocked();
			if (currentDurationSeconds > 0) {
				positionBaseNanos = Math.max(positionBaseNanos,
						(long) (currentDurationSeconds * 1_000_000_000.0));
			}
			String url = lastUrl;
			shouldRepeat = repeatEnabled && url != null && !url.isBlank();
			if (shouldRepeat) {
				repeatPending = true;
				status = Status.CONNECTING;
				statusDetail = "Repeating...";
				LOGGER.info("Playback finished, repeat enabled: {}", currentLabel);
			} else {
				repeatPending = false;
				status = Status.STOPPED;
				statusDetail = "Finished";
				LOGGER.info("Playback finished: {}", currentLabel);
			}
		}
		if (stream != null) {
			try {
				stream.close();
			} catch (Throwable ignored) {
			}
		}
	}

	private static PlaybackMeta lastMeta() {
		return new PlaybackMeta(lastDurationSeconds, lastArtUrl, lastTitle, lastArtist, lastAlbum);
	}

	private static void startPendingRepeatIfCurrent() {
		final String url;
		final String label;
		final String key;
		final boolean mp3;
		final PlaybackMeta meta;
		synchronized (LOCK) {
			if (!repeatPending) {
				return;
			}
			repeatPending = false;
			if (!repeatEnabled || lastUrl == null || lastUrl.isBlank()) {
				return;
			}
			url = lastUrl;
			label = lastLabel;
			key = lastKey;
			mp3 = lastMp3;
			meta = lastMeta();
		}
		LOGGER.info("Repeating track: {}", label);
		play(url, label, key, mp3, meta);
	}

	private static void freezePositionLocked() {
		if (segmentStartNanos != 0) {
			long delta = System.nanoTime() - segmentStartNanos;
			if (delta > 0) {
				positionBaseNanos += delta;
			}
			segmentStartNanos = 0;
		}
	}

	// ── Sound-engine reattachment ──────────────────────────────────────

	private static void scheduleReattach(ChannelAccess.ChannelHandle stoppedHandle, ChannelAccess access,
			PcmAudioStream stream) {
		final long token;
		synchronized (LOCK) {
			if (channelHandle != stoppedHandle) {
				return;
			}
			if (status != Status.PLAYING && status != Status.PAUSED) {
				return;
			}
			token = playToken;
			if (reattachToken == token) {
				return;
			}
			reattachToken = token;
			freezePositionLocked();
		}

		Thread thread = new Thread(() -> {
			try {
				reattachLoop(access, stream, token);
			} finally {
				synchronized (LOCK) {
					if (reattachToken == token) {
						reattachToken = -1;
					}
				}
			}
		}, "mstream-music-reattach");
		thread.setDaemon(true);
		thread.start();
	}

	private static void reattachLoop(ChannelAccess access, PcmAudioStream stream, long token) {
		while (playToken == token && !stream.isClosed()) {
			if (stream.isFinished() && stream.isDrained()) {
				return;
			}
			if (!isSoundEngineReady()) {
				sleepQuietly(50);
				if (Thread.currentThread().isInterrupted()) return;
				continue;
			}
			if (stream.availableBytes() <= 0 && !stream.isFinished()) {
				sleepQuietly(20);
				if (Thread.currentThread().isInterrupted()) return;
				continue;
			}

			final ChannelAccess.ChannelHandle handle;
			try {
				handle = acquireChannel(access, 2000L);
			} catch (InterruptedException e) {
				return;
			} catch (Throwable t) {
				LOGGER.debug("Channel reacquisition failed (will retry): {}", describeError(t));
				sleepQuietly(100);
				continue;
			}
			if (handle == null) {
				sleepQuietly(100);
				continue;
			}

			synchronized (LOCK) {
				if (playToken != token || stream.isClosed()) {
					handle.execute(Channel::stop);
					return;
				}
				// Publish the new handle immediately so tick() does not try to
				// schedule a second reattach while the attach task is queued.
				channelHandle = handle;
			}
			LOGGER.info("Reattaching audio to Minecraft sound engine: {}", currentLabel);
			float vol = lastAppliedVolume >= 0f ? lastAppliedVolume : computeEffectiveVolume();
			setupChannel(handle, stream, token, vol, true);
			return;
		}
	}

	private static boolean isSoundEngineReady() {
		try {
			Minecraft mc = Minecraft.getInstance();
			return mc != null && mc.getSoundManager() != null
					&& mc.getSoundManager().soundEngine != null
					&& mc.getSoundManager().soundEngine.loaded;
		} catch (Throwable t) {
			return false;
		}
	}

	private static ChannelAccess.ChannelHandle acquireChannel(ChannelAccess access, long timeoutMs) throws Exception {
		CompletableFuture<ChannelAccess.ChannelHandle> future = access.createHandle(Library.Pool.STREAMING);
		try {
			return future.get(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			// Do not leak the channel if the acquisition completes after we
			// gave up waiting (e.g. during a sound-engine restart).
			future.thenAccept(h -> {
				if (h != null) {
					try {
						h.execute(Channel::stop);
					} catch (Throwable ignored) {
					}
				}
			});
			return null;
		}
	}

	private static void sleepQuietly(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	// ── Playback internals ──────────────────────────────────────────────

	private static void stopResources(ChannelAccess.ChannelHandle handle, PcmAudioStream stream,
			Thread thread, HttpURLConnection connection) {
		if (stream != null) {
			try {
				stream.close();
			} catch (Throwable ignored) {
			}
		}
		if (connection != null) {
			try {
				connection.disconnect();
			} catch (Throwable ignored) {
			}
		}
		if (handle != null) {
			try {
				handle.execute(Channel::stop);
			} catch (Throwable ignored) {
			}
		}
		// Do not interrupt the decoder thread: it may be waiting for a channel
		// acquisition future, and interrupting it would leak the channel. The
		// closed stream/connection and token check make it exit on its own.
	}

	private static void runSession(ChannelAccess access, String urlString, boolean mp3, long token,
			float initialVolume) {
		HttpURLConnection connection = null;
		try {
			connection = openConnection(urlString);
			synchronized (LOCK) {
				if (playToken != token) {
					connection.disconnect();
					return;
				}
				currentConnection = connection;
			}

			InputStream raw = connection.getInputStream();
			PcmAudioStream stream = new PcmAudioStream();
			synchronized (LOCK) {
				if (playToken != token) {
					closeQuietly(raw);
					return;
				}
				pcmStream = stream;
			}

			if (mp3) {
				decodeMp3(access, stream, raw, token, initialVolume);
			} else {
				decodeJavaSound(access, stream, raw, token, initialVolume);
			}
		} catch (Throwable t) {
			if (playToken == token) {
				fail(token, describeError(t));
			}
		} finally {
			synchronized (LOCK) {
				if (currentConnection == connection) {
					currentConnection = null;
				}
			}
			if (connection != null) {
				try {
					connection.disconnect();
				} catch (Exception ignored) {
				}
			}
		}
	}

	private static void decodeMp3(ChannelAccess access, PcmAudioStream stream, InputStream raw, long token,
			float initialVolume) throws Exception {
		Bitstream bitstream = new Bitstream(new BufferedInputStream(raw, 64 * 1024));
		Decoder decoder = new Decoder();
		AudioFormat format = null;
		byte[] batch = new byte[PCM_BATCH_BYTES];
		int batchLen = 0;
		boolean attached = false;
		try {
			while (playToken == token && !stream.isClosed()) {
				Header frame = bitstream.readFrame();
				if (frame == null) break;

				SampleBuffer output = (SampleBuffer) decoder.decodeFrame(frame, bitstream);
				if (output == null) {
					bitstream.closeFrame();
					continue;
				}

				short[] samples = output.getBuffer();
				int sampleCount = output.getBufferLength();
				int rate = output.getSampleFrequency();
				int channels = output.getChannelCount();
				if (rate <= 0) rate = 44100;
				if (channels <= 0) channels = 2;

				if (format == null) {
					format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, rate, 16, channels,
							channels * 2, rate, false);
					stream.setFormat(format);
					LOGGER.info("MP3 stream: {} Hz, {} ch", rate, channels);
				}

				int needed = sampleCount * 2;
				if (needed > batch.length) {
					batch = new byte[Math.max(needed, batch.length * 2)];
				}
				if (batchLen + needed > batch.length) {
					if (!stream.offer(batch, batchLen)) return;
					batchLen = 0;
					if (!attached && shouldStartPlayback(stream)) {
						attached = true;
						attachChannel(access, stream, token, initialVolume);
					}
				}

				for (int i = 0; i < sampleCount; i++) {
					int sample = samples[i];
					if (sample > 32767) sample = 32767;
					if (sample < -32768) sample = -32768;
					batch[batchLen++] = (byte) (sample & 0xFF);
					batch[batchLen++] = (byte) ((sample >> 8) & 0xFF);
				}
				bitstream.closeFrame();

				if (!attached && shouldStartPlayback(stream)) {
					attached = true;
					attachChannel(access, stream, token, initialVolume);
				}
			}

			if (batchLen > 0 && playToken == token && !stream.isClosed()) {
				stream.offer(batch, batchLen);
			}
			stream.finish();
			if (!attached && playToken == token && !stream.isClosed()) {
				if (format == null) {
					throw new IOException("No playable MP3 audio data received from server");
				}
				attached = true;
				attachChannel(access, stream, token, initialVolume);
			}
		} finally {
			try {
				bitstream.close();
			} catch (Exception ignored) {
			}
		}
	}

	private static void decodeJavaSound(ChannelAccess access, PcmAudioStream stream, InputStream raw, long token,
			float initialVolume) throws Exception {
		AudioInputStream source;
		try {
			source = AudioSystem.getAudioInputStream(new BufferedInputStream(raw, 64 * 1024));
		} catch (UnsupportedAudioFileException e) {
			throw new IOException("Unsupported audio format for direct streaming. "
					+ "Enable mStream transcoding (ffmpeg) so the server sends MP3.");
		}

		try {
			AudioFormat base = source.getFormat();
			float sampleRate = base.getSampleRate() > 0 ? base.getSampleRate() : 44100f;
			int channels = base.getChannels() > 0 ? base.getChannels() : 2;
			AudioFormat pcmFormat = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, sampleRate, 16,
					channels, channels * 2, sampleRate, false);
			AudioInputStream pcm;
			try {
				pcm = AudioSystem.getAudioInputStream(pcmFormat, source);
			} catch (IllegalArgumentException e) {
				throw new IOException("Unsupported audio format: " + base, e);
			}

			try {
				stream.setFormat(pcm.getFormat());
				LOGGER.info("Java Sound stream: {}", pcm.getFormat());
				byte[] batch = new byte[PCM_BATCH_BYTES];
				int batchLen = 0;
				byte[] readBuffer = new byte[PCM_BATCH_BYTES];
				boolean attached = false;
				int read;
				while (playToken == token && !stream.isClosed() && (read = pcm.read(readBuffer)) > 0) {
					if (batchLen + read > batch.length) {
						if (!stream.offer(batch, batchLen)) return;
						batchLen = 0;
						if (!attached && shouldStartPlayback(stream)) {
							attached = true;
							attachChannel(access, stream, token, initialVolume);
						}
					}
					System.arraycopy(readBuffer, 0, batch, batchLen, read);
					batchLen += read;

					if (!attached && shouldStartPlayback(stream)) {
						attached = true;
						attachChannel(access, stream, token, initialVolume);
					}
				}

				if (batchLen > 0 && playToken == token && !stream.isClosed()) {
					stream.offer(batch, batchLen);
				}
				stream.finish();
				if (!attached && playToken == token && !stream.isClosed()) {
					attached = true;
					attachChannel(access, stream, token, initialVolume);
				}
			} finally {
				try {
					pcm.close();
				} catch (Exception ignored) {
				}
			}
		} finally {
			try {
				source.close();
			} catch (Exception ignored) {
			}
		}
	}

	private static boolean shouldStartPlayback(PcmAudioStream stream) {
		return stream.hasPrebuffer() || stream.isFinished();
	}

	/**
	 * Allocates a Minecraft OpenAL streaming channel and starts feeding it our
	 * decoded PCM. All channel operations run on Minecraft's sound engine thread
	 * via {@link ChannelAccess.ChannelHandle#execute}.
	 */
	private static void attachChannel(ChannelAccess access, PcmAudioStream stream, long token,
			float initialVolume) {
		final ChannelAccess.ChannelHandle handle;
		try {
			handle = acquireChannel(access, 5000L);
		} catch (Throwable t) {
			fail(token, "Could not allocate Minecraft audio channel: " + describeError(t));
			return;
		}
		if (handle == null) {
			fail(token, "No free Minecraft audio channel");
			return;
		}
		if (playToken != token) {
			handle.execute(Channel::stop);
			return;
		}
		setupChannel(handle, stream, token, initialVolume, false);
	}

	private static void setupChannel(ChannelAccess.ChannelHandle handle, PcmAudioStream stream, long token,
			float initialVolume, boolean reattach) {
		handle.execute(channel -> {
			if (playToken != token) {
				channel.stop();
				return;
			}
			try {
				channel.setRelative(true);
				channel.disableAttenuation();
				channel.setLooping(false);
				channel.setPitch(1.0f);
				channel.setVolume(paused ? 0f : (lastAppliedVolume >= 0f ? lastAppliedVolume : initialVolume));
				// A wrapper whose close() is a no-op: Minecraft's Channel.destroy()
				// closes the stream whenever it switches worlds/reloads sounds. We
				// keep the shared PCM buffer alive so playback can be reattached.
				channel.attachBufferStream(new ChannelAudioStream(stream));
				if (paused) {
					channel.play();
					channel.pause();
					channel.setVolume(0f);
				} else {
					channel.play();
				}
				synchronized (LOCK) {
					if (playToken == token) {
						channelHandle = handle;
						if (!paused) {
							status = Status.PLAYING;
							statusDetail = "Playing";
							if (segmentStartNanos == 0) {
								segmentStartNanos = System.nanoTime();
							}
						}
						LOGGER.info("Playback started on OpenAL channel: {} (format={}, volume={}, reattached={})",
								currentLabel, stream.getFormat(), lastAppliedVolume, reattach);
					}
				}
			} catch (Throwable t) {
				try {
					channel.stop();
				} catch (Throwable ignored) {
				}
				if (reattach) {
					LOGGER.warn("Reattaching audio channel failed (will retry): {}", describeError(t));
				} else {
					fail(token, "Audio output failed: " + describeError(t));
				}
			}
		});
	}

	/**
	 * Channel-facing stream view. Closing this view does not close the underlying
	 * PCM queue, because Minecraft closes it when it tears down its channels on
	 * world changes.
	 */
	private static final class ChannelAudioStream implements AudioStream {
		private final PcmAudioStream delegate;

		ChannelAudioStream(PcmAudioStream delegate) {
			this.delegate = delegate;
		}

		@Override
		public AudioFormat getFormat() {
			return delegate.getFormat();
		}

		@Override
		public ByteBuffer read(int maxBytes) throws IOException {
			return delegate.read(maxBytes);
		}

		@Override
		public void close() {
			// Intentionally keep the delegate alive for sound-engine restarts.
		}
	}

	private static HttpURLConnection openConnection(String urlString) throws IOException {
		URL url;
		try {
			url = URI.create(urlString).toURL();
		} catch (Exception e) {
			throw new IOException("Invalid stream URL", e);
		}
		String scheme = url.getProtocol();
		if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
			throw new IOException("Unsupported stream URL scheme");
		}
		HttpURLConnection connection = (HttpURLConnection) url.openConnection();
		connection.setInstanceFollowRedirects(true);
		connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
		connection.setReadTimeout(READ_TIMEOUT_MS);
		connection.setRequestProperty("User-Agent", "mstream-music-minecraft/1.0");
		connection.setRequestProperty("Accept", "*/*");

		int code = connection.getResponseCode();
		LOGGER.info("Stream HTTP {} ({})", code, redact(urlString));
		if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
			String detail = "";
			try (InputStream errorStream = connection.getErrorStream()) {
				if (errorStream != null) {
					byte[] buffer = new byte[512];
					int read = 0;
					int n;
					while (read < buffer.length
							&& (n = errorStream.read(buffer, read, buffer.length - read)) > 0) {
						read += n;
					}
					String body = new String(buffer, 0, read, StandardCharsets.UTF_8);
					if (!body.isBlank()) {
						detail = redact(body);
					}
				}
			} catch (Exception ignored) {
			}
			connection.disconnect();
			throw new IOException("HTTP " + code + " while opening stream"
					+ (detail.isBlank() ? "" : ": " + detail));
		}
		return connection;
	}

	private static void fail(long token, String message) {
		final ChannelAccess.ChannelHandle handle;
		final PcmAudioStream stream;
		synchronized (LOCK) {
			if (playToken != token) return;
			playToken++;
			errorMessage = redact(message);
			freezePositionLocked();
			repeatPending = false;
			status = Status.ERROR;
			statusDetail = "Playback failed";
			handle = channelHandle;
			channelHandle = null;
			stream = pcmStream;
			pcmStream = null;
			paused = false;
		}
		LOGGER.warn("Playback failed: {}", redact(message));
		if (stream != null) {
			try {
				stream.close();
			} catch (Throwable ignored) {
			}
		}
		if (handle != null) {
			try {
				handle.execute(Channel::stop);
			} catch (Throwable ignored) {
			}
		}
	}

	private static float computeEffectiveVolume() {
		float user = Math.max(0f, Math.min(1f, volume / 100f));
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.options != null) {
				float game = mc.options.getFinalSoundSourceVolume(SoundSource.MASTER);
				return Math.max(0f, Math.min(1f, user * game));
			}
		} catch (Throwable ignored) {
		}
		return user;
	}

	private static void applyVolumeAsync() {
		float target = computeEffectiveVolume();
		lastAppliedVolume = target;
		ChannelAccess.ChannelHandle handle = channelHandle;
		if (handle != null) {
			// Keep the channel muted while logically paused; resume restores the
			// current target volume atomically with unpausing.
			handle.execute(channel -> channel.setVolume(paused ? 0f : target));
		}
	}

	private static String describeError(Throwable t) {
		Throwable cause = t;
		while (cause.getCause() != null && (cause.getMessage() == null || cause.getMessage().isBlank())) {
			cause = cause.getCause();
		}
		if (cause instanceof InterruptedException) {
			return "Playback interrupted";
		}
		String msg = cause.getMessage();
		if (msg != null && !msg.isBlank()) {
			return redact(msg);
		}
		return cause.getClass().getSimpleName();
	}

	private static String redact(String text) {
		if (text == null) return "";
		String out = text.replaceAll("(?i)(token=)[^&\\s]+", "$1***");
		out = out.replaceAll("(?i)(token[\"']?\\s*[:=]\\s*[\"']?)[^&\\s\"',}]+", "$1***");
		out = out.replaceAll("[\\p{Cntrl}]", " ").trim();
		if (out.length() > 300) {
			out = out.substring(0, 300) + "...";
		}
		return out;
	}

	private static void closeQuietly(InputStream in) {
		try {
			in.close();
		} catch (Exception ignored) {
		}
	}
}
