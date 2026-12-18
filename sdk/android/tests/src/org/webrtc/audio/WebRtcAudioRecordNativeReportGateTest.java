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
 * Tests for the WebRtcAudioRecord nativeDataIsRecorded delivery gate and failed init/start state
 * recovery:
 * 1) Prewarmed reads running during InitRecording (when nativeCalledInitRecording is true
 *    but nativeCalledStartRecording is still false) must not call nativeDataIsRecorded.
 * 2) Reads that already entered AudioRecord.read() before native stopRecording() ran while
 *    requestStartRecording() keeps the reader alive must not call nativeDataIsRecorded once
 *    stopRecording() has returned.
 * 3) A failed native initRecording() must clear nativeCalledInitRecording so a later retry
 *    is not rejected as a duplicate call.
 * 4) A failed native startRecording() must clear nativeCalledStartRecording so a later retry
 *    does not throw IllegalStateException.
 *
 * <p>In Robolectric there is no JNI library loaded, so any call to nativeDataIsRecorded throws
 * UnsatisfiedLinkError on the AudioRecordJavaThread. We install a default uncaught exception
 * handler while each test runs and fail if any throwable escapes from the reader thread.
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
  private @Nullable Thread.UncaughtExceptionHandler previousDefaultHandler;
  private final List<Throwable> uncaughtReaderErrors = new CopyOnWriteArrayList<>();

  @Before
  public void setUp() {
    scheduler = Executors.newSingleThreadScheduledExecutor();
    uncaughtReaderErrors.clear();
    previousDefaultHandler = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
      if ("AudioRecordJavaThread".equals(thread.getName())) {
        uncaughtReaderErrors.add(throwable);
      } else if (previousDefaultHandler != null) {
        previousDefaultHandler.uncaughtException(thread, throwable);
      }
    });
  }

  @After
  public void tearDown() throws Exception {
    try {
      if (activeRecorder != null) {
        activeRecorder.stopRecordingIfNeeded();
        awaitTrue("reader thread leaked in tearDown", () -> readerThreadCount() == 0);
        activeRecorder = null;
      }
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previousDefaultHandler);
      scheduler.shutdownNow();
    }
  }

  /**
   * Prewarm starts AudioRecordJavaThread before native InitRecording or StartRecording runs.
   * Setting nativeCalledInitRecording to true simulates the window inside InitRecording after
   * Java caches the direct ByteBuffer and releases audioRecordStateLock, before C++ assigns
   * frames_per_buffer_ and before StartRecording runs.
   */
  @Test
  public void prewarmDuringInitRecording_doesNotCallNativeDataIsRecorded() throws Exception {
    AtomicInteger readsCompleted = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(null);
    activeRecorder = recorder;
    injectRecordingState(recorder, record);
    setAtomicBoolean(recorder, "nativeCalledInitRecording", true);

    assertTrue(recorder.prewarmRecordingIfNeeded());
    awaitTrue("reader never completed a full read",
        () -> readsCompleted.get() >= 3 || !uncaughtReaderErrors.isEmpty());

    setAtomicBoolean(recorder, "nativeCalledInitRecording", false);
    assertTrue(recorder.stopRecordingIfNeeded());
    awaitTrue("reader thread leaked after stop", () -> readerThreadCount() == 0);

    assertTrue("nativeDataIsRecorded or reader error escaped during InitRecording window: "
            + uncaughtReaderErrors,
        uncaughtReaderErrors.isEmpty());
  }

  /**
   * When clientCalledStartRecording keeps AudioRecordJavaThread running across native
   * stopRecording(), an in-flight read that started while native recording was active must not
   * call nativeDataIsRecorded after stopRecording() has returned.
   *
   * <p>Both native flags are set before starting the reader so the first loop iteration observes
   * active native recording before blocking inside read(), then pauses in AudioBufferCallback
   * right before the nativeDataIsRecorded gate until native stopRecording() has returned on a
   * helper thread.
   */
  @Test
  public void stopRecordingWhileClientRecordingActive_blocksLateNativeDataIsRecorded()
      throws Exception {
    AtomicInteger readsCompleted = new AtomicInteger(0);
    AudioRecord record = createFakeRecord(readsCompleted);

    CountDownLatch enteredCallback = new CountDownLatch(1);
    CountDownLatch stopReturned = new CountDownLatch(1);
    AtomicBoolean triggerStopOnce = new AtomicBoolean(false);
    AtomicReference<Throwable> stopFailure = new AtomicReference<>();

    JavaAudioDeviceModule.AudioBufferCallback bufferCallback =
        (buffer, audioFormat, channelCount, sampleRate, bytesRead, captureTimeNs) -> {
      if (triggerStopOnce.compareAndSet(false, true)) {
        enteredCallback.countDown();
        try {
          assertTrue("native stopRecording did not finish in time",
              stopReturned.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
      }
      return captureTimeNs;
    };

    WebRtcAudioRecord recorder = createWebRtcAudioRecord(bufferCallback);
    activeRecorder = recorder;
    injectRecordingState(recorder, record);

    setAtomicBoolean(recorder, "nativeCalledInitRecording", true);
    setAtomicBoolean(recorder, "nativeCalledStartRecording", true);
    assertTrue(recorder.startRecordingIfNeeded());

    try {
      assertTrue("reader never reached audioBufferCallback",
          enteredCallback.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS));

      Thread stopper = new Thread(() -> {
        try {
          invokeStopRecording(recorder);
        } catch (Throwable t) {
          stopFailure.set(t);
        } finally {
          stopReturned.countDown();
        }
      });
      stopper.start();
      stopper.join(AWAIT_TIMEOUT_MS);
      assertFalse("stopper thread hung", stopper.isAlive());
      if (stopFailure.get() != null) {
        throw new AssertionError("stopRecording threw", stopFailure.get());
      }
    } finally {
      stopReturned.countDown();
    }

    int countAfterStop = readsCompleted.get();
    awaitTrue("reader stopped delivering after native stop while client recording was active",
        () -> readsCompleted.get() >= countAfterStop + 2 || !uncaughtReaderErrors.isEmpty());

    assertTrue(recorder.stopRecordingIfNeeded());
    awaitTrue("reader thread leaked after client stop", () -> readerThreadCount() == 0);

    assertTrue(
        "nativeDataIsRecorded called after native stopRecording returned: " + uncaughtReaderErrors,
        uncaughtReaderErrors.isEmpty());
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

  private static int readerThreadCount() {
    int count = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && "AudioRecordJavaThread".equals(thread.getName())) {
        count++;
      }
    }
    return count;
  }

  private static void awaitTrue(String message, Supplier<Boolean> condition)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS;
    while (!condition.get() && System.currentTimeMillis() < deadline) {
      Thread.sleep(5);
    }
    assertTrue(message, condition.get());
  }
}
