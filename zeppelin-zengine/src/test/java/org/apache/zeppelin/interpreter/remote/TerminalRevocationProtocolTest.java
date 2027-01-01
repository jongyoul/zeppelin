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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;

import org.apache.zeppelin.interpreter.Interpreter;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.interpreter.InterpreterException;
import org.apache.zeppelin.interpreter.ManagedInterpreterGroup;
import org.apache.zeppelin.interpreter.thrift.InterpreterCompletion;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.Test;

class TerminalRevocationProtocolTest {
  private static final String SESSION_ID = "interpreter-session";
  private static final String PROCESS_ID = "process-generation";
  private static final String PROTOCOL_ID =
      AuthenticationInfo.TERMINAL_PROTOCOL_VERSION + ":remote-process";

  @Test
  void exactProcessAndTerminalCapabilityIsRequiredBeforeInterpretation() throws Exception {
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(process.getProcessIdentity()).thenReturn(PROCESS_ID);
    when(process.isAuthenticatedRegistrationComplete()).thenReturn(true);
    when(process.isRunning()).thenReturn(true);
    when(process.queryTerminalProtocolIdentity()).thenReturn(PROTOCOL_ID);
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    when(group.persistTerminalProtocolCapability(process)).thenReturn(true);
    RemoteInterpreter interpreter = interpreter(group, process);
    InterpreterContext context = terminalContext();
    context.getAuthenticationInfo().setTerminalInterpreterProtocolId(PROTOCOL_ID);
    String acknowledgment = SessionProof.createTerminalProtocolAck(
        context.getAuthenticationInfo(), context.getNoteId(), context.getParagraphId());
    when(process.callRemoteFunction(any())).thenReturn(List.of(new InterpreterCompletion(
        AuthenticationInfo.TERMINAL_PROTOCOL_VERSION,
        acknowledgment,
        AuthenticationInfo.TERMINAL_PROTOCOL_PROBE_META)));

    interpreter.verifyTerminalProtocolCapability(process, context);

    verify(process).markTerminalProtocolVerified(PROTOCOL_ID);
    verify(group).persistTerminalProtocolCapability(process);
    verify(group, never()).stopInterpreterProcess(any());
  }

  @Test
  void legacyTerminalWithoutCapabilityAckIsStoppedBeforeInterpretation() throws Exception {
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(process.getProcessIdentity()).thenReturn(PROCESS_ID);
    when(process.isAuthenticatedRegistrationComplete()).thenReturn(true);
    when(process.isRunning()).thenReturn(true);
    when(process.queryTerminalProtocolIdentity()).thenReturn(PROTOCOL_ID);
    when(process.callRemoteFunction(any())).thenReturn(List.of());
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    when(group.stopInterpreterProcess(process)).thenReturn(true);
    RemoteInterpreter interpreter = interpreter(group, process);

    assertThrows(InterpreterException.class,
        () -> interpreter.interpret("terminal", terminalContext()));

    verify(group).stopInterpreterProcess(process);
    assertNull(process(interpreter));
  }

  @Test
  void transportFailureStopsOnlyTheExactInterpreterProcess() throws Exception {
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(process.getProcessIdentity()).thenReturn(PROCESS_ID);
    when(process.isRunning()).thenReturn(false);
    doThrow(new RuntimeException("transport lost"))
        .when(process).callRemoteFunction(any());
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    when(group.stopInterpreterProcess(process)).thenReturn(true);
    RemoteInterpreter interpreter = interpreter(group, process);

    interpreter.cancel(revocationContext(PROCESS_ID, SESSION_ID));

    verify(group).stopInterpreterProcess(process);
    assertNull(process(interpreter));
  }

  @Test
  void delayedRevocationForOldProcessCannotStopReplacementProcess() throws Exception {
    RemoteInterpreterProcess replacement = mock(RemoteInterpreterProcess.class);
    when(replacement.getProcessIdentity()).thenReturn("replacement-process");
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    RemoteInterpreter interpreter = interpreter(group, replacement);

    interpreter.cancel(revocationContext(PROCESS_ID, SESSION_ID));

    verify(replacement, never()).callRemoteFunction(any());
    verify(group, never()).stopInterpreterProcess(any());
    assertFalse(interpreter.isTerminalExecutionCurrent(
        revocationContext(PROCESS_ID, SESSION_ID).getAuthenticationInfo()));
  }

  @Test
  void leaseTransportFailureStopsTheExactInterpreterProcess() throws Exception {
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(process.getProcessIdentity()).thenReturn(PROCESS_ID);
    when(process.isRunning()).thenReturn(false);
    doThrow(new RuntimeException("transport lost"))
        .when(process).callRemoteFunction(any());
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    when(group.stopInterpreterProcess(process)).thenReturn(true);
    RemoteInterpreter interpreter = interpreter(group, process);

    interpreter.cancel(leaseContext(PROCESS_ID, SESSION_ID));

    verify(group).stopInterpreterProcess(process);
    assertNull(process(interpreter));
  }

  @Test
  void delayedLeaseForOldProcessCannotReachReplacementProcess() throws Exception {
    RemoteInterpreterProcess replacement = mock(RemoteInterpreterProcess.class);
    when(replacement.getProcessIdentity()).thenReturn("replacement-process");
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    RemoteInterpreter interpreter = interpreter(group, replacement);

    interpreter.cancel(leaseContext(PROCESS_ID, SESSION_ID));

    verify(replacement, never()).callRemoteFunction(any());
    verify(group, never()).stopInterpreterProcess(any());
  }

  private RemoteInterpreter interpreter(
      ManagedInterpreterGroup group, RemoteInterpreterProcess process) throws Exception {
    RemoteInterpreter interpreter = new RemoteInterpreter(
        new Properties(), SESSION_ID,
        "org.apache.zeppelin.shell.TerminalInterpreter", "user", null);
    interpreter.setInterpreterGroup(group);
    Field field = RemoteInterpreter.class.getDeclaredField("interpreterProcess");
    field.setAccessible(true);
    field.set(interpreter, process);
    Field formType = RemoteInterpreter.class.getDeclaredField("formType");
    formType.setAccessible(true);
    formType.set(interpreter, Interpreter.FormType.SIMPLE);
    return interpreter;
  }

  private RemoteInterpreterProcess process(RemoteInterpreter interpreter) throws Exception {
    Field field = RemoteInterpreter.class.getDeclaredField("interpreterProcess");
    field.setAccessible(true);
    return (RemoteInterpreterProcess) field.get(interpreter);
  }

  private InterpreterContext revocationContext(String processId, String interpreterSessionId) {
    return controlContext(
        processId, interpreterSessionId,
        AuthenticationInfo.TERMINAL_REVOCATION_LOCAL_PROPERTY,
        AuthenticationInfo.TERMINAL_REVOCATION_VERSION);
  }

  private InterpreterContext leaseContext(String processId, String interpreterSessionId) {
    return controlContext(
        processId, interpreterSessionId,
        AuthenticationInfo.TERMINAL_LEASE_RENEWAL_LOCAL_PROPERTY,
        AuthenticationInfo.TERMINAL_LEASE_VERSION);
  }

  private InterpreterContext controlContext(
      String processId, String interpreterSessionId, String property, String value) {
    AuthenticationInfo authenticationInfo = new AuthenticationInfo("user");
    authenticationInfo.setTerminalInterpreterProcessId(processId);
    authenticationInfo.setTerminalInterpreterSessionId(interpreterSessionId);
    HashMap<String, String> localProperties = new HashMap<>();
    localProperties.put(property, value);
    return InterpreterContext.builder()
        .setNoteId("note")
        .setParagraphId("paragraph")
        .setAuthenticationInfo(authenticationInfo)
        .setLocalProperties(localProperties)
        .build();
  }

  private InterpreterContext terminalContext() {
    AuthenticationInfo authenticationInfo = new AuthenticationInfo("user");
    authenticationInfo.setExecutionProofKey("proof-key");
    authenticationInfo.setTerminalAuthorizationId("authorization");
    authenticationInfo.setTerminalExecutionGeneration("execution");
    authenticationInfo.setTerminalSessionGeneration("terminal-session");
    authenticationInfo.setTerminalInterpreterProcessId(PROCESS_ID);
    authenticationInfo.setTerminalInterpreterSessionId(SESSION_ID);
    authenticationInfo.setTerminalServerGeneration("server");
    return InterpreterContext.builder()
        .setNoteId("note")
        .setParagraphId("paragraph")
        .setAuthenticationInfo(authenticationInfo)
        .setLocalProperties(new HashMap<>())
        .build();
  }
}
