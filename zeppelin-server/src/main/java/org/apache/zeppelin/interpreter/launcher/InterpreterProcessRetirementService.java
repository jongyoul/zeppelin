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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    long processId();

    Optional<Instant> startInstant();

    boolean isAlive();

    boolean destroy();

    boolean destroyForcibly();

    default List<ProcessReference> descendants() {
      return List.of();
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
    prepare(identity, absoluteDeadlineNanos).retire(absoluteDeadlineNanos);
  }

  /**
   * Pins the exact root and every currently observable descendant before any shutdown signal is
   * sent. The returned reservation keeps those native process handles even if the root exits and
   * the descendants are subsequently re-parented by the operating system.
   */
  public PreparedRetirement prepare(
      InterpreterProcessLaunchIdentity identity, long absoluteDeadlineNanos) throws IOException {
    requireRemainingBudget(absoluteDeadlineNanos);
    LocalProcessLocator locator = validateLocalIdentity(identity);
    Optional<ProcessReference> candidate = processAccess.find(locator.processId);
    if (candidate.isEmpty() || !candidate.get().isAlive()) {
      return new PreparedRetirement(null);
    }
    ProcessReference process = candidate.get();
    Optional<Instant> observedStart = process.startInstant();
    if (observedStart.isEmpty() || !locator.startInstant.equals(observedStart.get())) {
      throw new IOException("Interpreter process identity no longer matches");
    }
    PreparedRetirement retirement = new PreparedRetirement(process);
    retirement.captureDescendants(absoluteDeadlineNanos);
    return retirement;
  }

  /** One exact local process tree pinned before shutdown and retired within one deadline. */
  public static final class PreparedRetirement {
    private final ProcessReference root;
    private final ProcessIdentity rootIdentity;
    private final Map<ProcessIdentity, ProcessReference> processes = new LinkedHashMap<>();

    private PreparedRetirement(ProcessReference root) throws IOException {
      this.root = root;
      ProcessIdentity observedRoot = root == null ? null : remember(root);
      if (root != null && observedRoot == null) {
        throw new IOException("Interpreter root exited before its process tree was pinned");
      }
      this.rootIdentity = observedRoot;
    }

    /** Whether the exact root was still live and could be pinned before shutdown. */
    public boolean hasObservedRoot() {
      return root != null;
    }

    /**
     * Sends graceful and forceful termination inside the caller's single absolute deadline, then
     * returns only after the root and every captured or newly observed descendant are dead.
     */
    public void retire(long absoluteDeadlineNanos) throws IOException {
      requireRemainingBudget(absoluteDeadlineNanos);
      if (root == null) {
        return;
      }
      // An exec keeps the admitted PID and birth time while replacing the gated shell with the
      // interpreter JVM (and may briefly pass through spark-submit). The exact birth identity is
      // the authority; command-line reconstruction would create an unretirable crash window.
      captureDescendants(absoluteDeadlineNanos);
      long gracefulDeadline = Math.min(
          absoluteDeadlineNanos, saturatingAdd(System.nanoTime(), MAX_GRACEFUL_NANOS));
      if (!retireDescendants(false, gracefulDeadline, absoluteDeadlineNanos)) {
        if (!retireDescendants(true, absoluteDeadlineNanos, absoluteDeadlineNanos)) {
          throw new IOException("Interpreter descendants did not stop before deadline");
        }
      }
      // Keep the root alive as the durable process-tree anchor until every known descendant is
      // terminal. Force the root last so a resistant child can never outlive the only locator in
      // the recovery ledger.
      if (!forceTreeUntilExit(absoluteDeadlineNanos)) {
        throw new IOException("Interpreter process tree did not stop before deadline");
      }
    }

    private boolean retireDescendants(
        boolean force, long phaseDeadlineNanos, long absoluteDeadlineNanos) throws IOException {
      while (System.nanoTime() < phaseDeadlineNanos) {
        captureDescendants(absoluteDeadlineNanos);
        boolean live = false;
        List<Map.Entry<ProcessIdentity, ProcessReference>> snapshot =
            new ArrayList<>(processes.entrySet());
        for (int index = snapshot.size() - 1; index >= 0; index--) {
          Map.Entry<ProcessIdentity, ProcessReference> tracked = snapshot.get(index);
          if (tracked.getKey().equals(rootIdentity)
              || !isExactAlive(tracked.getKey(), tracked.getValue())) {
            continue;
          }
          live = true;
          if (force) {
            tracked.getValue().destroyForcibly();
          } else {
            tracked.getValue().destroy();
          }
          captureDescendants(absoluteDeadlineNanos);
        }
        if (!live || !hasLiveDescendants()) {
          return true;
        }
        long remaining = phaseDeadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          return false;
        }
        LockSupport.parkNanos(Math.min(POLL_NANOS, remaining));
        if (Thread.currentThread().isInterrupted()) {
          throw new IOException("Interrupted while retiring interpreter descendants");
        }
      }
      return false;
    }

    private boolean forceTreeUntilExit(long absoluteDeadlineNanos) throws IOException {
      while (System.nanoTime() < absoluteDeadlineNanos) {
        captureDescendants(absoluteDeadlineNanos);
        List<Map.Entry<ProcessIdentity, ProcessReference>> snapshot =
            new ArrayList<>(processes.entrySet());
        boolean live = false;
        // LinkedHashMap contains the root first. Reverse iteration forces descendants first and
        // the root last; any newly observed child is forced on the next bounded iteration.
        for (int index = snapshot.size() - 1; index >= 0; index--) {
          Map.Entry<ProcessIdentity, ProcessReference> tracked = snapshot.get(index);
          if (isExactAlive(tracked.getKey(), tracked.getValue())) {
            live = true;
            tracked.getValue().destroyForcibly();
          }
        }
        if (!live || !hasLiveTree()) {
          return true;
        }
        long remaining = absoluteDeadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          return false;
        }
        LockSupport.parkNanos(Math.min(POLL_NANOS, remaining));
        if (Thread.currentThread().isInterrupted()) {
          throw new IOException("Interrupted while retiring interpreter process tree");
        }
      }
      return false;
    }

    private boolean hasLiveDescendants() throws IOException {
      for (Map.Entry<ProcessIdentity, ProcessReference> tracked : processes.entrySet()) {
        if (!tracked.getKey().equals(rootIdentity)
            && isExactAlive(tracked.getKey(), tracked.getValue())) {
          return true;
        }
      }
      return false;
    }

    private boolean hasLiveTree() throws IOException {
      for (Map.Entry<ProcessIdentity, ProcessReference> tracked : processes.entrySet()) {
        if (isExactAlive(tracked.getKey(), tracked.getValue())) {
          return true;
        }
      }
      return false;
    }

    private void captureDescendants(long absoluteDeadlineNanos) throws IOException {
      if (root == null) {
        return;
      }
      int previousSize;
      do {
        requireRemainingBudget(absoluteDeadlineNanos);
        previousSize = processes.size();
        for (Map.Entry<ProcessIdentity, ProcessReference> tracked :
            new ArrayList<>(processes.entrySet())) {
          ProcessReference process = tracked.getValue();
          if (isExactAlive(tracked.getKey(), process)) {
            for (ProcessReference descendant : process.descendants()) {
              remember(descendant);
            }
          }
        }
      } while (processes.size() > previousSize);
    }

    private ProcessIdentity remember(ProcessReference process) throws IOException {
      Optional<Instant> start = process.startInstant();
      if (process.processId() < 1) {
        throw new IOException("Interpreter descendant birth identity is unavailable");
      }
      if (start.isEmpty() && !process.isAlive()) {
        return null;
      }
      if (start.isEmpty()) {
        throw new IOException("Interpreter descendant birth identity is unavailable");
      }
      ProcessIdentity identity = new ProcessIdentity(process.processId(), start.get());
      processes.putIfAbsent(identity, process);
      return identity;
    }

    private boolean isExactAlive(ProcessIdentity identity, ProcessReference process)
        throws IOException {
      if (!process.isAlive()) {
        return false;
      }
      Optional<Instant> observedStart = process.startInstant();
      if (observedStart.isEmpty()) {
        throw new IOException("Interpreter process birth identity became unavailable");
      }
      // The admitted process is terminal if its PID has been reused. Never signal the replacement.
      return identity.startInstant.equals(observedStart.get());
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

  private static long saturatingAdd(long left, long right) {
    long result = left + right;
    return result < left ? Long.MAX_VALUE : result;
  }

  private static void requireRemainingBudget(long absoluteDeadlineNanos) throws IOException {
    if (System.nanoTime() >= absoluteDeadlineNanos) {
      throw new IOException("Interpreter retirement deadline reached");
    }
  }

  private static final class LocalProcessLocator {
    private final long processId;
    private final Instant startInstant;

    private LocalProcessLocator(long processId, Instant startInstant) {
      this.processId = processId;
      this.startInstant = startInstant;
    }
  }

  private static final class ProcessIdentity {
    private final long processId;
    private final Instant startInstant;

    private ProcessIdentity(long processId, Instant startInstant) {
      this.processId = processId;
      this.startInstant = startInstant;
    }

    @Override
    public boolean equals(Object value) {
      if (!(value instanceof ProcessIdentity)) {
        return false;
      }
      ProcessIdentity other = (ProcessIdentity) value;
      return processId == other.processId && startInstant.equals(other.startInstant);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(processId) + startInstant.hashCode();
    }
  }

  private static final class JvmProcessReference implements ProcessReference {
    private final ProcessHandle handle;

    private JvmProcessReference(ProcessHandle handle) {
      this.handle = handle;
    }

    @Override
    public long processId() {
      return handle.pid();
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
    public List<ProcessReference> descendants() {
      try (java.util.stream.Stream<ProcessHandle> descendants = handle.descendants()) {
        List<ProcessReference> references = new ArrayList<>();
        descendants.map(JvmProcessReference::new).forEach(references::add);
        return references;
      }
    }
  }
}
