package app.autplay.testing;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/** Deterministic short PCM WAV exposed as a real readable content URI for Media3/source tests. */
public final class ReadableAudioProvider extends ContentProvider {
    private File audio;
    private File tone;
    private File pulsedTone;
    private File shortAudio;

    @Override public boolean onCreate() {
        audio = new File(getContext().getCacheDir(), "p08-readable.wav");
        tone = new File(getContext().getCacheDir(), "p08-tone.wav");
        pulsedTone = new File(getContext().getCacheDir(), "p08-pulsed-tone.wav");
        shortAudio = new File(getContext().getCacheDir(), "p08-short.wav");
        try (FileOutputStream output = new FileOutputStream(audio);
             FileOutputStream toneOutput = new FileOutputStream(tone);
             FileOutputStream pulsedOutput = new FileOutputStream(pulsedTone);
             FileOutputStream shortOutput = new FileOutputStream(shortAudio)) {
            output.write(wav(false, 320_000));
            toneOutput.write(wav(true, 320_000));
            pulsedOutput.write(wav(true, 320_000, true));
            shortOutput.write(wav(false, 16_000));
            return true;
        } catch (IOException error) {
            throw new IllegalStateException("TEST_AUDIO_CREATE_FAILED", error);
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(selected(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[] {"p08-readable.wav", selected(uri).length()});
        return cursor;
    }

    @Override public String getType(Uri uri) { return "audio/wav"; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }

    private synchronized File selected(Uri uri) {
        if ("ring-load".equals(uri.getLastPathSegment())) return ringLoadSample(false);
        if ("ring-sweep".equals(uri.getLastPathSegment())) return ringLoadSample(true);
        if ("physical-lock".equals(uri.getLastPathSegment())) {
            // Leave playing time for the five-minute unlock window after the Vault range seek.
            File physical = new File(getContext().getCacheDir(), "physical-lock-360s.wav");
            int samples = 8_000 * 360;
            if (physical.length() != 44L + samples * 2L) {
                try (FileOutputStream stream = new FileOutputStream(physical)) {
                    stream.write(wav(true, samples));
                } catch (IOException error) {
                    throw new IllegalStateException("LOCK_TEST_AUDIO_CREATE_FAILED", error);
                }
            }
            return physical;
        }
        if ("short".equals(uri.getLastPathSegment())) return shortAudio;
        if ("pulsed-tone".equals(uri.getLastPathSegment())) return pulsedTone;
        return "tone".equals(uri.getLastPathSegment()) ? tone : audio;
    }

    // The steady clip holds every ring on screen. The sweep repeatedly passes through intermediate levels.
    private File ringLoadSample(boolean sweep) {
        int rate = 48_000;
        int seconds = 40;
        int period = sweep ? 4 : 1;
        int length = seconds * rate * 4;
        File file = new File(getContext().getCacheDir(), sweep ? "ring-sweep-stereo-48k.wav" : "ring-load-stereo-48k.wav");
        if (file.length() == 44L + length) return file;
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(file))) {
            out.writeBytes("RIFF"); writeLeInt(out, 36 + length); out.writeBytes("WAVEfmt "); writeLeInt(out, 16);
            writeLeShort(out, 1); writeLeShort(out, 2); writeLeInt(out, rate); writeLeInt(out, rate * 4);
            writeLeShort(out, 4); writeLeShort(out, 16); out.writeBytes("data"); writeLeInt(out, length);
            ByteArrayOutputStream block = new ByteArrayOutputStream(period * rate * 4);
            DataOutputStream pcm = new DataOutputStream(block);
            for (int i = 0; i < rate * period; i++) {
                double t = 2 * Math.PI * i / rate;
                double amplitude = sweep ? .505 + .495 * Math.cos(t / period) : 1.0;
                double bass = (.63 + .06 * Math.sin(2 * t)) * Math.sin(80 * t);
                double mid = (.20 + .03 * Math.cos(3 * t)) * Math.sin(440 * t);
                writeLeShort(pcm, (int) (32767 * amplitude * (bass + mid + .06 * Math.sin(1200 * t))));
                writeLeShort(pcm, (int) (32767 * amplitude * (bass + mid + .06 * Math.sin(1300 * t))));
            }
            byte[] periodBytes = block.toByteArray();
            for (int i = 0; i < seconds; i += period) out.write(periodBytes);
        } catch (IOException error) {
            throw new IllegalStateException("RING_LOAD_AUDIO_CREATE_FAILED", error);
        }
        return file;
    }

    private static byte[] wav(boolean tone, int samples) throws IOException {
        return wav(tone, samples, false);
    }

    private static byte[] wav(boolean tone, int samples, boolean pulsed) throws IOException {
        int payloadBytes = samples * 2;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(output);
        data.writeBytes("RIFF"); writeLeInt(data, 36 + payloadBytes); data.writeBytes("WAVEfmt "); writeLeInt(data, 16);
        writeLeShort(data, 1); writeLeShort(data, 1); writeLeInt(data, 8_000); writeLeInt(data, 16_000);
        writeLeShort(data, 2); writeLeShort(data, 16); data.writeBytes("data"); writeLeInt(data, payloadBytes);
        for (int index = 0; index < samples; index++) {
            boolean sounding = tone && (!pulsed || index % 16_000 < 8_000);
            double frequency = pulsed ? 80.0 : 440.0;
            int amplitude = pulsed ? 16_000 : 12_000;
            int sample = sounding ? (int) (Math.sin(index * 2.0 * Math.PI * frequency / 8_000.0) * amplitude) : 0;
            writeLeShort(data, sample);
        }
        data.flush();
        return output.toByteArray();
    }

    private static void writeLeInt(DataOutputStream data, int value) throws IOException {
        data.writeByte(value & 0xff); data.writeByte((value >>> 8) & 0xff);
        data.writeByte((value >>> 16) & 0xff); data.writeByte((value >>> 24) & 0xff);
    }

    private static void writeLeShort(DataOutputStream data, int value) throws IOException {
        data.writeByte(value & 0xff); data.writeByte((value >>> 8) & 0xff);
    }
}
