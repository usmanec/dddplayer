/*
 * Copyright 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.extractor.avi;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.Math.max;
import static java.lang.annotation.ElementType.TYPE_USE;

import androidx.annotation.IntDef;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.NoOpExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import java.io.EOFException;
import java.io.IOException;
import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/**
 * Copy of Media3 1.9.0 {@code AviExtractor}
 * (https://github.com/androidx/media/blob/1.9.0/libraries/extractor/src/main/java/androidx/media3/extractor/avi/AviExtractor.java)
 * that opens files on which the original fails with an {@link IllegalArgumentException}:
 *
 * <ul>
 *   <li>sizes and offsets are unsigned, so {@code movi} may be up to 4 GB;
 *   <li>chunks of an odd size in the headers may be followed by a padding byte;
 *   <li>a track may have no entries in the index: its times are counted from the frame of the seek;
 *   <li>the file may be broken off, or its recording not finished: without an index it is seeked by
 *       the share of bytes, to the nearest key frame.
 * </ul>
 *
 * It lives in the package of the original to reuse its package-private chunk classes. Subtitle
 * transcoding is dropped: the original outputs only video and audio tracks.
 */
@UnstableApi
public final class LenientAviExtractor implements Extractor {

  private static final String TAG = "LenientAviExtractor";

  /** Parser states. */
  @Documented
  @Retention(RetentionPolicy.SOURCE)
  @Target(TYPE_USE)
  @IntDef({
    STATE_SKIPPING_TO_HDRL,
    STATE_READING_HDRL_HEADER,
    STATE_READING_HDRL_BODY,
    STATE_FINDING_MOVI_HEADER,
    STATE_FINDING_IDX1_HEADER,
    STATE_READING_IDX1_BODY,
    STATE_READING_SAMPLES,
    STATE_ESTIMATING,
    STATE_ALIGNING,
  })
  private @interface State {}

  private static final int STATE_SKIPPING_TO_HDRL = 0;
  private static final int STATE_READING_HDRL_HEADER = 1;
  private static final int STATE_READING_HDRL_BODY = 2;
  private static final int STATE_FINDING_MOVI_HEADER = 3;
  private static final int STATE_FINDING_IDX1_HEADER = 4;
  private static final int STATE_READING_IDX1_BODY = 5;
  private static final int STATE_READING_SAMPLES = 6;
  /** Without an index: looks at the first frames to tell how long the file is. */
  private static final int STATE_ESTIMATING = 7;
  /** After a jump: goes on to the next key frame. */
  private static final int STATE_ALIGNING = 8;

  /** Enough to tell a key frame, and to look over a usual frame at the next chunk. */
  private static final int PEEK_SIZE = 512;
  private static final int ALIGN_BLOCK = 256 * 1024;
  private static final int MAX_CHUNK_SIZE = 16 * 1024 * 1024;
  /** The bitrate is not the same everywhere: the file is looked at in several places. */
  private static final int ESTIMATE_PLACES = 4;
  private static final int ESTIMATE_BYTES = 1024 * 1024;
  /** A broken off file ends in the middle of a frame. */
  private static final long MAX_LAST_CHUNK = 32L * 1024 * 1024;

  private static final int AVIIF_KEYFRAME = 16;

  /**
   * Maximum size to skip using {@link ExtractorInput#skip}. Boxes larger than this size are skipped
   * using {@link #RESULT_SEEK}.
   */
  private static final long RELOAD_MINIMUM_SEEK_DISTANCE = 256 * 1024;

  private final ParsableByteArray scratch;
  private final ChunkHeaderHolder chunkHeaderHolder;

  private @State int state;
  private ExtractorOutput extractorOutput;
  private @Nullable AviMainHeaderChunk aviHeader;
  private long durationUs;
  private ChunkReader[] chunkReaders;

  private long pendingReposition;
  @Nullable private ChunkReader currentChunkReader;
  private int hdrlSize;
  private long moviStart;
  private long moviEnd;
  private int idx1BodySize;
  private boolean seekMapHasBeenOutput;

  private final boolean canJump;
  private final ArrayList<UnindexedTrackOutput> trackOutputs = new ArrayList<>();
  private final byte[] peeked = new byte[ALIGN_BLOCK];
  /** Of the media in the samples, as the headers promise; 0 if the recording was not finished. */
  private long promisedMoviSize;
  /** The file is seeked by the share of bytes. */
  private boolean isApproximate;
  private long alignedTimeUs;
  private boolean isAligned;
  private long estimatedFrames;
  private long estimatedBytes;
  private int estimatedPlace;
  private long estimatedFrom;

  public LenientAviExtractor() {
    this(/* canJump= */ true);
  }

  /**
   * @param canJump false for a server that sends files only from the beginning: every jump would read
   *     it whole
   */
  public LenientAviExtractor(boolean canJump) {
    this.canJump = canJump;
    scratch = new ParsableByteArray(/* limit= */ 12);
    chunkHeaderHolder = new ChunkHeaderHolder();
    extractorOutput = new NoOpExtractorOutput();
    chunkReaders = new ChunkReader[0];
    moviStart = C.INDEX_UNSET;
    moviEnd = C.INDEX_UNSET;
    hdrlSize = C.LENGTH_UNSET;
    durationUs = C.TIME_UNSET;
  }

  // Extractor implementation.

  @Override
  public void init(ExtractorOutput output) {
    this.state = STATE_SKIPPING_TO_HDRL;
    this.extractorOutput = output;
    pendingReposition = C.INDEX_UNSET;
  }

  @Override
  public boolean sniff(ExtractorInput input) throws IOException {
    input.peekFully(scratch.getData(), /* offset= */ 0, /* length= */ 12);
    scratch.setPosition(0);
    if (scratch.readLittleEndianInt() != AviExtractor.FOURCC_RIFF) {
      return false;
    }
    scratch.skipBytes(4); // Skip the RIFF chunk length.
    return scratch.readLittleEndianInt() == AviExtractor.FOURCC_AVI_;
  }

  @Override
  public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
    if (resolvePendingReposition(input, seekPosition)) {
      return RESULT_SEEK;
    }
    switch (state) {
      case STATE_SKIPPING_TO_HDRL:
        // Check for RIFF and AVI fourcc's just in case the caller did not sniff, in order to
        // provide a meaningful error if the input is not an AVI file.
        if (sniff(input)) {
          input.skipFully(/* length= */ 12);
        } else {
          throw ParserException.createForMalformedContainer(
              /* message= */ "AVI Header List not found", /* cause= */ null);
        }
        state = STATE_READING_HDRL_HEADER;
        return RESULT_CONTINUE;
      case STATE_READING_HDRL_HEADER:
        input.readFully(scratch.getData(), /* offset= */ 0, /* length= */ 12);
        scratch.setPosition(0);
        chunkHeaderHolder.populateWithListHeaderFrom(scratch);
        if (chunkHeaderHolder.listType != AviExtractor.FOURCC_hdrl) {
          throw ParserException.createForMalformedContainer(
              /* message= */ "hdrl expected, found: " + chunkHeaderHolder.listType,
              /* cause= */ null);
        }
        hdrlSize = (int) chunkHeaderHolder.size;
        state = STATE_READING_HDRL_BODY;
        return RESULT_CONTINUE;
      case STATE_READING_HDRL_BODY:
        // hdrlSize includes the LIST type (hdrl), so we subtract 4 to the size.
        int bytesToRead = hdrlSize - 4;
        ParsableByteArray hdrlBody = new ParsableByteArray(bytesToRead);
        input.readFully(hdrlBody.getData(), /* offset= */ 0, bytesToRead);
        fixChunkSizes(hdrlBody.getData(), /* start= */ 0, bytesToRead);
        parseHdrlBody(hdrlBody);
        state = STATE_FINDING_MOVI_HEADER;
        return RESULT_CONTINUE;
      case STATE_FINDING_MOVI_HEADER:
        if (moviStart != C.INDEX_UNSET && input.getPosition() != moviStart) {
          pendingReposition = moviStart;
          return RESULT_CONTINUE;
        }
        skipPaddingByte(input);
        input.peekFully(scratch.getData(), /* offset= */ 0, /* length= */ 12);
        input.resetPeekPosition();
        scratch.setPosition(0);
        chunkHeaderHolder.populateFrom(scratch);
        int listType = scratch.readLittleEndianInt();
        if (chunkHeaderHolder.chunkType == AviExtractor.FOURCC_RIFF) {
          // We are at the start of the file. The movi chunk is in the RIFF chunk, so we skip the
          // header, so as to read the RIFF chunk's body.
          input.skipFully(12);
          return RESULT_CONTINUE;
        }
        if (chunkHeaderHolder.chunkType != AviExtractor.FOURCC_LIST
            || listType != AviExtractor.FOURCC_movi) {
          // The chunk header (8 bytes) plus the whole body.
          pendingReposition = input.getPosition() + chunkHeaderHolder.size + 8;
          return RESULT_CONTINUE;
        }
        moviStart = input.getPosition();
        // Size includes the list type, but not the LIST or size fields, so we add 8.
        moviEnd = moviStart + chunkHeaderHolder.size + 8;
        promisedMoviSize = max(0, chunkHeaderHolder.size - 4);
        long length = input.getLength();
        boolean isBrokenOff =
            length != C.LENGTH_UNSET && (promisedMoviSize == 0 || moviEnd >= length);
        if (isBrokenOff) {
          moviEnd = length;
        }
        if (!seekMapHasBeenOutput) {
          if (canSeekByBytes(input) && (isBrokenOff || !checkNotNull(aviHeader).hasIndex())) {
            startEstimating();
            return RESULT_CONTINUE;
          }
          if (checkNotNull(aviHeader).hasIndex() && !isBrokenOff) {
            state = STATE_FINDING_IDX1_HEADER;
            pendingReposition = moviEnd;
            return RESULT_CONTINUE;
          } else {
            extractorOutput.seekMap(new SeekMap.Unseekable(durationUs));
            seekMapHasBeenOutput = true;
          }
        }
        // No need to parse the idx1, so we start reading the samples from the movi chunk straight
        // away. We skip 12 bytes to move to the start of the movi's body.
        pendingReposition = input.getPosition() + 12;
        state = STATE_READING_SAMPLES;
        return RESULT_CONTINUE;
      case STATE_FINDING_IDX1_HEADER:
        skipPaddingByte(input);
        if (input.getLength() != C.LENGTH_UNSET && input.getPosition() + 8 > input.getLength()) {
          // There is no index, whatever the header says.
          if (canSeekByBytes(input)) {
            startEstimating();
          } else {
            extractorOutput.seekMap(new SeekMap.Unseekable(durationUs));
            seekMapHasBeenOutput = true;
            state = STATE_READING_SAMPLES;
            pendingReposition = moviStart + 12;
          }
          return RESULT_CONTINUE;
        }
        input.readFully(scratch.getData(), /* offset= */ 0, /* length= */ 8);
        scratch.setPosition(0);
        int idx1Fourcc = scratch.readLittleEndianInt();
        long boxSize = scratch.readLittleEndianUnsignedInt();
        if (idx1Fourcc == AviExtractor.FOURCC_idx1) {
          state = STATE_READING_IDX1_BODY;
          // It may be cut off: the rest of it is of use.
          idx1BodySize =
              (int)
                  (input.getLength() == C.LENGTH_UNSET
                      ? boxSize
                      : Math.min(boxSize, input.getLength() - input.getPosition()));
        } else {
          // This one is not idx1, skip to the next box.
          pendingReposition = input.getPosition() + boxSize;
        }
        return RESULT_CONTINUE;
      case STATE_READING_IDX1_BODY:
        ParsableByteArray idx1Body = new ParsableByteArray(idx1BodySize);
        input.readFully(idx1Body.getData(), /* offset= */ 0, /* length= */ idx1BodySize);
        if (!parseIdx1Body(idx1Body)) {
          if (canSeekByBytes(input)) {
            startEstimating();
            return RESULT_CONTINUE;
          }
          extractorOutput.seekMap(new SeekMap.Unseekable(durationUs));
          seekMapHasBeenOutput = true;
        }
        state = STATE_READING_SAMPLES;
        pendingReposition = moviStart;
        return RESULT_CONTINUE;
      case STATE_READING_SAMPLES:
        try {
          return readMoviChunks(input);
        } catch (EOFException e) {
          if (input.getLength() == C.LENGTH_UNSET
              || input.getLength() - input.getPosition() > MAX_LAST_CHUNK) {
            throw e;
          }
          return RESULT_END_OF_INPUT;
        }
      case STATE_ESTIMATING:
        return estimate(input);
      case STATE_ALIGNING:
        return align(input);
      default:
        throw new AssertionError(); // Should never happen.
    }
  }

  @Override
  public void seek(long position, long timeUs) {
    pendingReposition = C.INDEX_UNSET;
    currentChunkReader = null;
    for (ChunkReader chunkReader : chunkReaders) {
      chunkReader.seekToPosition(position);
    }
    if (position == 0) {
      for (UnindexedTrackOutput output : trackOutputs) {
        output.restart(/* timeUs= */ 0);
      }
      if (chunkReaders.length == 0) {
        // Still unprepared.
        state = STATE_SKIPPING_TO_HDRL;
      } else {
        state = STATE_FINDING_MOVI_HEADER;
      }
      return;
    }
    if (isApproximate) {
      state = STATE_ALIGNING;
      alignedTimeUs = timeUs;
      isAligned = false;
      return;
    }
    state = STATE_READING_SAMPLES;
    // Tracks without an index go on from the frame that has been found with it.
    long indexedTimeUs = 0;
    for (int i = 0; i < chunkReaders.length; i++) {
      if (!trackOutputs.get(i).isUsed) {
        indexedTimeUs = chunkReaders[i].getCurrentChunkTimestampUs();
        if (chunkReaders[i].isVideo()) {
          break;
        }
      }
    }
    for (UnindexedTrackOutput output : trackOutputs) {
      output.restart(indexedTimeUs);
    }
  }

  @Override
  public void release() {
    // Nothing to release.
  }

  // Internal methods.

  private boolean canSeekByBytes(ExtractorInput input) {
    return canJump && input.getLength() != C.LENGTH_UNSET && chunkReaders.length > 0;
  }

  private void startEstimating() {
    isApproximate = true;
    for (UnindexedTrackOutput output : trackOutputs) {
      output.isUsed = true;
    }
    state = STATE_ESTIMATING;
    estimatedFrom = moviStart + 12;
    pendingReposition = estimatedFrom;
  }

  /** Counts frames in several places: the rest is taken to be like them if the headers do not tell the duration. */
  private int estimate(ExtractorInput input) throws IOException {
    long moviBody = moviStart + 12;
    long bodySize = moviEnd - moviBody;
    @Nullable UnindexedTrackOutput main = getMainOutput();
    if (promisedMoviSize > 0 && durationUs > 0 && durationUs != C.TIME_UNSET) {
      if (bodySize < promisedMoviSize) {
        durationUs = (long) (durationUs * (double) bodySize / promisedMoviSize);
      } else if (checkNotNull(aviHeader).totalFrames > 0) {
        // The streams may go on in the next RIFF, which is not read.
        long partUs = aviHeader.totalFrames * (long) aviHeader.frameDurationUs;
        durationUs = partUs > 0 ? Math.min(durationUs, partUs) : durationUs;
      }
    } else if (main != null && estimatedPlace < ESTIMATE_PLACES) {
      if (!countFrames(input, main)) {
        // To the next place.
        estimatedPlace++;
        estimatedFrom =
            max(input.getPosition(), moviBody + bodySize * estimatedPlace / ESTIMATE_PLACES);
        if (estimatedPlace < ESTIMATE_PLACES) {
          pendingReposition = estimatedFrom + (estimatedFrom & 1);
        }
      }
      return RESULT_CONTINUE;
    } else if (main != null && estimatedFrames > 0) {
      durationUs = (long) (estimatedFrames * main.sampleDurationUs * bodySize / estimatedBytes);
    }
    extractorOutput.seekMap(
        durationUs > 0 && durationUs != C.TIME_UNSET
            ? new ByteShareSeekMap(durationUs, moviBody, moviEnd)
            : new SeekMap.Unseekable(C.TIME_UNSET));
    seekMapHasBeenOutput = true;
    state = STATE_READING_SAMPLES;
    pendingReposition = moviBody;
    return RESULT_CONTINUE;
  }

  /**
   * Counts the frames of a block.
   *
   * @return whether to go on in this place
   */
  private boolean countFrames(ExtractorInput input, UnindexedTrackOutput main) throws IOException {
    int count = peekBlock(input);
    int at = 0;
    while (at + 8 <= count && !isChunk(at, count)) {
      at += 2;
    }
    int from = at;
    while (at + 8 <= count) {
      long size = readInt(at + 4) & 0xFFFFFFFFL;
      long next = at + 8 + (readInt(at) == AviExtractor.FOURCC_LIST ? 4 : size + (size & 1));
      if (size > MAX_CHUNK_SIZE || next > count) {
        break;
      }
      @Nullable ChunkReader chunkReader = getChunkReader(readInt(at));
      if (chunkReader != null && trackOutputs.get(indexOf(chunkReader)) == main) {
        estimatedFrames++;
      }
      at = (int) next;
    }
    estimatedBytes += at - from;
    if (count < ALIGN_BLOCK || input.getPosition() + at - estimatedFrom >= ESTIMATE_BYTES) {
      return false;
    }
    // At least a step, even if a chunk is bigger than the block.
    input.skipFully(max(at, 2));
    return true;
  }

  /** As many bytes as there are for {@link #peeked}, without moving on. */
  private int peekBlock(ExtractorInput input) throws IOException {
    int count = 0;
    input.resetPeekPosition();
    while (count < ALIGN_BLOCK) {
      int read = input.peek(peeked, count, ALIGN_BLOCK - count);
      if (read == C.RESULT_END_OF_INPUT) {
        break;
      }
      count += read;
    }
    input.resetPeekPosition();
    return count;
  }

  /** Finds the chunks again after a jump into the middle of one, and goes on to a key frame. */
  private int align(ExtractorInput input) throws IOException {
    alignInputToEvenPosition(input);
    int count = peekBlock(input);
    int at = 0;
    if (!isAligned) {
      while (at + 8 <= count && !isChunk(at, count)) {
        at += 2;
      }
    }
    // From chunk to chunk
    while (at + 8 <= count) {
      @Nullable ChunkReader chunkReader = getChunkReader(readInt(at));
      long size = readInt(at + 4) & 0xFFFFFFFFL;
      if (size > MAX_CHUNK_SIZE) {
        // That was not a chunk after all.
        isAligned = false;
        input.skipFully(at + 2);
        return RESULT_CONTINUE;
      }
      if (chunkReader != null && size > 0) {
        UnindexedTrackOutput output = trackOutputs.get(indexOf(chunkReader));
        if (output.isVideo || !hasVideo()) {
          if (at > 0 && at + 8 + PEEK_SIZE > count && count == ALIGN_BLOCK) {
            // Its beginning is in the next block.
            break;
          }
          if (isKeyFrame(output, peeked, at + 8, (int) Math.min(size, count - at - 8))) {
            input.skipFully(at);
            for (UnindexedTrackOutput trackOutput : trackOutputs) {
              trackOutput.restart(alignedTimeUs);
            }
            state = STATE_READING_SAMPLES;
            return RESULT_CONTINUE;
          }
        }
      }
      isAligned = true;
      long next = at + 8 + (readInt(at) == AviExtractor.FOURCC_LIST ? 4 : size + (size & 1));
      if (next > count) {
        input.skipFully((int) Math.min(next, input.getLength() - input.getPosition()));
        return RESULT_CONTINUE;
      }
      at = (int) next;
    }
    if (count < ALIGN_BLOCK) {
      return RESULT_END_OF_INPUT;
    }
    input.skipFully(at);
    return RESULT_CONTINUE;
  }

  /** Two chunks in a row are no coincidence; the second one of a big first may be too far to look at. */
  private boolean isChunk(int at, int count) {
    if (getChunkReader(readInt(at)) == null) {
      return false;
    }
    long size = readInt(at + 4) & 0xFFFFFFFFL;
    long next = at + 8 + size + (size & 1);
    if (size > MAX_CHUNK_SIZE) {
      return false;
    }
    if (next + 4 > count) {
      return size > ALIGN_BLOCK / 4;
    }
    int nextType = readInt((int) next);
    return getChunkReader(nextType) != null
        || nextType == AviExtractor.FOURCC_LIST
        || nextType == AviExtractor.FOURCC_JUNK
        || nextType == AviExtractor.FOURCC_idx1;
  }

  private int readInt(int at) {
    return (peeked[at] & 0xFF)
        | (peeked[at + 1] & 0xFF) << 8
        | (peeked[at + 2] & 0xFF) << 16
        | (peeked[at + 3] & 0xFF) << 24;
  }

  private int indexOf(ChunkReader chunkReader) {
    for (int i = 0; i < chunkReaders.length; i++) {
      if (chunkReaders[i] == chunkReader) {
        return i;
      }
    }
    throw new IllegalArgumentException();
  }

  private boolean hasVideo() {
    @Nullable UnindexedTrackOutput main = getMainOutput();
    return main != null && main.isVideo;
  }

  /** The video, or the first track if there is none. */
  @Nullable
  private UnindexedTrackOutput getMainOutput() {
    for (UnindexedTrackOutput output : trackOutputs) {
      if (output.isVideo) {
        return output;
      }
    }
    return trackOutputs.isEmpty() ? null : trackOutputs.get(0);
  }

  /** True also if it cannot be told: without a key frame the player would wait for one forever. */
  private static boolean isKeyFrame(UnindexedTrackOutput output, byte[] data, int start, int size) {
    if (!output.isVideo || output.mimeType == null) {
      return true;
    }
    int end = start + Math.min(size, PEEK_SIZE);
    switch (output.mimeType) {
      case MimeTypes.VIDEO_MP4V:
        for (int i = start; i + 4 < end; i++) {
          if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 && (data[i + 3] & 0xFF) == 0xB6) {
            return (data[i + 4] & 0xC0) == 0;
          }
        }
        return true;
      case MimeTypes.VIDEO_MP42:
      case MimeTypes.VIDEO_MP43:
        return start < end && (data[start] & 0xC0) == 0;
      case MimeTypes.VIDEO_H264:
        for (int i = start; i + 3 < end; i++) {
          if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
            int type = data[i + 3] & 0x1F;
            if (type == 1 || type == 5 || type == 7) {
              return type != 1;
            }
          }
        }
        return true;
      default:
        return true;
    }
  }

  /**
   * Returns whether a {@link #RESULT_SEEK} is required for the pending reposition. A seek may not
   * be necessary when the desired position (as held by {@link #pendingReposition}) is after the
   * {@link ExtractorInput#getPosition() current position}, but not further than {@link
   * #RELOAD_MINIMUM_SEEK_DISTANCE}.
   */
  private boolean resolvePendingReposition(ExtractorInput input, PositionHolder seekPosition)
      throws IOException {
    boolean needSeek = false;
    if (pendingReposition != C.INDEX_UNSET) {
      long currentPosition = input.getPosition();
      if (pendingReposition < currentPosition
          || pendingReposition > currentPosition + RELOAD_MINIMUM_SEEK_DISTANCE) {
        seekPosition.position = pendingReposition;
        needSeek = true;
      } else {
        // The distance to the target position is short enough that it makes sense to just skip the
        // bytes, instead of doing a seek which might re-create an HTTP connection.
        input.skipFully((int) (pendingReposition - currentPosition));
      }
    }
    pendingReposition = C.INDEX_UNSET;
    return needSeek;
  }

  private void parseHdrlBody(ParsableByteArray hrdlBody) throws IOException {
    ListChunk headerList = ListChunk.parseFrom(AviExtractor.FOURCC_hdrl, hrdlBody);
    if (headerList.getType() != AviExtractor.FOURCC_hdrl) {
      throw ParserException.createForMalformedContainer(
          /* message= */ "Unexpected header list type " + headerList.getType(), /* cause= */ null);
    }
    @Nullable AviMainHeaderChunk aviHeader = headerList.getChild(AviMainHeaderChunk.class);
    if (aviHeader == null) {
      throw ParserException.createForMalformedContainer(
          /* message= */ "AviHeader not found", /* cause= */ null);
    }
    this.aviHeader = aviHeader;
    // This is usually wrong, so it will be overwritten by video if present
    durationUs = aviHeader.totalFrames * (long) aviHeader.frameDurationUs;
    ArrayList<ChunkReader> chunkReaderList = new ArrayList<>();
    int streamId = 0;
    for (AviChunk aviChunk : headerList.children) {
      if (aviChunk.getType() == AviExtractor.FOURCC_strl) {
        ListChunk streamList = (ListChunk) aviChunk;
        // Note the streamId needs to increment even if the corresponding `strl` is discarded.
        // See
        // https://docs.microsoft.com/en-us/windows/win32/directshow/avi-riff-file-reference#avi-stream-headers.
        @Nullable ChunkReader chunkReader = processStreamList(streamList, streamId++);
        if (chunkReader != null) {
          chunkReaderList.add(chunkReader);
        }
      }
    }
    chunkReaders = chunkReaderList.toArray(new ChunkReader[0]);
    extractorOutput.endTracks();
  }

  /**
   * Builds and outputs the {@link SeekMap} from the idx1 chunk.
   *
   * @return false if there are no frames of the video in it: it is of no use then
   */
  private boolean parseIdx1Body(ParsableByteArray body) {
    long seekOffset = peekSeekOffset(body);
    Set<ChunkReader> indexedReaders = new HashSet<>();
    while (body.bytesLeft() >= 16) {
      int chunkId = body.readLittleEndianInt();
      int flags = body.readLittleEndianInt();
      long offset = body.readLittleEndianUnsignedInt() + seekOffset;
      body.skipBytes(4); // Ignore size.
      ChunkReader chunkReader = getChunkReader(chunkId);
      if (chunkReader == null) {
        // We ignore unknown chunk IDs.
        continue;
      }
      indexedReaders.add(chunkReader);
      chunkReader.appendIndexChunk(
          offset, /* isKeyFrame= */ (flags & AVIIF_KEYFRAME) == AVIIF_KEYFRAME);
    }
    // Without a committed index the first frame is a key frame, as in files without idx1.
    for (ChunkReader chunkReader : indexedReaders) {
      chunkReader.commitIndex();
    }
    boolean isUsable = false;
    for (int i = 0; i < chunkReaders.length; i++) {
      boolean isIndexed = indexedReaders.contains(chunkReaders[i]);
      trackOutputs.get(i).isUsed = !isIndexed;
      isUsable |= isIndexed && (chunkReaders[i].isVideo() || !hasVideo());
    }
    if (!isUsable) {
      return false;
    }
    seekMapHasBeenOutput = true;
    extractorOutput.seekMap(new AviSeekMap(durationUs));
    return true;
  }

  private long peekSeekOffset(ParsableByteArray idx1Body) {
    // The spec states the offset is based on the start of the movi list type fourcc, but it also
    // says some files base the offset on the start of the file. We use a best effort approach to
    // figure out which is the case. See:
    // https://docs.microsoft.com/en-us/previous-versions/windows/desktop/api/Aviriff/ns-aviriff-avioldindex#dwoffset.
    if (idx1Body.bytesLeft() < 16) {
      // There are no full entries in the index, meaning we don't need to apply an offset.
      return 0;
    }
    int startingPosition = idx1Body.getPosition();
    idx1Body.skipBytes(8); // Skip chunkId (4 bytes) and flags (4 bytes).
    long offset = idx1Body.readLittleEndianUnsignedInt();

    // moviStart points at the start of the LIST, while the seek offset is based at the start of the
    // movi fourCC, so we add 8 to reconcile the difference.
    long seekOffset = offset > moviStart ? 0L : moviStart + 8;
    idx1Body.setPosition(startingPosition);
    return seekOffset;
  }

  @Nullable
  private ChunkReader getChunkReader(int chunkId) {
    for (ChunkReader chunkReader : chunkReaders) {
      if (chunkReader.handlesChunkId(chunkId)) {
        return chunkReader;
      }
    }
    return null;
  }

  private int readMoviChunks(ExtractorInput input) throws IOException {
    if (input.getPosition() >= moviEnd) {
      return C.RESULT_END_OF_INPUT;
    } else if (currentChunkReader != null) {
      if (currentChunkReader.onChunkData(input)) {
        currentChunkReader = null;
      }
    } else {
      alignInputToEvenPosition(input);
      input.peekFully(scratch.getData(), /* offset= */ 0, 12);
      scratch.setPosition(0);
      int chunkType = scratch.readLittleEndianInt();
      if (chunkType == AviExtractor.FOURCC_LIST) {
        scratch.setPosition(8);
        int listType = scratch.readLittleEndianInt();
        input.skipFully(listType == AviExtractor.FOURCC_movi ? 12 : 8);
        input.resetPeekPosition();
        return RESULT_CONTINUE;
      }
      long size = scratch.readLittleEndianUnsignedInt();
      if (chunkType == AviExtractor.FOURCC_JUNK) {
        pendingReposition = Math.min(input.getPosition() + size + 8, moviEnd);
        return RESULT_CONTINUE;
      }
      input.skipFully(8);
      input.resetPeekPosition();
      ChunkReader chunkReader = getChunkReader(chunkType);
      if (chunkReader == null || size > Integer.MAX_VALUE) {
        // No handler for this chunk, or its size is corrupted. We skip it.
        pendingReposition = Math.min(input.getPosition() + size, moviEnd);
        return RESULT_CONTINUE;
      } else {
        UnindexedTrackOutput output = trackOutputs.get(indexOf(chunkReader));
        if (output.isUsed) {
          if (size == 0) {
            output.onEmptyChunk();
          } else {
            int peekSize = (int) Math.min(size, PEEK_SIZE);
            input.peekFully(peeked, /* offset= */ 0, peekSize);
            input.resetPeekPosition();
            output.isKeyFrame = isKeyFrame(output, peeked, /* start= */ 0, peekSize);
          }
        }
        chunkReader.onChunkStart((int) size);
        this.currentChunkReader = chunkReader;
      }
    }
    return RESULT_CONTINUE;
  }

  @Nullable
  private ChunkReader processStreamList(ListChunk streamList, int streamId) {
    AviStreamHeaderChunk aviStreamHeaderChunk = streamList.getChild(AviStreamHeaderChunk.class);
    StreamFormatChunk streamFormatChunk = streamList.getChild(StreamFormatChunk.class);
    if (aviStreamHeaderChunk == null) {
      Log.w(TAG, "Missing Stream Header");
      return null;
    }
    if (streamFormatChunk == null) {
      Log.w(TAG, "Missing Stream Format");
      return null;
    }
    long durationUs = aviStreamHeaderChunk.getDurationUs();
    Format streamFormat = streamFormatChunk.format;
    Format.Builder builder = streamFormat.buildUpon();
    builder.setId(streamId);
    int suggestedBufferSize = aviStreamHeaderChunk.suggestedBufferSize;
    if (suggestedBufferSize != 0) {
      builder.setMaxInputSize(suggestedBufferSize);
    }
    StreamNameChunk streamName = streamList.getChild(StreamNameChunk.class);
    if (streamName != null) {
      builder.setLabel(streamName.name.replace("\0", ""));
    }
    int trackType = MimeTypes.getTrackType(streamFormat.sampleMimeType);
    if (trackType == C.TRACK_TYPE_AUDIO || trackType == C.TRACK_TYPE_VIDEO) {
      TrackOutput trackOutput = extractorOutput.track(streamId, trackType);
      trackOutput.format(builder.build());
      trackOutput.durationUs(durationUs);
      this.durationUs = max(this.durationUs, durationUs);
      UnindexedTrackOutput output =
          new UnindexedTrackOutput(
              trackOutput,
              aviStreamHeaderChunk,
              trackType == C.TRACK_TYPE_VIDEO,
              streamFormat.sampleMimeType);
      trackOutputs.add(output);
      return new ChunkReader(streamId, aviStreamHeaderChunk, output);
    } else {
      // We don't currently support tracks other than video and audio.
      return null;
    }
  }

  /**
   * Skips one byte from the given {@code input} if the current position is odd.
   *
   * <p>This isn't documented anywhere, but AVI files are aligned to even bytes and fill gaps with
   * zeros.
   */
  private static void alignInputToEvenPosition(ExtractorInput input) throws IOException {
    if ((input.getPosition() & 1) == 1) {
      input.skipFully(1);
    }
  }

  /**
   * Skips the padding byte after a chunk of an odd size. Not all muxers write it, so it is skipped
   * only if it is zero.
   */
  private void skipPaddingByte(ExtractorInput input) throws IOException {
    if ((input.getPosition() & 1) == 1) {
      input.peekFully(scratch.getData(), /* offset= */ 0, /* length= */ 1);
      input.resetPeekPosition();
      if (scratch.getData()[0] == 0) {
        input.skipFully(1);
      }
    }
  }

  /**
   * Makes the chunk sizes in the headers safe for {@link ListChunk}, which knows nothing about the
   * padding: includes the padding byte in the chunk, and limits the chunk by the buffer.
   */
  private static void fixChunkSizes(byte[] data, int start, int end) {
    ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    int position = start;
    while (end - position > 8) {
      int bodyStart = position + 8;
      int size = buffer.getInt(position + 4);
      if (size < 0 || size > data.length - bodyStart) {
        size = data.length - bodyStart;
      }
      if (buffer.getInt(position) == AviExtractor.FOURCC_LIST && size >= 4) {
        fixChunkSizes(data, bodyStart + 4, bodyStart + size);
      }
      if ((size & 1) == 1 && bodyStart + size < end && data[bodyStart + size] == 0) {
        size++;
      }
      buffer.putInt(position + 4, size);
      if (buffer.getInt(position) == AviExtractor.FOURCC_strh
          && size >= 36
          && buffer.getInt(bodyStart + 32) == 0) {
        // The number of frames of an unfinished recording: ChunkReader divides by it.
        buffer.putInt(bodyStart + 32, 1);
      }
      position = bodyStart + size;
    }
  }

  // Internal classes.

  private class AviSeekMap implements SeekMap {

    private final long durationUs;

    public AviSeekMap(long durationUs) {
      this.durationUs = durationUs;
    }

    @Override
    public boolean isSeekable() {
      return true;
    }

    @Override
    public long getDurationUs() {
      return durationUs;
    }

    @Override
    public SeekPoints getSeekPoints(long timeUs) {
      @Nullable SeekPoints result = null;
      for (int i = 0; i < chunkReaders.length; i++) {
        if (trackOutputs.get(i).isUsed) {
          // It has no index.
          continue;
        }
        SeekPoints seekPoints = chunkReaders[i].getSeekPoints(timeUs);
        if (result == null || seekPoints.first.position < result.first.position) {
          result = seekPoints;
        }
      }
      return checkNotNull(result);
    }
  }

  /** Takes the time for the share of bytes: the best guess without an index. */
  private static class ByteShareSeekMap implements SeekMap {

    private final long durationUs;
    private final long start;
    private final long end;

    public ByteShareSeekMap(long durationUs, long start, long end) {
      this.durationUs = durationUs;
      this.start = start;
      this.end = end;
    }

    @Override
    public boolean isSeekable() {
      return true;
    }

    @Override
    public long getDurationUs() {
      return durationUs;
    }

    @Override
    public SeekPoints getSeekPoints(long timeUs) {
      double share = Math.max(0, Math.min(1, (double) timeUs / durationUs));
      // Chunks are aligned to even bytes.
      return new SeekPoints(new SeekPoint(timeUs, start + (long) ((end - start) * share) / 2 * 2));
    }
  }

  private static class ChunkHeaderHolder {
    public int chunkType;
    public long size;
    public int listType;

    public void populateWithListHeaderFrom(ParsableByteArray headerBytes) throws ParserException {
      populateFrom(headerBytes);
      if (chunkType != AviExtractor.FOURCC_LIST) {
        throw ParserException.createForMalformedContainer(
            /* message= */ "LIST expected, found: " + chunkType, /* cause= */ null);
      }
      listType = headerBytes.readLittleEndianInt();
    }

    public void populateFrom(ParsableByteArray headerBytes) {
      chunkType = headerBytes.readLittleEndianInt();
      size = headerBytes.readLittleEndianUnsignedInt();
      listType = 0;
    }
  }
}
