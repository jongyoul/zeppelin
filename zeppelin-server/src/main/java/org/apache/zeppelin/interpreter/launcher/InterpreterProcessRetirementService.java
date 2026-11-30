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
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Bounded retirement of one provider-observed interpreter incarnation. */
public final class InterpreterProcessRetirementService {

  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(25);
  private static final long MAX_GRACEFUL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

  interface ProcessAccess {
    Optional<ProcessReference> find(long processId);
  }

  interface ProcessReference {
    Optional<Instant> startInstant();

    boolean isAlive();

    boolean destroy();

    boolean destroyForcibly();

    default void destroyDescendantsForcibly() {
    }
  }

  private final ProcessAccess processAccess;

  public InterpreterProcessRetirementService() {
    this(processId -> ProcessHandle.of(processId).map(JvmProcessReference::new));
  }

  InterpreterProcessRetirementService(ProcessAccess processAccess) {
    this.processAccess = processAccess;
  }

  /**
   * Retires an exact local interpreter before one caller-supplied monotonic deadline. Neither the
   * graceful phase nor the force phase receives a new timeout budget.
   */
  public void retire(InterpreterProcessLaunchIdentity identity, long absoluteDeadlineNanos)
      throws IOException {
    LocalProcessLocator locator = validateLocalIdentity(identity);
    if (System.nanoTime() >= absoluteDeadlineNanos) {
      throw new IOException("Interpreter retirement deadline reached");
    }
    Optional<ProcessReference> candidate = processAccess.find(locator.processId);
    if (candidate.isEmpty() || !candidate.get().isAlive()) {
      return;
    }
    ProcessReference process = candidate.get();
    Optional<Instant> observedStart = process.startInstant();
    if (observedStart.isEmpty() || !locator.startInstant.equals(observedStart.get())) {
      throw new IOException("Interpreter process identity no longer matches");
    }
    // An exec keeps the admitted PID and birth time while replacing the gated shell with the
    // interpreter JVM (and may briefly pass through spark-submit). The exact birth identity is the
    // authority; command-line reconstruction would create an unretirable crash window.
    process.destroyDescendantsForcibly();
    process.destroy();
    long gracefulDeadline = Math.min(
        absoluteDeadlineNanos, saturatingAdd(System.nanoTime(), MAX_GRACEFUL_NANOS));
    if (waitForExit(process, gracefulDeadline)) {
      return;
    }
    if (System.nanoTime() >= absoluteDeadlineNanos) {
      throw new IOException("Interpreter retirement deadline reached");
    }
    process.destroyDescendantsForcibly();
    process.destroyForcibly();
    if (!waitForExit(process, absoluteDeadlineNanos)) {
      throw new IOException("Interpreter process did not stop before deadline");
    }
  }

  private static LocalProcessLocator validateLocalIdentity(
      InterpreterProcessLaunchIdentity identity) throws IOException {
    if (identity == null
        || !InterpreterProcessLaunchIdentity.LOCAL_PROCESS.equals(identity.getProvider())) {
      throw new IOException("Unsupported or missing interpreter retirement provider");
    }
    String[] fields = identity.getLocator().split(":", -1);
    if (fields.length != 4 || !"local".equals(fields[0])) {
      throw new IOException("Interpreter process locator is invalid");
    }
    try {
      long processId = Long.parseLong(fields[1]);
      long epochSecond = Long.parseLong(fields[2]);
      int nano = Integer.parseInt(fields[3]);
      if (processId < 1 || nano < 0 || nano > 999_999_999) {
        throw new NumberFormatException("out of range");
      }
      return new LocalProcessLocator(processId, Instant.ofEpochSecond(epochSecond, nano));
    } catch (RuntimeException e) {
      throw new IOException("Interpreter process locator is invalid", e);
    }
  }

  private static boolean waitForExit(ProcessReference process, long deadlineNanos) {
    while (process.isAlive()) {
      long remaining = deadlineNanos - System.nanoTime();
      if (remaining <= 0) {
        return false;
      }
      LockSupport.parkNanos(Math.min(POLL_NANOS, remaining));
      if (Thread.currentThread().isInterrupted()) {
        return false;
      }
    }
    return true;
  }

  private static long saturatingAdd(long left, long right) {
    long result = left + right;
    return result < left ? Long.MAX_VALUE : result;
  }

  private static final class LocalProcessLocator {
    private final long processId;
    private final Instant startInstant;

    private LocalProcessLocator(long processId, Instant startInstant) {
      this.processId = processId;
      this.startInstant = startInstant;
    }
  }

  private static final class JvmProcessReference implements ProcessReference {
    private final ProcessHandle handle;

    private JvmProcessReference(ProcessHandle handle) {
      this.handle = handle;
    }

    @Override
    public Optional<Instant> startInstant() {
      return handle.info().startInstant();
    }

    @Override
    public boolean isAlive() {
      return handle.isAlive();
    }

    @Override
    public boolean destroy() {
      return handle.destroy();
    }

    @Override
    public boolean destroyForcibly() {
      return handle.destroyForcibly();
    }

    @Override
    public void destroyDescendantsForcibly() {
      try (java.util.stream.Stream<ProcessHandle> descendants = handle.descendants()) {
        descendants.forEach(ProcessHandle::destroyForcibly);
      }
    }
  }
}
