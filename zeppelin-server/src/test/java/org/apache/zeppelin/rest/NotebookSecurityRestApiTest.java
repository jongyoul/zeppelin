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

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.util.EntityUtils;
import org.apache.zeppelin.MiniZeppelinServer;
import org.apache.zeppelin.interpreter.Interpreter;
import org.apache.zeppelin.notebook.Notebook;
import org.apache.zeppelin.notebook.Paragraph;
import org.apache.zeppelin.notebook.LiveTerminalExecutionRegistry;
import org.apache.zeppelin.ticket.TicketContainer;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

public class NotebookSecurityRestApiTest extends AbstractTestRestApi {
  private static final String TERMINAL_CHALLENGE =
      "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  Gson gson = new Gson();

  private static MiniZeppelinServer zepServer;
  private Notebook notebook;

  @BeforeAll
  public static void init() throws Exception {
    zepServer = new MiniZeppelinServer(NotebookSecurityRestApiTest.class.getSimpleName());
    zepServer.addConfigFile("shiro.ini", ZEPPELIN_SHIRO);
    zepServer.start();
  }
  @AfterAll
  public static void destroy() throws Exception {
    zepServer.destroy();
  }

  @BeforeEach
  void setup() {
    notebook = zepServer.getService(Notebook.class);
    zConf = zepServer.getZeppelinConfiguration();
  }

  @Test
  void testThatUserCanCreateAndRemoveNote() throws IOException {
    String noteId = createNoteForUser("test_1", "admin", "password1");
    assertNotNull(noteId);
    String id = getNoteIdForUser(noteId, "admin", "password1");
    assertThat(id, is(noteId));
    deleteNoteForUser(noteId, "admin", "password1");
  }

  @Test
  void terminalProofRequiresCurrentExecutionOwnerAndKey() throws IOException {
    String noteId = createNoteForUser("terminal_auth", "admin", "password1");
    String paragraphId = createParagraphForUser(
        noteId, "admin", "password1", "terminal", "%sh.terminal");
    String executionProofKey = SessionProof.generateKey();
    String user2Session = getCookie("user2", "password3");
    String user2Ticket = TicketContainer.instance.getTicketEntry("user2").getTicket();
    notebook.processNote(noteId, note -> {
      AuthenticationInfo executionAuth = new AuthenticationInfo("user2");
      executionAuth.setExecutionProofKey(executionProofKey);
      executionAuth.setTicket(user2Ticket);
      setTerminalExecutionAuth(note.getParagraph(paragraphId), executionAuth);
      return null;
    });
    String permissions = "{ \"owners\": [\"admin\"], \"readers\": [\"user1\", \"user2\"], "
        + "\"runners\": [\"user2\", \"user3\"], \"writers\": [] }";
    try (CloseableHttpResponse put = httpPut(
        "/notebook/" + noteId + "/permissions", permissions, "admin", "password1")) {
      assertThat(put, isAllowed());
    }
    String endpoint = "/notebook/" + noteId + "/paragraph/" + paragraphId
        + "/terminal-auth";
    String request = "{\"challenge\":\"" + TERMINAL_CHALLENGE + "\"}";

    try (CloseableHttpResponse reader = httpPost(endpoint, request, "user1", "password2")) {
      assertThat(reader, isForbidden());
    }
    try (CloseableHttpResponse otherRunner =
             httpPost(endpoint, request, "user3", "password4")) {
      assertThat(otherRunner, isForbidden());
    }
    String otherUser2Session = getCookie("user2", "password3");
    try (CloseableHttpResponse otherSamePrincipal =
             httpPostWithSession(endpoint, request, otherUser2Session)) {
      assertThat(otherSamePrincipal, isForbidden());
    }
    try (CloseableHttpResponse response =
             httpPostWithSession(endpoint, request, user2Session)) {
      assertThat(response, isAllowed());
      Map<String, Object> body = gson.fromJson(
          EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8),
          new TypeToken<Map<String, Object>>() {}.getType());
      assertEquals(SessionProof.createTerminalProof(
          executionProofKey, TERMINAL_CHALLENGE, noteId, paragraphId, "user2"),
          body.get("body"));
    }

    String revokedPermissions = "{ \"owners\": [\"admin\"], \"readers\": [\"user1\"], "
        + "\"runners\": [\"user3\"], \"writers\": [] }";
    try (CloseableHttpResponse put = httpPut(
        "/notebook/" + noteId + "/permissions", revokedPermissions, "admin", "password1")) {
      assertThat(put, isAllowed());
    }
    notebook.processNote(noteId, note -> {
      assertNull(note.getParagraph(paragraphId).getTerminalExecutionAuth(),
          "ACL revocation must synchronously revoke the exact terminal execution");
      return null;
    });
    try (CloseableHttpResponse revoked =
             httpPostWithSession(endpoint, request, user2Session)) {
      assertThat(revoked, isForbidden());
    }
    deleteNoteForUser(noteId, "admin", "password1");
  }

  @Test
  void terminalProofRetriesOnlyWhileExactExecutionRegistrationIsPending()
      throws IOException {
    String noteId = createNoteForUser("terminal_auth_pending", "admin", "password1");
    String paragraphId = createParagraphForUser(
        noteId, "admin", "password1", "terminal", "%sh.terminal");
    String user2Session = getCookie("user2", "password3");
    String user2Ticket = TicketContainer.instance.getTicketEntry("user2").getTicket();
    AuthenticationInfo executionAuth = new AuthenticationInfo("user2");
    executionAuth.setTicket(user2Ticket);
    executionAuth.setExecutionProofKey(SessionProof.generateKey());
    executionAuth.setTerminalAuthorizationId(TERMINAL_CHALLENGE);
    String permissions = "{ \"owners\": [\"admin\"], \"readers\": [\"user2\"], "
        + "\"runners\": [\"user2\"], \"writers\": [] }";
    try (CloseableHttpResponse put = httpPut(
        "/notebook/" + noteId + "/permissions", permissions, "admin", "password1")) {
      assertThat(put, isAllowed());
    }
    notebook.processNote(noteId, note -> {
      setTerminalExecutionAuth(note.getParagraph(paragraphId), executionAuth, false);
      return null;
    });
    String endpoint = "/notebook/" + noteId + "/paragraph/" + paragraphId
        + "/terminal-auth";
    String request = "{\"challenge\":\"" + TERMINAL_CHALLENGE + "\"}";

    try (CloseableHttpResponse pending =
             httpPostWithSession(endpoint, request, user2Session)) {
      assertEquals(409, pending.getStatusLine().getStatusCode());
    }
    notebook.processNote(noteId, note -> {
      LiveTerminalExecutionRegistry.instance.register(
          note.getParagraph(paragraphId), executionAuth);
      return null;
    });
    try (CloseableHttpResponse current =
             httpPostWithSession(endpoint, request, user2Session)) {
      assertThat(current, isAllowed());
    }

    deleteNoteForUser(noteId, "admin", "password1");
  }

  @Test
  void terminalProofUsesOnlyTheCurrentTransientExecutionGeneration() throws IOException {
    String noteId = createNoteForUser(
        "terminal_auth_generation", "admin", "password1");
    String paragraphId = createParagraphForUser(
        noteId, "admin", "password1", "terminal", "%sh.terminal");
    String user2Session = getCookie("user2", "password3");
    String user2Ticket = TicketContainer.instance.getTicketEntry("user2").getTicket();
    String firstExecutionProofKey = SessionProof.generateKey();
    String firstChallenge = SessionProof.generateKey();
    AuthenticationInfo firstExecutionAuth = new AuthenticationInfo("user2");
    firstExecutionAuth.setTicket(user2Ticket);
    setTerminalExecutionAuth(
        noteId, paragraphId, firstExecutionAuth, firstExecutionProofKey,
        firstChallenge);
    String permissions = "{ \"owners\": [\"admin\"], \"readers\": [], "
        + "\"runners\": [\"user2\"], \"writers\": [] }";
    try (CloseableHttpResponse put = httpPut(
        "/notebook/" + noteId + "/permissions", permissions, "admin", "password1")) {
      assertThat(put, isAllowed());
    }
    String endpoint = "/notebook/" + noteId + "/paragraph/" + paragraphId
        + "/terminal-auth";
    String firstRequest = "{\"challenge\":\"" + firstChallenge + "\"}";

    String firstProof = terminalProofResponse(
        endpoint, firstRequest, user2Session);
    assertEquals(
        SessionProof.createTerminalProof(
            firstExecutionProofKey, firstChallenge, noteId, paragraphId, "user2"),
        firstProof);

    String secondExecutionProofKey = SessionProof.generateKey();
    String secondChallenge = SessionProof.generateKey();
    AuthenticationInfo secondExecutionAuth = new AuthenticationInfo("user2");
    secondExecutionAuth.setTicket(user2Ticket);
    setTerminalExecutionAuth(
        noteId, paragraphId, secondExecutionAuth, secondExecutionProofKey,
        secondChallenge);
    try (CloseableHttpResponse stale = httpPostWithSession(
        endpoint, firstRequest, user2Session)) {
      assertThat(stale, isForbidden());
    }
    String secondRequest = "{\"challenge\":\"" + secondChallenge + "\"}";
    String secondProof = terminalProofResponse(
        endpoint, secondRequest, user2Session);
    assertNotEquals(firstProof, secondProof);

    try (CloseableHttpResponse deleteParagraph = httpDelete(
        "/notebook/" + noteId + "/paragraph/" + paragraphId,
        "admin", "password1")) {
      assertThat(deleteParagraph, isAllowed());
    }
    try (CloseableHttpResponse removed = httpPostWithSession(
        endpoint, secondRequest, user2Session)) {
      assertThat(removed, isNotFound());
    }
    deleteNoteForUser(noteId, "admin", "password1");
  }

  @Test
  void testThatOtherUserCanAccessNoteIfPermissionNotSet() throws IOException {
    String noteId = createNoteForUser("test_2", "admin", "password1");

    userTryGetNote(noteId, "user1", "password2", isAllowed());

    deleteNoteForUser(noteId, "admin", "password1");
  }

  @Test
  void testThatOtherUserCannotAccessNoteIfPermissionSet() throws IOException {
    String noteId = createNoteForUser("test_3", "admin", "password1");

    //set permission
    String payload = "{ \"owners\": [\"admin\"], \"readers\": [\"user2\"], " +
            "\"runners\": [\"user2\"], \"writers\": [\"user2\"] }";
    CloseableHttpResponse put = httpPut("/notebook/" + noteId + "/permissions", payload , "admin", "password1");
    assertThat("test set note permission method:", put, isAllowed());
    put.close();

    userTryGetNote(noteId, "user1", "password2", isForbidden());

    userTryGetNote(noteId, "user2", "password3", isAllowed());

    deleteNoteForUser(noteId, "admin", "password1");
  }

  @Test
  void testThatWriterCannotRemoveNote() throws IOException {
    String noteId = createNoteForUser("test_4", "admin", "password1");

    //set permission
    String payload = "{ \"owners\": [\"admin\", \"user1\"], \"readers\": [\"user2\"], " +
            "\"runners\": [\"user2\"], \"writers\": [\"user2\"] }";
    CloseableHttpResponse put = httpPut("/notebook/" + noteId + "/permissions", payload , "admin", "password1");
    assertThat("test set note permission method:", put, isAllowed());
    put.close();

    userTryRemoveNote(noteId, "user2", "password3", isForbidden());
    userTryRemoveNote(noteId, "user1", "password2", isAllowed());

    notebook.processNote(noteId,
      deletedNote -> {
        assertNull(deletedNote, "Deleted note should be null");
        return null;
      });
  }

  private void userTryRemoveNote(String noteId, String user, String pwd,
          Matcher<? super CloseableHttpResponse> m) throws IOException {
    CloseableHttpResponse delete = httpDelete(("/notebook/" + noteId), user, pwd);
    assertThat(delete, m);
    delete.close();
  }

  private void userTryGetNote(String noteId, String user, String pwd,
          Matcher<? super CloseableHttpResponse> m) throws IOException {
    CloseableHttpResponse get = httpGet("/notebook/" + noteId, user, pwd);
    assertThat(get, m);
    get.close();
  }

  private String getNoteIdForUser(String noteId, String user, String pwd) throws IOException {
    CloseableHttpResponse get = httpGet("/notebook/" + noteId, user, pwd);
    assertThat("test note create method:", get, isAllowed());
    Map<String, Object> resp = gson.fromJson(EntityUtils.toString(get.getEntity(), StandardCharsets.UTF_8),
            new TypeToken<Map<String, Object>>() {}.getType());
    get.close();
    return (String) ((Map<String, Object>) resp.get("body")).get("id");
  }

  private String createNoteForUser(String noteName, String user, String pwd) throws IOException {
    String jsonRequest = "{\"name\":\"" + noteName + "\"}";
    CloseableHttpResponse post = httpPost("/notebook/", jsonRequest, user, pwd);
    assertThat("test note create method:", post, isAllowed());
    Map<String, Object> resp =
        gson.fromJson(
          EntityUtils.toString(post.getEntity(), StandardCharsets.UTF_8), new TypeToken<Map<String, Object>>() {}.getType());
    post.close();
    String newNoteId = (String) resp.get("body");
    notebook.processNote(newNoteId,
      newNote -> {
        assertNotNull(newNote, "Can not find new note by id");
        return null;
      });
    return newNoteId;
  }

  private void deleteNoteForUser(String noteId, String user, String pwd) throws IOException {
    CloseableHttpResponse delete = httpDelete(("/notebook/" + noteId), user, pwd);
    assertThat("Test delete method:", delete, isAllowed());
    delete.close();
    // make sure note is deleted
    if (!noteId.isEmpty()) {
      notebook.processNote(noteId,
        deletedNote -> {
          assertNull(deletedNote, "Deleted note should be null");
          return null;
        });
    }
  }

  private String createParagraphForUser(String noteId, String user, String pwd,
          String title, String text) throws IOException {
    String payload = "{\"title\": \"" + title + "\",\"text\": \"" + text + "\"}";
    try (CloseableHttpResponse post =
             httpPost(("/notebook/" + noteId + "/paragraph"), payload, user, pwd)) {
      assertThat(post, isAllowed());
      Map<String, Object> response = gson.fromJson(
          EntityUtils.toString(post.getEntity(), StandardCharsets.UTF_8),
          new TypeToken<Map<String, Object>>() {}.getType());
      return (String) response.get("body");
    }
  }

  private void setTerminalExecutionAuth(Paragraph paragraph, AuthenticationInfo auth) {
    setTerminalExecutionAuth(paragraph, auth, true);
  }

  private void setTerminalExecutionAuth(
      Paragraph paragraph, AuthenticationInfo auth, boolean register) {
    try {
      if (auth != null) {
        if (auth.getTicket() == null) {
          auth.setTicket(TicketContainer.instance.getTicket(auth.getUser(), Set.of()));
        }
        if (auth.getTerminalAuthorizationId() == null) {
          auth.setTerminalAuthorizationId(TERMINAL_CHALLENGE);
        }
        auth.setTerminalExecutionGeneration(SessionProof.generateKey());
        auth.setTerminalSessionGeneration(SessionProof.generateKey());
        auth.setTerminalInterpreterProcessId(SessionProof.generateKey());
        auth.setTerminalInterpreterSessionId(SessionProof.generateKey());
        auth.setTerminalInterpreterProtocolId(
            AuthenticationInfo.TERMINAL_PROTOCOL_VERSION + ":" + SessionProof.generateKey());
        auth.setTerminalServerGeneration(SessionProof.generateKey());
        auth.setTerminalControlLeaseKey(SessionProof.generateKey());
        TicketContainer.Entry ticketEntry = TicketContainer.instance.getCurrentTicketEntry(
            auth.getUser(), auth.getTicket());
        auth.setTerminalRoleFingerprint(ticketEntry.getRoleFingerprint());
      } else {
        LiveTerminalExecutionRegistry.instance.revokeParagraph(paragraph);
      }
      Field field = Paragraph.class.getDeclaredField("terminalExecutionAuth");
      field.setAccessible(true);
      field.set(paragraph, auth);
      Field interpreterField = Paragraph.class.getDeclaredField("terminalExecutionInterpreter");
      interpreterField.setAccessible(true);
      interpreterField.set(paragraph, auth == null ? null : mock(Interpreter.class));
      if (auth != null && register) {
        LiveTerminalExecutionRegistry.instance.register(paragraph, auth);
      }
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private void setTerminalExecutionAuth(
      String noteId, String paragraphId, AuthenticationInfo auth, String executionProofKey,
      String authorizationId) {
    auth.setExecutionProofKey(executionProofKey);
    if (auth.getTicket() == null) {
      auth.setTicket(TicketContainer.instance.getTicket(auth.getUser(), Set.of()));
    }
    auth.setTerminalAuthorizationId(authorizationId);
    notebook.processNote(noteId, note -> {
      setTerminalExecutionAuth(note.getParagraph(paragraphId), auth);
      return null;
    });
  }

  private String terminalProofResponse(
      String endpoint, String request, String sessionId) throws IOException {
    try (CloseableHttpResponse response = httpPostWithSession(endpoint, request, sessionId)) {
      assertThat(response, isAllowed());
      Map<String, Object> payload = gson.fromJson(
          EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8),
          new TypeToken<Map<String, Object>>() {}.getType());
      return (String) payload.get("body");
    }
  }

  private void setPermissionForNote(String noteId, String user, String pwd) throws IOException {
    String payload = "{\"owners\":[\"" + user + "\"],\"readers\":[\"" + user +
            "\"],\"runners\":[\"" + user + "\"],\"writers\":[\"" + user + "\"]}";
    CloseableHttpResponse put = httpPut(("/notebook/" + noteId + "/permissions"), payload, user, pwd);
    put.close();
  }
}
