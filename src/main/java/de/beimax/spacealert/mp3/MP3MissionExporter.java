/**
 * This file is part of the JSpaceAlertMissionGenerator software.
 * Copyright (C) 2011 Maximilian Kalus
 * See http://www.beimax.de/ and https://github.com/mkalus/JSpaceAlertMissionGenerator
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 **/
package de.beimax.spacealert.mp3;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.sound.sampled.AudioFormat;

import de.beimax.spacealert.mission.Event;
import de.beimax.spacealert.mission.EventList;
import de.beimax.spacealert.mission.Mission;
import de.beimax.spacealert.util.Options;
import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.BitstreamException;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.DecoderException;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;
import de.sciss.jump3r.lowlevel.LameEncoder;

/**
 * Exports a generated mission timeline to a single MP3 file by decoding clips
 * with JLayer and encoding the assembled PCM timeline with jump3r (LAME).
 */
public class MP3MissionExporter {
	static private Logger logger = Logger.getLogger("MP3MissionExporter");
	static {
		if (Options.getOptions().debug) logger.setLevel(Level.FINEST);
		else logger.setLevel(Level.WARNING);
	}

	/** Output sample rate in Hz. */
	public static final int SAMPLE_RATE = 44100;
	/** Output channel count (stereo). */
	public static final int CHANNELS = 2;
	/** Bytes per single-channel 16-bit PCM sample. */
	public static final int BYTES_PER_SAMPLE = 2;
	/** Bytes per stereo 16-bit PCM frame. */
	public static final int BYTES_PER_FRAME = CHANNELS * BYTES_PER_SAMPLE;
	/** Default output bitrate in kbps. */
	public static final int DEFAULT_BITRATE_KBPS = 128;

	private static final AudioFormat PCM_FORMAT = new AudioFormat(
			AudioFormat.Encoding.PCM_SIGNED,
			SAMPLE_RATE,
			16,
			CHANNELS,
			BYTES_PER_FRAME,
			SAMPLE_RATE,
			false);

	private final MP3Cache cache;
	private final String alarmMode;
	private final int bitRateKbps;
	private final Map<String, byte[]> decodedClipCache = new HashMap<String, byte[]>();
	private int normalAlarmIndex = 0;

	/**
	 * Creates an exporter using the shared MP3 clip cache and default bitrate.
	 * @param alarmMode background alarm mode ("normal", "fixed", or "none")
	 */
	public MP3MissionExporter(String alarmMode) {
		this(MP3Cache.getSingleton(), alarmMode, DEFAULT_BITRATE_KBPS);
	}

	/**
	 * Creates an exporter with explicit cache, alarm mode, and bitrate.
	 * @param cache clip cache to read raw MP3 clips from
	 * @param alarmMode background alarm mode ("normal", "fixed", or "none")
	 * @param bitRateKbps CBR output bitrate in kbps
	 */
	public MP3MissionExporter(MP3Cache cache, String alarmMode, int bitRateKbps) {
		this.cache = cache;
		this.alarmMode = normalizeAlarmMode(alarmMode);
		this.bitRateKbps = bitRateKbps;
	}

	private static String normalizeAlarmMode(String mode) {
		if (mode == null) return "normal";
		String normalized = mode.toLowerCase();
		if (normalized.equals("normal") || normalized.equals("fixed") || normalized.equals("none")) {
			return normalized;
		}
		logger.warning("Incorrect alarm setting " + mode + ". Fallback to \"normal.\"");
		return "normal";
	}

	/**
	 * Renders the given mission timeline into an MP3 file.
	 * @param mission mission to export
	 * @param outputFile destination MP3 file
	 * @throws IOException if clips cannot be read/decoded or output cannot be written
	 */
	public void export(Mission mission, File outputFile) throws IOException {
		normalAlarmIndex = 0;
		decodedClipCache.clear();

		File parent = outputFile.getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs()) {
			throw new IOException("Could not create output directory: " + parent.getPath());
		}

		boolean completed = false;
		FileOutputStream fos = new FileOutputStream(outputFile);
		ChunkedMp3Writer writer = null;
		try {
			writer = new ChunkedMp3Writer(fos, bitRateKbps);
			EventList events = mission.getMissionEvents();
			if (events != null && !events.getEntrySet().isEmpty()) {
				Map.Entry<Integer, Event> nextEvent = events.getNextEvent(0);
				while (nextEvent != null) {
					int eventTime = nextEvent.getKey();
					Event event = nextEvent.getValue();

					long targetFrame = (long) eventTime * SAMPLE_RATE;
					long gapFrames = targetFrame - writer.getFramesWritten();
					if (gapFrames > 0) {
						writeBackground(writer, gapFrames);
					} else if (gapFrames < 0) {
						logger.warning("Event at " + EventList.formatTime(eventTime)
								+ " starts " + String.format("%.2f", -gapFrames / (double) SAMPLE_RATE)
								+ "s after previous audio ended; playing immediately.");
					}

					writeEventClips(writer, event);
					nextEvent = events.getNextEvent(eventTime + 1);
				}
			}
			writer.close();
			writer = null;
			completed = true;
		} finally {
			if (writer != null) {
				try {
					writer.close();
				} catch (IOException ignored) {}
			} else if (!completed) {
				try {
					fos.close();
				} catch (IOException ignored) {}
			}
			if (!completed && outputFile.exists()) {
				outputFile.delete();
			}
		}
	}

	private void writeBackground(ChunkedMp3Writer writer, long gapFrames) throws IOException {
		if (alarmMode.equals("none")) {
			writer.writeSilence(gapFrames);
			return;
		}

		long remaining = gapFrames;
		while (remaining > 0) {
			String clipName = nextAlarmClipName();
			byte[] clipPcm;
			try {
				clipPcm = getDecodedClip(clipName);
			} catch (IOException e) {
				logger.warning("Background sound unavailable (" + clipName + "): " + e.getMessage());
				writer.writeSilence(remaining);
				return;
			}
			if (clipPcm.length == 0) {
				writer.writeSilence(remaining);
				return;
			}
			long clipFrames = clipPcm.length / BYTES_PER_FRAME;
			long toWrite = Math.min(remaining, clipFrames);
			writer.writePcm(clipPcm, 0, (int) (toWrite * BYTES_PER_FRAME));
			remaining -= toWrite;
		}
	}

	private String nextAlarmClipName() {
		if (alarmMode.equals("fixed")) {
			return "red_alert_2.mp3";
		}
		String name = "red_alert_" + normalAlarmIndex + ".mp3";
		normalAlarmIndex = (normalAlarmIndex + 1) % 4;
		return name;
	}

	private void writeEventClips(ChunkedMp3Writer writer, Event event) throws IOException {
		String mp3List = event.getMP3s();
		if (mp3List == null || mp3List.trim().isEmpty()) {
			logger.warning("Empty file list for event: " + event);
			return;
		}

		String[] entries = mp3List.split(",");
		for (String rawEntry : entries) {
			String entry = rawEntry.trim();
			if (entry.isEmpty()) continue;

			int colonIdx = entry.indexOf(':');
			if (colonIdx != -1) {
				String file = entry.substring(0, colonIdx).trim();
				int seconds = Integer.parseInt(entry.substring(colonIdx + 1).trim());
				if (seconds > 0) {
					byte[] clipPcm = getDecodedClip(file);
					writer.writeClipLooped(clipPcm, (long) seconds * SAMPLE_RATE);
				}
			} else {
				byte[] clipPcm = getDecodedClip(entry);
				writer.writePcm(clipPcm, 0, clipPcm.length);
			}
		}
	}

	private byte[] getDecodedClip(String file) throws IOException {
		byte[] cached = decodedClipCache.get(file);
		if (cached != null) return cached;

		InputStream is = cache.getMP3InputStream(file);
		try {
			byte[] decoded = decodeToPcm(is, file);
			decodedClipCache.put(file, decoded);
			return decoded;
		} finally {
			is.close();
		}
	}

	/**
	 * Decodes an MP3 stream into 44.1 kHz, 16-bit signed little-endian stereo PCM bytes.
	 * @param mp3Stream input MP3 stream
	 * @param label filename or label for error messages
	 * @return decoded PCM bytes
	 * @throws IOException if decoding fails
	 */
	public static byte[] decodeToPcm(InputStream mp3Stream, String label) throws IOException {
		Bitstream bitstream = new Bitstream(mp3Stream);
		Decoder decoder = new Decoder();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			Header header;
			while ((header = bitstream.readFrame()) != null) {
				SampleBuffer buffer = (SampleBuffer) decoder.decodeFrame(header, bitstream);
				if (buffer != null) {
					appendNormalizedFrame(out, buffer);
				}
				bitstream.closeFrame();
			}
		} catch (BitstreamException e) {
			throw new IOException("Error reading MP3 clip " + label + ": " + e.getMessage(), e);
		} catch (DecoderException e) {
			throw new IOException("Error decoding MP3 clip " + label + ": " + e.getMessage(), e);
		} finally {
			try {
				bitstream.close();
			} catch (BitstreamException ignored) {}
		}
		return out.toByteArray();
	}

	private static void appendNormalizedFrame(ByteArrayOutputStream out, SampleBuffer buffer) {
		short[] samples = buffer.getBuffer();
		int length = buffer.getBufferLength();
		int srcChannels = Math.max(1, buffer.getChannelCount());
		int srcRate = buffer.getSampleFrequency();
		int srcFrames = length / srcChannels;
		if (srcFrames <= 0) return;

		if (srcRate == SAMPLE_RATE) {
			byte[] bytes = new byte[srcFrames * BYTES_PER_FRAME];
			int bi = 0;
			for (int i = 0; i < srcFrames; i++) {
				short left = samples[i * srcChannels];
				short right = srcChannels >= 2 ? samples[i * srcChannels + 1] : left;
				bytes[bi++] = (byte) (left & 0xFF);
				bytes[bi++] = (byte) ((left >> 8) & 0xFF);
				bytes[bi++] = (byte) (right & 0xFF);
				bytes[bi++] = (byte) ((right >> 8) & 0xFF);
			}
			out.write(bytes, 0, bytes.length);
			return;
		}

		// Resample to SAMPLE_RATE using linear interpolation.
		int dstFrames = (int) Math.max(1, Math.round(srcFrames * ((double) SAMPLE_RATE / srcRate)));
		double ratio = (double) srcFrames / dstFrames;
		byte[] bytes = new byte[dstFrames * BYTES_PER_FRAME];
		int bi = 0;
		for (int i = 0; i < dstFrames; i++) {
			double srcPos = i * ratio;
			int idx0 = (int) srcPos;
			if (idx0 >= srcFrames) idx0 = srcFrames - 1;
			int idx1 = Math.min(idx0 + 1, srcFrames - 1);
			double frac = srcPos - idx0;

			short l0 = samples[idx0 * srcChannels];
			short l1 = samples[idx1 * srcChannels];
			short r0 = srcChannels >= 2 ? samples[idx0 * srcChannels + 1] : l0;
			short r1 = srcChannels >= 2 ? samples[idx1 * srcChannels + 1] : l1;

			short left = (short) Math.round(l0 + (l1 - l0) * frac);
			short right = (short) Math.round(r0 + (r1 - r0) * frac);

			bytes[bi++] = (byte) (left & 0xFF);
			bytes[bi++] = (byte) ((left >> 8) & 0xFF);
			bytes[bi++] = (byte) (right & 0xFF);
			bytes[bi++] = (byte) ((right >> 8) & 0xFF);
		}
		out.write(bytes, 0, bytes.length);
	}

	/**
	 * Streams normalized PCM bytes into jump3r's LameEncoder in fixed chunks.
	 */
	private static class ChunkedMp3Writer implements Closeable {
		private final LameEncoder encoder;
		private final OutputStream out;
		private final byte[] pcmBuf;
		private final byte[] mp3Buf;
		private final byte[] silenceChunk;
		private int pcmBufPos;
		private long framesWritten;
		private boolean closed;

		ChunkedMp3Writer(OutputStream out, int bitRateKbps) {
			this.out = out;
			this.encoder = new LameEncoder(
					PCM_FORMAT,
					bitRateKbps,
					LameEncoder.CHANNEL_MODE_JOINT_STEREO,
					LameEncoder.QUALITY_MIDDLE,
					false);
			int rawPcmSize = Math.max(BYTES_PER_FRAME * 1152, encoder.getPCMBufferSize());
			int alignedPcmSize = (rawPcmSize / BYTES_PER_FRAME) * BYTES_PER_FRAME;
			this.pcmBuf = new byte[alignedPcmSize];
			this.mp3Buf = new byte[Math.max(encoder.getMP3BufferSize(), alignedPcmSize)];
			this.silenceChunk = new byte[alignedPcmSize];
		}

		long getFramesWritten() {
			return framesWritten;
		}

		void writePcm(byte[] src, int offset, int length) throws IOException {
			int remaining = length;
			int pos = offset;
			while (remaining > 0) {
				int space = pcmBuf.length - pcmBufPos;
				int toCopy = Math.min(remaining, space);
				System.arraycopy(src, pos, pcmBuf, pcmBufPos, toCopy);
				pcmBufPos += toCopy;
				pos += toCopy;
				remaining -= toCopy;
				framesWritten += toCopy / BYTES_PER_FRAME;
				if (pcmBufPos == pcmBuf.length) {
					flushPcm();
				}
			}
		}

		void writeSilence(long frames) throws IOException {
			long remainingBytes = frames * BYTES_PER_FRAME;
			while (remainingBytes > 0) {
				int chunk = (int) Math.min(remainingBytes, silenceChunk.length);
				writePcm(silenceChunk, 0, chunk);
				remainingBytes -= chunk;
			}
		}

		void writeClipLooped(byte[] clipPcm, long targetFrames) throws IOException {
			if (clipPcm.length == 0) {
				writeSilence(targetFrames);
				return;
			}
			long remainingBytes = targetFrames * BYTES_PER_FRAME;
			while (remainingBytes > 0) {
				int chunk = (int) Math.min(remainingBytes, clipPcm.length);
				writePcm(clipPcm, 0, chunk);
				remainingBytes -= chunk;
			}
		}

		private void flushPcm() throws IOException {
			if (pcmBufPos == 0) return;
			int encoded = encoder.encodeBuffer(pcmBuf, 0, pcmBufPos, mp3Buf);
			if (encoded > 0) {
				out.write(mp3Buf, 0, encoded);
			}
			pcmBufPos = 0;
		}

		public void close() throws IOException {
			if (closed) return;
			closed = true;
			try {
				flushPcm();
				int encoded = encoder.encodeFinish(mp3Buf);
				if (encoded > 0) {
					out.write(mp3Buf, 0, encoded);
				}
			} finally {
				encoder.close();
				out.close();
			}
		}
	}
}
