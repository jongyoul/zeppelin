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
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Enforces one caller-owned absolute deadline at a blocking provider API boundary. */
public final class ProviderOperationDeadline {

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
    if (absoluteDeadlineNanos - System.nanoTime() <= 0) {
      throw new IOException(description + " exceeded its provider deadline");
    }
    ThreadFactory threads = runnable -> {
      Thread thread = new Thread(runnable, "zeppelin-provider-deadline");
      thread.setDaemon(true);
      return thread;
    };
    ExecutorService executor = Executors.newSingleThreadExecutor(threads);
    Future<T> future = executor.submit(operation::call);
    try {
      long remainingNanos = absoluteDeadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        future.cancel(true);
        throw new IOException(description + " exceeded its provider deadline");
      }
      return future.get(remainingNanos, TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new IOException(description + " exceeded its provider deadline", e);
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted during " + description, e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof IOException) {
        throw (IOException) cause;
      }
      throw new IOException(description + " failed", cause);
    } finally {
      executor.shutdownNow();
    }
  }

  public static void run(long absoluteDeadlineNanos,
                         String description,
                         Operation<Void> operation) throws IOException {
    call(absoluteDeadlineNanos, description, operation);
  }
}
