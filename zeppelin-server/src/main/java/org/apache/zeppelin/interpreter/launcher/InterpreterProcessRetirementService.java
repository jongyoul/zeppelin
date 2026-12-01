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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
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

  interface ProcessGroupAccess {
    List<Long> members(long processGroupId, long absoluteDeadlineNanos) throws IOException;
  }

  private final ProcessAccess processAccess;
  private final ProcessGroupAccess processGroupAccess;

  public InterpreterProcessRetirementService() {
    this(processId -> ProcessHandle.of(processId).map(JvmProcessReference::new),
        new PsProcessGroupAccess());
  }

  InterpreterProcessRetirementService(ProcessAccess processAccess) {
    this(processAccess, new PsProcessGroupAccess());
  }

  InterpreterProcessRetirementService(ProcessAccess processAccess,
                                      ProcessGroupAccess processGroupAccess) {
    this.processAccess = processAccess;
    this.processGroupAccess = processGroupAccess;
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
   * Pins the exact group leader when present and every currently observable group member before
   * any shutdown signal is sent. The returned reservation keeps those native process handles even
   * if the leader exits and group members are subsequently re-parented by the operating system.
   * This does not contain a descendant that creates a different process group/session.
   */
  public PreparedRetirement prepare(
      InterpreterProcessLaunchIdentity identity, long absoluteDeadlineNanos) throws IOException {
    requireRemainingBudget(absoluteDeadlineNanos);
    LocalProcessLocator locator = validateLocalIdentity(identity);
    List<Long> groupMembers = processGroupAccess.members(
        locator.processGroupId, absoluteDeadlineNanos);
    Optional<ProcessReference> candidate = processAccess.find(locator.processId);
    if (candidate.isEmpty() || !candidate.get().isAlive()) {
      if (groupMembers.isEmpty()) {
        return new PreparedRetirement(
            null, locator.processGroupId, true, processAccess, processGroupAccess);
      }
      // The PGID cannot be reused while any member of the old group remains. Pin and retire those
      // re-parented members even though the original leader has already exited.
      PreparedRetirement retirement = new PreparedRetirement(
          null, locator.processGroupId, false, processAccess, processGroupAccess);
      retirement.captureProcesses(absoluteDeadlineNanos);
      return retirement;
    }
    ProcessReference process = candidate.get();
    Optional<Instant> observedStart = process.startInstant();
    if (observedStart.isEmpty() || !locator.startInstant.equals(observedStart.get())) {
      // A PGID cannot be reused until its former group is empty. A different birth identity for
      // the process-group leader therefore proves the recorded group terminal; never signal the
      // replacement incarnation.
      return new PreparedRetirement(
          null, locator.processGroupId, true, processAccess, processGroupAccess);
    }
    if (!groupMembers.contains(locator.processId)) {
      throw new IOException("Interpreter process-group leader left its recorded group");
    }
    PreparedRetirement retirement = new PreparedRetirement(
        process, locator.processGroupId, false, processAccess, processGroupAccess);
    retirement.captureProcesses(absoluteDeadlineNanos);
    return retirement;
  }

  /** One exact local process tree pinned before shutdown and retired within one deadline. */
  public static final class PreparedRetirement {
    private final ProcessReference root;
    private final ProcessIdentity rootIdentity;
    private final long processGroupId;
    private final boolean terminalWithoutSignal;
    private final ProcessAccess processAccess;
    private final ProcessGroupAccess processGroupAccess;
    private final Map<ProcessIdentity, ProcessReference> processes = new LinkedHashMap<>();

    private PreparedRetirement(ProcessReference root,
                               long processGroupId,
                               boolean terminalWithoutSignal,
                               ProcessAccess processAccess,
                               ProcessGroupAccess processGroupAccess) throws IOException {
      this.root = root;
      this.processGroupId = processGroupId;
      this.terminalWithoutSignal = terminalWithoutSignal;
      this.processAccess = processAccess;
      this.processGroupAccess = processGroupAccess;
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
     * returns only after the root and every captured or newly observed group member are dead.
     */
    public void retire(long absoluteDeadlineNanos) throws IOException {
      requireRemainingBudget(absoluteDeadlineNanos);
      if (root == null && terminalWithoutSignal) {
        return;
      }
      // An exec keeps the admitted PID and birth time while replacing the gated shell with the
      // interpreter JVM (and may briefly pass through spark-submit). The exact birth identity is
      // the authority; command-line reconstruction would create an unretirable crash window.
      captureProcesses(absoluteDeadlineNanos);
      long gracefulDeadline = Math.min(
          absoluteDeadlineNanos, saturatingAdd(System.nanoTime(), MAX_GRACEFUL_NANOS));
      if (!retireDescendants(false, gracefulDeadline, absoluteDeadlineNanos)) {
        if (!retireDescendants(true, absoluteDeadlineNanos, absoluteDeadlineNanos)) {
          throw new IOException("Interpreter descendants did not stop before deadline");
        }
      }
      // When present, keep the root alive as the durable process-tree anchor until every known
      // descendant is terminal. When it already exited, the still-live PGID is the anchor. Force
      // the root last and require a final empty-group observation before deleting the ledger.
      if (!forceTreeUntilExit(absoluteDeadlineNanos)) {
        throw new IOException("Interpreter process tree did not stop before deadline");
      }
    }

    private boolean retireDescendants(
        boolean force, long phaseDeadlineNanos, long absoluteDeadlineNanos) throws IOException {
      while (System.nanoTime() < phaseDeadlineNanos) {
        captureProcesses(absoluteDeadlineNanos);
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
          captureProcesses(absoluteDeadlineNanos);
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
        captureProcesses(absoluteDeadlineNanos);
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
          captureProcesses(absoluteDeadlineNanos);
          if (!hasLiveTree() && processGroupAccess.members(
              processGroupId, absoluteDeadlineNanos).isEmpty()) {
            return true;
          }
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

    private void captureProcesses(long absoluteDeadlineNanos) throws IOException {
      int previousSize;
      do {
        requireRemainingBudget(absoluteDeadlineNanos);
        previousSize = processes.size();
        List<Long> observedMembers = processGroupAccess.members(
            processGroupId, absoluteDeadlineNanos);
        Map<Long, ProcessReference> candidates = new LinkedHashMap<>();
        for (Long memberPid : observedMembers) {
          processAccess.find(memberPid).ifPresent(member -> candidates.put(memberPid, member));
        }
        // Re-read membership after pinning ProcessHandles. This prevents signalling a PID that
        // exited and was reused in another process group between ps(1) and ProcessHandle.of().
        List<Long> confirmedMembers = processGroupAccess.members(
            processGroupId, absoluteDeadlineNanos);
        for (Long confirmedPid : confirmedMembers) {
          if (!candidates.containsKey(confirmedPid)) {
            throw new IOException(
                "Interpreter process-group member could not be pinned");
          }
        }
        for (Map.Entry<Long, ProcessReference> candidate : candidates.entrySet()) {
          if (confirmedMembers.contains(candidate.getKey())) {
            remember(candidate.getValue());
          }
        }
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
    if (fields.length != 5 || !"local-group".equals(fields[0])) {
      throw new IOException("Interpreter process locator is invalid");
    }
    try {
      long processId = Long.parseLong(fields[1]);
      long epochSecond = Long.parseLong(fields[2]);
      int nano = Integer.parseInt(fields[3]);
      long processGroupId = Long.parseLong(fields[4]);
      if (processId < 1 || processGroupId != processId
          || nano < 0 || nano > 999_999_999) {
        throw new NumberFormatException("out of range");
      }
      return new LocalProcessLocator(
          processId, Instant.ofEpochSecond(epochSecond, nano), processGroupId);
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
    private final long processGroupId;

    private LocalProcessLocator(long processId, Instant startInstant, long processGroupId) {
      this.processId = processId;
      this.startInstant = startInstant;
      this.processGroupId = processGroupId;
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

  /** Bounded, read-only enumeration of native Unix process-group membership. */
  private static final class PsProcessGroupAccess implements ProcessGroupAccess {
    private static final long MAX_PS_OUTPUT_BYTES = 4L * 1024L * 1024L;

    @Override
    public List<Long> members(long processGroupId, long absoluteDeadlineNanos)
        throws IOException {
      requireRemainingBudget(absoluteDeadlineNanos);
      Path output = Files.createTempFile("zeppelin-process-groups-", ".txt");
      Files.setPosixFilePermissions(output,
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      Process ps = null;
      try {
        Path executable = Path.of("/bin/ps");
        if (!Files.isExecutable(executable)) {
          throw new IOException("Unable to enumerate native process groups");
        }
        ps = new ProcessBuilder(executable.toString(), "-axo", "pid=,pgid=")
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
        long remaining = absoluteDeadlineNanos - System.nanoTime();
        if (remaining <= 0 || !ps.waitFor(remaining, TimeUnit.NANOSECONDS)) {
          ps.destroyForcibly();
          throw new IOException("Native process-group enumeration exceeded deadline");
        }
        if (ps.exitValue() != 0 || Files.size(output) > MAX_PS_OUTPUT_BYTES) {
          throw new IOException("Unable to enumerate native process groups");
        }
        List<Long> members = new ArrayList<>();
        for (String line : Files.readAllLines(output, StandardCharsets.UTF_8)) {
          String[] fields = line.trim().split("\\s+", -1);
          if (fields.length != 2) {
            continue;
          }
          try {
            long pid = Long.parseLong(fields[0]);
            long observedGroup = Long.parseLong(fields[1]);
            if (pid > 0 && observedGroup == processGroupId) {
              members.add(pid);
            }
          } catch (NumberFormatException e) {
            throw new IOException("Native process-group enumeration is malformed", e);
          }
        }
        return members;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while enumerating native process groups", e);
      } finally {
        if (ps != null && ps.isAlive()) {
          ps.destroyForcibly();
        }
        Files.deleteIfExists(output);
      }
    }
  }
}
