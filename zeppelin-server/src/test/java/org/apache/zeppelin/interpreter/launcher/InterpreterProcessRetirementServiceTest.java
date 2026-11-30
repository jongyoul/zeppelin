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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InterpreterProcessRetirementServiceTest {

  @Test
  void rejectsExpiredDeadlineBeforeSignallingProcess() {
    FakeProcess process = new FakeProcess(Instant.ofEpochSecond(10, 20), "group");
    InterpreterProcessRetirementService service =
        new InterpreterProcessRetirementService(pid -> Optional.of(process));

    assertThrows(IOException.class,
        () -> service.retire(identity(process.startInstant().orElseThrow()), System.nanoTime()));

    assertFalse(process.destroyed);
    assertFalse(process.destroyedForcibly);
  }

  @Test
  void rejectsPidReuseWithoutSignallingReplacement() {
    FakeProcess replacement = new FakeProcess(Instant.ofEpochSecond(11, 20), "group");
    InterpreterProcessRetirementService service =
        new InterpreterProcessRetirementService(pid -> Optional.of(replacement));

    assertThrows(IOException.class, () -> service.retire(
        identity(Instant.ofEpochSecond(10, 20)), deadline()));

    assertFalse(replacement.destroyed);
    assertFalse(replacement.destroyedForcibly);
  }

  @Test
  void gracefulAndForcedRetirementUseOneCallerDeadline() throws Exception {
    FakeProcess process = new FakeProcess(Instant.ofEpochSecond(10, 20), "group");
    process.exitOnForce = true;
    InterpreterProcessRetirementService service =
        new InterpreterProcessRetirementService(pid -> Optional.of(process));

    service.retire(identity(process.startInstant().orElseThrow()), deadline());

    assertTrue(process.destroyed);
    assertTrue(process.destroyedForcibly);
    assertTrue(process.descendantsDestroyedForcibly);
    assertFalse(process.alive);
  }

  private static InterpreterProcessLaunchIdentity identity(Instant start) {
    return new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.LOCAL_PROCESS, "group", "incarnation",
        "local:123:" + start.getEpochSecond() + ":" + start.getNano());
  }

  private static long deadline() {
    return System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
  }

  private static final class FakeProcess
      implements InterpreterProcessRetirementService.ProcessReference {
    private final Instant start;
    private final String group;
    private boolean alive = true;
    private boolean destroyed;
    private boolean destroyedForcibly;
    private boolean descendantsDestroyedForcibly;
    private boolean exitOnForce;

    private FakeProcess(Instant start, String group) {
      this.start = start;
      this.group = group;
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
    public void destroyDescendantsForcibly() {
      descendantsDestroyedForcibly = true;
    }
  }
}
