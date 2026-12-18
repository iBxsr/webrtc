/*
 *  Copyright 2026 The WebRTC Project Authors. All rights reserved.
 *
 *  Use of this source code is governed by a BSD-style license
 *  that can be found in the LICENSE file in the root of the source
 *  tree. An additional intellectual property rights grant can be found
 *  in the file PATENTS.  All contributing project authors may
 *  be found in the AUTHORS file in the root of the source tree.
 */

package org.webrtc.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.os.Build;
import androidx.annotation.Nullable;
import androidx.test.runner.AndroidJUnit4;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Tests for the WebRtcAudioRecord nativeDataIsRecorded delivery gate, bounded in-flight drain,
 * session generation filtering, and failed init/start flag resets.
 */
@RunWith(AndroidJUnit4.class)
@Config(manifest = Config.NONE, sdk = Build.VERSION_CODES.O)
public class WebRtcAudioRecordNativeReportGateTest {
  private static final int CAPTURE_BUFFER_BYTES = 160;
  private static final long AWAIT_TIMEOUT_MS = 5000;
  private static final int SAMPLE_RATE = 8000;
  private static final int CHANNELS = 1;

  private ScheduledExecutorService scheduler;
  private @Nullable WebRtcAudioRecord activeRecorder;
  private @Nullable Thread activeReaderThread;
  private final List<CountDownLatch> latchesToRelease = new CopyOnWriteArrayList<>();
  private final List<Thread> helperThreads = new CopyOnWriteArrayList<>();

  @Before
  public void setUp() {
    scheduler = Executors.newSingleThreadScheduledExecutor();
    activeRecorder = null;
    activeReaderThread = null;
    latchesToRelease.clear();
    helperThreads.clear();
  }

  @After
  public void tearDown() throws Exception {
    try {
      for (CountDownLatch latch : latchesToRelease) {
        while (latch.getCount() > 0) {
          latch.countDown();
        }
      }
      if (activeRecorder != null) {
        Thread reader = getReaderThread(activeRecorder);
        if (reader == null) {
          reader = activeReaderThread;
        }
        invokeStopRecording(activeRecorder);
        activeRecorder.stopRecordingIfNeeded();
        if (reader != null) {
          reader.join(AWAIT_TIMEOUT_MS);
          assertFalse("reader thread leaked in tearDown", reader.isAlive());
        }
        activeRecorder.setNativeDataCallbackForTesting(null);
        activeRecorder = null;
        activeReaderThread = null;
      }
      for (Thread helper : helperThreads) {
        helper.join(AWAIT_TIMEOUT_MS);
        assertFalse("helper thread leaked in tearDown", helper.isAlive());
      }
    } finally {
      scheduler.shutdownNow();
      assertTrue("scheduler did not terminate in tearDown",
          scheduler.awaitTermination(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));
    }
  }

  @Test
  public void prewarmDuringInitRecording_doesNotDeliverNativeData() throws Exception {
    AtomicInteger readsCompleted = new AtomicInteger(0);
    AtomicInteger nativeDeliveries = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(null);
    activeRecorder = recorder;
    recorder.setNativeDataCallbackForTesting(
        (nativePtr, bytes, timestampNs) -> nativeDeliveries.incrementAndGet());
    injectRecordingState(recorder, record);
    setAtomicBoolean(recorder, "nativeCalledInitRecording", true);

    assertTrue(recorder.prewarmRecordingIfNeeded());
    Thread reader = trackReaderThread(recorder);
    awaitTrue("reader never completed a full read", () -> readsCompleted.get() >= 3);

    setAtomicBoolean(recorder, "nativeCalledInitRecording", false);
    assertTrue(recorder.stopRecordingIfNeeded());
    awaitThreadExit(reader);

    assertEquals(0, nativeDeliveries.get());
  }

  @Test
  public void startRecording_deliversNativeData() throws Exception {
    AtomicInteger readsCompleted = new AtomicInteger(0);
    AtomicInteger nativeDeliveries = new AtomicInteger(0);
    AtomicInteger lastBytes = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(null);
    activeRecorder = recorder;
    recorder.setNativeDataCallbackForTesting((nativePtr, bytes, timestampNs) -> {
      lastBytes.set(bytes);
      nativeDeliveries.incrementAndGet();
    });
    injectRecordingState(recorder, record);

    assertTrue(invokeStartRecording(recorder));
    Thread reader = trackReaderThread(recorder);
    awaitTrue("native delivery never ran after startRecording", () -> nativeDeliveries.get() >= 3);

    invokeStopRecording(recorder);
    awaitThreadExit(reader);

    assertEquals(CAPTURE_BUFFER_BYTES, lastBytes.get());
  }

  @Test
  public void stopRecordingWhileClientRecordingActive_blocksLateNativeDelivery() throws Exception {
    AtomicInteger readsCompleted = new AtomicInteger(0);
    AtomicInteger nativeDeliveries = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    CountDownLatch enteredCallback = trackLatch(new CountDownLatch(1));
    CountDownLatch stopReturned = trackLatch(new CountDownLatch(1));
    AtomicBoolean pauseOnce = new AtomicBoolean(false);
    AtomicReference<Throwable> stopFailure = new AtomicReference<>();

    JavaAudioDeviceModule.AudioBufferCallback bufferCallback =
        (buffer, audioFormat, channelCount, sampleRate, bytesRead, captureTimeNs) -> {
      if (pauseOnce.compareAndSet(false, true)) {
        enteredCallback.countDown();
        awaitLatchUninterruptibly(stopReturned);
      }
      return captureTimeNs;
    };

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(bufferCallback);
    activeRecorder = recorder;
    recorder.setNativeDataCallbackForTesting(
        (nativePtr, bytes, timestampNs) -> nativeDeliveries.incrementAndGet());
    injectRecordingState(recorder, record);

    assertTrue(invokeStartRecording(recorder));
    assertTrue(recorder.startRecordingIfNeeded());
    Thread reader = trackReaderThread(recorder);

    assertTrue("reader never reached audioBufferCallback",
        enteredCallback.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));

    Thread stopper = startHelperThread(() -> {
      try {
        invokeStopRecording(recorder);
      } catch (Throwable t) {
        stopFailure.set(t);
      } finally {
        stopReturned.countDown();
      }
    });
    stopper.join(AWAIT_TIMEOUT_MS);
    assertFalse("stopper thread hung", stopper.isAlive());
    if (stopFailure.get() != null) {
      throw new AssertionError("stopRecording threw", stopFailure.get());
    }

    int countAfterStop = readsCompleted.get();
    awaitTrue("reader stopped running while client recording was active",
        () -> readsCompleted.get() >= countAfterStop + 2);

    assertTrue(recorder.stopRecordingIfNeeded());
    awaitThreadExit(reader);

    assertEquals(0, nativeDeliveries.get());
  }

  @Test
  public void stopRecording_waitsForInFlightNativeDeliveryToFinish() throws Exception {
    AtomicInteger readsCompleted = new AtomicInteger(0);
    AtomicInteger nativeDeliveries = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    CountDownLatch enteredDelivery = trackLatch(new CountDownLatch(1));
    CountDownLatch allowDeliveryExit = trackLatch(new CountDownLatch(1));
    CountDownLatch stopReturned = trackLatch(new CountDownLatch(1));
    AtomicReference<Throwable> stopFailure = new AtomicReference<>();

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(null);
    activeRecorder = recorder;
    recorder.setNativeDataCallbackForTesting((nativePtr, bytes, timestampNs) -> {
      if (nativeDeliveries.incrementAndGet() == 1) {
        enteredDelivery.countDown();
        awaitLatchUninterruptibly(allowDeliveryExit);
      }
    });
    injectRecordingState(recorder, record);

    assertTrue(invokeStartRecording(recorder));
    assertTrue(recorder.startRecordingIfNeeded());
    Thread reader = trackReaderThread(recorder);

    assertTrue("reader never entered native delivery",
        enteredDelivery.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));

    Thread stopper = startHelperThread(() -> {
      try {
        invokeStopRecording(recorder);
      } catch (Throwable t) {
        stopFailure.set(t);
      } finally {
        stopReturned.countDown();
      }
    });

    assertFalse("stopRecording returned while native delivery was still in flight",
        stopReturned.await(100, TimeUnit.MILLISECONDS));

    allowDeliveryExit.countDown();
    stopper.join(AWAIT_TIMEOUT_MS);
    assertFalse("stopper thread hung after delivery exited", stopper.isAlive());
    if (stopFailure.get() != null) {
      throw new AssertionError("stopRecording threw", stopFailure.get());
    }

    int countAfterStop = readsCompleted.get();
    awaitTrue("reader stopped running while client recording was active",
        () -> readsCompleted.get() >= countAfterStop + 2);

    assertTrue(recorder.stopRecordingIfNeeded());
    awaitThreadExit(reader);

    assertEquals(1, nativeDeliveries.get());
  }

  @Test
  public void stopRecording_timesOutWhenNativeDeliveryStalls() throws Exception {
    AtomicInteger readsCompleted = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    CountDownLatch enteredDelivery = trackLatch(new CountDownLatch(1));
    CountDownLatch allowDeliveryExit = trackLatch(new CountDownLatch(1));
    AtomicReference<Throwable> stopFailure = new AtomicReference<>();

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(null);
    activeRecorder = recorder;
    recorder.setNativeReportDrainTimeoutMsForTesting(150);
    recorder.setNativeDataCallbackForTesting((nativePtr, bytes, timestampNs) -> {
      enteredDelivery.countDown();
      awaitLatchUninterruptibly(allowDeliveryExit);
    });
    injectRecordingState(recorder, record);

    assertTrue(invokeStartRecording(recorder));
    assertTrue(recorder.startRecordingIfNeeded());
    Thread reader = trackReaderThread(recorder);

    assertTrue("reader never entered native delivery",
        enteredDelivery.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));

    long startNs = System.nanoTime();
    Thread stopper = startHelperThread(() -> {
      try {
        invokeStopRecording(recorder);
      } catch (Throwable t) {
        stopFailure.set(t);
      }
    });
    stopper.join(AWAIT_TIMEOUT_MS);
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

    assertFalse("stopRecording deadlocked on stalled native delivery", stopper.isAlive());
    if (stopFailure.get() != null) {
      throw new AssertionError("stopRecording threw", stopFailure.get());
    }
    assertTrue("stopRecording returned before bounded drain timeout: " + elapsedMs + "ms",
        elapsedMs >= 100);

    allowDeliveryExit.countDown();
    assertTrue(recorder.stopRecordingIfNeeded());
    awaitThreadExit(reader);
  }

  @Test
  public void stopAndRapidRestart_dropsFrameReadBeforeStop() throws Exception {
    final long sessionATimestamp = 1001L;
    final long sessionBTimestamp = 2002L;

    AtomicInteger readsCompleted = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    CountDownLatch enteredFirstBuffer = trackLatch(new CountDownLatch(1));
    CountDownLatch allowFirstBufferExit = trackLatch(new CountDownLatch(1));
    AtomicBoolean pauseFirstFrame = new AtomicBoolean(false);
    List<Long> deliveredTimestamps = new CopyOnWriteArrayList<>();

    JavaAudioDeviceModule.AudioBufferCallback bufferCallback =
        (buffer, audioFormat, channelCount, sampleRate, bytesRead, captureTimeNs) -> {
      if (pauseFirstFrame.compareAndSet(false, true)) {
        enteredFirstBuffer.countDown();
        awaitLatchUninterruptibly(allowFirstBufferExit);
        return sessionATimestamp;
      }
      return sessionBTimestamp;
    };

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(bufferCallback);
    activeRecorder = recorder;
    recorder.setNativeDataCallbackForTesting(
        (nativePtr, bytes, timestampNs) -> deliveredTimestamps.add(timestampNs));
    injectRecordingState(recorder, record);

    assertTrue(invokeStartRecording(recorder));
    assertTrue(recorder.startRecordingIfNeeded());
    Thread reader = trackReaderThread(recorder);

    assertTrue("reader never paused in session A buffer callback",
        enteredFirstBuffer.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));

    invokeStopRecording(recorder);
    assertTrue(invokeStartRecording(recorder));

    allowFirstBufferExit.countDown();
    awaitTrue("session B never delivered frames after restart",
        () -> deliveredTimestamps.contains(sessionBTimestamp));

    invokeStopRecording(recorder);
    assertTrue(recorder.stopRecordingIfNeeded());
    awaitThreadExit(reader);

    assertFalse("stale session A frame entered session B: " + deliveredTimestamps,
        deliveredTimestamps.contains(sessionATimestamp));
  }

  /**
   * On the test JVM, ByteBuffer.allocateDirect() has no backing array, so initRecordingImpl()
   * returns -1 before touching JNI. initRecording() must clear nativeCalledInitRecording on
   * that failure path so a subsequent initRecording() call is not rejected as a duplicate.
   */
  @Test
  public void failedInitRecording_resetsNativeCalledInitRecording() throws Exception {
    List<String> initErrors = new CopyOnWriteArrayList<>();
    JavaAudioDeviceModule.AudioRecordErrorCallback errorCallback =
        new JavaAudioDeviceModule.AudioRecordErrorCallback() {
          @Override
          public void onWebRtcAudioRecordInitError(String errorMessage) {
            initErrors.add(errorMessage);
          }

          @Override
          public void onWebRtcAudioRecordStartError(
              JavaAudioDeviceModule.AudioRecordStartErrorCode errorCode, String errorMessage) {}

          @Override
          public void onWebRtcAudioRecordError(String errorMessage) {}
        };

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(null, errorCallback);
    assertEquals(-1, invokeInitRecording(recorder, SAMPLE_RATE, CHANNELS));
    assertFalse("nativeCalledInitRecording stayed true after failed initRecording",
        getAtomicBoolean(recorder, "nativeCalledInitRecording"));

    assertEquals(-1, invokeInitRecording(recorder, SAMPLE_RATE, CHANNELS));
    assertEquals(2, initErrors.size());
    assertFalse("second initRecording was rejected as a duplicate call: " + initErrors,
        initErrors.get(1).contains("called twice"));
  }

  /**
   * When startRecordingImpl() returns false (for example, audioRecord is null after a failed
   * init), native startRecording() must clear nativeCalledStartRecording so a later retry does
   * not throw IllegalStateException.
   */
  @Test
  public void failedStartRecording_resetsNativeCalledStartRecording() throws Exception {
    WebRtcAudioRecord recorder = createWebRtcAudioRecord(null);
    assertFalse(invokeStartRecording(recorder));
    assertFalse("nativeCalledStartRecording stayed true after failed startRecording",
        getAtomicBoolean(recorder, "nativeCalledStartRecording"));
    assertFalse(invokeStartRecording(recorder));
  }

  private CountDownLatch trackLatch(CountDownLatch latch) {
    latchesToRelease.add(latch);
    return latch;
  }

  private @Nullable Thread trackReaderThread(WebRtcAudioRecord recorder) throws Exception {
    Thread reader = getReaderThread(recorder);
    activeReaderThread = reader;
    return reader;
  }

  private Thread startHelperThread(Runnable runnable) {
    Thread thread = new Thread(runnable, "WebRtcAudioRecordGateTestHelper");
    helperThreads.add(thread);
    thread.start();
    return thread;
  }

  private static void awaitLatchUninterruptibly(CountDownLatch latch) {
    try {
      assertTrue("latch timed out", latch.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void awaitThreadExit(@Nullable Thread thread) throws InterruptedException {
    if (thread != null) {
      thread.join(AWAIT_TIMEOUT_MS);
      assertFalse("reader thread did not exit in time", thread.isAlive());
    }
  }

  private static AudioRecord createFakeRecord(AtomicInteger readsCompleted) {
    AudioRecord record = mock(AudioRecord.class);
    AtomicBoolean recording = new AtomicBoolean(false);
    when(record.getState()).thenReturn(AudioRecord.STATE_INITIALIZED);
    when(record.getRecordingState())
        .thenAnswer(invocation
            -> recording.get() ? AudioRecord.RECORDSTATE_RECORDING
                               : AudioRecord.RECORDSTATE_STOPPED);
    doAnswer(invocation -> {
      recording.set(true);
      return null;
    })
        .when(record)
        .startRecording();
    doAnswer(invocation -> {
      recording.set(false);
      return null;
    })
        .when(record)
        .stop();
    when(record.read(any(ByteBuffer.class), anyInt())).thenAnswer(invocation -> {
      Thread.sleep(1);
      readsCompleted.incrementAndGet();
      return CAPTURE_BUFFER_BYTES;
    });
    return record;
  }

  private WebRtcAudioRecord createWebRtcAudioRecord(
      @Nullable JavaAudioDeviceModule.AudioBufferCallback bufferCallback) {
    return createWebRtcAudioRecord(bufferCallback, null);
  }

  private WebRtcAudioRecord createWebRtcAudioRecord(
      @Nullable JavaAudioDeviceModule.AudioBufferCallback bufferCallback,
      @Nullable JavaAudioDeviceModule.AudioRecordErrorCallback errorCallback) {
    Context context = RuntimeEnvironment.getApplication();
    AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    return new WebRtcAudioRecord(context, scheduler, audioManager,
        WebRtcAudioRecord.DEFAULT_AUDIO_SOURCE, WebRtcAudioRecord.DEFAULT_AUDIO_FORMAT,
        errorCallback, null /* stateCallback */, null /* audioSamplesReadyCallback */,
        bufferCallback, false /* isAcousticEchoCancelerSupported */,
        false /* isNoiseSuppressorSupported */, SAMPLE_RATE, CHANNELS);
  }

  private static void injectRecordingState(WebRtcAudioRecord recorder, AudioRecord record)
      throws Exception {
    ByteBuffer byteBuffer = ByteBuffer.allocate(CAPTURE_BUFFER_BYTES);
    setField(recorder, "audioRecord", record);
    setField(recorder, "byteBuffer", byteBuffer);
    setField(recorder, "emptyBytes", new byte[byteBuffer.capacity()]);
    setField(recorder, "sampleRate", SAMPLE_RATE);
    setField(recorder, "channelCount", CHANNELS);
  }

  private static @Nullable Thread getReaderThread(WebRtcAudioRecord instance) throws Exception {
    Field field = WebRtcAudioRecord.class.getDeclaredField("audioThread");
    field.setAccessible(true);
    return (Thread) field.get(instance);
  }

  private static void setField(WebRtcAudioRecord instance, String name, Object value)
      throws Exception {
    Field field = WebRtcAudioRecord.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(instance, value);
  }

  private static void setAtomicBoolean(WebRtcAudioRecord instance, String name, boolean value)
      throws Exception {
    Field field = WebRtcAudioRecord.class.getDeclaredField(name);
    field.setAccessible(true);
    ((AtomicBoolean) field.get(instance)).set(value);
  }

  private static boolean getAtomicBoolean(WebRtcAudioRecord instance, String name)
      throws Exception {
    Field field = WebRtcAudioRecord.class.getDeclaredField(name);
    field.setAccessible(true);
    return ((AtomicBoolean) field.get(instance)).get();
  }

  private static int invokeInitRecording(WebRtcAudioRecord instance, int sampleRate, int channels)
      throws Exception {
    Method method =
        WebRtcAudioRecord.class.getDeclaredMethod("initRecording", int.class, int.class);
    method.setAccessible(true);
    return (int) method.invoke(instance, sampleRate, channels);
  }

  private static boolean invokeStartRecording(WebRtcAudioRecord instance) throws Exception {
    Method method = WebRtcAudioRecord.class.getDeclaredMethod("startRecording");
    method.setAccessible(true);
    return (boolean) method.invoke(instance);
  }

  private static void invokeStopRecording(WebRtcAudioRecord instance) throws Exception {
    Method method = WebRtcAudioRecord.class.getDeclaredMethod("stopRecording");
    method.setAccessible(true);
    method.invoke(instance);
  }

  private static void awaitTrue(String message, Supplier<Boolean> condition)
      throws InterruptedException {
    long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_TIMEOUT_MS);
    while (!condition.get() && System.nanoTime() < deadlineNs) {
      Thread.sleep(5);
    }
    assertTrue(message, condition.get());
  }
}
