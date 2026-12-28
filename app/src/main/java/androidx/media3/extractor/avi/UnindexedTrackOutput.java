package androidx.media3.extractor.avi;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.TrackOutput;
import java.io.IOException;

/**
 * Times of the samples of a track that has no index: {@link ChunkReader} counts them from the beginning of the file, which is
 * wrong after a seek, and takes a chunk of constant bitrate audio for one sample. Used only when {@link #isUsed} is set.
 */
@UnstableApi
final class UnindexedTrackOutput implements TrackOutput {

  final boolean isVideo;
  final double sampleDurationUs;
  @Nullable final String mimeType;

  boolean isUsed;
  boolean isKeyFrame;

  private final TrackOutput output;
  /** Of a sample; 0 if every chunk is one sample. */
  private final int sampleSize;

  private long startUs;
  private long samples;

  UnindexedTrackOutput(
      TrackOutput output, AviStreamHeaderChunk header, boolean isVideo, @Nullable String mimeType) {
    this.mimeType = mimeType;
    this.output = output;
    this.isVideo = isVideo;
    sampleSize = isVideo ? 0 : header.sampleSize;
    sampleDurationUs = header.rate > 0 ? header.scale * 1_000_000d / header.rate : 0;
  }

  void restart(long timeUs) {
    startUs = timeUs;
    samples = 0;
  }

  /** An empty chunk stands for a repeated frame. */
  void onEmptyChunk() {
    samples++;
  }

  @Override
  public void format(Format format) {
    output.format(format);
  }

  @Override
  public void durationUs(long durationUs) {
    output.durationUs(durationUs);
  }

  @Override
  public int sampleData(
      DataReader input, int length, boolean allowEndOfInput, @SampleDataPart int sampleDataPart)
      throws IOException {
    return output.sampleData(input, length, allowEndOfInput, sampleDataPart);
  }

  @Override
  public void sampleData(ParsableByteArray data, int length, @SampleDataPart int sampleDataPart) {
    output.sampleData(data, length, sampleDataPart);
  }

  @Override
  public void sampleMetadata(
      long timeUs, @C.BufferFlags int flags, int size, int offset, @Nullable CryptoData cryptoData) {
    if (isUsed) {
      timeUs = startUs + (long) (samples * sampleDurationUs);
      flags = isKeyFrame ? C.BUFFER_FLAG_KEY_FRAME : 0;
    }
    samples += sampleSize > 0 ? size / sampleSize : 1;
    output.sampleMetadata(timeUs, flags, size, offset, cryptoData);
  }
}
