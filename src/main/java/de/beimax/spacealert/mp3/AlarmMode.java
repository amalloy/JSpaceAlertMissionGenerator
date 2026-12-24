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

import java.io.IOException;
import java.util.logging.Logger;

/**
 * Background alarm modes played in the gaps between mission events.
 */
public enum AlarmMode {
	/** Cycles through red_alert_0.mp3 .. red_alert_3.mp3 (increasing intensity). */
	NORMAL {
		@Override
		BackgroundTrack createTrack(ClipProvider clips) {
			return new NormalBackgroundTrack(clips);
		}
	},
	/** Always plays red_alert_2.mp3 so the background alarm stays at one level. */
	FIXED {
		@Override
		BackgroundTrack createTrack(ClipProvider clips) {
			return new FixedBackgroundTrack(clips);
		}
	},
	/** Leaves silence between mission events. */
	NONE {
		@Override
		BackgroundTrack createTrack(ClipProvider clips) {
			return new SilentBackgroundTrack();
		}
	};

	private static final Logger logger = Logger.getLogger("AlarmMode");
	private static final int NORMAL_ALARM_CLIP_COUNT = 4;
	private static final String FIXED_ALARM_CLIP = "red_alert_2.mp3";

	/**
	 * Parses a CLI alarm option value (case-insensitive).
	 * @param value raw option string ("normal", "fixed", or "none")
	 * @return matching AlarmMode
	 * @throws IllegalArgumentException if value is null or unrecognized
	 */
	public static AlarmMode parse(String value) {
		if (value == null) {
			throw new IllegalArgumentException("Alarm mode must not be null (expected normal, fixed, or none).");
		}
		switch (value.trim().toLowerCase()) {
		case "normal": return NORMAL;
		case "fixed": return FIXED;
		case "none": return NONE;
		default:
			throw new IllegalArgumentException(
					"Unknown alarm mode \"" + value + "\" (expected normal, fixed, or none).");
		}
	}

	/**
	 * Creates a stateful track that fills gaps between events for one mission export.
	 */
	abstract BackgroundTrack createTrack(ClipProvider clips);

	/** Supplies decoded stereo PCM bytes for a named clip file. */
	interface ClipProvider {
		byte[] getDecodedClip(String file) throws IOException;
	}

	/** Receives raw stereo PCM bytes or silence while filling a gap. */
	interface AudioSink {
		void writePcm(byte[] pcm, int offset, int length) throws IOException;
		void writeSilence(long frames) throws IOException;
		long bytesToFrames(int byteCount);
		int framesToBytes(long frameCount);
	}

	/** Stateful generator for background audio between mission events. */
	interface BackgroundTrack {
		/**
		 * Writes exactly {@code gapFrames} frames of background audio to {@code sink}.
		 */
		void writeBackground(AudioSink sink, long gapFrames) throws IOException;
	}

	private static void writeRepeatingClips(AudioSink sink, long gapFrames, ClipProvider clips, ClipNameSupplier nextClip)
			throws IOException {
		long remainingFrames = gapFrames;
		while (remainingFrames > 0) {
			String clipName = nextClip.next();
			byte[] clipPcm;
			try {
				clipPcm = clips.getDecodedClip(clipName);
			} catch (IOException e) {
				// Match real-time playback: if an alarm clip is missing, fall back to silence
				// rather than aborting the entire mission export.
				logger.warning("Background sound unavailable (" + clipName + "): " + e.getMessage());
				sink.writeSilence(remainingFrames);
				return;
			}
			long clipFrames = sink.bytesToFrames(clipPcm.length);
			if (clipFrames == 0) {
				sink.writeSilence(remainingFrames);
				return;
			}
			long framesToWrite = Math.min(remainingFrames, clipFrames);
			sink.writePcm(clipPcm, 0, sink.framesToBytes(framesToWrite));
			remainingFrames -= framesToWrite;
		}
	}

	private interface ClipNameSupplier {
		String next();
	}

	private static final class NormalBackgroundTrack implements BackgroundTrack {
		private final ClipProvider clips;
		private int nextAlertIndex = 0;

		NormalBackgroundTrack(ClipProvider clips) {
			this.clips = clips;
		}

		@Override
		public void writeBackground(AudioSink sink, long gapFrames) throws IOException {
			writeRepeatingClips(sink, gapFrames, clips, new ClipNameSupplier() {
				@Override
				public String next() {
					String name = "red_alert_" + nextAlertIndex + ".mp3";
					nextAlertIndex = (nextAlertIndex + 1) % NORMAL_ALARM_CLIP_COUNT;
					return name;
				}
			});
		}
	}

	private static final class FixedBackgroundTrack implements BackgroundTrack {
		private final ClipProvider clips;

		FixedBackgroundTrack(ClipProvider clips) {
			this.clips = clips;
		}

		@Override
		public void writeBackground(AudioSink sink, long gapFrames) throws IOException {
			writeRepeatingClips(sink, gapFrames, clips, new ClipNameSupplier() {
				@Override
				public String next() {
					return FIXED_ALARM_CLIP;
				}
			});
		}
	}

	private static final class SilentBackgroundTrack implements BackgroundTrack {
		@Override
		public void writeBackground(AudioSink sink, long gapFrames) throws IOException {
			sink.writeSilence(gapFrames);
		}
	}
}
