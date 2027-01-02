package com.example.modname.listenbrainz;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Minimal ListenBrainz API client for scrobbling.
 *
 * <p>The user token is sent only in the {@code Authorization} header over
 * HTTPS. Redirects are disabled so the header can never be forwarded to
 * another host, responses are size-limited, and the token is redacted from
 * every exception message.
 */
public final class ListenBrainzClient {
	private static final String SUBMIT_URL = "https://api.listenbrainz.org/1/submit-listens";
	private static final String VALIDATE_URL = "https://api.listenbrainz.org/1/validate-token";
	private static final String USER_AGENT = "mstream-music-minecraft/1.0";
	private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
	private static final long MAX_DURATION_SECONDS = 2_073_600L; // 24 days, ListenBrainz limit
	private static final Gson GSON = new Gson();

	private static final HttpClient HTTP = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();

	private ListenBrainzClient() {
	}

	public record TokenInfo(boolean valid, String username) {
	}

	public static TokenInfo validateToken(String token) throws IOException {
		String trimmed = requireToken(token);
		HttpRequest request;
		try {
			request = HttpRequest.newBuilder(URI.create(VALIDATE_URL))
					.timeout(Duration.ofSeconds(15))
					.header("Authorization", "Token " + trimmed)
					.header("Accept", "application/json")
					.header("User-Agent", USER_AGENT)
					.GET()
					.build();
		} catch (IllegalArgumentException e) {
			throw new IOException("Could not build ListenBrainz request", e);
		}

		Response response = send(request, trimmed, "validate token");
		JsonObject obj = parseObject(response.body, response.status, trimmed);
		JsonElement validEl = obj.get("valid");
		boolean valid = validEl != null && validEl.isJsonPrimitive()
				&& validEl.getAsJsonPrimitive().isBoolean() && validEl.getAsBoolean();
		if (!valid) {
			return new TokenInfo(false, "");
		}
		String name = string(obj, "user_name");
		return new TokenInfo(true, name == null ? "" : name);
	}

	public static void playingNow(String token, String artist, String track, String album,
			long durationSeconds) throws IOException {
		JsonObject listen = buildListen(artist, track, album, durationSeconds, null);
		submit(token, "playing_now", listen);
	}

	public static void submitSingle(String token, String artist, String track, String album,
			long durationSeconds, long timestamp) throws IOException {
		JsonObject listen = buildListen(artist, track, album, durationSeconds, timestamp);
		submit(token, "single", listen);
	}

	private static void submit(String token, String listenType, JsonObject listen) throws IOException {
		String trimmed = requireToken(token);
		JsonObject root = new JsonObject();
		root.addProperty("listen_type", listenType);
		JsonArray payload = new JsonArray();
		payload.add(listen);
		root.add("payload", payload);
		String body = GSON.toJson(root);

		HttpRequest request;
		try {
			request = HttpRequest.newBuilder(URI.create(SUBMIT_URL))
					.timeout(Duration.ofSeconds(15))
					.header("Authorization", "Token " + trimmed)
					.header("Content-Type", "application/json; charset=UTF-8")
					.header("Accept", "application/json")
					.header("User-Agent", USER_AGENT)
					.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
					.build();
		} catch (IllegalArgumentException e) {
			throw new IOException("Could not build ListenBrainz request", e);
		}

		Response response = send(request, trimmed, "submit listen");
		if (response.status < 200 || response.status >= 300) {
			throw new IOException(errorMessage(response, trimmed));
		}
		if (!response.body.isBlank()) {
			JsonObject obj = parseObject(response.body, response.status, trimmed);
			String error = string(obj, "error");
			if (error != null && !error.isBlank()) {
				throw new IOException("ListenBrainz error: " + sanitize(error, trimmed));
			}
		}
	}

	private static JsonObject buildListen(String artist, String track, String album,
			long durationSeconds, Long timestamp) throws IOException {
		if (artist == null || artist.isBlank() || track == null || track.isBlank()) {
			throw new IOException("Missing artist or track name");
		}
		JsonObject listen = new JsonObject();
		if (timestamp != null) {
			listen.addProperty("listened_at", Math.max(0L, timestamp));
		}
		JsonObject metadata = new JsonObject();
		metadata.addProperty("artist_name", artist);
		metadata.addProperty("track_name", track);
		if (album != null && !album.isBlank()) {
			metadata.addProperty("release_name", album);
		}
		JsonObject extra = new JsonObject();
		if (durationSeconds > 0) {
			long seconds = Math.min(durationSeconds, MAX_DURATION_SECONDS);
			extra.addProperty("duration_ms", seconds * 1000L);
		}
		extra.addProperty("media_player", "Minecraft");
		extra.addProperty("submission_client", "mstream-music-minecraft");
		extra.addProperty("submission_client_version", "1.0.0");
		metadata.add("additional_info", extra);
		listen.add("track_metadata", metadata);
		return listen;
	}

	private static Response send(HttpRequest request, String token, String action) throws IOException {
		HttpResponse<InputStream> response;
		try {
			response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("ListenBrainz " + action + " request interrupted", e);
		} catch (IOException e) {
			throw new IOException("Could not reach ListenBrainz: " + sanitize(e.getMessage(), token), e);
		}

		int status = response.statusCode();
		byte[] data;
		try (InputStream in = response.body()) {
			data = readBounded(in, MAX_RESPONSE_BYTES);
		} catch (IOException e) {
			throw new IOException("Could not read ListenBrainz response: " + sanitize(e.getMessage(), token), e);
		}
		return new Response(status, new String(data, StandardCharsets.UTF_8));
	}

	private static JsonObject parseObject(String body, int status, String token) throws IOException {
		JsonElement parsed;
		try {
			parsed = JsonParser.parseString(body);
		} catch (Exception e) {
			throw new IOException("ListenBrainz returned an invalid response (HTTP " + status + ")");
		}
		if (parsed == null || !parsed.isJsonObject()) {
			throw new IOException("ListenBrainz returned an unexpected response (HTTP " + status + ")");
		}
		return parsed.getAsJsonObject();
	}

	private static String errorMessage(Response response, String token) {
		try {
			JsonObject obj = parseObject(response.body, response.status, token);
			String error = string(obj, "error");
			if (error != null && !error.isBlank()) {
				return "ListenBrainz error (HTTP " + response.status + "): " + sanitize(error, token);
			}
			String message = string(obj, "message");
			if (message != null && !message.isBlank()) {
				return "ListenBrainz error (HTTP " + response.status + "): " + sanitize(message, token);
			}
		} catch (Exception ignored) {
		}
		if (response.status == 401) {
			return "ListenBrainz rejected the token (HTTP 401)";
		}
		return "ListenBrainz HTTP " + response.status;
	}

	private static String requireToken(String token) throws IOException {
		if (token == null || token.isBlank()) {
			throw new IOException("ListenBrainz user token is required");
		}
		String trimmed = token.trim();
		if (trimmed.length() > 512) {
			throw new IOException("ListenBrainz user token is too long");
		}
		for (int i = 0; i < trimmed.length(); i++) {
			char c = trimmed.charAt(i);
			if (c < 0x21 || c > 0x7E) {
				throw new IOException("ListenBrainz user token contains invalid characters");
			}
		}
		return trimmed;
	}

	private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
		if (in == null) return new byte[0];
		ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
		byte[] buffer = new byte[4096];
		long total = 0;
		int read;
		while ((read = in.read(buffer)) != -1) {
			total += read;
			if (total > maxBytes) {
				throw new IOException("response too large");
			}
			out.write(buffer, 0, read);
		}
		return out.toByteArray();
	}

	private static String string(JsonObject obj, String key) {
		if (obj == null) return null;
		JsonElement el = obj.get(key);
		if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
		return el.getAsString();
	}

	private static String sanitize(String text, String token) {
		if (text == null) return "";
		String out = text;
		if (token != null && !token.isEmpty()) {
			out = out.replace(token, "[redacted]");
		}
		out = out.replaceAll("[\\p{Cntrl}]", " ").trim();
		if (out.length() > 240) {
			out = out.substring(0, 240) + "...";
		}
		return out;
	}

	private record Response(int status, String body) {
	}
}
