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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InterpreterProcessRetirementServiceTest {

  @Test
  void rejectsExpiredDeadlineBeforeSignallingProcess() {
    FakeProcess process = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    InterpreterProcessRetirementService service = service(process);

    assertThrows(IOException.class,
        () -> service.retire(identity(process.startInstant().orElseThrow()), System.nanoTime()));

    assertFalse(process.destroyed);
    assertFalse(process.destroyedForcibly);
  }

  @Test
  void pidReuseProvesOldGroupTerminalWithoutSignallingReplacement() throws Exception {
    FakeProcess replacement = new FakeProcess(123, Instant.ofEpochSecond(11, 20));
    InterpreterProcessRetirementService service = service(replacement);

    service.retire(identity(Instant.ofEpochSecond(10, 20)), deadline());

    assertFalse(replacement.destroyed);
    assertFalse(replacement.destroyedForcibly);
  }

  @Test
  void gracefulAndForcedRetirementUseOneCallerDeadline() throws Exception {
    FakeProcess process = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    process.exitOnForce = true;
    InterpreterProcessRetirementService service = service(process);

    service.retire(identity(process.startInstant().orElseThrow()), deadline());

    assertFalse(process.destroyed);
    assertTrue(process.destroyedForcibly);
    assertFalse(process.alive);
  }

  @Test
  void termResistantDescendantMustExitBeforeRetirementSucceeds() throws Exception {
    FakeProcess root = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    FakeProcess child = new FakeProcess(124, Instant.ofEpochSecond(10, 21));
    root.descendants.add(child);
    root.exitOnForce = true;
    child.exitOnForce = true;
    InterpreterProcessRetirementService service = service(root, child);

    service.retire(identity(root.startInstant().orElseThrow()), deadline());

    assertTrue(child.destroyed);
    assertTrue(child.destroyedForcibly);
    assertFalse(child.alive);
  }

  @Test
  void descendantAppearingDuringGracefulShutdownIsCapturedAndRetired() throws Exception {
    FakeProcess root = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    FakeProcess child = new FakeProcess(124, Instant.ofEpochSecond(10, 21));
    FakeProcess delayedChild = new FakeProcess(125, Instant.ofEpochSecond(10, 22));
    root.descendants.add(child);
    child.descendantAppearingAfterDestroy = delayedChild;
    child.exitOnForce = true;
    delayedChild.exitOnForce = true;
    root.exitOnForce = true;
    InterpreterProcessRetirementService service = service(root, child, delayedChild);

    service.retire(identity(root.startInstant().orElseThrow()), deadline());

    assertTrue(delayedChild.destroyedForcibly);
    assertFalse(delayedChild.alive);
  }

  @Test
  void liveDescendantAtDeadlineKeepsRetirementPending() {
    FakeProcess root = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    FakeProcess child = new FakeProcess(124, Instant.ofEpochSecond(10, 21));
    root.descendants.add(child);
    InterpreterProcessRetirementService service = service(root, child);

    assertThrows(IOException.class, () -> service.retire(
        identity(root.startInstant().orElseThrow()),
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)));

    assertTrue(child.alive);
    assertFalse(root.destroyedForcibly);
  }

  @Test
  void descendantPidReuseIsNeverSignalledAsPartOfTheOldTree() throws Exception {
    FakeProcess root = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    FakeProcess child = new FakeProcess(124, Instant.ofEpochSecond(10, 21));
    root.descendants.add(child);
    root.exitOnForce = true;
    InterpreterProcessRetirementService service = service(root, child);
    InterpreterProcessRetirementService.PreparedRetirement retirement = service.prepare(
        identity(root.startInstant().orElseThrow()), deadline());

    root.descendants.clear();
    child.start = Instant.ofEpochSecond(11, 21);
    retirement.retire(deadline());

    assertFalse(child.destroyed);
    assertFalse(child.destroyedForcibly);
  }

  @Test
  void reparentedChildRemainingInDurableProcessGroupIsRetired() throws Exception {
    FakeProcess root = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    FakeProcess reparentedChild = new FakeProcess(124, Instant.ofEpochSecond(10, 21));
    root.exitOnForce = true;
    reparentedChild.exitOnForce = true;
    InterpreterProcessRetirementService service = service(root, reparentedChild);

    service.retire(identity(root.startInstant().orElseThrow()), deadline());

    assertTrue(reparentedChild.destroyedForcibly);
    assertFalse(reparentedChild.alive);
  }

  @Test
  void absentLeaderStillRetiresReparentedMemberOfDurableProcessGroup() throws Exception {
    FakeProcess root = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    FakeProcess reparentedChild = new FakeProcess(124, Instant.ofEpochSecond(10, 21));
    root.alive = false;
    reparentedChild.exitOnForce = true;
    InterpreterProcessRetirementService service = service(root, reparentedChild);

    service.retire(identity(root.startInstant().orElseThrow()), deadline());

    assertTrue(reparentedChild.destroyedForcibly);
    assertFalse(reparentedChild.alive);
  }

  @Test
  void emptyDurableProcessGroupProvesTerminalAfterLeaderExit() throws Exception {
    FakeProcess root = new FakeProcess(123, Instant.ofEpochSecond(10, 20));
    root.alive = false;
    InterpreterProcessRetirementService service = service(root);

    service.retire(identity(root.startInstant().orElseThrow()), deadline());

    assertFalse(root.destroyed);
    assertFalse(root.destroyedForcibly);
  }

  private static InterpreterProcessRetirementService service(FakeProcess... processes) {
    Map<Long, FakeProcess> byPid = new java.util.HashMap<>();
    List<Long> groupMembers = new ArrayList<>();
    for (FakeProcess process : processes) {
      byPid.put(process.processId(), process);
      if (process.isAlive()) {
        groupMembers.add(process.processId());
      }
    }
    return new InterpreterProcessRetirementService(
        pid -> Optional.ofNullable(byPid.get(pid)),
        (groupId, absoluteDeadlineNanos) -> {
          List<Long> live = new ArrayList<>();
          for (Long pid : groupMembers) {
            FakeProcess process = byPid.get(pid);
            if (process != null && process.isAlive()) {
              live.add(pid);
            }
          }
          return live;
        });
  }

  private static InterpreterProcessLaunchIdentity identity(Instant start) {
    return new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.LOCAL_PROCESS, "group", "incarnation",
        "local-group:123:" + start.getEpochSecond() + ":" + start.getNano() + ":123");
  }

  private static long deadline() {
    return System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
  }

  private static final class FakeProcess
      implements InterpreterProcessRetirementService.ProcessReference {
    private final long processId;
    private Instant start;
    private final List<InterpreterProcessRetirementService.ProcessReference> descendants =
        new ArrayList<>();
    private boolean alive = true;
    private boolean destroyed;
    private boolean destroyedForcibly;
    private boolean exitOnGraceful;
    private boolean exitOnForce;
    private FakeProcess descendantAppearingAfterDestroy;

    private FakeProcess(long processId, Instant start) {
      this.processId = processId;
      this.start = start;
    }

    @Override
    public long processId() {
      return processId;
    }

    @Override
    public Optional<Instant> startInstant() {
      return Optional.of(start);
    }

    @Override
    public boolean isAlive() {
      return alive;
    }

    @Override
    public boolean destroy() {
      destroyed = true;
      if (descendantAppearingAfterDestroy != null
          && !descendants.contains(descendantAppearingAfterDestroy)) {
        descendants.add(descendantAppearingAfterDestroy);
      }
      if (exitOnGraceful) {
        alive = false;
      }
      return true;
    }

    @Override
    public boolean destroyForcibly() {
      destroyedForcibly = true;
      if (exitOnForce) {
        alive = false;
      }
      return true;
    }

    @Override
    public List<InterpreterProcessRetirementService.ProcessReference> descendants() {
      return new ArrayList<>(descendants);
    }
  }
}
