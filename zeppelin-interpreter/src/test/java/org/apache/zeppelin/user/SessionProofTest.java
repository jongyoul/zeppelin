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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SessionProofTest {
  @Test
  void generatedKeysAreRandomAndUrlSafe() {
    String first = SessionProof.generateKey();
    String second = SessionProof.generateKey();

    assertTrue(first.matches("[A-Za-z0-9_-]{43}"));
    assertNotEquals(first, second);
  }

  @Test
  void proofIsDeterministicAndUrlSafe() {
    String proof = SessionProof.create(
        "ticket", "terminal-websocket-v1", "challenge", "note", "paragraph", "user");

    assertEquals(proof, SessionProof.create(
        "ticket", "terminal-websocket-v1", "challenge", "note", "paragraph", "user"));
    assertTrue(proof.matches("[A-Za-z0-9_-]{43}"));
  }

  @Test
  void keyPurposeAndContextAreBoundIntoProof() {
    String proof = SessionProof.create(
        "ticket", "terminal-websocket-v1", "challenge", "note", "paragraph", "user");

    assertNotEquals(proof, SessionProof.create(
        "other-ticket", "terminal-websocket-v1", "challenge", "note", "paragraph", "user"));
    assertNotEquals(proof, SessionProof.create(
        "ticket", "other-purpose", "challenge", "note", "paragraph", "user"));
    assertNotEquals(proof, SessionProof.create(
        "ticket", "terminal-websocket-v1", "challenge", "other-note", "paragraph", "user"));
    assertNotEquals(proof, SessionProof.create(
        "ticket", "terminal-websocket-v1", "challenge", "note", "paragraph", "other-user"));
  }

  @Test
  void missingSecretOrContextFailsClosed() {
    assertThrows(IllegalArgumentException.class,
        () -> SessionProof.create(null, "purpose", "context"));
    assertThrows(IllegalArgumentException.class,
        () -> SessionProof.create("ticket", "purpose", (String) null));
  }

  @Test
  void terminalProtocolAckBindsExactExecutionAndInterpreterProcess() {
    AuthenticationInfo authenticationInfo = terminalAuthentication();
    String acknowledgment = SessionProof.createTerminalProtocolAck(
        authenticationInfo, "note", "paragraph");

    assertTrue(SessionProof.verifiesTerminalProtocolAck(
        acknowledgment, authenticationInfo, "note", "paragraph"));
    authenticationInfo.setTerminalInterpreterProtocolId("terminal-auth-v2:replacement");
    assertFalse(SessionProof.verifiesTerminalProtocolAck(
        acknowledgment, authenticationInfo, "note", "paragraph"));
  }

  @Test
  void interpreterRegistrationProofBindsGroupAndEndpoint() {
    String key = SessionProof.generateKey();
    String proof = SessionProof.createInterpreterRegistrationProof(
        key, "group", "host-a", 1234);
    String identity = SessionProof.authenticatedInterpreterGroupId("group", proof);

    assertEquals("group", SessionProof.interpreterGroupIdFromRegistration(identity));
    assertEquals(proof, SessionProof.proofFromInterpreterRegistration(identity));
    assertTrue(SessionProof.verifiesInterpreterRegistrationProof(
        proof, key, "group", "host-a", 1234));
    assertFalse(SessionProof.verifiesInterpreterRegistrationProof(
        proof, key, "group", "host-b", 1234));
    assertEquals("legacy.group.id",
        SessionProof.interpreterGroupIdFromRegistration("legacy.group.id"));
    assertEquals(null, SessionProof.proofFromInterpreterRegistration("legacy.group.id"));
  }

  private AuthenticationInfo terminalAuthentication() {
    AuthenticationInfo authenticationInfo = new AuthenticationInfo("user");
    authenticationInfo.setExecutionProofKey("proof-key");
    authenticationInfo.setTerminalAuthorizationId("authorization");
    authenticationInfo.setTerminalExecutionGeneration("execution");
    authenticationInfo.setTerminalSessionGeneration("terminal-session");
    authenticationInfo.setTerminalInterpreterProcessId("process");
    authenticationInfo.setTerminalInterpreterSessionId("interpreter-session");
    authenticationInfo.setTerminalInterpreterProtocolId("terminal-auth-v2:process-protocol");
    authenticationInfo.setTerminalServerGeneration("server");
    return authenticationInfo;
  }
}
