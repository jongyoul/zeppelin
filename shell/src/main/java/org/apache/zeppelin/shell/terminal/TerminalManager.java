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

import static org.apache.zeppelin.shell.TerminalInterpreter.TERMINAL_SOCKET_CLOSE;
import static org.apache.zeppelin.shell.TerminalInterpreter.TERMINAL_SOCKET_CONNECT;
import static org.apache.zeppelin.shell.TerminalInterpreter.TERMINAL_SOCKET_ERROR;

import java.util.ArrayList;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.shell.terminal.service.TerminalService;
import org.apache.zeppelin.shell.terminal.websocket.TerminalSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Each notebook supports multiple terminals.
public class TerminalManager {
  private static final Logger LOGGER = LoggerFactory.getLogger(TerminalManager.class);
  static final long CONTROL_LEASE_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(30);

  private final Map<TerminalSocket, TerminalServiceRegistration> terminalSocket2Service;
  private final Map<TerminalContextKey, TerminalContextRegistration> interpreterContexts;
  private final ScheduledExecutorService contextCleanupExecutor;
  private final LongSupplier nanoTime;

  private static TerminalManager instance;

  public static synchronized TerminalManager getInstance() {
    if (instance == null) {
      instance = new TerminalManager();
    }
    return instance;
  }

  TerminalManager() {
    this(createContextCleanupExecutor());
  }

  private static ScheduledExecutorService createContextCleanupExecutor() {
    ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
      Thread thread = new Thread(runnable, "terminal-context-cleanup");
      thread.setDaemon(true);
      return thread;
    });
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }

  TerminalManager(ScheduledExecutorService contextCleanupExecutor) {
    this(contextCleanupExecutor, System::nanoTime);
  }

  TerminalManager(
      ScheduledExecutorService contextCleanupExecutor, LongSupplier nanoTime) {
    terminalSocket2Service = new ConcurrentHashMap<>();
    interpreterContexts = new ConcurrentHashMap<>();
    this.contextCleanupExecutor = contextCleanupExecutor;
    this.nanoTime = nanoTime;
  }

  boolean addTerminalService(
      TerminalSocket terminalSocket, TerminalService terminalService,
      TerminalAuthorizationRegistry authorizationRegistry) {
    return authorizationRegistry.executeIfOpen(() -> {
      terminalSocket2Service.put(
          terminalSocket,
          new TerminalServiceRegistration(terminalService, authorizationRegistry));
      return true;
    });
  }

  /**
   * @deprecated terminal services require a listener and verified execution identity
   */
  @Deprecated
  public TerminalService addTerminalService(TerminalSocket terminalSocket) {
    throw new UnsupportedOperationException(
        "Terminal services require listener and execution authorization identity");
  }

  public boolean addTerminalService(
      TerminalSocket terminalSocket, TerminalService terminalService,
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity) {
    synchronized (this) {
      return authorizationRegistry.executeIfOpen(() -> {
        TerminalContextRegistration context = currentRegistration(
            authorizationRegistry, identity);
        if (context == null || !context.claimed) {
          return false;
        }
        terminalSocket2Service.put(
            terminalSocket,
            new TerminalServiceRegistration(
                terminalService, authorizationRegistry, identity));
        return true;
      });
    }
  }

  public void revokeTerminalExecution(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity) {
    List<Map.Entry<TerminalSocket, TerminalServiceRegistration>> servicesToClose =
        new ArrayList<>();
    synchronized (this) {
      authorizationRegistry.revoke(identity);
      for (Map.Entry<TerminalSocket, TerminalServiceRegistration> entry
          : terminalSocket2Service.entrySet()) {
        if (entry.getValue().matches(authorizationRegistry, identity)
            && terminalSocket2Service.remove(entry.getKey(), entry.getValue())) {
          servicesToClose.add(entry);
        }
      }
      TerminalContextKey key = new TerminalContextKey(
          authorizationRegistry, identity.getNoteId(), identity.getParagraphId(),
          identity.getExecutionOwner());
      TerminalContextRegistration context = interpreterContexts.get(key);
      if (context != null && identity.equals(context.identity)
          && interpreterContexts.remove(key, context)) {
        cleanupRegistration(context);
      }
    }
    for (Map.Entry<TerminalSocket, TerminalServiceRegistration> entry : servicesToClose) {
      entry.getValue().terminalService.close();
      entry.getKey().closeForRevokedExecution();
    }
  }

  /** @deprecated retained for binary compatibility; removes only the exact socket service. */
  @Deprecated
  public void removeTerminalService(TerminalSocket terminalSocket) {
    TerminalServiceRegistration registration = terminalSocket2Service.remove(terminalSocket);
    if (registration != null) {
      registration.terminalService.close();
    }
  }

  /** @deprecated ownerless note-wide cleanup is not safe for execution-scoped terminals. */
  @Deprecated
  public void cleanIntpContext(String noteId) {
    throw new UnsupportedOperationException(
        "Terminal context cleanup requires listener and execution authorization identity");
  }

  /** @deprecated injecting a command into user-owned PTYs is not supported. */
  @Deprecated
  public void runCommand(String command) {
    throw new UnsupportedOperationException(
        "Global terminal command injection is no longer supported");
  }

  /** @deprecated ownerless contexts cannot be routed safely. */
  @Deprecated
  public void setInterpreterContext(InterpreterContext intpContext) {
    throw new UnsupportedOperationException(
        "Terminal contexts require listener and execution authorization identity");
  }

  /** @deprecated terminal status requires a verified execution identity. */
  @Deprecated
  public void onWebSocketConnect(String noteId, String paragraphId) {
    throw new UnsupportedOperationException(
        "Terminal status requires verified execution authorization identity");
  }

  /** @deprecated terminal status requires a verified execution identity. */
  @Deprecated
  public void onWebSocketClose(
      TerminalSocket terminalSocket, String noteId, String paragraphId) {
    removeTerminalService(terminalSocket);
    throw new UnsupportedOperationException(
        "Terminal status requires verified execution authorization identity");
  }

  /** @deprecated terminal status requires a verified execution identity. */
  @Deprecated
  public void onWebSocketError(
      TerminalSocket terminalSocket, String noteId, String paragraphId) {
    throw new UnsupportedOperationException(
        "Terminal status requires verified execution authorization identity");
  }

  public synchronized void cleanInterpreterContexts(
      TerminalAuthorizationRegistry authorizationRegistry) {
    for (Map.Entry<TerminalContextKey, TerminalContextRegistration> entry
        : interpreterContexts.entrySet()) {
      if (entry.getKey().authorizationRegistry == authorizationRegistry
          && interpreterContexts.remove(entry.getKey(), entry.getValue())) {
        cleanupRegistration(entry.getValue());
      }
    }
  }

  public void cleanTerminalServices(
      TerminalAuthorizationRegistry authorizationRegistry) {
    for (Map.Entry<TerminalSocket, TerminalServiceRegistration> entry
        : terminalSocket2Service.entrySet()) {
      if (entry.getValue().authorizationRegistry == authorizationRegistry
          && terminalSocket2Service.remove(entry.getKey(), entry.getValue())) {
        entry.getValue().terminalService.close();
      }
    }
  }

  /** @deprecated Kerberos refresh must never write commands into user-owned PTYs. */
  @Deprecated
  public void runCommand(
      TerminalAuthorizationRegistry authorizationRegistry, String command) {
    throw new UnsupportedOperationException(
        "Terminal command injection is no longer supported");
  }

  public synchronized boolean setInterpreterContext(
      TerminalAuthorizationRegistry authorizationRegistry, InterpreterContext intpContext,
      String authorizationId, String terminalStatusName) {
    String executionOwner = intpContext.getAuthenticationInfo() == null
        ? null : intpContext.getAuthenticationInfo().getUser();
    if (executionOwner == null || authorizationId == null) {
      return false;
    }
    TerminalExecutionIdentity identity = new TerminalExecutionIdentity(
        intpContext.getNoteId(), intpContext.getParagraphId(), executionOwner, authorizationId,
        authorizationId, authorizationId, authorizationId, authorizationId);
    return setInterpreterContext(
        authorizationRegistry, intpContext, identity, terminalStatusName);
  }

  public synchronized boolean setInterpreterContext(
      TerminalAuthorizationRegistry authorizationRegistry, InterpreterContext intpContext,
      TerminalExecutionIdentity identity, String terminalStatusName) {
    String executionOwner = intpContext.getAuthenticationInfo() == null
        ? null : intpContext.getAuthenticationInfo().getUser();
    if (executionOwner == null || executionOwner.isEmpty()
        || identity == null || !identity.isComplete()
        || !Objects.equals(intpContext.getNoteId(), identity.getNoteId())
        || !Objects.equals(intpContext.getParagraphId(), identity.getParagraphId())
        || !Objects.equals(executionOwner, identity.getExecutionOwner())) {
      LOGGER.error("Can't register ownerless terminal InterpreterContext for {}@{}",
          intpContext.getNoteId(), intpContext.getParagraphId());
      return false;
    }
    TerminalContextKey key = new TerminalContextKey(
        authorizationRegistry, intpContext.getNoteId(), intpContext.getParagraphId(),
        executionOwner);
    TerminalContextRegistration registration = new TerminalContextRegistration(
        intpContext, identity, terminalStatusName, terminalControlLeaseKey(intpContext, identity));
    return authorizationRegistry.executeIfOpen(() -> {
      TerminalContextRegistration previous = interpreterContexts.put(key, registration);
      if (previous != null) {
        cleanupRegistration(previous);
      }
      long expirationDelayMillis =
          authorizationRegistry.remainingAuthorizationMillis(identity.getAuthorizationId());
      registration.expirationTask = contextCleanupExecutor.schedule(
          () -> expireInterpreterContext(key, registration),
          expirationDelayMillis, TimeUnit.MILLISECONDS);
      scheduleLeaseExpiration(
          authorizationRegistry, registration, registration.lastLeaseSequence);
      return true;
    });
  }

  public synchronized boolean claimInterpreterContext(
      TerminalAuthorizationRegistry authorizationRegistry, String noteId, String paragraphId,
      String executionOwner, String authorizationId) {
    return authorizationRegistry.executeIfOpen(() -> {
      TerminalContextRegistration registration = currentRegistration(
          authorizationRegistry, noteId, paragraphId, executionOwner, authorizationId);
      if (registration == null || registration.claimed) {
        return false;
      }
      registration.claimed = true;
      cancelExpiration(registration);
      return true;
    });
  }

  public boolean renewTerminalExecution(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity, String leaseKey, long leaseSequence) {
    if (identity == null || leaseKey == null || leaseSequence <= 0) {
      return false;
    }
    boolean[] overdue = new boolean[1];
    boolean renewed;
    synchronized (this) {
      renewed = authorizationRegistry.executeIfOpen(() -> {
        TerminalContextRegistration registration = currentRegistration(
            authorizationRegistry, identity);
        if (registration == null || registration.leaseExpired
            || leaseSequence <= registration.lastLeaseSequence
            || !MessageDigest.isEqual(registration.leaseKeyDigest, sha256(leaseKey))) {
          return false;
        }
        if (registration.leaseDeadlineNanos != 0
            && nanoTime.getAsLong() - registration.leaseDeadlineNanos >= 0) {
          registration.leaseExpired = true;
          overdue[0] = true;
          return false;
        }
        registration.lastLeaseSequence = leaseSequence;
        scheduleLeaseExpiration(authorizationRegistry, registration, leaseSequence);
        return true;
      });
    }
    if (overdue[0]) {
      revokeTerminalExecution(authorizationRegistry, identity);
    }
    return renewed;
  }

  public synchronized boolean claimInterpreterContext(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity) {
    return authorizationRegistry.executeIfOpen(() -> {
      TerminalContextRegistration registration = currentRegistration(
          authorizationRegistry, identity);
      if (registration == null || registration.claimed) {
        return false;
      }
      registration.claimed = true;
      cancelExpiration(registration);
      return true;
    });
  }

  public void onWebSocketConnect(
      TerminalAuthorizationRegistry authorizationRegistry, String noteId, String paragraphId,
      String executionOwner, String authorizationId) {
    publishConnectStatus(
        authorizationRegistry, noteId, paragraphId, executionOwner, authorizationId);
  }

  public void onWebSocketConnect(
      TerminalAuthorizationRegistry authorizationRegistry, TerminalExecutionIdentity identity) {
    publishConnectStatus(authorizationRegistry, identity);
  }

  public void onWebSocketClose(
      TerminalSocket terminalSocket, TerminalAuthorizationRegistry authorizationRegistry,
      String noteId, String paragraphId, String executionOwner, String authorizationId) {
    finishStatus(
        authorizationRegistry, noteId, paragraphId, executionOwner, authorizationId,
        TERMINAL_SOCKET_CLOSE);
    removeTerminalService(terminalSocket);
  }

  public void onWebSocketClose(
      TerminalSocket terminalSocket, TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity) {
    finishStatus(authorizationRegistry, identity, TERMINAL_SOCKET_CLOSE);
    removeTerminalService(terminalSocket);
  }

  public void onWebSocketError(
      TerminalSocket terminalSocket, TerminalAuthorizationRegistry authorizationRegistry,
      String noteId, String paragraphId, String executionOwner, String authorizationId) {
    finishStatus(
        authorizationRegistry, noteId, paragraphId, executionOwner, authorizationId,
        TERMINAL_SOCKET_ERROR);
    removeTerminalService(terminalSocket);
  }

  public void onWebSocketError(
      TerminalSocket terminalSocket, TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity) {
    finishStatus(authorizationRegistry, identity, TERMINAL_SOCKET_ERROR);
    removeTerminalService(terminalSocket);
  }

  private synchronized void publishConnectStatus(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity) {
    TerminalContextRegistration registration = currentRegistration(
        authorizationRegistry, identity);
    if (registration == null || !registration.claimed) {
      return;
    }
    InterpreterContext intpContext = registration.interpreterContext;
    intpContext.getAngularObjectRegistry().add(
        registration.terminalStatusName, TERMINAL_SOCKET_CONNECT,
        intpContext.getNoteId(), intpContext.getParagraphId());
    registration.statusObjectPresent = true;
  }

  private synchronized void finishStatus(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity, String status) {
    TerminalContextKey key = new TerminalContextKey(
        authorizationRegistry, identity.getNoteId(), identity.getParagraphId(),
        identity.getExecutionOwner());
    TerminalContextRegistration registration = currentRegistration(
        authorizationRegistry, identity);
    if (registration == null) {
      return;
    }
    InterpreterContext intpContext = registration.interpreterContext;
    if (registration.statusObjectPresent) {
      intpContext.getAngularObjectRegistry().add(
          registration.terminalStatusName, status,
          intpContext.getNoteId(), intpContext.getParagraphId());
      removeStatusObject(registration);
    }
    if (interpreterContexts.remove(key, registration)) {
      cleanupRegistration(registration);
    }
  }

  private synchronized void publishConnectStatus(
      TerminalAuthorizationRegistry authorizationRegistry, String noteId, String paragraphId,
      String executionOwner, String authorizationId) {
    TerminalContextRegistration registration = currentRegistration(
        authorizationRegistry, noteId, paragraphId, executionOwner, authorizationId);
    if (registration == null || !registration.claimed) {
      LOGGER.error("Can't find terminal InterpreterContext for {}@{}", noteId, paragraphId);
      return;
    }
    InterpreterContext intpContext = registration.interpreterContext;
    intpContext.getAngularObjectRegistry().add(
        registration.terminalStatusName, TERMINAL_SOCKET_CONNECT,
        intpContext.getNoteId(), intpContext.getParagraphId());
    registration.statusObjectPresent = true;
  }

  private synchronized void finishStatus(
      TerminalAuthorizationRegistry authorizationRegistry, String noteId, String paragraphId,
      String executionOwner, String authorizationId, String status) {
    TerminalContextKey key =
        new TerminalContextKey(authorizationRegistry, noteId, paragraphId, executionOwner);
    TerminalContextRegistration registration = currentRegistration(
        authorizationRegistry, noteId, paragraphId, executionOwner, authorizationId);
    if (registration == null) {
      return;
    }
    InterpreterContext intpContext = registration.interpreterContext;
    if (registration.statusObjectPresent) {
      intpContext.getAngularObjectRegistry().add(
          registration.terminalStatusName, status,
          intpContext.getNoteId(), intpContext.getParagraphId());
      removeStatusObject(registration);
    }
    if (interpreterContexts.remove(key, registration)) {
      cleanupRegistration(registration);
    }
  }

  private synchronized void expireInterpreterContext(
      TerminalContextKey key, TerminalContextRegistration registration) {
    if (!registration.claimed && interpreterContexts.remove(key, registration)) {
      cleanupRegistration(registration);
    }
  }

  private void scheduleLeaseExpiration(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalContextRegistration registration, long expectedSequence) {
    if (registration.leaseExpirationTask != null) {
      registration.leaseExpirationTask.cancel(false);
    }
    long delayNanos = TimeUnit.MILLISECONDS.toNanos(CONTROL_LEASE_TIMEOUT_MILLIS);
    registration.leaseDeadlineNanos = nanoTime.getAsLong() + delayNanos;
    registration.leaseExpirationTask = contextCleanupExecutor.schedule(
        () -> expireTerminalLease(
            authorizationRegistry, registration, expectedSequence),
        delayNanos, TimeUnit.NANOSECONDS);
  }

  private void expireTerminalLease(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalContextRegistration registration, long expectedSequence) {
    synchronized (this) {
      if (registration.leaseExpired
          || registration.lastLeaseSequence != expectedSequence
          || currentRegistration(authorizationRegistry, registration.identity) != registration) {
        return;
      }
      long remainingNanos = registration.leaseDeadlineNanos - nanoTime.getAsLong();
      if (remainingNanos > 0) {
        registration.leaseExpirationTask = contextCleanupExecutor.schedule(
            () -> expireTerminalLease(
                authorizationRegistry, registration, expectedSequence),
            remainingNanos, TimeUnit.NANOSECONDS);
        return;
      }
      registration.leaseExpired = true;
      registration.leaseExpirationTask = null;
    }
    revokeTerminalExecution(authorizationRegistry, registration.identity);
  }

  private TerminalContextRegistration currentRegistration(
      TerminalAuthorizationRegistry authorizationRegistry, String noteId, String paragraphId,
      String executionOwner, String authorizationId) {
    TerminalContextRegistration registration = interpreterContexts.get(
        new TerminalContextKey(authorizationRegistry, noteId, paragraphId, executionOwner));
    if (registration == null || !Objects.equals(registration.authorizationId, authorizationId)) {
      return null;
    }
    return registration;
  }

  private TerminalContextRegistration currentRegistration(
      TerminalAuthorizationRegistry authorizationRegistry,
      TerminalExecutionIdentity identity) {
    if (identity == null) {
      return null;
    }
    TerminalContextRegistration registration = interpreterContexts.get(
        new TerminalContextKey(
            authorizationRegistry, identity.getNoteId(), identity.getParagraphId(),
            identity.getExecutionOwner()));
    return registration != null && identity.equals(registration.identity) ? registration : null;
  }

  private void removeStatusObject(TerminalContextRegistration registration) {
    if (!registration.statusObjectPresent) {
      return;
    }
    InterpreterContext intpContext = registration.interpreterContext;
    intpContext.getAngularObjectRegistry().remove(
        registration.terminalStatusName,
        intpContext.getNoteId(), intpContext.getParagraphId());
    registration.statusObjectPresent = false;
  }

  private void cleanupRegistration(TerminalContextRegistration registration) {
    cancelExpiration(registration);
    if (registration.leaseExpirationTask != null) {
      registration.leaseExpirationTask.cancel(false);
      registration.leaseExpirationTask = null;
    }
    removeStatusObject(registration);
  }

  private static String terminalControlLeaseKey(
      InterpreterContext context, TerminalExecutionIdentity identity) {
    String leaseKey = context.getAuthenticationInfo() == null
        ? null : context.getAuthenticationInfo().getTerminalControlLeaseKey();
    return leaseKey == null || leaseKey.isEmpty() ? identity.getAuthorizationId() : leaseKey;
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private void cancelExpiration(TerminalContextRegistration registration) {
    if (registration.expirationTask != null) {
      registration.expirationTask.cancel(false);
      registration.expirationTask = null;
    }
  }

  synchronized int interpreterContextCount() {
    return interpreterContexts.size();
  }

  private static final class TerminalContextKey {
    private final TerminalAuthorizationRegistry authorizationRegistry;
    private final String noteId;
    private final String paragraphId;
    private final String executionOwner;

    private TerminalContextKey(
        TerminalAuthorizationRegistry authorizationRegistry, String noteId, String paragraphId,
        String executionOwner) {
      this.authorizationRegistry = authorizationRegistry;
      this.noteId = noteId;
      this.paragraphId = paragraphId;
      this.executionOwner = executionOwner;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof TerminalContextKey)) {
        return false;
      }
      TerminalContextKey that = (TerminalContextKey) other;
      return authorizationRegistry == that.authorizationRegistry
          && Objects.equals(noteId, that.noteId)
          && Objects.equals(paragraphId, that.paragraphId)
          && Objects.equals(executionOwner, that.executionOwner);
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          System.identityHashCode(authorizationRegistry), noteId, paragraphId, executionOwner);
    }
  }

  private static final class TerminalContextRegistration {
    private final InterpreterContext interpreterContext;
    private final String authorizationId;
    private final TerminalExecutionIdentity identity;
    private final String terminalStatusName;
    private final byte[] leaseKeyDigest;
    private ScheduledFuture<?> expirationTask;
    private ScheduledFuture<?> leaseExpirationTask;
    private long lastLeaseSequence;
    private long leaseDeadlineNanos;
    private boolean leaseExpired;
    private boolean claimed;
    private boolean statusObjectPresent;

    private TerminalContextRegistration(
        InterpreterContext interpreterContext, TerminalExecutionIdentity identity,
        String terminalStatusName, String leaseKey) {
      this.interpreterContext = interpreterContext;
      this.identity = identity;
      this.authorizationId = identity.getAuthorizationId();
      this.terminalStatusName = terminalStatusName;
      this.leaseKeyDigest = sha256(leaseKey);
    }
  }

  private static final class TerminalServiceRegistration {
    private final TerminalService terminalService;
    private final TerminalAuthorizationRegistry authorizationRegistry;
    private final TerminalExecutionIdentity identity;

    private TerminalServiceRegistration(
        TerminalService terminalService,
        TerminalAuthorizationRegistry authorizationRegistry) {
      this.terminalService = terminalService;
      this.authorizationRegistry = authorizationRegistry;
      this.identity = null;
    }

    private TerminalServiceRegistration(
        TerminalService terminalService,
        TerminalAuthorizationRegistry authorizationRegistry,
        TerminalExecutionIdentity identity) {
      this.terminalService = terminalService;
      this.authorizationRegistry = authorizationRegistry;
      this.identity = identity;
    }

    private boolean matches(
        TerminalAuthorizationRegistry registry, TerminalExecutionIdentity targetIdentity) {
      return authorizationRegistry == registry && targetIdentity.equals(identity);
    }
  }
}
