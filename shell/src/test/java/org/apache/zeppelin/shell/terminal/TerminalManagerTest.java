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

package org.apache.zeppelin.shell.terminal;

import static org.apache.zeppelin.shell.TerminalInterpreter.TERMINAL_SOCKET_CONNECT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.apache.zeppelin.display.AngularObjectRegistry;
import org.apache.zeppelin.display.AngularObjectRegistryListener;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.shell.terminal.service.TerminalService;
import org.apache.zeppelin.shell.terminal.websocket.TerminalSocket;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TerminalManagerTest {
  private static final String NOTE_ID = "note";
  private static final String PARAGRAPH_ID = "paragraph";

  @Test
  void personalizedUsersShareRegistryWithoutSharingLifecycle() {
    TerminalManager manager = new TerminalManager();
    TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry();
    AngularObjectRegistry registry = registry();
    String firstAuthorization = authorization(listener, "first-user");
    String secondAuthorization = authorization(listener, "second-user");
    String firstStatus = statusName(firstAuthorization);
    String secondStatus = statusName(secondAuthorization);
    manager.setInterpreterContext(
        listener, context("first-user", registry), firstAuthorization, firstStatus);
    manager.setInterpreterContext(
        listener, context("second-user", registry), secondAuthorization, secondStatus);
    assertTrue(manager.claimInterpreterContext(
        listener, NOTE_ID, PARAGRAPH_ID, "first-user", firstAuthorization));
    assertTrue(manager.claimInterpreterContext(
        listener, NOTE_ID, PARAGRAPH_ID, "second-user", secondAuthorization));
    TerminalSocket firstSocket = mock(TerminalSocket.class);
    TerminalSocket secondSocket = mock(TerminalSocket.class);
    TerminalService firstService = mock(TerminalService.class);
    TerminalService secondService = mock(TerminalService.class);
    assertTrue(manager.addTerminalService(firstSocket, firstService, listener));
    assertTrue(manager.addTerminalService(secondSocket, secondService, listener));

    manager.onWebSocketConnect(
        listener, NOTE_ID, PARAGRAPH_ID, "first-user", firstAuthorization);
    manager.onWebSocketConnect(
        listener, NOTE_ID, PARAGRAPH_ID, "second-user", secondAuthorization);
    manager.onWebSocketClose(
        firstSocket, listener, NOTE_ID, PARAGRAPH_ID, "first-user", firstAuthorization);

    assertNull(status(registry, firstStatus));
    assertEquals(TERMINAL_SOCKET_CONNECT, status(registry, secondStatus));
    verify(firstService).close();
    verify(secondService, never()).close();

    manager.onWebSocketError(
        secondSocket, listener, NOTE_ID, PARAGRAPH_ID, "second-user", secondAuthorization);
    assertNull(status(registry, secondStatus));
    verify(secondService).close();
  }

  @Test
  void sameOwnerLateCloseCannotChangeNewerExecution() {
    TerminalManager manager = new TerminalManager();
    TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry();
    AngularObjectRegistry registry = registry();
    TerminalSocket firstSocket = mock(TerminalSocket.class);
    TerminalService firstService = mock(TerminalService.class);
    String firstAuthorization = authorization(listener, "user");
    String firstStatus = statusName(firstAuthorization);
    manager.setInterpreterContext(
        listener, context("user", registry), firstAuthorization, firstStatus);
    assertTrue(manager.claimInterpreterContext(
        listener, NOTE_ID, PARAGRAPH_ID, "user", firstAuthorization));
    assertTrue(manager.addTerminalService(firstSocket, firstService, listener));
    manager.onWebSocketConnect(
        listener, NOTE_ID, PARAGRAPH_ID, "user", firstAuthorization);

    TerminalSocket secondSocket = mock(TerminalSocket.class);
    TerminalService secondService = mock(TerminalService.class);
    String secondAuthorization = authorization(listener, "user");
    String secondStatus = statusName(secondAuthorization);
    manager.setInterpreterContext(
        listener, context("user", registry), secondAuthorization, secondStatus);
    assertTrue(manager.claimInterpreterContext(
        listener, NOTE_ID, PARAGRAPH_ID, "user", secondAuthorization));
    assertTrue(manager.addTerminalService(secondSocket, secondService, listener));
    manager.onWebSocketConnect(
        listener, NOTE_ID, PARAGRAPH_ID, "user", secondAuthorization);

    manager.onWebSocketClose(
        firstSocket, listener, NOTE_ID, PARAGRAPH_ID, "user", firstAuthorization);
    manager.onWebSocketError(
        firstSocket, listener, NOTE_ID, PARAGRAPH_ID, "user", firstAuthorization);

    assertNull(status(registry, firstStatus));
    assertEquals(TERMINAL_SOCKET_CONNECT, status(registry, secondStatus));
    verify(firstService).close();
    verify(secondService, never()).close();
  }

  @Test
  void listenerCleanupClosesOnlyOwnedServicesAndStatuses() {
    TerminalManager manager = new TerminalManager();
    TerminalAuthorizationRegistry firstListener = new TerminalAuthorizationRegistry();
    TerminalAuthorizationRegistry secondListener = new TerminalAuthorizationRegistry();
    AngularObjectRegistry firstRegistry = registry();
    AngularObjectRegistry secondRegistry = registry();
    String firstAuthorization = authorization(firstListener, "user");
    String secondAuthorization = authorization(secondListener, "user");
    String firstStatus = statusName(firstAuthorization);
    String secondStatus = statusName(secondAuthorization);
    manager.setInterpreterContext(
        firstListener, context("user", firstRegistry), firstAuthorization, firstStatus);
    manager.setInterpreterContext(
        secondListener, context("user", secondRegistry), secondAuthorization, secondStatus);
    assertTrue(manager.claimInterpreterContext(
        firstListener, NOTE_ID, PARAGRAPH_ID, "user", firstAuthorization));
    assertTrue(manager.claimInterpreterContext(
        secondListener, NOTE_ID, PARAGRAPH_ID, "user", secondAuthorization));
    TerminalService firstService = mock(TerminalService.class);
    TerminalService secondService = mock(TerminalService.class);
    manager.addTerminalService(mock(TerminalSocket.class), firstService, firstListener);
    manager.addTerminalService(mock(TerminalSocket.class), secondService, secondListener);
    manager.onWebSocketConnect(
        firstListener, NOTE_ID, PARAGRAPH_ID, "user", firstAuthorization);
    manager.onWebSocketConnect(
        secondListener, NOTE_ID, PARAGRAPH_ID, "user", secondAuthorization);

    firstListener.close();
    manager.cleanTerminalServices(firstListener);
    manager.cleanInterpreterContexts(firstListener);

    assertNull(status(firstRegistry, firstStatus));
    assertEquals(TERMINAL_SOCKET_CONNECT, status(secondRegistry, secondStatus));
    verify(firstService).close();
    verify(secondService, never()).close();
  }

  @Test
  void legacyCommandInjectionIsRejected() {
    TerminalManager manager = new TerminalManager();
    TerminalAuthorizationRegistry firstListener = new TerminalAuthorizationRegistry();
    TerminalAuthorizationRegistry secondListener = new TerminalAuthorizationRegistry();
    TerminalService firstService = mock(TerminalService.class);
    TerminalService secondService = mock(TerminalService.class);
    manager.addTerminalService(mock(TerminalSocket.class), firstService, firstListener);
    manager.addTerminalService(mock(TerminalSocket.class), secondService, secondListener);

    assertThrows(
        UnsupportedOperationException.class,
        () -> manager.runCommand(firstListener, "kinit command"));

    verify(firstService, never()).onCommand("kinit command\r");
    verify(secondService, never()).onCommand("kinit command\r");
  }

  @Test
  void delayedExactRevocationCannotCloseNewerSameOwnerExecution() {
    TerminalManager manager = new TerminalManager();
    TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry();
    AngularObjectRegistry sharedRegistry = registry();
    TerminalExecutionIdentity oldIdentity = identity("user", "old-generation");
    TerminalExecutionIdentity newIdentity = identity("user", "new-generation");
    listener.issue(oldIdentity, "old-key", true);
    manager.setInterpreterContext(
        listener, context("user", sharedRegistry), oldIdentity,
        statusName(oldIdentity.getAuthorizationId()));
    assertTrue(manager.claimInterpreterContext(listener, oldIdentity));
    TerminalSocket oldSocket = mock(TerminalSocket.class);
    TerminalService oldService = mock(TerminalService.class);
    assertTrue(manager.addTerminalService(oldSocket, oldService, listener, oldIdentity));

    listener.issue(newIdentity, "new-key", true);
    manager.setInterpreterContext(
        listener, context("user", sharedRegistry), newIdentity,
        statusName(newIdentity.getAuthorizationId()));
    assertTrue(manager.claimInterpreterContext(listener, newIdentity));
    TerminalSocket newSocket = mock(TerminalSocket.class);
    TerminalService newService = mock(TerminalService.class);
    assertTrue(manager.addTerminalService(newSocket, newService, listener, newIdentity));
    manager.onWebSocketConnect(listener, newIdentity);

    manager.revokeTerminalExecution(listener, oldIdentity);

    verify(oldService).close();
    verify(oldSocket).closeForRevokedExecution();
    verify(newService, never()).close();
    verify(newSocket, never()).closeForRevokedExecution();
    assertEquals(
        TERMINAL_SOCKET_CONNECT,
        status(sharedRegistry, statusName(newIdentity.getAuthorizationId())));
  }

  @Test
  void unclaimedContextExpiresWithoutRegistryActivity() throws Exception {
    ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    try {
      TerminalManager manager = new TerminalManager(executor);
      TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry(
          new SecureRandom(), Clock.systemUTC(), 25);
      String authorization = authorization(listener, "user");
      manager.setInterpreterContext(
          listener, context("user", registry()), authorization, statusName(authorization));

      await(() -> manager.interpreterContextCount() == 0
          && listener.pendingAuthorizationCount() == 0);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void controlLeaseIsAuthenticatedMonotonicAndFailsClosedOnExpiry() {
    ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
    ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
    ArgumentCaptor<Runnable> tasks = ArgumentCaptor.forClass(Runnable.class);
    doReturn(scheduled).when(executor)
        .schedule(tasks.capture(), anyLong(), any(TimeUnit.class));
    AtomicLong nanoTime = new AtomicLong();
    TerminalManager manager = new TerminalManager(executor, nanoTime::get);
    TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry();
    String leaseKey = "control-lease-key";
    TerminalExecutionIdentity identity = identity("user", "lease-generation");
    listener.issue(identity, "execution-key", true);
    assertTrue(manager.setInterpreterContext(
        listener, context("user", registry(), leaseKey), identity,
        statusName(identity.getAuthorizationId())));
    assertTrue(manager.claimInterpreterContext(listener, identity));
    TerminalSocket socket = mock(TerminalSocket.class);
    TerminalService service = mock(TerminalService.class);
    assertTrue(manager.addTerminalService(socket, service, listener, identity));

    assertFalse(manager.renewTerminalExecution(listener, identity, "wrong-key", 1));
    assertTrue(manager.renewTerminalExecution(listener, identity, leaseKey, 1));
    assertFalse(manager.renewTerminalExecution(listener, identity, leaseKey, 1));
    TerminalExecutionIdentity oldServerGeneration = new TerminalExecutionIdentity(
        identity.getNoteId(), identity.getParagraphId(), identity.getExecutionOwner(),
        identity.getAuthorizationId(), identity.getExecutionGeneration(),
        identity.getTerminalSessionGeneration(), identity.getInterpreterProcessId(),
        identity.getInterpreterSessionId(), "old-server-generation");
    assertFalse(manager.renewTerminalExecution(
        listener, oldServerGeneration, leaseKey, 2));

    tasks.getAllValues().get(1).run();
    verify(service, never()).close();
    nanoTime.set(TimeUnit.MILLISECONDS.toNanos(
        TerminalManager.CONTROL_LEASE_TIMEOUT_MILLIS) + 1);
    tasks.getAllValues().get(2).run();
    verify(service).close();
    verify(socket).closeForRevokedExecution();
  }

  @Test
  void delayedOldLeaseExpiryCannotCloseReplacementExecution() {
    ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
    ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
    ArgumentCaptor<Runnable> tasks = ArgumentCaptor.forClass(Runnable.class);
    doReturn(scheduled).when(executor)
        .schedule(tasks.capture(), anyLong(), any(TimeUnit.class));
    TerminalManager manager = new TerminalManager(executor);
    TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry();
    TerminalExecutionIdentity oldIdentity = identity("user", "old-lease-generation");
    listener.issue(oldIdentity, "old-execution-key", true);
    assertTrue(manager.setInterpreterContext(
        listener, context("user", registry(), "old-lease-key"), oldIdentity,
        statusName(oldIdentity.getAuthorizationId())));

    TerminalExecutionIdentity replacement = identity("user", "replacement-generation");
    listener.issue(replacement, "replacement-execution-key", true);
    assertTrue(manager.setInterpreterContext(
        listener, context("user", registry(), "replacement-lease-key"), replacement,
        statusName(replacement.getAuthorizationId())));
    assertTrue(manager.claimInterpreterContext(listener, replacement));
    TerminalSocket socket = mock(TerminalSocket.class);
    TerminalService service = mock(TerminalService.class);
    assertTrue(manager.addTerminalService(socket, service, listener, replacement));

    tasks.getAllValues().get(1).run();

    verify(service, never()).close();
    verify(socket, never()).closeForRevokedExecution();
    assertEquals(1, manager.interpreterContextCount());
  }

  @Test
  void listenerProcessAndServerGenerationsRouteOnlyTheExactExecution() {
    TerminalManager manager = new TerminalManager();
    TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry();
    TerminalAuthorizationRegistry otherListener = new TerminalAuthorizationRegistry();
    TerminalExecutionIdentity identity = identity("user", "server-generation");
    listener.issue(identity, "execution-key", true);
    assertTrue(manager.setInterpreterContext(
        listener, context("user", registry()), identity,
        statusName(identity.getAuthorizationId())));
    assertTrue(manager.claimInterpreterContext(listener, identity));
    TerminalSocket socket = mock(TerminalSocket.class);
    TerminalService service = mock(TerminalService.class);
    assertTrue(manager.addTerminalService(socket, service, listener, identity));

    TerminalExecutionIdentity wrongProcess = new TerminalExecutionIdentity(
        identity.getNoteId(), identity.getParagraphId(), identity.getExecutionOwner(),
        identity.getAuthorizationId(), identity.getExecutionGeneration(),
        identity.getTerminalSessionGeneration(), "other-process",
        identity.getInterpreterSessionId(), identity.getServerGeneration());
    TerminalExecutionIdentity wrongServer = new TerminalExecutionIdentity(
        identity.getNoteId(), identity.getParagraphId(), identity.getExecutionOwner(),
        identity.getAuthorizationId(), identity.getExecutionGeneration(),
        identity.getTerminalSessionGeneration(), identity.getInterpreterProcessId(),
        identity.getInterpreterSessionId(), "other-server-generation");

    manager.revokeTerminalExecution(otherListener, identity);
    manager.revokeTerminalExecution(listener, wrongProcess);
    manager.revokeTerminalExecution(listener, wrongServer);

    verify(service, never()).close();
    verify(socket, never()).closeForRevokedExecution();

    manager.revokeTerminalExecution(listener, identity);

    verify(service).close();
    verify(socket).closeForRevokedExecution();
  }

  @Test
  void overdueLeaseCannotBeRenewedWhenSchedulerCallbackIsDelayed() {
    ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
    ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
    doReturn(scheduled).when(executor)
        .schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    AtomicLong nanoTime = new AtomicLong();
    TerminalManager manager = new TerminalManager(executor, nanoTime::get);
    TerminalAuthorizationRegistry listener = new TerminalAuthorizationRegistry();
    String leaseKey = "lease-key";
    TerminalExecutionIdentity identity = identity("user", "generation");
    listener.issue(identity, "execution-key", true);
    assertTrue(manager.setInterpreterContext(
        listener, context("user", registry(), leaseKey), identity,
        statusName(identity.getAuthorizationId())));
    assertTrue(manager.claimInterpreterContext(listener, identity));
    TerminalSocket socket = mock(TerminalSocket.class);
    TerminalService service = mock(TerminalService.class);
    assertTrue(manager.addTerminalService(socket, service, listener, identity));

    nanoTime.set(TimeUnit.MILLISECONDS.toNanos(
        TerminalManager.CONTROL_LEASE_TIMEOUT_MILLIS) + 1);

    assertFalse(manager.renewTerminalExecution(listener, identity, leaseKey, 1));
    verify(service).close();
    verify(socket).closeForRevokedExecution();
  }

  private AngularObjectRegistry registry() {
    return new AngularObjectRegistry("group", mock(AngularObjectRegistryListener.class));
  }

  private InterpreterContext context(String owner, AngularObjectRegistry registry) {
    return context(owner, registry, null);
  }

  private InterpreterContext context(
      String owner, AngularObjectRegistry registry, String leaseKey) {
    InterpreterContext context = mock(InterpreterContext.class);
    AuthenticationInfo authenticationInfo = new AuthenticationInfo(owner);
    authenticationInfo.setTerminalControlLeaseKey(leaseKey);
    when(context.getNoteId()).thenReturn(NOTE_ID);
    when(context.getParagraphId()).thenReturn(PARAGRAPH_ID);
    when(context.getAuthenticationInfo()).thenReturn(authenticationInfo);
    when(context.getAngularObjectRegistry()).thenReturn(registry);
    return context;
  }

  private String authorization(TerminalAuthorizationRegistry listener, String owner) {
    return listener.issue(NOTE_ID, PARAGRAPH_ID, owner, owner + "-key");
  }

  private TerminalExecutionIdentity identity(String owner, String generation) {
    return new TerminalExecutionIdentity(
        NOTE_ID, PARAGRAPH_ID, owner, SessionProof.generateKey(), generation,
        generation + "-terminal-session", "process", "interpreter-session");
  }

  private String statusName(String authorization) {
    return TerminalAuthorizationRegistry.terminalStatusName(authorization);
  }

  private Object status(AngularObjectRegistry registry, String name) {
    return registry.get(name, NOTE_ID, PARAGRAPH_ID) == null
        ? null : registry.get(name, NOTE_ID, PARAGRAPH_ID).get();
  }

  private void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(condition.getAsBoolean(), "Timed out waiting for terminal cleanup");
  }
}
