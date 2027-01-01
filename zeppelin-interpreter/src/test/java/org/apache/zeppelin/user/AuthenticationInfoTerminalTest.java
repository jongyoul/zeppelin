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

package org.apache.zeppelin.user;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class AuthenticationInfoTerminalTest {
  @Test
  void terminalExecutionIdentitySurvivesServerToInterpreterSerialization() {
    AuthenticationInfo original = new AuthenticationInfo("user");
    original.setTerminalAuthorizationId("authorization");
    original.setTerminalExecutionGeneration("execution");
    original.setTerminalSessionGeneration("terminal-session");
    original.setTerminalInterpreterProcessId("process");
    original.setTerminalInterpreterSessionId("interpreter-session");
    original.setTerminalInterpreterProtocolId("terminal-auth-v2:process-protocol");
    original.setTerminalServerGeneration("server-generation");
    original.setTerminalRoleFingerprint("role-fingerprint");
    original.setTerminalControlLeaseKey("control-lease-key");
    original.setTerminalControlLeaseSequence(17);

    AuthenticationInfo restored = AuthenticationInfo.fromJson(original.toJson());

    assertEquals("authorization", restored.getTerminalAuthorizationId());
    assertEquals("execution", restored.getTerminalExecutionGeneration());
    assertEquals("terminal-session", restored.getTerminalSessionGeneration());
    assertEquals("process", restored.getTerminalInterpreterProcessId());
    assertEquals("interpreter-session", restored.getTerminalInterpreterSessionId());
    assertEquals(
        "terminal-auth-v2:process-protocol", restored.getTerminalInterpreterProtocolId());
    assertEquals("server-generation", restored.getTerminalServerGeneration());
    assertEquals("role-fingerprint", restored.getTerminalRoleFingerprint());
    assertEquals("control-lease-key", restored.getTerminalControlLeaseKey());
    assertEquals(17, restored.getTerminalControlLeaseSequence());
  }
}
