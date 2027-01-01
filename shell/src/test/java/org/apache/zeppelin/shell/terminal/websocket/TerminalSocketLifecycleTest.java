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

package org.apache.zeppelin.shell.terminal.websocket;

import static org.apache.zeppelin.shell.TerminalInterpreter.TERMINAL_SOCKET_CONNECT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.websocket.CloseReason;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import java.lang.reflect.Constructor;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.zeppelin.display.AngularObjectRegistry;
import org.apache.zeppelin.display.AngularObjectRegistryListener;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.shell.terminal.TerminalAuthorizationRegistry;
import org.apache.zeppelin.shell.terminal.TerminalExecutionIdentity;
import org.apache.zeppelin.shell.terminal.TerminalManager;
import org.apache.zeppelin.shell.terminal.service.TerminalService;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TerminalSocketLifecycleTest {
  private TerminalAuthorizationRegistry authorizationRegistry;
  private TerminalManager terminalManager;
  private TerminalSocket terminalSocket;
  private Session webSocketSession;

  @BeforeEach
  void setUp() {
    authorizationRegistry = mock(TerminalAuthorizationRegistry.class);
    terminalManager = mock(TerminalManager.class);
    terminalSocket = new TerminalSocket(terminalManager);
    webSocketSession = mock(Session.class);
    when(webSocketSession.isOpen()).thenReturn(true);
    openSocket(terminalSocket, authorizationRegistry);
  }

  @Test
  void repeatedAuthorizationFailureClosesOnlyOnce() throws Exception {
    when(authorizationRegistry.claim(anyString(), anyString(), anyString(), anyString()))
        .thenReturn(null);
    String message = "{\"type\":\"TERMINAL_READY\",\"noteId\":\"note\","
        + "\"paragraphId\":\"paragraph\",\"challenge\":\"challenge\","
        + "\"proof\":\"proof\"}";

    terminalSocket.onWebSocketText(message);
    terminalSocket.onWebSocketText(message);

    verify(webSocketSession, times(1)).close(any(CloseReason.class));
    verifyNoInteractions(terminalManager);
  }

  @Test
  void oversizedFirstFrameIsRejectedBeforeAuthorizationParsing() throws Exception {
    terminalSocket.onWebSocketText("{" + "x".repeat(9 * 1024) + "}");

    verify(webSocketSession, times(1)).close(any(CloseReason.class));
    verifyNoInteractions(authorizationRegistry, terminalManager);
  }

  @Test
  void authorizationFrameIsBoundedByContainerBeforeStringDelivery() {
    verify(webSocketSession).setMaxTextMessageBufferSize(8 * 1024);
  }

  @Test
  void runtimeFactoryFailureCleansContextAndClosesOnlyOnce() throws Exception {
    TerminalAuthorizationRegistry registry = realRegistry();
    String challenge = registry.issue("note", "paragraph", "user", "key");
    String proof = SessionProof.createTerminalProof(
        "key", challenge, "note", "paragraph", "user");
    terminalSocket = new TerminalSocket(terminalManager, session -> {
      throw new IllegalStateException("factory failed");
    });
    openSocket(terminalSocket, registry);
    when(terminalManager.claimInterpreterContext(
        registry, "note", "paragraph", "user", challenge)).thenReturn(true);

    terminalSocket.onWebSocketText(authorizationMessage(challenge, proof));
    terminalSocket.onWebSocketClose(mock(CloseReason.class));

    verify(terminalManager, times(1)).onWebSocketError(
        terminalSocket, registry, "note", "paragraph", "user", challenge);
    verify(terminalManager, never()).addTerminalService(
        any(TerminalSocket.class), any(TerminalService.class), any());
    verify(webSocketSession, times(1)).close(any(CloseReason.class));
  }

  @Test
  void closeDuringFactoryCannotRegisterOrLeakService() throws Exception {
    TerminalAuthorizationRegistry registry = realRegistry();
    String challenge = registry.issue("note", "paragraph", "user", "key");
    String proof = SessionProof.createTerminalProof(
        "key", challenge, "note", "paragraph", "user");
    TerminalService createdService = mock(TerminalService.class);
    CountDownLatch factoryStarted = new CountDownLatch(1);
    CountDownLatch releaseFactory = new CountDownLatch(1);
    terminalSocket = new TerminalSocket(terminalManager, session -> {
      factoryStarted.countDown();
      await(releaseFactory);
      return createdService;
    });
    openSocket(terminalSocket, registry);
    when(terminalManager.claimInterpreterContext(
        registry, "note", "paragraph", "user", challenge)).thenReturn(true);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> authorization = executor.submit(
          () -> terminalSocket.onWebSocketText(authorizationMessage(challenge, proof)));
      assertTrue(factoryStarted.await(5, TimeUnit.SECONDS));

      terminalSocket.onWebSocketClose(mock(CloseReason.class));
      releaseFactory.countDown();
      authorization.get(5, TimeUnit.SECONDS);

      verify(terminalManager).onWebSocketClose(
          terminalSocket, registry, "note", "paragraph", "user", challenge);
      verify(terminalManager, never()).addTerminalService(
          any(TerminalSocket.class), any(TerminalService.class), any());
      verify(createdService).close();
    } finally {
      releaseFactory.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void listenerCleanupDuringFactoryCannotResurrectService() throws Exception {
    TerminalAuthorizationRegistry registry = realRegistry();
    TerminalManager manager = realManager();
    String challenge = registry.issue("note", "paragraph", "user", "key");
    String proof = SessionProof.createTerminalProof(
        "key", challenge, "note", "paragraph", "user");
    String statusName = TerminalAuthorizationRegistry.terminalStatusName(challenge);
    AngularObjectRegistry statusRegistry = new AngularObjectRegistry(
        "group", mock(AngularObjectRegistryListener.class));
    InterpreterContext context = mock(InterpreterContext.class);
    when(context.getNoteId()).thenReturn("note");
    when(context.getParagraphId()).thenReturn("paragraph");
    when(context.getAuthenticationInfo()).thenReturn(new AuthenticationInfo("user"));
    when(context.getAngularObjectRegistry()).thenReturn(statusRegistry);
    assertTrue(manager.setInterpreterContext(registry, context, challenge, statusName));
    TerminalService createdService = mock(TerminalService.class);
    CountDownLatch factoryStarted = new CountDownLatch(1);
    CountDownLatch releaseFactory = new CountDownLatch(1);
    terminalSocket = new TerminalSocket(manager, session -> {
      factoryStarted.countDown();
      await(releaseFactory);
      return createdService;
    });
    openSocket(terminalSocket, registry);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> authorization = executor.submit(
          () -> terminalSocket.onWebSocketText(authorizationMessage(challenge, proof)));
      assertTrue(factoryStarted.await(5, TimeUnit.SECONDS));

      registry.close();
      manager.cleanTerminalServices(registry);
      manager.cleanInterpreterContexts(registry);
      releaseFactory.countDown();
      authorization.get(5, TimeUnit.SECONDS);

      assertThrows(
          UnsupportedOperationException.class,
          () -> manager.runCommand(registry, "must-not-run"));
      verify(createdService).close();
      verify(createdService, never()).onCommand(anyString());
      assertNull(statusRegistry.get(statusName, "note", "paragraph"));
      verify(webSocketSession, times(1)).close(any(CloseReason.class));
    } finally {
      releaseFactory.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void concurrentPersonalizedSocketsKeepServicesAndStatusesIsolated() throws Exception {
    TerminalAuthorizationRegistry registry = realRegistry();
    TerminalManager manager = realManager();
    AngularObjectRegistry statusRegistry = new AngularObjectRegistry(
        "group", mock(AngularObjectRegistryListener.class));
    String firstChallenge = registry.issue("note", "paragraph", "first", "first-key");
    String secondChallenge = registry.issue("note", "paragraph", "second", "second-key");
    String firstStatus = TerminalAuthorizationRegistry.terminalStatusName(firstChallenge);
    String secondStatus = TerminalAuthorizationRegistry.terminalStatusName(secondChallenge);
    assertTrue(manager.setInterpreterContext(
        registry, context("first", statusRegistry), firstChallenge, firstStatus));
    assertTrue(manager.setInterpreterContext(
        registry, context("second", statusRegistry), secondChallenge, secondStatus));
    TerminalService firstService = mock(TerminalService.class);
    TerminalService secondService = mock(TerminalService.class);
    CountDownLatch factoriesStarted = new CountDownLatch(2);
    CountDownLatch releaseFactories = new CountDownLatch(1);
    TerminalSocket firstSocket = new TerminalSocket(manager, session -> {
      factoriesStarted.countDown();
      await(releaseFactories);
      return firstService;
    });
    TerminalSocket secondSocket = new TerminalSocket(manager, session -> {
      factoriesStarted.countDown();
      await(releaseFactories);
      return secondService;
    });
    Session firstWebSocket = mock(Session.class);
    Session secondWebSocket = mock(Session.class);
    when(firstWebSocket.isOpen()).thenReturn(true);
    when(secondWebSocket.isOpen()).thenReturn(true);
    openSocket(firstSocket, firstWebSocket, registry);
    openSocket(secondSocket, secondWebSocket, registry);
    String firstProof = SessionProof.createTerminalProof(
        "first-key", firstChallenge, "note", "paragraph", "first");
    String secondProof = SessionProof.createTerminalProof(
        "second-key", secondChallenge, "note", "paragraph", "second");
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> firstAuthorization = executor.submit(
          () -> firstSocket.onWebSocketText(authorizationMessage(firstChallenge, firstProof)));
      Future<?> secondAuthorization = executor.submit(
          () -> secondSocket.onWebSocketText(authorizationMessage(secondChallenge, secondProof)));
      assertTrue(factoriesStarted.await(5, TimeUnit.SECONDS));
      releaseFactories.countDown();
      firstAuthorization.get(5, TimeUnit.SECONDS);
      secondAuthorization.get(5, TimeUnit.SECONDS);

      assertEquals(TERMINAL_SOCKET_CONNECT,
          statusRegistry.get(firstStatus, "note", "paragraph").get());
      assertEquals(TERMINAL_SOCKET_CONNECT,
          statusRegistry.get(secondStatus, "note", "paragraph").get());
      firstSocket.onWebSocketClose(mock(CloseReason.class));

      assertNull(statusRegistry.get(firstStatus, "note", "paragraph"));
      assertEquals(TERMINAL_SOCKET_CONNECT,
          statusRegistry.get(secondStatus, "note", "paragraph").get());
      verify(firstService).close();
      verify(secondService, never()).close();
      secondSocket.onWebSocketError(new RuntimeException("second failed"));
      verify(secondService).close();
    } finally {
      releaseFactories.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void exactRevocationWhileServiceFactoryIsBlockedPreventsResurrection() throws Exception {
    TerminalAuthorizationRegistry registry = realRegistry();
    TerminalManager manager = realManager();
    AngularObjectRegistry statusRegistry = new AngularObjectRegistry(
        "group", mock(AngularObjectRegistryListener.class));
    TerminalExecutionIdentity identity = identity("user", "generation");
    String challenge = registry.issue(identity, "execution-key", true);
    assertTrue(manager.setInterpreterContext(
        registry, context("user", statusRegistry), identity,
        TerminalAuthorizationRegistry.terminalStatusName(challenge)));
    TerminalService createdService = mock(TerminalService.class);
    CountDownLatch factoryStarted = new CountDownLatch(1);
    CountDownLatch releaseFactory = new CountDownLatch(1);
    TerminalSocket socket = new TerminalSocket(manager, session -> {
      factoryStarted.countDown();
      await(releaseFactory);
      return createdService;
    });
    Session webSocket = mock(Session.class);
    when(webSocket.isOpen()).thenReturn(true);
    openSocket(socket, webSocket, registry);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> authorization = executor.submit(() -> socket.onWebSocketText(
          authorizationMessage(
              challenge,
              SessionProof.createTerminalProof(
                  "execution-key", challenge, "note", "paragraph", "user"))));
      assertTrue(factoryStarted.await(5, TimeUnit.SECONDS));

      manager.revokeTerminalExecution(registry, identity);
      releaseFactory.countDown();
      authorization.get(5, TimeUnit.SECONDS);

      verify(createdService).close();
      verify(webSocket).close(any(CloseReason.class));
      assertNull(statusRegistry.get(
          TerminalAuthorizationRegistry.terminalStatusName(challenge), "note", "paragraph"));
    } finally {
      releaseFactory.countDown();
      executor.shutdownNow();
    }
  }

  private void await(CountDownLatch latch) throws java.io.IOException {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new java.io.IOException("Timed out waiting for terminal construction");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new java.io.IOException("Interrupted while constructing terminal", e);
    }
  }

  private void openSocket(TerminalSocket socket, TerminalAuthorizationRegistry registry) {
    openSocket(socket, webSocketSession, registry);
  }

  private void openSocket(
      TerminalSocket socket, Session session, TerminalAuthorizationRegistry registry) {
    EndpointConfig config = mock(EndpointConfig.class);
    when(config.getUserProperties()).thenReturn(Map.of(
        TerminalSocket.AUTHORIZATION_REGISTRY_PROPERTY, registry));
    socket.onWebSocketConnect(session, config);
  }

  private InterpreterContext context(String owner, AngularObjectRegistry statusRegistry) {
    InterpreterContext context = mock(InterpreterContext.class);
    when(context.getNoteId()).thenReturn("note");
    when(context.getParagraphId()).thenReturn("paragraph");
    when(context.getAuthenticationInfo()).thenReturn(new AuthenticationInfo(owner));
    when(context.getAngularObjectRegistry()).thenReturn(statusRegistry);
    return context;
  }

  private String authorizationMessage(String challenge, String proof) {
    return "{\"type\":\"TERMINAL_READY\",\"noteId\":\"note\","
        + "\"paragraphId\":\"paragraph\",\"challenge\":\"" + challenge + "\","
        + "\"proof\":\"" + proof + "\"}";
  }

  private TerminalExecutionIdentity identity(String owner, String generation) {
    return new TerminalExecutionIdentity(
        "note", "paragraph", owner, SessionProof.generateKey(), generation,
        generation + "-terminal-session", "process", "interpreter-session");
  }

  private TerminalAuthorizationRegistry realRegistry() throws Exception {
    Constructor<TerminalAuthorizationRegistry> constructor =
        TerminalAuthorizationRegistry.class.getDeclaredConstructor();
    constructor.setAccessible(true);
    return constructor.newInstance();
  }

  private TerminalManager realManager() throws Exception {
    Constructor<TerminalManager> constructor = TerminalManager.class.getDeclaredConstructor();
    constructor.setAccessible(true);
    return constructor.newInstance();
  }
}
