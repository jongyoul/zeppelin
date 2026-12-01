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
package org.apache.zeppelin.interpreter.launcher;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Enforces one caller-owned absolute deadline at a blocking provider API boundary. */
public final class ProviderOperationDeadline {
  static final int MAX_PENDING_PROVIDER_OPERATIONS = 32;
  static final int MAX_PENDING_CLEANUP_OPERATIONS = 8;
  private static final ThreadFactory PROVIDER_THREADS = runnable -> {
    Thread thread = new Thread(runnable, "zeppelin-provider-operation");
    thread.setDaemon(true);
    return thread;
  };
  private static final ThreadFactory CLEANUP_THREADS = runnable -> {
    Thread thread = new Thread(runnable, "zeppelin-provider-cleanup");
    thread.setDaemon(true);
    return thread;
  };
  private static final ExecutorService PROVIDER_OPERATIONS = new ThreadPoolExecutor(
      0, MAX_PENDING_PROVIDER_OPERATIONS, 60, TimeUnit.SECONDS,
      new SynchronousQueue<>(), PROVIDER_THREADS, new ThreadPoolExecutor.AbortPolicy());
  private static final ExecutorService CLEANUP_OPERATIONS = new ThreadPoolExecutor(
      0, MAX_PENDING_CLEANUP_OPERATIONS, 60, TimeUnit.SECONDS,
      new SynchronousQueue<>(), CLEANUP_THREADS, new ThreadPoolExecutor.AbortPolicy());

  /**
   * A provider call is still running after the caller's bounded wait expired.
   *
   * <p>The provider worker is deliberately not interrupted or cancelled: many provider clients do
   * not make interruption a transaction boundary and may mutate remote state after returning from
   * the caller's timeout. The holder of this exception must retain the admitted operation identity
   * and reconcile the eventual result before treating the operation as terminal.</p>
   */
  public static final class PendingOperationException extends IOException {
    private final Future<?> future;

    private PendingOperationException(String message, Future<?> future, Throwable cause) {
      super(message, cause);
      this.future = future;
    }

    public boolean isComplete() {
      return future.isDone();
    }

    public Object completedResult() throws IOException {
      if (!future.isDone()) {
        throw new IOException("Provider operation is still pending");
      }
      try {
        return future.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while reconciling provider operation", e);
      } catch (ExecutionException e) {
        throw providerFailure("Pending provider operation", e.getCause());
      }
    }
  }

  /** The bounded provider executor rejected an operation before it could start. */
  public static final class CapacityExhaustedException extends IOException {
    private CapacityExhaustedException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  @FunctionalInterface
  public interface Operation<T> {
    T call() throws Exception;
  }

  private ProviderOperationDeadline() {
  }

  public static int remainingMillis(long absoluteDeadlineNanos) throws IOException {
    long remainingNanos = absoluteDeadlineNanos - System.nanoTime();
    if (remainingNanos <= 0) {
      throw new IOException("Provider operation deadline reached");
    }
    long millis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos - 1) + 1);
    return (int) Math.min(Integer.MAX_VALUE, millis);
  }

  public static <T> T call(long absoluteDeadlineNanos,
                           String description,
                           Operation<T> operation) throws IOException {
    return call(PROVIDER_OPERATIONS, absoluteDeadlineNanos, description, operation);
  }

  /**
   * Runs exact-identity retirement outside the admission pool.
   *
   * <p>This pool is separately bounded, so admission exhaustion cannot prevent a caller from
   * retiring an already admitted provider identity. Cleanup exhaustion remains fail closed and a
   * later stop/recovery attempt can retry with the same durable identity.</p>
   */
  public static <T> T callCleanup(long absoluteDeadlineNanos,
                                  String description,
                                  Operation<T> operation) throws IOException {
    return call(CLEANUP_OPERATIONS, absoluteDeadlineNanos, description, operation);
  }

  private static <T> T call(ExecutorService executor,
                            long absoluteDeadlineNanos,
                            String description,
                            Operation<T> operation) throws IOException {
    if (absoluteDeadlineNanos - System.nanoTime() <= 0) {
      throw new IOException(description + " exceeded its provider deadline");
    }
    Future<T> future;
    try {
      future = executor.submit(operation::call);
    } catch (RejectedExecutionException e) {
      throw new CapacityExhaustedException(
          "Provider operation capacity is exhausted before submission", e);
    }
    try {
      long remainingNanos = absoluteDeadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        throw pending(description, future, null);
      }
      return future.get(remainingNanos, TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      throw pending(description, future, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw pending(description, future, e);
    } catch (ExecutionException e) {
      throw providerFailure(description, e.getCause());
    }
  }

  private static PendingOperationException pending(String description,
                                                    Future<?> future,
                                                    Throwable cause) {
    return new PendingOperationException(
        description + " remains pending after its provider deadline", future, cause);
  }

  private static IOException providerFailure(String description, Throwable cause) {
    if (cause instanceof IOException) {
      return (IOException) cause;
    }
    return new IOException(description + " failed", cause);
  }

  public static void run(long absoluteDeadlineNanos,
                         String description,
                         Operation<Void> operation) throws IOException {
    call(absoluteDeadlineNanos, description, operation);
  }

  public static void runCleanup(long absoluteDeadlineNanos,
                                String description,
                                Operation<Void> operation) throws IOException {
    callCleanup(absoluteDeadlineNanos, description, operation);
  }
}
