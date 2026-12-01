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
package org.apache.zeppelin.interpreter.util;

import org.apache.commons.exec.CommandLine;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessLauncherIdentityTest {

  @Test
  void exactLocalIdentityUsesPidAndBirthWithoutLauncherAncestry() {
    ProcessHandle current = ProcessHandle.current();
    Instant start = current.info().startInstant().orElseThrow();
    String identity = "local:" + current.pid() + ":"
        + start.getEpochSecond() + ":" + start.getNano();
    TestProcessLauncher launcher = new TestProcessLauncher();

    assertTrue(launcher.isExactProcessIdentityCurrent(identity));
    assertFalse(launcher.isExactProcessIdentityCurrent(
        "local:" + current.pid() + ":" + start.minusSeconds(1).getEpochSecond()
            + ":" + start.getNano()));
    assertFalse(launcher.isExactProcessIdentityCurrent("local-group:1:2:3:1"));
  }

  @Test
  void exactLiveProcessCannotBeReportedTerminalAtDeadline() {
    ProcessHandle current = ProcessHandle.current();
    Instant start = current.info().startInstant().orElseThrow();
    String identity = "local:" + current.pid() + ":"
        + start.getEpochSecond() + ":" + start.getNano();

    assertThrows(IOException.class, () -> new TestProcessLauncher()
        .waitForExactProcessIdentityTerminationUntil(identity, System.nanoTime()));
  }

  private static final class TestProcessLauncher extends ProcessLauncher {
    private TestProcessLauncher() {
      super(CommandLine.parse("java -version"), Collections.emptyMap());
    }

    @Override
    public void waitForReady(int timeout) {
    }
  }
}
