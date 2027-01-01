package com.example.modname.mstream;

public class MStreamTrack {
	/** mStream filepath, e.g. {@code library/Artist/Album/Song.mp3}. */
	public final String filepath;
	public final String title;
	public final String artist;
	public final String album;
	public final double durationSeconds;
	/** mStream album-art filename (served from {@code /album-art/<file>?token=...}). */
	public final String albumArt;

	public MStreamTrack(String filepath, String title, String artist, String album, double durationSeconds) {
		this(filepath, title, artist, album, durationSeconds, "");
	}

	public MStreamTrack(String filepath, String title, String artist, String album, double durationSeconds,
			String albumArt) {
		this.filepath = filepath == null ? "" : filepath;
		this.title = title == null || title.isBlank() ? lastNamePart(this.filepath) : title;
		this.artist = artist == null || artist.isBlank() ? "Unknown Artist" : artist;
		this.album = album == null ? "" : album;
		this.durationSeconds = durationSeconds;
		this.albumArt = albumArt == null ? "" : albumArt;
	}

	public String subtitle() {
		StringBuilder sb = new StringBuilder();
		sb.append(artist);
		if (!album.isBlank()) {
			sb.append(" \u2022 ").append(album);
		}
		if (durationSeconds > 0) {
			sb.append(" \u2022 ").append(formatDuration(durationSeconds));
		}
		return sb.toString();
	}

	public String label() {
		return title + " - " + artist;
	}

	public static String formatDuration(double seconds) {
		long total = Math.max(0, Math.round(seconds));
		long minutes = total / 60;
		long secs = total % 60;
		return String.format("%d:%02d", minutes, secs);
	}

	private static String lastNamePart(String filepath) {
		if (filepath == null || filepath.isEmpty()) return "Unknown Track";
		String normalized = filepath.replace('\\', '/');
		int idx = normalized.lastIndexOf('/');
		String name = idx >= 0 ? normalized.substring(idx + 1) : normalized;
		int dot = name.lastIndexOf('.');
		if (dot > 0) name = name.substring(0, dot);
		return name.isBlank() ? "Unknown Track" : name;
	}
}
