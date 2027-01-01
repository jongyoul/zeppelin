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

package org.apache.zeppelin.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.transport.TSocket;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterServer;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterUtils;
import org.apache.zeppelin.interpreter.thrift.InterpreterCompletion;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterContext;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterService;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.Test;

class TerminalInterpreterThriftProtocolTest {

  @Test
  void remoteServerAndTerminalInterpreterProduceExecutionBoundAcknowledgment() throws Exception {
    int eventPort = RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces();
    RemoteInterpreterServer server = new RemoteInterpreterServer(
        "localhost", eventPort, ":", "group", true);
    server.start();
    long deadline = System.currentTimeMillis() + 10_000;
    while (!server.isRunning() && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(server.isRunning());

    try (TSocket transport = new TSocket("localhost", server.getPort())) {
      transport.open();
      RemoteInterpreterService.Client client =
          new RemoteInterpreterService.Client(new TBinaryProtocol(transport));
      client.init(new HashMap<>());
      client.createInterpreter(
          "group", "session", TerminalInterpreter.class.getName(),
          Collections.emptyMap(), "alice");
      String protocolIdentity = client.getStatus(
          AuthenticationInfo.TERMINAL_PROTOCOL_STATUS_SESSION,
          AuthenticationInfo.TERMINAL_PROTOCOL_STATUS_JOB);
      AuthenticationInfo authentication = terminalAuthentication(protocolIdentity);
      RemoteInterpreterContext context = new RemoteInterpreterContext();
      context.setNoteId("note");
      context.setParagraphId("paragraph");
      context.setAuthenticationInfo(authentication.toJson());
      context.setConfig("{}");
      context.setGui("{}");
      context.setNoteGui("{}");
      context.setLocalProperties(new HashMap<>());

      List<InterpreterCompletion> acknowledgment = client.completion(
          "session", TerminalInterpreter.class.getName(),
          AuthenticationInfo.TERMINAL_PROTOCOL_PROBE, 0, context);

      assertEquals(1, acknowledgment.size());
      assertTrue(SessionProof.verifiesTerminalProtocolAck(
          acknowledgment.get(0).getValue(), authentication, "note", "paragraph"));
      client.shutdown();
    } finally {
      if (server.isRunning()) {
        server.shutdown();
      }
      server.join(10_000);
    }
  }

  private AuthenticationInfo terminalAuthentication(String protocolIdentity) {
    AuthenticationInfo authentication = new AuthenticationInfo("alice");
    authentication.setExecutionProofKey(SessionProof.generateKey());
    authentication.setTerminalAuthorizationId("authorization");
    authentication.setTerminalExecutionGeneration("execution");
    authentication.setTerminalSessionGeneration("terminal-session");
    authentication.setTerminalInterpreterProcessId("process");
    authentication.setTerminalInterpreterSessionId("interpreter-session");
    authentication.setTerminalInterpreterProtocolId(protocolIdentity);
    authentication.setTerminalServerGeneration("server");
    return authentication;
  }
}
