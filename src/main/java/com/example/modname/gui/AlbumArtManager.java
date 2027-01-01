package com.example.modname.gui;

import com.example.modname.mstream.MStreamClient;
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Downloads mStream album art off the render thread and exposes it as a
 * Minecraft GUI texture. Rendering code calls {@link #textureFor(String)}
 * every frame; the first call starts a background download and returns
 * {@code null} until the texture has been registered on the render thread.
 */
public final class AlbumArtManager {
	private static final Logger LOGGER = LoggerFactory.getLogger("mstreammusic");
	private static final Object LOCK = new Object();
	private static final int MAX_CACHED_TEXTURES = 8;
	private static final int MAX_FAILED_ENTRIES = 256;
	private static final long FAILURE_RETRY_NANOS = 20_000_000_000L;
	private static final int MAX_IMAGE_DIMENSION = 4096;
	private static final long MAX_IMAGE_PIXELS = 16_000_000L;

	private static final Map<String, Identifier> LOADED =
			new LinkedHashMap<>(16, 0.75f, true);
	private static final Map<String, Long> FAILED_AT =
			new LinkedHashMap<>(16, 0.75f, false);
	private static final java.util.Set<String> LOADING = new java.util.HashSet<>();
	private static final AtomicInteger ID_COUNTER = new AtomicInteger();

	private AlbumArtManager() {
	}

	/**
	 * Returns the texture identifier for the given album-art URL, or {@code null}
	 * if there is no art URL, the image is still loading, or loading failed.
	 */
	public static Identifier textureFor(String albumArtUrl) {
		if (albumArtUrl == null || albumArtUrl.isBlank()) {
			return null;
		}
		synchronized (LOCK) {
			Identifier loaded = LOADED.get(albumArtUrl);
			if (loaded != null) {
				return loaded;
			}
			if (LOADING.contains(albumArtUrl)) {
				return null;
			}
			Long failedAt = FAILED_AT.get(albumArtUrl);
			if (failedAt != null) {
				if (System.nanoTime() - failedAt < FAILURE_RETRY_NANOS) {
					return null;
				}
				FAILED_AT.remove(albumArtUrl);
			}
			LOADING.add(albumArtUrl);
		}

		Thread thread = new Thread(() -> download(albumArtUrl), "mstream-album-art");
		thread.setDaemon(true);
		thread.start();
		return null;
	}

	private static void download(String url) {
		NativeImage image = null;
		try {
			byte[] bytes = MStreamClient.fetchAlbumArt(url);
			image = decodeImage(bytes);
			if (image.getWidth() <= 0 || image.getHeight() <= 0) {
				throw new IllegalStateException("Image has no pixels");
			}
			final NativeImage decoded = image;
			image = null;
			Minecraft minecraft = Minecraft.getInstance();
			if (minecraft == null) {
				decoded.close();
				markFailed(url);
				return;
			}
			try {
				minecraft.execute(() -> install(url, decoded));
			} catch (Throwable t) {
				decoded.close();
				throw t;
			}
		} catch (Throwable t) {
			if (image != null) {
				try {
					image.close();
				} catch (Throwable ignored) {
				}
			}
			markFailed(url);
			LOGGER.warn("Album art unavailable: {}", describe(t));
		}
	}

	/**
	 * Decodes JPEG/PNG/GIF/etc. album art into an RGBA NativeImage. mStream
	 * commonly returns JPEG covers, which {@link NativeImage#read(byte[])}
	 * cannot decode (it only understands PNG), so use ImageIO and copy the
	 * pixels across. Dimensions are checked before decoding to avoid huge
	 * decompression bombs.
	 */
	private static NativeImage decodeImage(byte[] bytes) throws IOException {
		if (bytes == null || bytes.length == 0) {
			throw new IOException("Empty album art");
		}
		try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
			Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
			if (!readers.hasNext()) {
				throw new IOException("Unsupported album art image format");
			}
			ImageReader reader = readers.next();
			try {
				reader.setInput(in, true, true);
				int width = reader.getWidth(0);
				int height = reader.getHeight(0);
				if (width <= 0 || height <= 0) {
					throw new IOException("Album art has invalid dimensions");
				}
				if (width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION
						|| (long) width * (long) height > MAX_IMAGE_PIXELS) {
					throw new IOException("Album art dimensions are too large (" + width + "x" + height + ")");
				}
				BufferedImage buffered = reader.read(0);
				if (buffered == null) {
					throw new IOException("Could not decode album art");
				}
				int w = buffered.getWidth();
				int h = buffered.getHeight();
				if (w != width || h != height) {
					throw new IOException("Album art dimensions changed while decoding");
				}
				NativeImage nativeImage = new NativeImage(w, h, false);
				try {
					for (int y = 0; y < h; y++) {
						for (int x = 0; x < w; x++) {
							nativeImage.setPixel(x, y, buffered.getRGB(x, y));
						}
					}
					return nativeImage;
				} catch (Throwable t) {
					try {
						nativeImage.close();
					} catch (Throwable ignored) {
					}
					if (t instanceof IOException io) throw io;
					throw new IOException("Could not convert album art", t);
				}
			} finally {
				reader.dispose();
			}
		}
	}

	private static void install(String url, NativeImage image) {
		Identifier id = null;
		AlbumArtTexture texture = null;
		boolean transferred = false;
		try {
			Minecraft minecraft = Minecraft.getInstance();
			if (minecraft == null || minecraft.getTextureManager() == null) {
				throw new IllegalStateException("Texture manager unavailable");
			}
			id = Identifier.fromNamespaceAndPath("mstreammusic",
					"album_art/" + ID_COUNTER.getAndIncrement());
			texture = new AlbumArtTexture(image);
			minecraft.getTextureManager().register(id, texture);
			texture = null; // owned by the texture manager from here on
			transferred = true;

			List<Identifier> evicted = new ArrayList<>();
			synchronized (LOCK) {
				LOADING.remove(url);
				FAILED_AT.remove(url);
				LOADED.put(url, id);
				Iterator<Map.Entry<String, Identifier>> it = LOADED.entrySet().iterator();
				while (LOADED.size() > MAX_CACHED_TEXTURES && it.hasNext()) {
					Map.Entry<String, Identifier> eldest = it.next();
					if (eldest.getKey().equals(url)) {
						continue;
					}
					it.remove();
					evicted.add(eldest.getValue());
				}
			}
			for (Identifier oldId : evicted) {
				try {
					minecraft.getTextureManager().release(oldId);
				} catch (Throwable ignored) {
				}
			}
			LOGGER.info("Loaded album art ({}x{})", image.getWidth(), image.getHeight());
		} catch (Throwable t) {
			try {
				if (texture != null) {
					texture.close();
				} else if (!transferred) {
					image.close();
				}
			} catch (Throwable ignored) {
			}
			markFailed(url);
			LOGGER.warn("Could not register album art texture: {}", describe(t));
		}
	}

	private static void markFailed(String url) {
		synchronized (LOCK) {
			LOADING.remove(url);
			long now = System.nanoTime();
			FAILED_AT.put(url, now);
			if (FAILED_AT.size() > MAX_FAILED_ENTRIES) {
				Iterator<Map.Entry<String, Long>> it = FAILED_AT.entrySet().iterator();
				while (FAILED_AT.size() > MAX_FAILED_ENTRIES && it.hasNext()) {
					Map.Entry<String, Long> entry = it.next();
					if (now - entry.getValue() >= FAILURE_RETRY_NANOS || FAILED_AT.size() > MAX_FAILED_ENTRIES) {
						it.remove();
					}
				}
			}
		}
	}

	private static String describe(Throwable t) {
		String msg = t.getMessage();
		if (msg == null || msg.isBlank()) {
			return t.getClass().getSimpleName();
		}
		return msg.replaceAll("(?i)(token=)[^&\\s]+", "$1***");
	}

	/**
	 * A single album-art GPU texture. Sampled with linear filtering and
	 * clamped edges so covers scale smoothly without wrapping at the border.
	 */
	private static final class AlbumArtTexture extends AbstractTexture {
		private final NativeImage pixels;

		AlbumArtTexture(NativeImage pixels) {
			this.pixels = pixels;
			GpuDevice device = RenderSystem.getDevice();
			GpuTexture gpuTexture = device.createTexture(() -> "MStream album art",
					GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
					GpuFormat.RGBA8_UNORM, pixels.getWidth(), pixels.getHeight(), 1, 1);
			this.texture = gpuTexture;
			try {
				this.textureView = device.createTextureView(gpuTexture);
				this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
				device.createCommandEncoder().writeToTexture(gpuTexture, pixels);
			} catch (Throwable t) {
				try {
					if (this.textureView != null) {
						this.textureView.close();
					}
				} catch (Throwable ignored) {
				}
				try {
					gpuTexture.close();
				} catch (Throwable ignored) {
				}
				this.texture = null;
				this.textureView = null;
				throw t instanceof RuntimeException re ? re : new RuntimeException(t);
			}
		}

		@Override
		public void close() {
			try {
				super.close();
			} finally {
				try {
					pixels.close();
				} catch (Throwable ignored) {
				}
			}
		}
	}
}
