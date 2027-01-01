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

package org.apache.zeppelin.rest;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.util.EntityUtils;
import org.apache.zeppelin.MiniZeppelinServer;
import org.apache.zeppelin.interpreter.Interpreter;
import org.apache.zeppelin.notebook.LiveTerminalExecutionRegistry;
import org.apache.zeppelin.notebook.Notebook;
import org.apache.zeppelin.notebook.Paragraph;
import org.apache.zeppelin.ticket.TicketContainer;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NotebookAnonymousTerminalRestApiTest extends AbstractTestRestApi {
  private static MiniZeppelinServer server;
  private Notebook notebook;

  @BeforeAll
  static void startServer() throws Exception {
    server = new MiniZeppelinServer(NotebookAnonymousTerminalRestApiTest.class.getSimpleName());
    server.start();
  }

  @AfterAll
  static void stopServer() throws Exception {
    server.destroy();
  }

  @BeforeEach
  void setUp() {
    notebook = server.getService(Notebook.class);
    zConf = server.getZeppelinConfiguration();
  }

  @Test
  void anonymousModeIssuesExecutionBoundTerminalProofWithoutShiroSession() throws Exception {
    String noteId = notebook.createNote("/anonymous-terminal", AuthenticationInfo.ANONYMOUS);
    Paragraph paragraph = notebook.processNote(noteId,
        note -> note.insertNewParagraph(0, AuthenticationInfo.ANONYMOUS));
    String challenge = SessionProof.generateKey();
    String proofKey = SessionProof.generateKey();
    AuthenticationInfo authenticationInfo = terminalAuthentication(challenge, proofKey);
    setTerminalExecution(paragraph, authenticationInfo);
    String endpoint = "/notebook/" + noteId + "/paragraph/" + paragraph.getId()
        + "/terminal-auth";

    try (CloseableHttpResponse response = httpPost(
        endpoint, "{\"challenge\":\"" + challenge + "\"}")) {
      assertThat("anonymous terminal proof", response, isAllowed());
      Map<String, Object> payload = new Gson().fromJson(
          EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8),
          new TypeToken<Map<String, Object>>() { }.getType());
      assertEquals(
          SessionProof.createTerminalProof(
              proofKey, challenge, noteId, paragraph.getId(), "anonymous"),
          payload.get("body"));
    } finally {
      notebook.removeNote(noteId, AuthenticationInfo.ANONYMOUS);
    }
  }

  private AuthenticationInfo terminalAuthentication(String challenge, String proofKey) {
    TicketContainer.Entry ticket = TicketContainer.ANONYMOUS_ENTRY;
    AuthenticationInfo authenticationInfo = new AuthenticationInfo(
        "anonymous", ticket.getRoles(), ticket.getTicket());
    authenticationInfo.setExecutionProofKey(proofKey);
    authenticationInfo.setTerminalAuthorizationId(challenge);
    authenticationInfo.setTerminalExecutionGeneration(SessionProof.generateKey());
    authenticationInfo.setTerminalSessionGeneration(SessionProof.generateKey());
    authenticationInfo.setTerminalInterpreterProcessId(SessionProof.generateKey());
    authenticationInfo.setTerminalInterpreterSessionId(SessionProof.generateKey());
    authenticationInfo.setTerminalInterpreterProtocolId(
        AuthenticationInfo.TERMINAL_PROTOCOL_VERSION + ":" + SessionProof.generateKey());
    authenticationInfo.setTerminalServerGeneration(SessionProof.generateKey());
    authenticationInfo.setTerminalControlLeaseKey(SessionProof.generateKey());
    authenticationInfo.setTerminalRoleFingerprint(ticket.getRoleFingerprint());
    return authenticationInfo;
  }

  private void setTerminalExecution(
      Paragraph paragraph, AuthenticationInfo authenticationInfo) throws Exception {
    Field authenticationField = Paragraph.class.getDeclaredField("terminalExecutionAuth");
    authenticationField.setAccessible(true);
    authenticationField.set(paragraph, authenticationInfo);
    Field interpreterField = Paragraph.class.getDeclaredField("terminalExecutionInterpreter");
    interpreterField.setAccessible(true);
    interpreterField.set(paragraph, mock(Interpreter.class));
    LiveTerminalExecutionRegistry.instance.register(paragraph, authenticationInfo);
  }
}
