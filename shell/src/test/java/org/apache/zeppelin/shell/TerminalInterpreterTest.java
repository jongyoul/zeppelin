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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ClientEndpointConfig.Builder;
import jakarta.websocket.ClientEndpointConfig.Configurator;
import jakarta.websocket.CloseReason;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.interpreter.InterpreterException;
import org.apache.zeppelin.interpreter.InterpreterResult;
import org.apache.zeppelin.shell.terminal.TerminalAuthorizationRegistry;
import org.apache.zeppelin.shell.terminal.TerminalManager;
import org.apache.zeppelin.shell.terminal.TerminalSocketTest;
import org.apache.zeppelin.shell.terminal.TerminalThread;
import org.apache.zeppelin.shell.terminal.service.TerminalService;
import org.apache.zeppelin.shell.terminal.websocket.TerminalSocket;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.eclipse.jetty.util.component.LifeCycle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TerminalInterpreterTest extends BaseInterpreterTest {
  private static final String EXECUTION_PROOF_KEY = "execution-proof-key";

  private TerminalInterpreter terminal;
  private InterpreterContext intpContext;
  private String terminalChallenge;
  private String terminalProof;

  @Test
  void preservesPublicTerminalThreadDescriptors() throws Exception {
    assertEquals(void.class, TerminalThread.class.getMethod("stopRunning").getReturnType());
    assertEquals(
        TerminalThread.class,
        TerminalThread.class.getConstructor(int.class, String.class).getDeclaringClass());
    assertEquals(
        void.class,
        TerminalInterpreter.class.getMethod(
            "createTerminalDashboard",
            String.class, String.class, String.class, int.class).getReturnType());
    assertEquals(
        TerminalService.class,
        TerminalManager.class.getMethod(
            "addTerminalService", TerminalSocket.class).getReturnType());
    assertEquals(
        void.class,
        TerminalManager.class.getMethod(
            "removeTerminalService", TerminalSocket.class).getReturnType());
    assertEquals(
        void.class,
        TerminalManager.class.getMethod("cleanIntpContext", String.class).getReturnType());
    assertEquals(
        void.class,
        TerminalManager.class.getMethod("runCommand", String.class).getReturnType());
    assertEquals(
        void.class,
        TerminalManager.class.getMethod(
            "setInterpreterContext", InterpreterContext.class).getReturnType());
    assertEquals(
        void.class,
        TerminalManager.class.getMethod(
            "onWebSocketConnect", String.class, String.class).getReturnType());
    assertEquals(
        void.class,
        TerminalManager.class.getMethod(
            "onWebSocketClose",
            TerminalSocket.class, String.class, String.class).getReturnType());
    assertEquals(
        void.class,
        TerminalManager.class.getMethod(
            "onWebSocketError",
            TerminalSocket.class, String.class, String.class).getReturnType());
    assertEquals(
        TerminalService.class,
        TerminalService.class.getConstructor().getDeclaringClass());
    assertEquals(
        void.class,
        TerminalService.class.getMethod("onTerminalReady").getReturnType());
    assertEquals(
        void.class,
        TerminalService.class.getMethod(
            "onWebSocketConnect", Session.class).getReturnType());
    assertEquals(
        void.class,
        TerminalService.class.getMethod(
            "startThread", Runnable.class).getReturnType());
    assertEquals(
        void.class,
        TerminalSocket.class.getMethod(
            "onWebSocketConnect", Session.class).getReturnType());
  }

  @Test
  void legacyBinaryDescriptorsResolveWithExactJvmMethodTypes() throws Exception {
    MethodHandles.Lookup lookup = MethodHandles.publicLookup();
    lookup.findConstructor(TerminalService.class, MethodType.methodType(void.class));
    lookup.findVirtual(
        TerminalService.class, "onWebSocketConnect",
        MethodType.methodType(void.class, Session.class));
    lookup.findVirtual(
        TerminalSocket.class, "onWebSocketConnect",
        MethodType.methodType(void.class, Session.class));
    lookup.findVirtual(
        TerminalThread.class, "stopRunning", MethodType.methodType(void.class));
  }

  @Test
  void legacyDashboardDescriptorFailsClosed() {
    assertThrows(
        UnsupportedOperationException.class,
        () -> terminal.createTerminalDashboard("note", "paragraph", "127.0.0.1", 1234));
  }

  @Test
  void legacyTerminalServiceAndSocketFacadesFailClosed() throws Exception {
    TerminalService service = new TerminalService();
    assertThrows(IllegalStateException.class, service::onTerminalReady);
    assertThrows(UnsupportedOperationException.class,
        () -> TerminalService.startThread(() -> { }));

    Session session = mock(Session.class);
    when(session.isOpen()).thenReturn(true);
    new TerminalSocket().onWebSocketConnect(session);
    verify(session).close(any(CloseReason.class));
  }

  @Override
  @BeforeEach
  public void setUp() throws InterpreterException {
    TerminalSocketTest.ReceivedMsg.clear();
    intpContext = getIntpContext();
    intpContext.getAuthenticationInfo().setExecutionProofKey(EXECUTION_PROOF_KEY);
    intpContext.getAuthenticationInfo().setTerminalAuthorizationId(SessionProof.generateKey());
    intpContext.getAuthenticationInfo().setTerminalExecutionGeneration(SessionProof.generateKey());
    intpContext.getAuthenticationInfo().setTerminalSessionGeneration(SessionProof.generateKey());
    intpContext.getAuthenticationInfo().setTerminalInterpreterProcessId("process");
    intpContext.getAuthenticationInfo().setTerminalInterpreterSessionId("interpreter-session");
    intpContext.getAuthenticationInfo().setTerminalInterpreterProtocolId(
        AuthenticationInfo.TERMINAL_PROTOCOL_VERSION + ":process-protocol");
    intpContext.getAuthenticationInfo().setTerminalServerGeneration("server-generation");
    intpContext.getAuthenticationInfo().setTerminalControlLeaseKey("control-lease-key");
    terminal = new TerminalInterpreter(new Properties());
    terminal.open();
    InterpreterResult result = terminal.interpret("ls", intpContext);
    assertEquals(InterpreterResult.Code.SUCCESS, result.code());
    terminalChallenge = challenge(intpContext);
    terminalProof = SessionProof.createTerminalProof(
        EXECUTION_PROOF_KEY, terminalChallenge, "noteId", "paragraphId", "user");
  }

  @Test
  void acknowledgesExactTerminalProtocolBeforeListenerAdmission() {
    List<org.apache.zeppelin.interpreter.thrift.InterpreterCompletion> acknowledgments =
        terminal.completion(AuthenticationInfo.TERMINAL_PROTOCOL_PROBE, 0, intpContext);

    assertEquals(1, acknowledgments.size());
    assertEquals(AuthenticationInfo.TERMINAL_PROTOCOL_VERSION, acknowledgments.get(0).getName());
    assertEquals(AuthenticationInfo.TERMINAL_PROTOCOL_PROBE_META,
        acknowledgments.get(0).getMeta());
    assertTrue(SessionProof.verifiesTerminalProtocolAck(
        acknowledgments.get(0).getValue(), intpContext.getAuthenticationInfo(),
        intpContext.getNoteId(), intpContext.getParagraphId()));
  }

  @Override
  @AfterEach
  public void tearDown() throws InterpreterException {
    terminal.close();
  }

  @Test
  void outputContainsOnlyPublicChallengeAndOpaqueStatus() {
    String output = intpContext.out.getOutputAt(0).toString();
    String statusName = TerminalAuthorizationRegistry.terminalStatusName(terminalChallenge);
    assertTrue(output.contains("#noteId=noteId"));
    assertTrue(output.contains("challenge=" + terminalChallenge));
    assertFalse(output.contains("?noteId="));
    assertFalse(output.contains("token="));
    assertFalse(output.contains("proof="));
    assertFalse(output.contains(EXECUTION_PROOF_KEY));
    assertTrue(output.contains(statusName));
    assertFalse(statusName.contains(terminalChallenge));
    assertTrue(output.contains("ng-switch-when='TERMINAL_SOCKET_ERROR'"));
    assertTrue(output.contains(">DISCONNECTED</i>"));
  }

  @Test
  void newInterpreterRejectsLegacyServerContextWithoutTerminalProtocolFields()
      throws InterpreterException {
    TerminalInterpreter interpreter = new TerminalInterpreter(new Properties());
    InterpreterContext context = getIntpContext();
    interpreter.open();
    try {
      InterpreterResult result = interpreter.interpret("ls", context);
      assertEquals(InterpreterResult.Code.ERROR, result.code());
      assertFalse(interpreter.terminalThreadIsRunning());
    } finally {
      interpreter.close();
    }
  }

  @Test
  void listenerDeathAfterStartupIsDetectedAndRecreatedBeforeNextExecution()
      throws Exception {
    TerminalThread failedListener = terminalThread();
    TerminalAuthorizationRegistry failedRegistry =
        failedListener.getAuthorizationRegistry();

    assertTrue(failedListener.stopRunningAndWait());
    assertFalse(terminal.terminalThreadIsRunning());

    InterpreterContext replacementContext = getIntpContext();
    replacementContext.getAuthenticationInfo().setExecutionProofKey("replacement-proof-key");
    replacementContext.getAuthenticationInfo().setTerminalPersonalizedExecution(true);
    setTerminalIdentity(replacementContext.getAuthenticationInfo());

    InterpreterResult replacement = terminal.interpret("ls", replacementContext);
    String replacementChallenge = challenge(replacementContext);

    assertEquals(InterpreterResult.Code.SUCCESS, replacement.code());
    assertTrue(terminal.terminalThreadIsRunning());
    assertNotEquals(terminalChallenge, replacementChallenge);
    assertNull(failedRegistry.claim(
        terminalChallenge, terminalProof, "noteId", "paragraphId"));
  }

  @Test
  void validProofStartsShellAndAllowsCommands() throws Exception {
    WebSocketContainer container = ContainerProvider.getWebSocketContainer();
    try (Session session = container.connectToServer(
        TerminalSocketTest.class, getOriginRequestHeaderConfig(terminalOrigin()), terminalUri())) {
      session.getBasicRemote().sendText(new Gson().toJson(Map.of(
          "type", "TERMINAL_READY", "noteId", "noteId", "paragraphId", "paragraphId",
          "challenge", terminalChallenge, "proof", terminalProof)));
      await(() -> !TerminalSocketTest.ReceivedMsg.isEmpty());

      session.getBasicRemote().sendText(new Gson().toJson(Map.of(
          "type", "TERMINAL_COMMAND", "command", "echo terminal_verified\r")));
      await(() -> TerminalSocketTest.ReceivedMsg.stream()
          .map(message -> JsonParser.parseString(message).getAsJsonObject())
          .filter(message -> "TERMINAL_PRINT".equals(message.get("type").getAsString()))
          .map(message -> message.get("text").getAsString())
          .collect(Collectors.joining())
          .contains("terminal_verified"));
    } finally {
      if (container instanceof LifeCycle) {
        ((LifeCycle) container).stop();
      }
    }
  }

  @Test
  void invalidProofCannotStartShell() throws Exception {
    WebSocketContainer container = ContainerProvider.getWebSocketContainer();
    try {
      try (Session session = container.connectToServer(
          TerminalSocketTest.class, getOriginRequestHeaderConfig(terminalOrigin()), terminalUri())) {
        session.getBasicRemote().sendText(new Gson().toJson(Map.of(
            "type", "TERMINAL_READY", "noteId", "noteId", "paragraphId", "paragraphId",
            "challenge", terminalChallenge, "proof", "invalid-proof")));
        await(() -> !session.isOpen());
        assertTrue(TerminalSocketTest.ReceivedMsg.isEmpty());
      }
    } finally {
      if (container instanceof LifeCycle) {
        ((LifeCycle) container).stop();
      }
    }
  }

  @Test
  void invalidOriginIsRejected() throws Exception {
    WebSocketContainer container = ContainerProvider.getWebSocketContainer();
    try {
      assertThrows(Exception.class, () -> container.connectToServer(
          TerminalSocketTest.class,
          getOriginRequestHeaderConfig("http://invalid-origin"), terminalUri()));
    } finally {
      if (container instanceof LifeCycle) {
        ((LifeCycle) container).stop();
      }
    }
  }

  @Test
  void kerberosRefreshUsesExternalKinitInsteadOfAUserTerminal() {
    Properties properties = new Properties();
    properties.setProperty("zeppelin.shell.auth.type", "kerberos");
    properties.setProperty("zeppelin.shell.keytab.location", "/keytab");
    properties.setProperty("zeppelin.shell.principal", "principal");
    AtomicReference<String> invocation = new AtomicReference<>();
    TerminalInterpreter interpreter = new TerminalInterpreter(properties) {
      @Override
      protected void executeKerberosLogin(String keytab, String principal) {
        invocation.set(keytab + "\u0000" + principal);
      }
    };

    assertTrue(interpreter.runKerberosLogin());
    assertEquals("/keytab\u0000principal", invocation.get());
  }

  private String terminalOrigin() {
    return "http://" + terminal.getTerminalHostIp() + ":" + terminal.getTerminalPort();
  }

  private URI terminalUri() {
    return URI.create("ws://" + terminal.getTerminalHostIp()
        + ":" + terminal.getTerminalPort() + "/terminal/");
  }

  private String challenge(InterpreterContext context) {
    Matcher matcher = Pattern.compile("challenge=([A-Za-z0-9_-]+)")
        .matcher(context.out.getOutputAt(0).toString());
    assertTrue(matcher.find());
    return matcher.group(1);
  }

  private TerminalThread terminalThread() throws Exception {
    Field field = TerminalInterpreter.class.getDeclaredField("terminalThread");
    field.setAccessible(true);
    return (TerminalThread) field.get(terminal);
  }

  private void setTerminalIdentity(AuthenticationInfo authenticationInfo) {
    authenticationInfo.setTerminalAuthorizationId(SessionProof.generateKey());
    authenticationInfo.setTerminalExecutionGeneration(SessionProof.generateKey());
    authenticationInfo.setTerminalSessionGeneration(SessionProof.generateKey());
    authenticationInfo.setTerminalInterpreterProcessId(SessionProof.generateKey());
    authenticationInfo.setTerminalInterpreterSessionId(SessionProof.generateKey());
    authenticationInfo.setTerminalInterpreterProtocolId(
        AuthenticationInfo.TERMINAL_PROTOCOL_VERSION + ":" + SessionProof.generateKey());
    authenticationInfo.setTerminalServerGeneration(SessionProof.generateKey());
    authenticationInfo.setTerminalControlLeaseKey(SessionProof.generateKey());
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(condition.getAsBoolean(), "Timed out waiting for terminal state");
  }

  private static ClientEndpointConfig getOriginRequestHeaderConfig(String origin) {
    Configurator configurator = new Configurator() {
      @Override
      public void beforeRequest(Map<String, List<String>> headers) {
        headers.put("Origin", Arrays.asList(origin));
      }
    };
    return Builder.create().configurator(configurator).build();
  }
}
