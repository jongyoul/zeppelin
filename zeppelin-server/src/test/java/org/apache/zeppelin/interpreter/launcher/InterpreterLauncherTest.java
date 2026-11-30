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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.junit.jupiter.api.Test;

public class InterpreterLauncherTest {

  @Test
  public void testEscapeSpecialCharacters() {
    String cmd = "{}.";
    assertEquals("\\{\\}\\.", InterpreterLauncher.escapeSpecialCharacter(cmd));
  }

  @Test
  void wrongProviderAuthorityFailsBeforeRetirementAdapterDispatch() {
    ProbeLauncher launcher = new ProbeLauncher();
    String persisted = InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.LOCAL_PROCESS, "host-a");
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.LOCAL_PROCESS,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "local:1234:5678:900",
        persisted);

    assertThrows(IOException.class, () -> launcher.retireRecoveredProcess(
        identity, System.nanoTime() + 1_000_000));
  }

  private static final class ProbeLauncher extends InterpreterLauncher {
    private ProbeLauncher() {
      super(ZeppelinConfiguration.load(), null);
    }

    @Override
    public InterpreterClient launchDirectly(InterpreterLaunchContext context) {
      throw new UnsupportedOperationException();
    }
  }
}
