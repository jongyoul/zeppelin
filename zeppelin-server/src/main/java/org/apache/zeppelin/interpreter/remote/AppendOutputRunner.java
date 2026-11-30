/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.zeppelin.interpreter.remote;

import org.apache.zeppelin.interpreter.InterpreterResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * Sends paragraph output periodically. Adjacent append events are batched, while update events
 * share the same queue so that they cannot overtake earlier appends.
 */
public class AppendOutputRunner implements Runnable {

  private static final Logger LOGGER = LoggerFactory.getLogger(AppendOutputRunner.class);
  public static final Long BUFFER_TIME_MS = Long.valueOf(100);
  private static final Long SAFE_PROCESSING_TIME = Long.valueOf(10);
  private static final Long SAFE_PROCESSING_STRING_SIZE = Long.valueOf(100000);
  static final int MAX_QUEUED_EVENTS = 4096;
  static final long MAX_QUEUED_CHARACTERS = 8L * 1024 * 1024;
  static final int MAX_QUEUED_EVENTS_PER_EXECUTION = 512;
  static final long MAX_QUEUED_CHARACTERS_PER_EXECUTION = 1024L * 1024;

  private final BlockingQueue<AppendOutputBuffer> queue =
      new LinkedBlockingQueue<>(MAX_QUEUED_EVENTS);
  private final AtomicLong queuedCharacters = new AtomicLong();
  private final Map<String, Integer> queuedEventsByExecution = new HashMap<>();
  private final Map<String, Long> queuedCharactersByExecution = new HashMap<>();
  private final RemoteInterpreterProcessListener listener;
  private final BiFunction<String, Runnable, Boolean> executionExecutor;

  public AppendOutputRunner(RemoteInterpreterProcessListener listener) {
    this(listener, executionId -> true);
  }

  public AppendOutputRunner(RemoteInterpreterProcessListener listener,
                            Predicate<String> executionValidator) {
    this(listener, (executionId, action) -> {
      if (!executionValidator.test(executionId)) {
        return false;
      }
      action.run();
      return true;
    });
  }

  public AppendOutputRunner(RemoteInterpreterProcessListener listener,
                            BiFunction<String, Runnable, Boolean> executionExecutor) {
    this.listener = listener;
    this.executionExecutor = executionExecutor;
  }

  // Serialize scheduled and RPC drains to preserve callback order.
  // Empty drains must return immediately to RPC callers.
  @Override
  public synchronized void run() {

    Map<AppendKey, StringBuilder> stringBufferMap = new LinkedHashMap<>();
    List<AppendOutputBuffer> list = new LinkedList<>();

    queue.drainTo(list);
    if (list.isEmpty()) {
      return;
    }
    Long processingStartTime = System.currentTimeMillis();

    Long sizeProcessed = Long.valueOf(0);
    for (AppendOutputBuffer buffer : list) {
      releaseBudget(buffer);
      if (buffer instanceof UpdateOutputBuffer) {
        sizeProcessed += flushAppendBuffers(stringBufferMap);
        UpdateOutputBuffer update = (UpdateOutputBuffer) buffer;
        try {
          if (!executionExecutor.apply(update.getExecutionId(), () ->
              listener.onParagraphOutputUpdated(update.getNoteId(), update.getParagraphId(),
                  update.getIndex(), update.getExecutionOwner(), update.getType(),
                  update.getData()))) {
            LOGGER.debug("Dropping stale output event for execution {}",
                update.getExecutionId());
          }
        } catch (RuntimeException e) {
          // A stale callback must not abort another paragraph's synchronous drain.
          LOGGER.warn("Failed to update output for note {} paragraph {}",
              update.getNoteId(), update.getParagraphId(), e);
        }
        continue;
      }

      AppendKey key = new AppendKey(buffer.getExecutionId(), buffer.getNoteId(),
          buffer.getParagraphId(), buffer.getIndex(), buffer.getExecutionOwner());

      stringBufferMap.computeIfAbsent(key, unused -> new StringBuilder())
          .append(buffer.getData());
    }
    sizeProcessed += flushAppendBuffers(stringBufferMap);
    Long processingTime = System.currentTimeMillis() - processingStartTime;

    if (processingTime > SAFE_PROCESSING_TIME) {
      LOGGER.warn("Processing time for buffered append-output is high: {} milliseconds.", processingTime);
    } else {
      LOGGER.debug("Processing time for append-output took {} milliseconds", processingTime);
    }

    if (sizeProcessed > SAFE_PROCESSING_STRING_SIZE) {
      LOGGER.warn("Processing size for buffered append-output is high: {} characters.", sizeProcessed);
    } else {
      LOGGER.debug("Processing size for append-output is {} characters", sizeProcessed);
    }
  }

  private long flushAppendBuffers(Map<AppendKey, StringBuilder> stringBufferMap) {
    long sizeProcessed = 0;
    for (Entry<AppendKey, StringBuilder> stringBufferMapEntry : stringBufferMap.entrySet()) {
      AppendKey key = stringBufferMapEntry.getKey();
      StringBuilder buffer = stringBufferMapEntry.getValue();
      sizeProcessed += buffer.length();
      try {
        if (!executionExecutor.apply(key.executionId, () ->
            listener.onParagraphOutputAppend(key.noteId, key.paragraphId, key.index,
                key.executionOwner, buffer.toString()))) {
          LOGGER.debug("Dropping stale output event for execution {}", key.executionId);
        }
      } catch (RuntimeException e) {
        // One stale append must not abort another paragraph's synchronous drain.
        LOGGER.warn("Failed to append output for {}", key, e);
      }
    }
    stringBufferMap.clear();
    return sizeProcessed;
  }

  /**
   * Identifies one stream of appended output. An owner name can contain any character, so the
   * parts are kept separate instead of being joined into a delimited string.
   */
  private static final class AppendKey {
    private final String executionId;
    private final String noteId;
    private final String paragraphId;
    private final int index;
    private final String executionOwner;

    private AppendKey(String executionId, String noteId, String paragraphId, int index,
                      String executionOwner) {
      this.executionId = executionId;
      this.noteId = noteId;
      this.paragraphId = paragraphId;
      this.index = index;
      this.executionOwner = executionOwner;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof AppendKey)) {
        return false;
      }
      AppendKey other = (AppendKey) o;
      return index == other.index
          && Objects.equals(executionId, other.executionId)
          && Objects.equals(noteId, other.noteId)
          && Objects.equals(paragraphId, other.paragraphId)
          && Objects.equals(executionOwner, other.executionOwner);
    }

    @Override
    public int hashCode() {
      return Objects.hash(executionId, noteId, paragraphId, index, executionOwner);
    }

    @Override
    public String toString() {
      return "execution " + executionId + " note " + noteId + " paragraph " + paragraphId
          + " index " + index
          + " executionOwner " + executionOwner;
    }
  }

  public void appendBuffer(String noteId, String paragraphId, int index, String executionOwner,
                           String outputToAppend) {
    appendBuffer(null, noteId, paragraphId, index, executionOwner, outputToAppend);
  }

  public void appendBuffer(String executionId, String noteId, String paragraphId, int index,
                           String executionOwner, String outputToAppend) {
    offer(new AppendOutputBuffer(
        executionId, noteId, paragraphId, index, executionOwner, outputToAppend));
  }

  /** Enqueues a replacement; callers needing completion must also invoke run(). */
  public void updateBuffer(String noteId, String paragraphId, int index, String executionOwner,
                           InterpreterResult.Type type, String output) {
    updateBuffer(null, noteId, paragraphId, index, executionOwner, type, output);
  }

  public void updateBuffer(String executionId, String noteId, String paragraphId, int index,
                           String executionOwner, InterpreterResult.Type type, String output) {
    offer(new UpdateOutputBuffer(
        executionId, noteId, paragraphId, index, executionOwner, type, output));
  }

  private synchronized void offer(AppendOutputBuffer buffer) {
    if (buffer == null || buffer.getData() == null) {
      throw new IllegalArgumentException("Interpreter output data is required");
    }
    long length = buffer.getData().length();
    String executionId = String.valueOf(buffer.getExecutionId());
    int executionEvents = queuedEventsByExecution.getOrDefault(executionId, 0);
    long executionCharacters = queuedCharactersByExecution.getOrDefault(executionId, 0L);
    long total = queuedCharacters.get();
    if (executionEvents >= MAX_QUEUED_EVENTS_PER_EXECUTION
        || executionCharacters + length > MAX_QUEUED_CHARACTERS_PER_EXECUTION
        || total + length > MAX_QUEUED_CHARACTERS
        || !queue.offer(buffer)) {
      throw new IllegalStateException("Interpreter output queue limit exceeded");
    }
    queuedCharacters.addAndGet(length);
    queuedEventsByExecution.put(executionId, executionEvents + 1);
    queuedCharactersByExecution.put(executionId, executionCharacters + length);
  }

  private synchronized void releaseBudget(AppendOutputBuffer buffer) {
    long length = buffer.getData().length();
    String executionId = String.valueOf(buffer.getExecutionId());
    queuedCharacters.addAndGet(-length);
    int events = queuedEventsByExecution.getOrDefault(executionId, 0) - 1;
    long characters = queuedCharactersByExecution.getOrDefault(executionId, 0L) - length;
    if (events <= 0) {
      queuedEventsByExecution.remove(executionId);
      queuedCharactersByExecution.remove(executionId);
    } else {
      queuedEventsByExecution.put(executionId, events);
      queuedCharactersByExecution.put(executionId, Math.max(0, characters));
    }
  }
}
