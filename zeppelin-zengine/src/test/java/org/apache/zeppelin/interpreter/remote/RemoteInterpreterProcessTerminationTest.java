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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RemoteInterpreterProcessTerminationTest {

  @Test
  void exactCrashDeathDoesNotRequireCleanShutdownReceipt() {
    RemoteInterpreterProcess.TerminalTerminationResult result =
        new RemoteInterpreterProcess.TerminalTerminationResult(
            false, false, false, true, true);

    assertTrue(result.isCrashDeathConfirmed());
    assertTrue(result.isConfirmed());
  }

  @Test
  void reusedEndpointIsNeverSentShutdownBeforeExactIdentityProof() {
    ProbeProcess process = new ProbeProcess(false);
    process.markTerminalProtocolVerified("terminal-auth-v2:original-process");

    RemoteInterpreterProcess.TerminalTerminationResult result =
        process.terminateTerminalProcess(false, () -> { }, 1);

    assertEquals(0, process.mutatingRpcCalls);
    assertFalse(result.isShutdownAcknowledged());
    assertFalse(result.isConfirmed());
  }

  @Test
  void missingProcessIdentityAlsoForbidsShutdownRpc() {
    ProbeProcess process = new ProbeProcess(false);

    process.terminateTerminalProcess(false, () -> { }, 1);

    assertEquals(0, process.mutatingRpcCalls);
  }

  private static final class ProbeProcess extends RemoteInterpreterProcess {
    private final boolean exactEndpoint;
    private int mutatingRpcCalls;

    ProbeProcess(boolean exactEndpoint) {
      super(1, 1, "event", 1);
      this.exactEndpoint = exactEndpoint;
    }

    @Override
    protected void shutdownExactTerminalEndpoint() {
      if (!exactEndpoint) {
        throw new IllegalStateException("endpoint identity mismatch");
      }
      mutatingRpcCalls++;
    }

    @Override
    public String getHost() {
      return null;
    }

    @Override
    public int getPort() {
      return -1;
    }

    @Override
    public String getInterpreterSettingName() {
      return "setting";
    }

    @Override
    public String getInterpreterGroupId() {
      return "group";
    }

    @Override
    public void start(String userName) {
    }

    @Override
    public void stop() {
    }

    @Override
    public boolean isAlive() {
      return false;
    }

    @Override
    public boolean isRunning() {
      return false;
    }

    @Override
    public void processStarted(int port, String host) {
    }

    @Override
    public String getErrorMessage() {
      return null;
    }
  }
}
