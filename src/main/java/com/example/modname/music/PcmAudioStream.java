package com.example.modname.music;

import net.minecraft.client.sounds.AudioStream;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * A bounded, thread-safe PCM byte queue exposed as a Minecraft
 * {@link AudioStream}. The background decoder thread pushes 16-bit signed
 * little-endian PCM into it; Minecraft's sound engine (OpenAL) reads it on its
 * own thread and feeds the buffers to a streaming channel.
 *
 * <p>{@link #read(int)} never blocks: it hands over whatever is queued (up to a
 * chunk) so the sound engine thread is never stalled by network jitter.
 */
final class PcmAudioStream implements AudioStream {
	/** How many bytes we hand to OpenAL in one buffer (~0.25s at 48k stereo). */
	static final int CHUNK_SIZE = 49152;
	/** Prebuffer before starting playback: four chunks (~1s at 48k stereo). */
	static final int PREBUFFER_BYTES = CHUNK_SIZE * 4;
	/** Stop decoding ahead once this much PCM is waiting (about 44s at 48k stereo). */
	private static final int MAX_BUFFERED_BYTES = 8 * 1024 * 1024;

	private final Object lock = new Object();
	private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
	private int headOffset = 0;
	private long bufferedBytes = 0;
	private volatile AudioFormat format;
	private boolean finished = false;
	private boolean closed = false;
	private IOException failure = null;

	void setFormat(AudioFormat format) {
		synchronized (lock) {
			if (this.format == null) {
				this.format = format;
				lock.notifyAll();
			}
		}
	}

	@Override
	public AudioFormat getFormat() {
		return format;
	}

	boolean isClosed() {
		synchronized (lock) {
			return closed;
		}
	}

	boolean hasPrebuffer() {
		synchronized (lock) {
			return bufferedBytes >= PREBUFFER_BYTES;
		}
	}

	boolean isFinished() {
		synchronized (lock) {
			return finished;
		}
	}

	boolean isDrained() {
		synchronized (lock) {
			return finished && bufferedBytes <= 0;
		}
	}

	long availableBytes() {
		synchronized (lock) {
			return bufferedBytes;
		}
	}

	/**
	 * Called on the decoder thread. Blocks when the buffer is full so we don't
	 * download an entire track ahead of playback.
	 *
	 * @return false when the stream was closed/cancelled and the decoder should stop
	 */
	boolean offer(byte[] data, int length) throws IOException {
		if (length <= 0) return true;
		synchronized (lock) {
			while (!closed && bufferedBytes >= MAX_BUFFERED_BYTES) {
				try {
					lock.wait(200L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
			if (closed) return false;
			if (failure != null) throw failure;
			chunks.addLast(Arrays.copyOf(data, length));
			bufferedBytes += length;
			lock.notifyAll();
			return true;
		}
	}

	void finish() {
		synchronized (lock) {
			finished = true;
			lock.notifyAll();
		}
	}

	void fail(IOException error) {
		synchronized (lock) {
			failure = error;
			finished = true;
			lock.notifyAll();
		}
	}

	@Override
	public ByteBuffer read(int maxBytes) throws IOException {
		int target = Math.max(1, Math.min(maxBytes, CHUNK_SIZE));
		synchronized (lock) {
			if (closed) return null;
			if (failure != null) throw failure;
			if (bufferedBytes <= 0) return null;

			int available = (int) Math.min(bufferedBytes, target);
			int frameAlign = frameAlign();
			available -= available % frameAlign;
			if (available <= 0) return null;

			ByteBuffer out = ByteBuffer.allocateDirect(available);
			int remaining = available;
			while (remaining > 0) {
				byte[] head = chunks.peekFirst();
				if (head == null) break;
				int take = Math.min(remaining, head.length - headOffset);
				out.put(head, headOffset, take);
				headOffset += take;
				remaining -= take;
				bufferedBytes -= take;
				if (headOffset >= head.length) {
					chunks.pollFirst();
					headOffset = 0;
				}
			}
			out.flip();
			lock.notifyAll();
			return out.remaining() > 0 ? out : null;
		}
	}

	private int frameAlign() {
		AudioFormat f = format;
		if (f == null) return 4;
		int channels = Math.max(1, f.getChannels());
		int bytesPerSample = Math.max(1, f.getSampleSizeInBits() / 8);
		return Math.max(1, channels * bytesPerSample);
	}

	@Override
	public void close() {
		synchronized (lock) {
			closed = true;
			chunks.clear();
			bufferedBytes = 0;
			lock.notifyAll();
		}
	}
}
