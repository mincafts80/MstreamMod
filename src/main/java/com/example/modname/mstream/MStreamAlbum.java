package com.example.modname.mstream;

public class MStreamAlbum {
	public final String name;
	/** Album credit from mStream (the album_artist field). May be null for compilations. */
	public final String albumArtist;
	/** Human-readable artist for display (album credit, otherwise first contributing artist). */
	public final String displayArtist;
	public final Integer year;
	public final int trackCount;
	public final double durationSeconds;
	/** mStream album-art filename, if the album has a cover. */
	public final String albumArt;

	public MStreamAlbum(String name, String albumArtist, String displayArtist, Integer year,
			int trackCount, double durationSeconds, String albumArt) {
		this.name = name == null ? "Unknown Album" : name;
		this.albumArtist = albumArtist;
		this.displayArtist = displayArtist == null || displayArtist.isBlank() ? "Unknown Artist" : displayArtist;
		this.year = year;
		this.trackCount = trackCount;
		this.durationSeconds = durationSeconds;
		this.albumArt = albumArt == null ? "" : albumArt;
	}

	/** Text shown as the main line in the albums list. */
	public String subtitle() {
		StringBuilder sb = new StringBuilder();
		sb.append(displayArtist);
		if (year != null) {
			sb.append(" \u2022 ").append(year);
		}
		if (trackCount > 0) {
			sb.append(" \u2022 ").append(trackCount).append(trackCount == 1 ? " track" : " tracks");
		}
		return sb.toString();
	}
}
