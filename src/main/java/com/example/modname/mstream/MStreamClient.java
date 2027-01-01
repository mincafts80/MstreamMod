package com.example.modname.mstream;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Small client for the real mStream HTTP API (v1).
 *
 * <p>Endpoints used:
 * <ul>
 *   <li>{@code POST /api/v1/auth/login} – obtain the access token</li>
 *   <li>{@code GET  /api/v1/ping} – server capabilities (transcode) and libraries</li>
 *   <li>{@code POST /api/v1/db/albums} – album list</li>
 *   <li>{@code POST /api/v1/db/album-songs} – tracks of an album</li>
 *   <li>{@code POST /api/v1/db/search} – track search</li>
 *   <li>{@code POST /api/v1/db/recent/added} – most recently added tracks</li>
 *   <li>{@code GET  /media/<filepath>?token=…} – direct audio stream</li>
 *   <li>{@code GET  /transcode/<filepath>?codec=mp3&bitrate=…&token=…} – MP3 transcode stream</li>
 * </ul>
 */
public final class MStreamClient {
	private static final Gson GSON = new Gson();
	private static final String USER_AGENT = "mstream-music-minecraft/1.0";
	// Redirects are handled manually so the session token is never forwarded
	// to another origin and the response size stays bounded.
	private static final HttpClient HTTP = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
	private static final int MAX_REDIRECTS = 5;
	private static final int MAX_API_RESPONSE_BYTES = 8 * 1024 * 1024;
	private static final int MAX_ALBUM_ART_BYTES = 16 * 1024 * 1024;
	private static final int MAX_ERROR_MESSAGE_CHARS = 300;

	private MStreamClient() {
	}

	public static final class LoginResult {
		public final String token;
		public final List<String> vpaths;

		public LoginResult(String token, List<String> vpaths) {
			this.token = token;
			this.vpaths = vpaths;
		}
	}

	public static final class PingResult {
		public final boolean transcodeAvailable;
		public final String defaultTranscodeCodec;
		public final String defaultTranscodeBitrate;
		public final List<String> vpaths;

		public PingResult(boolean transcodeAvailable, String defaultTranscodeCodec,
				String defaultTranscodeBitrate, List<String> vpaths) {
			this.transcodeAvailable = transcodeAvailable;
			this.defaultTranscodeCodec = defaultTranscodeCodec;
			this.defaultTranscodeBitrate = defaultTranscodeBitrate;
			this.vpaths = vpaths;
		}
	}

	/**
	 * Normalizes user input into the mStream server root, e.g.
	 * {@code http://localhost:3000}. Trailing slashes and an accidental
	 * {@code /api} or {@code /api/v1} suffix are removed.
	 */
	public static String normalizeBaseUrl(String raw) {
		String s = raw == null ? "" : raw.trim();
		s = s.replaceAll("[\\p{Cntrl}]", "");
		if (s.isEmpty()) s = "http://localhost:3000";
		if (s.regionMatches(true, 0, "https://", 0, 8)) {
			s = "https://" + s.substring(8);
		} else if (s.regionMatches(true, 0, "http://", 0, 7)) {
			s = "http://" + s.substring(7);
		} else {
			s = "http://" + s;
		}
		while (s.endsWith("/")) {
			s = s.substring(0, s.length() - 1);
		}
		if (s.endsWith("/api/v1")) {
			s = s.substring(0, s.length() - "/api/v1".length());
		} else if (s.endsWith("/api")) {
			s = s.substring(0, s.length() - "/api".length());
		}
		while (s.endsWith("/")) {
			s = s.substring(0, s.length() - 1);
		}
		return s;
	}

	public static LoginResult login(String baseUrl, String username, String password) throws IOException {
		JsonObject body = new JsonObject();
		body.addProperty("username", username == null ? "" : username);
		body.addProperty("password", password == null ? "" : password);
		JsonElement response = requestJson("POST", baseUrl, "/api/v1/auth/login", null, body);
		if (!response.isJsonObject()) {
			throw new IOException("Unexpected login response from mStream");
		}
		JsonObject obj = response.getAsJsonObject();
		String token = stringOrNull(obj, "token");
		List<String> vpaths = stringList(obj.get("vpaths"));
		return new LoginResult(token, vpaths);
	}

	public static PingResult ping(String baseUrl, String token) throws IOException {
		JsonElement response = requestJson("GET", baseUrl, "/api/v1/ping", token, null);
		if (!response.isJsonObject()) {
			throw new IOException("Unexpected ping response from mStream");
		}
		JsonObject obj = response.getAsJsonObject();
		boolean transcode = false;
		String codec = null;
		String bitrate = null;
		JsonElement transcodeEl = obj.get("transcode");
		if (transcodeEl != null && transcodeEl.isJsonObject()) {
			transcode = true;
			JsonObject t = transcodeEl.getAsJsonObject();
			codec = stringOrNull(t, "defaultCodec");
			bitrate = stringOrNull(t, "defaultBitrate");
		}
		return new PingResult(transcode, codec, bitrate, stringList(obj.get("vpaths")));
	}

	public static List<MStreamAlbum> fetchAlbums(String baseUrl, String token) throws IOException {
		JsonElement response = requestJson("POST", baseUrl, "/api/v1/db/albums", token, new JsonObject());
		List<MStreamAlbum> result = new ArrayList<>();
		if (response.isJsonObject()) {
			JsonElement albumsEl = response.getAsJsonObject().get("albums");
			if (albumsEl != null && albumsEl.isJsonArray()) {
				for (JsonElement el : albumsEl.getAsJsonArray()) {
					if (!el.isJsonObject()) continue;
					JsonObject o = el.getAsJsonObject();
					String name = stringOrNull(o, "name");
					if (name == null || name.isBlank()) continue;

					String albumArtist = stringOrNull(o, "album_artist");
					String displayArtist = albumArtist;
					if (displayArtist == null || displayArtist.isBlank()) {
						List<String> artists = stringList(o.get("artists"));
						if (!artists.isEmpty()) {
							if (artists.size() <= 2) {
								displayArtist = String.join(", ", artists);
							} else {
								displayArtist = artists.get(0) + " +" + (artists.size() - 1);
							}
						}
					}

					Integer year = intOrNull(o, "year");
					int trackCount = intOrZero(o, "track_count");
					double duration = doubleOrZero(o, "duration");
					String albumArt = stringOrNull(o, "album_art_file");
					result.add(new MStreamAlbum(name, albumArtist, displayArtist, year, trackCount, duration, albumArt));
				}
			}
		}
		return result;
	}

	public static List<MStreamTrack> fetchAlbumTracks(String baseUrl, String token, MStreamAlbum album) throws IOException {
		JsonObject body = new JsonObject();
		body.addProperty("album", album.name);
		if (album.year != null) {
			body.addProperty("year", album.year);
		}
		if (album.albumArtist != null && !album.albumArtist.isBlank()) {
			body.addProperty("album_artist", album.albumArtist);
		}
		JsonElement response = requestJson("POST", baseUrl, "/api/v1/db/album-songs", token, body);
		return parseTrackList(response, album.albumArt);
	}

	public static List<MStreamTrack> searchTracks(String baseUrl, String token, String query) throws IOException {
		JsonObject body = new JsonObject();
		body.addProperty("search", query);
		JsonElement response = requestJson("POST", baseUrl, "/api/v1/db/search", token, body);
		if (!response.isJsonObject()) {
			return new ArrayList<>();
		}
		JsonObject obj = response.getAsJsonObject();
		Map<String, MStreamTrack> deduped = new LinkedHashMap<>();
		for (String category : new String[]{"title", "files", "lyrics"}) {
			JsonElement catEl = obj.get(category);
			if (catEl == null || !catEl.isJsonArray()) continue;
			for (JsonElement el : catEl.getAsJsonArray()) {
				if (!el.isJsonObject()) continue;
				MStreamTrack track = parseTrack(el.getAsJsonObject(), null);
				if (track != null && !track.filepath.isEmpty()) {
					deduped.putIfAbsent(track.filepath, track);
				}
			}
		}
		return new ArrayList<>(deduped.values());
	}

	public static List<MStreamTrack> fetchRecentAdded(String baseUrl, String token, int limit) throws IOException {
		JsonObject body = new JsonObject();
		body.addProperty("limit", limit);
		JsonElement response = requestJson("POST", baseUrl, "/api/v1/db/recent/added", token, body);
		return parseTrackList(response, null);
	}

	/**
	 * Builds the actual stream URL for the given track. When
	 * {@code useTranscode} is true, mStream's ffmpeg-backed transcode route
	 * is used so any source format becomes MP3 (which JLayer can decode).
	 */
	public static String buildStreamUrl(String baseUrl, String token, MStreamTrack track,
			boolean useTranscode, String bitrate) {
		String base = normalizeBaseUrl(baseUrl);
		String encodedPath = encodePath(track.filepath);
		StringBuilder url = new StringBuilder(base);
		if (useTranscode) {
			url.append("/transcode/").append(encodedPath);
			url.append("?codec=mp3&bitrate=").append(encodeQueryValue(bitrate == null ? "192k" : bitrate));
			if (token != null && !token.isBlank()) {
				url.append("&token=").append(encodeQueryValue(token));
			}
		} else {
			url.append("/media/").append(encodedPath);
			if (token != null && !token.isBlank()) {
				url.append("?token=").append(encodeQueryValue(token));
			}
		}
		return url.toString();
	}

	/**
	 * Builds the URL for an album-art file served by mStream. Album art lives
	 * outside the authenticated API routes, so the access token is appended as
	 * a query parameter when present.
	 */
	public static String buildAlbumArtUrl(String baseUrl, String token, String albumArtFile) {
		if (albumArtFile == null || albumArtFile.isBlank()) {
			return "";
		}
		String file = albumArtFile.trim().replace('\\', '/');
		while (file.startsWith("/")) {
			file = file.substring(1);
		}
		if (file.isEmpty() || file.contains("..")) {
			return "";
		}
		String base = normalizeBaseUrl(baseUrl);
		// Album art is a single filename; encode it as one path segment so it
		// cannot escape /album-art/ into another endpoint.
		String encodedPath = encodeQueryValue(file);
		StringBuilder url = new StringBuilder(base).append("/album-art/").append(encodedPath);
		if (token != null && !token.isBlank()) {
			url.append("?token=").append(encodeQueryValue(token));
		}
		return url.toString();
	}

	/** Downloads the raw image bytes for an album-art URL (jpeg/png/etc). */
	public static byte[] fetchAlbumArt(String albumArtUrl) throws IOException {
		if (albumArtUrl == null || albumArtUrl.isBlank()) {
			throw new IOException("No album art available");
		}
		URI uri;
		try {
			uri = URI.create(albumArtUrl);
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid album art URL", e);
		}
		HttpResult response = send("GET", uri, null, null, "image/*,*/*;q=0.8",
				Duration.ofSeconds(20), MAX_ALBUM_ART_BYTES);
		if (response.status < 200 || response.status >= 300) {
			throw new IOException("HTTP " + response.status + " while loading album art");
		}
		byte[] body = response.body;
		if (body == null || body.length == 0) {
			throw new IOException("mStream returned an empty album art response");
		}
		return body;
	}

	private static String encodePath(String filepath) {
		String normalized = filepath == null ? "" : filepath.replace('\\', '/');
		while (normalized.startsWith("/")) {
			normalized = normalized.substring(1);
		}
		String[] segments = normalized.split("/");
		StringBuilder out = new StringBuilder();
		for (String segment : segments) {
			if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
				continue;
			}
			if (out.length() > 0) out.append('/');
			out.append(encodeQueryValue(segment));
		}
		return out.toString();
	}

	private static String encodeQueryValue(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
	}

	private static List<MStreamTrack> parseTrackList(JsonElement response, String fallbackAlbumArt) {
		List<MStreamTrack> tracks = new ArrayList<>();
		if (response == null || !response.isJsonArray()) {
			return tracks;
		}
		for (JsonElement el : response.getAsJsonArray()) {
			if (!el.isJsonObject()) continue;
			MStreamTrack track = parseTrack(el.getAsJsonObject(), fallbackAlbumArt);
			if (track != null && !track.filepath.isEmpty()) {
				tracks.add(track);
			}
		}
		return tracks;
	}

	private static MStreamTrack parseTrack(JsonObject obj, String fallbackAlbumArt) {
		String filepath = stringOrNull(obj, "filepath");
		if (filepath == null) {
			return null; // album/artist search hits have filepath:false
		}
		JsonObject meta = null;
		JsonElement metaEl = obj.get("metadata");
		if (metaEl != null && metaEl.isJsonObject()) {
			meta = metaEl.getAsJsonObject();
		}

		String title = meta != null ? stringOrNull(meta, "title") : null;
		String artist = meta != null ? stringOrNull(meta, "artist") : null;
		if ((artist == null || artist.isBlank()) && meta != null) {
			artist = stringOrNull(meta, "artist-display");
		}
		String album = meta != null ? stringOrNull(meta, "album") : null;
		double duration = meta != null ? doubleOrZero(meta, "duration") : 0;
		String albumArt = meta != null ? stringOrNull(meta, "album-art") : null;
		if (albumArt == null || albumArt.isBlank()) {
			albumArt = meta != null ? stringOrNull(meta, "albumArt") : null;
		}
		if (albumArt == null || albumArt.isBlank()) {
			albumArt = fallbackAlbumArt;
		}

		if (title == null || title.isBlank()) {
			String name = stringOrNull(obj, "name");
			if (name != null && !name.isBlank()) {
				// Search title hits name tracks as "Artist - Title".
				int dash = name.indexOf(" - ");
				if (artist == null && dash > 0) {
					artist = name.substring(0, dash).trim();
					title = name.substring(dash + 3).trim();
				} else {
					title = name;
				}
			}
		}

		return new MStreamTrack(filepath, title, artist, album, duration, albumArt);
	}

	private static JsonElement requestJson(String method, String baseUrl, String path,
			String token, JsonElement body) throws IOException {
		String url = normalizeBaseUrl(baseUrl) + path;
		URI uri;
		try {
			uri = URI.create(url);
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid server URL", e);
		}
		String payload = "POST".equals(method)
				? (body == null ? "{}" : GSON.toJson(body))
				: null;
		HttpResult response = send(method, uri, token, payload, "application/json",
				REQUEST_TIMEOUT, MAX_API_RESPONSE_BYTES);
		String responseBody = response.body == null ? ""
				: new String(response.body, StandardCharsets.UTF_8);

		if (response.status < 200 || response.status >= 300) {
			String message = "HTTP " + response.status;
			if (response.status == 401) {
				message = "HTTP 401 (not logged in / wrong username or password)";
			}
			if (!responseBody.isBlank()) {
				try {
					JsonElement err = JsonParser.parseString(responseBody);
					if (err.isJsonObject() && err.getAsJsonObject().has("error")) {
						message += ": " + sanitizeMessage(err.getAsJsonObject().get("error").getAsString());
					}
				} catch (Exception ignored) {
					// Not JSON – keep the status message.
				}
			}
			throw new IOException(message);
		}

		if (responseBody.isBlank()) {
			return new JsonObject();
		}
		try {
			return JsonParser.parseString(responseBody);
		} catch (Exception e) {
			throw new IOException("mStream returned invalid JSON", e);
		}
	}

	private static final class HttpResult {
		final int status;
		final byte[] body;

		HttpResult(int status, byte[] body) {
			this.status = status;
			this.body = body;
		}
	}

	/**
	 * Sends an HTTP request, following only same-origin redirects (or an
	 * http -&gt; https upgrade on the same host) and bounding the response size.
	 */
	private static HttpResult send(String method, URI startUri, String token, String jsonBody,
			String accept, Duration timeout, int maxBytes) throws IOException {
		String currentMethod = method;
		URI currentUri = startUri;
		String currentBody = jsonBody;
		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			HttpRequest request;
			try {
				HttpRequest.Builder builder = HttpRequest.newBuilder(currentUri)
						.timeout(timeout)
						.header("Accept", accept)
						.header("User-Agent", USER_AGENT);
				if (token != null && !token.isBlank()) {
					builder.header("x-access-token", token);
				}
				if ("POST".equals(currentMethod)) {
					builder.header("Content-Type", "application/json");
					builder.POST(HttpRequest.BodyPublishers.ofString(
							currentBody == null ? "{}" : currentBody, StandardCharsets.UTF_8));
				} else {
					builder.GET();
				}
				request = builder.build();
			} catch (IllegalArgumentException e) {
				throw new IOException("Invalid server URL", e);
			}

			HttpResponse<InputStream> response;
			try {
				response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("Request interrupted", e);
			} catch (IOException e) {
				throw new IOException(describeConnectionError(currentUri, e), e);
			}

			int status = response.statusCode();
			InputStream bodyStream = response.body();
			if (isRedirect(status)) {
				String location = response.headers().firstValue("Location").orElse(null);
				closeQuietly(bodyStream);
				if (location == null || location.isBlank()) {
					throw new IOException("HTTP " + status + " redirect without Location");
				}
				URI next;
				try {
					next = currentUri.resolve(location.trim());
				} catch (IllegalArgumentException e) {
					throw new IOException("Invalid redirect URL", e);
				}
				if (!isSafeRedirect(currentUri, next)) {
					throw new IOException("Refusing redirect from " + safeUri(currentUri)
							+ " to another host or insecure protocol");
				}
				if (hop == MAX_REDIRECTS) {
					throw new IOException("Too many redirects");
				}
				if (status == 303 || ((status == 301 || status == 302) && "POST".equals(currentMethod))) {
					currentMethod = "GET";
					currentBody = null;
				}
				currentUri = next;
				continue;
			}

			try (InputStream in = bodyStream) {
				if (in == null) {
					return new HttpResult(status, new byte[0]);
				}
				return new HttpResult(status, readBounded(in, maxBytes));
			}
		}
		throw new IOException("Too many redirects");
	}

	private static boolean isRedirect(int status) {
		return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
	}

	private static boolean isSafeRedirect(URI from, URI to) {
		if (from == null || from.getHost() == null || to == null || to.getScheme() == null
				|| to.getHost() == null || to.getUserInfo() != null) {
			return false;
		}
		String fromScheme = from.getScheme() == null ? "" : from.getScheme().toLowerCase(Locale.ROOT);
		String toScheme = to.getScheme().toLowerCase(Locale.ROOT);
		if (!"http".equals(toScheme) && !"https".equals(toScheme)) {
			return false;
		}
		if (!toScheme.equals(fromScheme) && !("http".equals(fromScheme) && "https".equals(toScheme))) {
			return false;
		}
		if (!from.getHost().equalsIgnoreCase(to.getHost())) {
			return false;
		}
		int fromPort = effectivePort(from);
		int toPort = effectivePort(to);
		if (fromPort == toPort) {
			return true;
		}
		return "http".equals(fromScheme) && "https".equals(toScheme)
				&& fromPort == 80 && toPort == 443;
	}

	private static int effectivePort(URI uri) {
		if (uri.getPort() >= 0) {
			return uri.getPort();
		}
		return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
	}

	private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(8192, maxBytes));
		byte[] buffer = new byte[8192];
		long total = 0;
		int read;
		while ((read = in.read(buffer)) != -1) {
			total += read;
			if (total > maxBytes) {
				throw new IOException("Server response is too large");
			}
			out.write(buffer, 0, read);
		}
		return out.toByteArray();
	}

	private static String describeConnectionError(URI uri, IOException e) {
		String url = safeUri(uri);
		String msg = e.getMessage() == null ? e.getClass().getSimpleName() : sanitizeMessage(e.getMessage());
		if (e instanceof java.net.ConnectException) {
			return "Cannot connect to " + url + " (" + msg + ")";
		}
		if (e instanceof java.net.UnknownHostException) {
			return "Unknown host in " + url;
		}
		if (e instanceof java.net.http.HttpTimeoutException) {
			return "Connection to " + url + " timed out";
		}
		return "Network error talking to " + url + ": " + msg;
	}

	private static String safeUri(URI uri) {
		if (uri == null) return "(unknown)";
		StringBuilder sb = new StringBuilder();
		if (uri.getScheme() != null) sb.append(uri.getScheme()).append("://");
		if (uri.getHost() != null) sb.append(uri.getHost());
		if (uri.getPort() >= 0) sb.append(':').append(uri.getPort());
		if (uri.getPath() != null) sb.append(uri.getPath());
		return sb.toString();
	}

	private static String sanitizeMessage(String text) {
		if (text == null) return "";
		String out = text.replaceAll("(?i)(token=)[^&\\s]+", "$1***");
		out = out.replaceAll("[\\p{Cntrl}]", " ").trim();
		if (out.length() > MAX_ERROR_MESSAGE_CHARS) {
			out = out.substring(0, MAX_ERROR_MESSAGE_CHARS) + "...";
		}
		return out;
	}

	private static void closeQuietly(InputStream in) {
		if (in == null) return;
		try {
			in.close();
		} catch (IOException ignored) {
		}
	}

	private static String stringOrNull(JsonObject obj, String key) {
		if (obj == null) return null;
		JsonElement el = obj.get(key);
		if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
		if (!el.getAsJsonPrimitive().isString()) return null;
		return el.getAsString();
	}

	private static Integer intOrNull(JsonObject obj, String key) {
		if (obj == null) return null;
		JsonElement el = obj.get(key);
		if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
		try {
			return el.getAsInt();
		} catch (Exception e) {
			return null;
		}
	}

	private static int intOrZero(JsonObject obj, String key) {
		Integer v = intOrNull(obj, key);
		return v == null ? 0 : v;
	}

	private static double doubleOrZero(JsonObject obj, String key) {
		if (obj == null) return 0;
		JsonElement el = obj.get(key);
		if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return 0;
		try {
			return el.getAsDouble();
		} catch (Exception e) {
			return 0;
		}
	}

	private static List<String> stringList(JsonElement el) {
		List<String> list = new ArrayList<>();
		if (el != null && el.isJsonArray()) {
			JsonArray arr = el.getAsJsonArray();
			for (JsonElement item : arr) {
				if (item != null && item.isJsonPrimitive()) {
					list.add(item.getAsString());
				}
			}
		}
		return list;
	}
}
