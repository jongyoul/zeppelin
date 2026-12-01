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

package org.apache.zeppelin.interpreter;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.thrift.TException;
import org.apache.thrift.server.ServerContext;
import org.apache.thrift.server.TServerEventHandler;
import org.apache.thrift.server.TThreadPoolServer;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.transport.TSaslServerTransport;
import org.apache.thrift.transport.TServerSocket;
import org.apache.thrift.transport.TTransport;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.display.AngularObject;
import org.apache.zeppelin.interpreter.remote.AppendOutputRunner;
import org.apache.zeppelin.interpreter.remote.InvokeResourceMethodEventMessage;
import org.apache.zeppelin.interpreter.remote.RemoteAngularObject;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcessListener;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterUtils;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.LibraryMetadata;
import org.apache.zeppelin.interpreter.thrift.ParagraphInfo;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.interpreter.thrift.OutputAppendEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateAllEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateEvent;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterEventService;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage;
import org.apache.zeppelin.interpreter.thrift.RunParagraphsEvent;
import org.apache.zeppelin.interpreter.thrift.WebUrlInfo;
import org.apache.zeppelin.notebook.AuthorizationService;
import org.apache.zeppelin.notebook.Note;
import org.apache.zeppelin.notebook.Paragraph;
import org.apache.zeppelin.resource.RemoteResource;
import org.apache.zeppelin.resource.Resource;
import org.apache.zeppelin.resource.ResourceId;
import org.apache.zeppelin.resource.ResourcePool;
import org.apache.zeppelin.resource.ResourceResponseErrors;
import org.apache.zeppelin.resource.ResourceResponseDeserializer;
import org.apache.zeppelin.resource.ResourceResponseLimits;
import org.apache.zeppelin.resource.ResourceResponseMethodInvoker;
import org.apache.zeppelin.resource.ResourceResponseSerializer;
import org.apache.zeppelin.resource.ResourceSet;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.NameCallback;
import javax.security.auth.callback.PasswordCallback;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.sasl.AuthorizeCallback;
import javax.security.sasl.RealmCallback;
import javax.security.sasl.RealmChoiceCallback;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class RemoteInterpreterEventServer implements RemoteInterpreterEventService.Iface {

  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterEventServer.class);
  private static final Gson GSON = new Gson();
  private static final int CALLBACK_TOKEN_BYTES = 32;
  private static final int MAX_LIBRARY_ENTRIES = 10_000;
  private static final int MAX_QUEUED_ACTIONS_PER_EXECUTION = 32;
  private static final long ASYNC_CALLBACK_LEASE_NANOS = TimeUnit.MINUTES.toNanos(5);
  private static final Set<ExecutionCallbackClass> ASYNC_CALLBACK_CLASSES =
      Collections.unmodifiableSet(EnumSet.of(
          ExecutionCallbackClass.OUTPUT_MUTATION,
          ExecutionCallbackClass.ANGULAR_MUTATION,
          ExecutionCallbackClass.RUNTIME_INFO,
          ExecutionCallbackClass.CONFIG_MUTATION));
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final ThreadLocal<String> AUTHENTICATED_INTERPRETER_GROUP = new ThreadLocal<>();
  private static final ThreadLocal<CallbackCredential> AUTHENTICATED_CREDENTIAL =
      new ThreadLocal<>();
  private static final ThreadLocal<ExecutionIdentity> AUTHENTICATED_EXECUTION =
      new ThreadLocal<>();
  private static final ThreadLocal<ExecutionAuthorization> AUTHORIZED_EXECUTION_CALLBACK =
      new ThreadLocal<>();

  private int port;
  private String host;
  private ZeppelinConfiguration zConf;
  private TThreadPoolServer thriftServer;
  private ExecutorService callbackExecutor;
  private InterpreterSettingManager interpreterSettingManager;
  private final Map<String, CallbackCredential> callbackCredentials = new ConcurrentHashMap<>();
  private final Map<String, CallbackCredential> callbackCredentialsByAuthenticationId =
      new ConcurrentHashMap<>();
  private final Map<String, ExecutionIdentity> executionsByAuthenticationId =
      new ConcurrentHashMap<>();
  private final Map<String, ExecutionIdentity> executionsById = new ConcurrentHashMap<>();
  private final Map<ExecutionSourceKey, ExecutionIdentity> executionsBySource =
      new ConcurrentHashMap<>();
  private final Map<String, QueuedExecutionAuthorization> queuedAuthorizations =
      new ConcurrentHashMap<>();
  private final Semaphore libraryReadPermits = new Semaphore(2, true);

  private final ScheduledExecutorService appendService =
      Executors.newSingleThreadScheduledExecutor();
  private ScheduledFuture<?> appendFuture;
  private AppendOutputRunner runner;
  private final RemoteInterpreterProcessListener listener;

  public RemoteInterpreterEventServer(ZeppelinConfiguration zConf,
                                      InterpreterSettingManager interpreterSettingManager) {
    this.zConf = zConf;
    this.interpreterSettingManager = interpreterSettingManager;
    this.listener = interpreterSettingManager.getRemoteInterpreterProcessListener();
  }

  public void start() throws IOException {
    Thread startingThread = new Thread() {
      @Override
      public void run() {
        try (TServerSocket tSocket = new TServerSocket(
            zConf.getZeppelinServerRpcPort().orElse(
                RemoteInterpreterUtils.findAvailablePort(zConf.getZeppelinServerRPCPortRange())),
            InterpreterRpcSasl.SASL_SOCKET_TIMEOUT_MILLIS)
        ) {
          port = tSocket.getServerSocket().getLocalPort();
          host = RemoteInterpreterUtils.findAvailableHostAddress();
          LOGGER.info("InterpreterEventServer is starting at {}:{}", host, port);
          RemoteInterpreterEventService.Processor<RemoteInterpreterEventServer> processor =
              new RemoteInterpreterEventService.Processor<>(RemoteInterpreterEventServer.this);
          TSaslServerTransport.Factory transportFactory = new TSaslServerTransport.Factory(
              RemoteInterpreterEventClient.SASL_MECHANISM,
              RemoteInterpreterEventClient.SASL_PROTOCOL,
              RemoteInterpreterEventClient.SASL_SERVER_NAME,
              RemoteInterpreterEventClient.SASL_PROPERTIES,
              createSaslCallbackHandler());
          callbackExecutor = new ThreadPoolExecutor(
              2, 64, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128),
              new ThreadPoolExecutor.CallerRunsPolicy());
          thriftServer = new TThreadPoolServer(
              new TThreadPoolServer.Args(tSocket)
                  .processor(processor)
                  .protocolFactory(new TBinaryProtocol.Factory(
                      true, true, ResourceResponseLimits.MAX_CALLBACK_MESSAGE_BYTES,
                      ResourceResponseLimits.MAX_CONTAINER_ELEMENTS))
                  .transportFactory(transportFactory)
                  .minWorkerThreads(2)
                  .maxWorkerThreads(64)
                  .requestTimeout(30)
                  .requestTimeoutUnit(TimeUnit.SECONDS)
                  .executorService(callbackExecutor));
          thriftServer.setServerEventHandler(new AuthenticationContextCleaner());
          thriftServer.serve();
        } catch (IOException | TTransportException e ) {
          throw new RuntimeException("Fail to create TServerSocket", e);
        }
        LOGGER.info("ThriftServer-Thread finished");
      }
    };
    startingThread.start();
    long start = System.currentTimeMillis();
    while ((System.currentTimeMillis() - start) < 30 * 1000) {
      if (thriftServer != null && thriftServer.isServing()) {
        break;
      }
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
    }

    if (thriftServer != null && !thriftServer.isServing()) {
      throw new IOException("Fail to start InterpreterEventServer in 30 seconds.");
    }
    LOGGER.info("RemoteInterpreterEventServer is started");

    runner = new AppendOutputRunner(listener, this::runQueuedExecutionIfValid);
    appendFuture = appendService.scheduleWithFixedDelay(
        this::drainOutput, 0, AppendOutputRunner.BUFFER_TIME_MS, TimeUnit.MILLISECONDS);
  }

  private void drainOutput() {
    AuthorizationService authorization =
        interpreterSettingManager.getNotebook().getAuthorizationService();
    // Every drain uses the same authorization -> output-runner lock order as synchronous RPCs.
    // The queued action re-enters this monitor only after the runner lock is already ordered.
    synchronized (authorization) {
      revokeExpiredAsyncExecutions();
      runner.run();
    }
  }

  private void revokeExpiredAsyncExecutions() {
    long nowNanos = System.nanoTime();
    for (ExecutionIdentity identity : executionsById.values()) {
      if (identity.state == ExecutionState.ASYNC_ACTIVE
          && !isAsyncLeaseFresh(identity, nowNanos)) {
        revokeExecution(identity);
      }
    }
  }

  public void stop() {
    for (Map.Entry<String, CallbackCredential> entry
        : new ArrayList<>(callbackCredentials.entrySet())) {
      removeCallbackCredential(entry.getKey(), entry.getValue());
    }
    for (ExecutionIdentity identity : new ArrayList<>(executionsById.values())) {
      revokeExecution(identity);
    }
    if (thriftServer != null) {
      thriftServer.stop();
    }
    if (appendFuture != null) {
      appendFuture.cancel(true);
    }
    if (callbackExecutor != null) {
      callbackExecutor.shutdownNow();
    }
    appendService.shutdownNow();
    LOGGER.info("RemoteInterpreterEventServer is stopped");
  }


  public int getPort() {
    return port;
  }

  public String getHost() {
    return host;
  }

  public String issueCallbackToken(String interpreterGroupId) {
    if (StringUtils.isBlank(interpreterGroupId)) {
      throw new IllegalArgumentException("Interpreter group id is required");
    }
    byte[] tokenBytes = new byte[CALLBACK_TOKEN_BYTES];
    SECURE_RANDOM.nextBytes(tokenBytes);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
    installCallbackCredential(
        interpreterGroupId, token, null, -1, CallbackCredentialState.BOOTSTRAP);
    return token;
  }

  public void registerCallbackToken(String interpreterGroupId, String callbackToken) {
    if (StringUtils.isAnyBlank(interpreterGroupId, callbackToken)) {
      throw new IllegalArgumentException("Interpreter group id and callback token are required");
    }
    installCallbackCredential(
        interpreterGroupId, callbackToken, null, -1, CallbackCredentialState.BOOTSTRAP);
  }

  public synchronized CallbackCredentialRegistration registerCallbackToken(
      String interpreterGroupId,
      String callbackToken,
      String registeredHost,
      int registeredPort) {
    throw new IllegalStateException(
        "Interpreter recovery requires a coordinated process restart");
  }

  public String getCallbackToken(String interpreterGroupId) {
    CallbackCredential credential = callbackCredentials.get(interpreterGroupId);
    return credential == null ? null : credential.token;
  }

  public synchronized void bindCallbackCredential(String interpreterGroupId,
                                                  String callbackToken,
                                                  RemoteInterpreterProcess process,
                                                  String principal) {
    CallbackCredential credential = callbackCredentials.get(interpreterGroupId);
    ManagedInterpreterGroup group = interpreterSettingManager.getInterpreterGroupById(
        interpreterGroupId);
    if (credential == null || credential.state != CallbackCredentialState.BOOTSTRAP
        || !credential.token.equals(callbackToken) || process == null
        || StringUtils.isBlank(principal)
        || !StringUtils.equals(interpreterGroupId, process.getInterpreterGroupId())) {
      throw new IllegalStateException("Interpreter callback credential cannot be bound");
    }
    if (group == null) {
      throw new IllegalStateException("Interpreter callback group cannot be bound");
    }
    ProcessBinding existing = credential.binding;
    if (existing != null) {
      if (existing.group == group && existing.process == process
          && StringUtils.equals(existing.incarnationId, process.getIncarnationId())
          && StringUtils.equals(existing.principal, principal)) {
        return;
      }
      throw new IllegalStateException("Interpreter callback credential is already bound");
    }
    credential.binding = new ProcessBinding(
        group, process, process.getIncarnationId(), null, principal);
  }

  public synchronized CallbackRecoveryCredential getCallbackRecoveryCredential(
      String interpreterGroupId) {
    return null;
  }

  public void revokeCallbackToken(String interpreterGroupId, String callbackToken) {
    CallbackCredential credential = callbackCredentials.get(interpreterGroupId);
    if (credential != null && credential.token.equals(callbackToken)) {
      removeCallbackCredential(interpreterGroupId, credential);
    }
  }

  public synchronized void revokeCallbackCredential(String interpreterGroupId,
                                                     RemoteInterpreterProcess process) {
    CallbackCredential credential = callbackCredentials.get(interpreterGroupId);
    if (credential != null && credential.binding != null
        && credential.binding.process == process) {
      removeCallbackCredential(interpreterGroupId, credential);
    }
  }

  /** Registers one live paragraph execution and returns its short-lived callback credential. */
  public ExecutionRegistration beginExecution(RemoteInterpreterProcess process,
                                              String sessionId,
                                              InterpreterContext context) throws IOException {
    return beginExecution(process, sessionId, context, null, null);
  }

  /**
   * Registers one live paragraph execution and binds it to the exact server-side source objects.
   * The object references are never serialized or exposed to the interpreter process.
   */
  public ExecutionRegistration beginExecution(RemoteInterpreterProcess process,
                                              String sessionId,
                                              InterpreterContext context,
                                              Note sourceNote,
                                              Paragraph sourceParagraph) throws IOException {
    if (process == null || context == null || StringUtils.isAnyBlank(
        process.getInterpreterGroupId(), sessionId, context.getNoteId(), context.getParagraphId())) {
      throw new IOException("Interpreter execution identity is incomplete");
    }
    String interpreterGroupId = process.getInterpreterGroupId();
    CallbackCredential processCredential = callbackCredentials.get(interpreterGroupId);
    ManagedInterpreterGroup group = interpreterSettingManager.getInterpreterGroupById(
        interpreterGroupId);
    if (processCredential == null || processCredential.state != CallbackCredentialState.ACTIVE
        || processCredential.binding == null || processCredential.binding.group != group
        || processCredential.binding.process != process
        || group == null || group.getInterpreterProcess() != process) {
      throw new IOException("Interpreter process incarnation is not active");
    }
    List<Interpreter> session = group.get(sessionId);
    if (session == null) {
      throw new IOException("Interpreter session incarnation is not active");
    }

    AuthenticationInfo originalSubject = context.getAuthenticationInfo();
    AuthenticationInfo subject = copySubject(originalSubject);
    if (!StringUtils.equals(processCredential.binding.principal, subject.getUser())) {
      throw new IOException("Interpreter process principal does not match the execution subject");
    }
    AuthorizationService authorization =
        interpreterSettingManager.getNotebook().getAuthorizationService();
    Note note;
    Paragraph paragraph;
    String authorizationRevision;
    synchronized (authorization) {
      subject.setRoles(authorization.getRoles(subject.getUser()));
      Set<String> entities = new HashSet<>(subject.getUsersAndRoles());
      if (!authorization.hasRunPermission(entities, context.getNoteId())
          || !group.getInterpreterSetting().isUserAuthorized(new ArrayList<>(entities))) {
        throw new IOException("Execution subject is no longer authorized");
      }

      note = interpreterSettingManager.getNotebook().processNote(
          context.getNoteId(), current -> current);
      Paragraph baseParagraph = note == null ? null : note.getParagraph(context.getParagraphId());
      paragraph = baseParagraph;
      if (note != null && note.isPersonalizedMode() && baseParagraph != null) {
        paragraph = baseParagraph.getUserParagraphMap().get(subject.getUser());
      }
      if (paragraph == null) {
        throw new IOException("Execution paragraph incarnation no longer exists");
      }
      if ((sourceNote != null || sourceParagraph != null)
          && (note != sourceNote || paragraph != sourceParagraph)) {
        throw new IOException("Execution paragraph incarnation was replaced before dispatch");
      }
      authorizationRevision = authorization.getAuthorizationRevision(context.getNoteId());
    }

    byte[] tokenBytes = new byte[CALLBACK_TOKEN_BYTES];
    SECURE_RANDOM.nextBytes(tokenBytes);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
    ExecutionIdentity identity = new ExecutionIdentity(
        UUID.randomUUID().toString(), token, processCredential, process, sessionId, session,
        group.getInterpreterSetting().getId(), context.getNoteId(), context.getParagraphId(),
        subject, note, paragraph, authorizationRevision,
        EnumSet.allOf(ExecutionCallbackClass.class));
    synchronized (authorization) {
      executionsById.put(identity.executionId, identity);
      executionsByAuthenticationId.put(identity.authenticationId, identity);
      ExecutionIdentity previous = executionsBySource.put(identity.sourceKey, identity);
      if (previous != null && previous != identity) {
        revokeExecution(previous);
      }
    }
    return new ExecutionRegistration(identity);
  }

  /** Stops accepting callbacks, then drains and checkpoints all already accepted output. */
  public boolean prepareExecutionCompletion(ExecutionRegistration registration) {
    return prepareExecutionCompletion(registration, true);
  }

  private boolean prepareExecutionCompletion(ExecutionRegistration registration,
                                             boolean allowAsyncRetention) {
    if (registration == null) {
      return false;
    }
    ExecutionIdentity identity = registration.identity;
    boolean alreadyPrepared;
    synchronized (identity) {
      if (identity.state == ExecutionState.REVOKED) {
        return false;
      }
      alreadyPrepared = identity.state == ExecutionState.DRAINING
          || (allowAsyncRetention && identity.state == ExecutionState.ASYNC_ACTIVE);
      if (!alreadyPrepared) {
        if (!allowAsyncRetention) {
          // Cancellation is terminal for callback authority. A lease retained before cancel
          // cannot renew or preserve the execution after the terminal state is published.
          identity.asyncRetained = false;
          identity.asyncRetentionClosed = true;
        }
        identity.state = allowAsyncRetention && identity.asyncRetained
            ? ExecutionState.ASYNC_ACTIVE : ExecutionState.DRAINING;
      }
    }
    if (alreadyPrepared) {
      return isExecutionValid(identity, true);
    }
    AuthorizationService authorization =
        interpreterSettingManager.getNotebook().getAuthorizationService();
    synchronized (authorization) {
      revokeQueuedAuthorizations(identity);
      runner.run();
      if (!isExecutionValid(identity, true)) {
        return false;
      }
      return runQueuedExecutionIfValid(identity.executionId,
          () -> listener.checkpointOutput(identity.noteId, identity.paragraphId));
    }
  }

  /**
   * Publishes the terminal paragraph state only while the exact execution incarnation is still
   * current, then revokes it before releasing the authorization lease.
   */
  public boolean publishTerminalAndRevoke(ExecutionRegistration registration,
                                          Runnable terminalPublisher) {
    if (registration == null || terminalPublisher == null) {
      return false;
    }
    ExecutionIdentity identity = registration.identity;
    AuthorizationService authorization =
        interpreterSettingManager.getNotebook().getAuthorizationService();
    synchronized (authorization) {
      boolean current = isExecutionValid(identity, true);
      boolean published = false;
      try {
        if (current) {
          terminalPublisher.run();
          identity.terminalPublished = true;
          published = true;
        }
        return current;
      } finally {
        if (!published || identity.state != ExecutionState.ASYNC_ACTIVE
            || !isAsyncLeaseFresh(identity, System.nanoTime())) {
          revokeExecution(identity);
        }
      }
    }
  }

  /** Drains, checkpoints, and revokes an execution when no terminal publisher owns it. */
  public void completeExecution(ExecutionRegistration registration) {
    try {
      prepareExecutionCompletion(registration);
    } finally {
      if (registration != null) {
        revokeQueuedAuthorizations(registration.identity);
        revokeExecution(registration.identity);
      }
    }
  }

  public void cancelExecution(ExecutionRegistration registration) {
    completeExecution(registration);
  }

  public boolean prepareCancelledExecution(ExecutionRegistration registration) {
    if (registration != null) {
      revokeQueuedAuthorizations(registration.identity);
    }
    return prepareExecutionCompletion(registration, false);
  }

  private void revokeExecutions(String interpreterGroupId) {
    for (ExecutionIdentity identity : executionsById.values()) {
      if (identity.processCredential.interpreterGroupId.equals(interpreterGroupId)) {
        revokeExecution(identity);
      }
    }
    for (QueuedExecutionAuthorization authorization : queuedAuthorizations.values()) {
      if (authorization.identity.processCredential.interpreterGroupId.equals(
          interpreterGroupId)) {
        authorization.close();
      }
    }
  }

  /** Revokes only callbacks bound to the exact session object that was removed. */
  void revokeExecutionsForSession(ManagedInterpreterGroup group,
                                  String sessionId,
                                  List<Interpreter> session) {
    if (group == null || session == null) {
      return;
    }
    for (ExecutionIdentity identity : executionsById.values()) {
      if (identity.processCredential.binding != null
          && identity.processCredential.binding.group == group
          && StringUtils.equals(identity.sessionId, sessionId)
          && identity.session == session) {
        revokeExecution(identity);
      }
    }
  }

  private void revokeExecution(ExecutionIdentity identity) {
    revokeExecution(identity, true);
  }

  private void revokeExecution(ExecutionIdentity identity, boolean closeAuthenticatedConnections) {
    identity.state = ExecutionState.REVOKED;
    revokeQueuedAuthorizations(identity);
    executionsById.remove(identity.executionId, identity);
    executionsByAuthenticationId.remove(identity.authenticationId, identity);
    executionsBySource.remove(identity.sourceKey, identity);
    if (closeAuthenticatedConnections) {
      closeConnections(identity.connections);
    }
  }

  private void revokeQueuedAuthorizations(ExecutionIdentity identity) {
    for (QueuedExecutionAuthorization authorization : queuedAuthorizations.values()) {
      if (authorization.identity == identity) {
        authorization.close();
      }
    }
  }

  private QueuedExecutionAuthorization reserveQueuedAuthorization(ExecutionIdentity identity) {
    if (!isExecutionValid(identity, false)) {
      throw new IllegalStateException("Interpreter execution callback is not active");
    }
    synchronized (identity) {
      if (executionsById.get(identity.executionId) != identity
          || !(identity.state == ExecutionState.ACTIVE
              || (identity.state == ExecutionState.ASYNC_ACTIVE
                  && isAsyncLeaseFresh(identity, System.nanoTime())))) {
        throw new IllegalStateException("Interpreter execution callback is not active");
      }
      if (identity.queuedActions >= MAX_QUEUED_ACTIONS_PER_EXECUTION) {
        throw new IllegalStateException("Interpreter execution action queue limit exceeded");
      }
      identity.queuedActions++;
    }
    QueuedExecutionAuthorization authorization = new QueuedExecutionAuthorization(
        this, UUID.randomUUID().toString(), identity);
    queuedAuthorizations.put(authorization.id, authorization);
    return authorization;
  }

  private boolean runQueuedExecutionIfValid(String executionId, Runnable action) {
    if (executionId == null || action == null) {
      return false;
    }
    AuthorizationService authorization =
        interpreterSettingManager.getNotebook().getAuthorizationService();
    synchronized (authorization) {
      ExecutionIdentity identity = executionsById.get(executionId);
      if (identity == null || !isExecutionValid(
          identity, identity.state == ExecutionState.DRAINING)) {
        return false;
      }
      try {
        return runWithExecutionAuthorization(identity, ignored -> {
          action.run();
          return true;
        });
      } catch (Exception e) {
        LOGGER.warn("Authenticated queued callback action failed", e);
        return false;
      }
    }
  }

  private void retainAsyncExecution(ExecutionIdentity identity, String leaseId)
      throws InterpreterRPCException {
    synchronized (identity) {
      if (!isBoundedIdentifier(leaseId, 128)
          || identity.asyncRetentionClosed
          || !(identity.state == ExecutionState.ACTIVE
              || identity.state == ExecutionState.ASYNC_ACTIVE)) {
        throw new InterpreterRPCException(
            "Interpreter execution is unavailable for asynchronous retention");
      }
      if (identity.asyncLeaseId != null
          && !StringUtils.equals(identity.asyncLeaseId, leaseId)) {
        throw new InterpreterRPCException(
            "Interpreter asynchronous execution lease does not match");
      }
      identity.asyncLeaseId = leaseId;
      identity.asyncRetained = true;
      identity.asyncLeaseDeadlineNanos = asyncLeaseDeadline();
    }
  }

  private void renewAsyncExecution(ExecutionIdentity identity, String leaseId)
      throws InterpreterRPCException {
    synchronized (identity) {
      if (!identity.asyncRetained
          || !StringUtils.equals(identity.asyncLeaseId, leaseId)
          || !(identity.state == ExecutionState.ACTIVE
              || identity.state == ExecutionState.ASYNC_ACTIVE)) {
        throw new InterpreterRPCException(
            "Interpreter asynchronous execution lease is no longer active");
      }
      identity.asyncLeaseDeadlineNanos = asyncLeaseDeadline();
    }
  }

  private void releaseAsyncExecution(ExecutionIdentity identity, String leaseId)
      throws InterpreterRPCException {
    boolean terminalPublished;
    synchronized (identity) {
      if (StringUtils.equals(identity.lastReleasedAsyncLeaseId, leaseId)) {
        return;
      }
      if (!isBoundedIdentifier(leaseId, 128)
          || !StringUtils.equals(identity.asyncLeaseId, leaseId)) {
        throw new InterpreterRPCException(
            "Interpreter asynchronous execution lease does not match");
      }
      identity.lastReleasedAsyncLeaseId = leaseId;
      identity.asyncRetentionClosed = true;
      identity.asyncLeaseId = null;
      identity.asyncLeaseDeadlineNanos = 0;
      if (identity.state == ExecutionState.ACTIVE) {
        // The asynchronous task completed before interpret() returned. Let the ordinary terminal
        // path drain and revoke after the response is published.
        identity.asyncRetained = false;
        return;
      }
      if (identity.state != ExecutionState.ASYNC_ACTIVE) {
        throw new InterpreterRPCException(
            "Interpreter asynchronous execution is no longer active");
      }
      identity.asyncRetained = false;
      identity.state = ExecutionState.DRAINING;
      terminalPublished = identity.terminalPublished;
    }
    try {
      revokeQueuedAuthorizations(identity);
      runner.run();
      if (isExecutionValid(identity, true)) {
        listener.checkpointOutput(identity.noteId, identity.paragraphId);
      }
    } finally {
      if (terminalPublished) {
        // Return the release acknowledgement before the interpreter closes its local pool. The
        // identity maps are already removed, so this transport cannot authorize another request.
        revokeExecution(identity, false);
      }
    }
  }

  private ExecutionIdentity requireExecution(String noteId,
                                              String paragraphId,
                                              ExecutionCallbackClass callbackClass)
      throws InterpreterRPCException {
    ExecutionIdentity identity = AUTHENTICATED_EXECUTION.get();
    if (identity == null || !isExecutionValid(identity, false)) {
      throw new InterpreterRPCException("Interpreter execution callback is not active");
    }
    if (callbackClass == null || !identity.allowedCallbacks.contains(callbackClass)) {
      throw new InterpreterRPCException(
          "Interpreter execution callback class is not permitted");
    }
    if (identity.state == ExecutionState.ASYNC_ACTIVE
        && !ASYNC_CALLBACK_CLASSES.contains(callbackClass)) {
      throw new InterpreterRPCException(
          "Interpreter asynchronous callback class is not permitted");
    }
    if (noteId != null && !StringUtils.equals(identity.noteId, noteId)) {
      throw new InterpreterRPCException("Callback note does not match the live execution");
    }
    if (paragraphId != null && !StringUtils.equals(identity.paragraphId, paragraphId)) {
      throw new InterpreterRPCException("Callback paragraph does not match the live execution");
    }
    return identity;
  }

  @FunctionalInterface
  private interface ExecutionAction<T> {
    T run(ExecutionIdentity identity) throws Exception;
  }

  /**
   * Runs one callback action while ACL mutations are excluded. This makes the final generation
   * check and the note operation one authorization lease instead of two raceable steps.
   */
  private <T> T withExecution(ExecutionCallbackClass callbackClass,
                              String noteId,
                              String paragraphId,
                              ExecutionAction<T> action) throws InterpreterRPCException {
    AuthorizationService authorization =
        interpreterSettingManager.getNotebook().getAuthorizationService();
    synchronized (authorization) {
      ExecutionIdentity identity = requireExecution(noteId, paragraphId, callbackClass);
      try {
        return runWithExecutionAuthorization(identity, ignored -> action.run(identity));
      } catch (InterpreterRPCException e) {
        throw e;
      } catch (Exception e) {
        LOGGER.warn("Authenticated interpreter callback action failed", e);
        throw new InterpreterRPCException("Interpreter callback action failed");
      }
    }
  }

  private <T> T runWithExecutionAuthorization(ExecutionIdentity identity,
                                               ExecutionAction<T> action) throws Exception {
    ExecutionAuthorization previous = AUTHORIZED_EXECUTION_CALLBACK.get();
    AUTHORIZED_EXECUTION_CALLBACK.set(new ExecutionAuthorization(this, identity));
    try {
      return action.run(identity);
    } finally {
      if (previous == null) {
        AUTHORIZED_EXECUTION_CALLBACK.remove();
      } else {
        AUTHORIZED_EXECUTION_CALLBACK.set(previous);
      }
    }
  }

  private static Paragraph currentExecutionParagraph(Note note, ExecutionIdentity identity) {
    if (note == null) {
      return null;
    }
    Paragraph base = note.getParagraph(identity.paragraphId);
    return note.isPersonalizedMode() && base != null
        ? base.getUserParagraphMap().get(identity.subject.getUser()) : base;
  }

  private static void requireExecutionScope(ExecutionIdentity identity,
                                            String noteId,
                                            String paragraphId)
      throws InterpreterRPCException {
    if (noteId == null) {
      if (paragraphId != null) {
        throw new InterpreterRPCException(
            "Global callback object cannot select a paragraph");
      }
      return;
    }
    if (!StringUtils.equals(identity.noteId, noteId)
        || (paragraphId != null && !StringUtils.equals(identity.paragraphId, paragraphId))) {
      throw new InterpreterRPCException(
          "Callback object scope does not match the live execution");
    }
  }

  private ResourceTargetLease validateResourceTarget(
      ExecutionIdentity execution, ResourceId resourceId)
      throws InterpreterRPCException {
    ResourceTargetLease lease = execution.issuedResources.get(resourceId);
    if (!isValidResourceDescription(resourceId, null, execution.noteId) || lease == null) {
      throw new InterpreterRPCException("Remote resource target is outside the live execution");
    }
    ManagedInterpreterGroup target = lease.group;
    if (interpreterSettingManager.getInterpreterGroupById(
            resourceId.getResourcePoolId()) != target
        || target.getRemoteInterpreterProcess() != lease.process
        || !target.getInterpreterSetting().isUserAuthorized(
        new ArrayList<>(execution.subject.getUsersAndRoles()))) {
      throw new InterpreterRPCException("Remote resource target is not authorized");
    }
    if (lease.process == null) {
      ResourcePool pool = target.getResourcePool();
      Resource current = pool == null ? null : pool.get(
          resourceId.getNoteId(), resourceId.getParagraphId(), resourceId.getName());
      if (current != lease.resource) {
        throw new InterpreterRPCException("Remote resource target was replaced");
      }
    }
    return lease;
  }

  private static boolean isValidResourceDescription(ResourceId resourceId,
                                                    String expectedResourcePoolId,
                                                    String expectedNoteId) {
    return resourceId != null
        && isBoundedIdentifier(resourceId.getResourcePoolId(), 512)
        && isBoundedIdentifier(resourceId.getName(), 512)
        && isBoundedIdentifier(resourceId.getNoteId(), 512)
        && (resourceId.getParagraphId() == null
            || isBoundedIdentifier(resourceId.getParagraphId(), 512))
        && (expectedResourcePoolId == null
            || StringUtils.equals(expectedResourcePoolId, resourceId.getResourcePoolId()))
        && StringUtils.equals(expectedNoteId, resourceId.getNoteId());
  }

  private static boolean isBoundedIdentifier(String value, int maximumLength) {
    return StringUtils.isNotBlank(value) && value.length() <= maximumLength
        && value.indexOf('\n') < 0 && value.indexOf('\r') < 0 && value.indexOf('\t') < 0;
  }

  private boolean isExecutionValid(ExecutionIdentity identity, boolean allowDraining) {
    if (identity == null || executionsById.get(identity.executionId) != identity
        || !(identity.state == ExecutionState.ACTIVE
            || (identity.state == ExecutionState.ASYNC_ACTIVE
                && (allowDraining || isAsyncLeaseFresh(identity, System.nanoTime())))
            || (allowDraining && identity.state == ExecutionState.DRAINING))) {
      return false;
    }
    return isExecutionIncarnationValid(identity);
  }

  private static boolean isAsyncLeaseFresh(ExecutionIdentity identity, long nowNanos) {
    return identity.asyncRetained && identity.asyncLeaseId != null
        && identity.asyncLeaseDeadlineNanos - nowNanos > 0;
  }

  private static long asyncLeaseDeadline() {
    long nowNanos = System.nanoTime();
    long deadline = nowNanos + ASYNC_CALLBACK_LEASE_NANOS;
    return deadline < nowNanos ? Long.MAX_VALUE : deadline;
  }

  private boolean isQueuedAuthorizationValid(QueuedExecutionAuthorization authorization) {
    return authorization != null && authorization.active
        && queuedAuthorizations.get(authorization.id) == authorization
        && executionsById.get(authorization.identity.executionId) == authorization.identity
        && (authorization.identity.state == ExecutionState.ACTIVE
            || (authorization.identity.state == ExecutionState.ASYNC_ACTIVE
                && isAsyncLeaseFresh(authorization.identity, System.nanoTime()))
            || authorization.identity.state == ExecutionState.DRAINING)
        && isExecutionIncarnationValid(authorization.identity);
  }

  private boolean isExecutionIncarnationValid(ExecutionIdentity identity) {
    CallbackCredential processCredential = identity.processCredential;
    ProcessBinding binding = processCredential.binding;
    ManagedInterpreterGroup group = binding == null ? null : binding.group;
    if (callbackCredentials.get(processCredential.interpreterGroupId) != processCredential
        || processCredential.state != CallbackCredentialState.ACTIVE
        || binding == null
        || interpreterSettingManager.getInterpreterGroupById(
            processCredential.interpreterGroupId) != group
        || binding.process != identity.process
        || group.getInterpreterProcess() != identity.process
        || group.get(identity.sessionId) != identity.session
        || !StringUtils.equals(group.getInterpreterSetting().getId(), identity.settingId)
        || !isProcessCredentialCurrent(processCredential)) {
      return false;
    }
    try {
      AuthorizationService authorization =
          interpreterSettingManager.getNotebook().getAuthorizationService();
      synchronized (authorization) {
        Set<String> entities = new HashSet<>(identity.subject.getUsersAndRoles());
        if (!authorization.hasRunPermission(entities, identity.noteId)
            || !group.getInterpreterSetting().isUserAuthorized(new ArrayList<>(entities))
            || !StringUtils.equals(identity.authorizationRevision,
                authorization.getAuthorizationRevision(identity.noteId))) {
          return false;
        }
        Note note = interpreterSettingManager.getNotebook().processNote(
            identity.noteId, current -> current);
        if (note != identity.note) {
          return false;
        }
        Paragraph baseParagraph = note.getParagraph(identity.paragraphId);
        Paragraph currentParagraph = note.isPersonalizedMode() && baseParagraph != null
            ? baseParagraph.getUserParagraphMap().get(identity.subject.getUser()) : baseParagraph;
        return currentParagraph == identity.paragraph;
      }
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  private static AuthenticationInfo copySubject(AuthenticationInfo subject) throws IOException {
    if (subject == null || StringUtils.isBlank(subject.getUser())) {
      throw new IOException("Execution subject is unavailable");
    }
    AuthenticationInfo copy = AuthenticationInfo.fromJson(subject.toJson());
    if (copy == null || StringUtils.isBlank(copy.getUser())) {
      throw new IOException("Execution subject cannot be copied");
    }
    copy.setRoles(copy.getRoles() == null
        ? Collections.emptySet() : new HashSet<>(copy.getRoles()));
    return copy;
  }

  /**
   * Returns the server-authenticated execution authorization while a callback is being dispatched.
   * The value is thread-bound and contains no transport credential, so it cannot be replayed from
   * an interpreter process or a later callback.
   */
  public static ExecutionAuthorization currentExecutionAuthorization() {
    return AUTHORIZED_EXECUTION_CALLBACK.get();
  }

  public boolean isCallbackTokenActive(CallbackCredentialRegistration registration) {
    return false;
  }

  public void revokeCallbackToken(CallbackCredentialRegistration registration) {
    if (registration != null) {
      CallbackCredential credential = registration.credential;
      removeCallbackCredential(credential.interpreterGroupId, credential);
    }
  }

  public synchronized CallbackCredentialRegistration rotateRecoveryCallbackToken(
      CallbackCredentialRegistration registration) {
    throw new IllegalStateException(
        "Interpreter recovery requires a coordinated process restart");
  }

  private synchronized CallbackCredential installCallbackCredential(
      String interpreterGroupId,
      String callbackToken,
      String registeredHost,
      int registeredPort,
      CallbackCredentialState state) {
    CallbackCredential replacement = new CallbackCredential(
        interpreterGroupId, callbackToken, registeredHost, registeredPort, state);
    CallbackCredential previous = callbackCredentials.put(interpreterGroupId, replacement);
    callbackCredentialsByAuthenticationId.put(replacement.authenticationId, replacement);
    if (previous != null) {
      previous.state = CallbackCredentialState.REVOKED;
      callbackCredentialsByAuthenticationId.remove(previous.authenticationId, previous);
      closeConnections(previous.connections);
      revokeExecutions(interpreterGroupId);
    }
    return replacement;
  }

  private synchronized CallbackCredential rotateBootstrapCredential(
      CallbackCredential bootstrap,
      String runtimeToken,
      String registeredHost,
      int registeredPort,
      String providerIdentity) throws InterpreterRPCException {
    if (bootstrap == null || bootstrap.state != CallbackCredentialState.BOOTSTRAP
        || callbackCredentials.get(bootstrap.interpreterGroupId) != bootstrap) {
      throw new InterpreterRPCException(
          "Interpreter bootstrap credential is no longer current");
    }
    ProcessBinding bootstrapBinding = bootstrap.binding;
    if (bootstrapBinding == null) {
      throw new InterpreterRPCException("Interpreter bootstrap binding is unavailable");
    }
    bootstrap.state = CallbackCredentialState.ROTATING;
    CallbackCredential runtime = new CallbackCredential(
        bootstrap.interpreterGroupId, runtimeToken, registeredHost, registeredPort,
        CallbackCredentialState.PENDING_RUNTIME);
    runtime.binding = new ProcessBinding(
        bootstrapBinding.group, bootstrapBinding.process,
        bootstrapBinding.incarnationId, providerIdentity, bootstrapBinding.principal);
    callbackCredentialsByAuthenticationId.put(runtime.authenticationId, runtime);
    if (!callbackCredentials.replace(bootstrap.interpreterGroupId, bootstrap, runtime)) {
      callbackCredentialsByAuthenticationId.remove(runtime.authenticationId, runtime);
      bootstrap.state = CallbackCredentialState.REVOKED;
      closeConnections(bootstrap.connections);
      throw new InterpreterRPCException(
          "Interpreter runtime credential transaction was replaced");
    }
    callbackCredentialsByAuthenticationId.remove(bootstrap.authenticationId, bootstrap);
    bootstrap.state = CallbackCredentialState.REVOKED;
    closeConnections(bootstrap.connections);
    revokeExecutions(bootstrap.interpreterGroupId);
    return runtime;
  }

  private synchronized void removeCallbackCredential(String interpreterGroupId,
                                                     CallbackCredential credential) {
    if (callbackCredentials.remove(interpreterGroupId, credential)) {
      credential.state = CallbackCredentialState.REVOKED;
      callbackCredentialsByAuthenticationId.remove(credential.authenticationId, credential);
      closeConnections(credential.connections);
      revokeExecutions(interpreterGroupId);
    }
  }

  private static void closeConnections(Set<TTransport> connections) {
    for (TTransport connection : connections) {
      try {
        connection.close();
      } finally {
        connections.remove(connection);
      }
    }
  }

  private CallbackHandler createSaslCallbackHandler() {
    return callbacks -> {
      String authenticationId = null;
      for (Callback callback : callbacks) {
        if (callback instanceof NameCallback) {
          authenticationId = ((NameCallback) callback).getDefaultName();
          break;
        }
      }

      for (Callback callback : callbacks) {
        if (callback instanceof NameCallback) {
          // The DIGEST-MD5 provider supplies the requested authentication id as the default name.
        } else if (callback instanceof PasswordCallback) {
          CallbackCredential credential =
              authenticationId == null ? null : callbackCredentialsByAuthenticationId.get(authenticationId);
          if (credential != null) {
            ((PasswordCallback) callback).setPassword(credential.token.toCharArray());
          } else {
            ExecutionIdentity execution = authenticationId == null
                ? null : executionsByAuthenticationId.get(authenticationId);
            if (execution != null) {
              ((PasswordCallback) callback).setPassword(execution.token.toCharArray());
            }
          }
        } else if (callback instanceof AuthorizeCallback) {
          AuthorizeCallback authorizeCallback = (AuthorizeCallback) callback;
          CallbackCredential credential = callbackCredentialsByAuthenticationId.get(
              authorizeCallback.getAuthenticationID());
          ExecutionIdentity execution = executionsByAuthenticationId.get(
              authorizeCallback.getAuthenticationID());
          boolean authorized = authorizeCallback.getAuthenticationID().equals(
              authorizeCallback.getAuthorizationID())
              && ((credential != null
                  && callbackCredentials.get(credential.interpreterGroupId) == credential
                  && credential.state != CallbackCredentialState.ROTATING
                  && credential.state != CallbackCredentialState.REVOKED)
                  || (execution != null && isExecutionValid(execution, false)));
          authorizeCallback.setAuthorized(authorized);
          if (authorized) {
            authorizeCallback.setAuthorizedID(authorizeCallback.getAuthorizationID());
          }
        } else if (callback instanceof RealmCallback) {
          RealmCallback realmCallback = (RealmCallback) callback;
          realmCallback.setText(realmCallback.getDefaultText());
        } else if (callback instanceof RealmChoiceCallback) {
          ((RealmChoiceCallback) callback).setSelectedIndex(0);
        } else {
          throw new UnsupportedCallbackException(callback);
        }
      }
    };
  }

  void requireAuthenticatedGroup(String interpreterGroupId)
      throws InterpreterRPCException {
    String authenticatedGroup = AUTHENTICATED_INTERPRETER_GROUP.get();
    if (!StringUtils.equals(authenticatedGroup, interpreterGroupId)) {
      throw new InterpreterRPCException(
          "Authenticated interpreter group does not match the requested interpreter group");
    }
  }

  void requireActiveCredential() throws InterpreterRPCException {
    CallbackCredential credential = AUTHENTICATED_CREDENTIAL.get();
    if (AUTHENTICATED_EXECUTION.get() != null || credential == null
        || callbackCredentials.get(credential.interpreterGroupId) != credential
        || credential.state != CallbackCredentialState.ACTIVE
        || !isProcessCredentialCurrent(credential)) {
      throw new InterpreterRPCException(
          "Interpreter callback credential is not active");
    }
  }

  private ManagedInterpreterGroup requireBoundGroup(String interpreterGroupId)
      throws InterpreterRPCException {
    requireAuthenticatedGroup(interpreterGroupId);
    CallbackCredential credential = AUTHENTICATED_CREDENTIAL.get();
    ProcessBinding binding = credential == null ? null : credential.binding;
    if (binding == null
        || !StringUtils.equals(credential.interpreterGroupId, interpreterGroupId)
        || interpreterSettingManager.getInterpreterGroupById(interpreterGroupId) != binding.group
        || binding.group.getInterpreterProcess() != binding.process) {
      throw new InterpreterRPCException("Interpreter process binding is no longer current");
    }
    return binding.group;
  }

  void requireLibraryCredential() throws InterpreterRPCException {
    CallbackCredential credential = AUTHENTICATED_CREDENTIAL.get();
    if (AUTHENTICATED_EXECUTION.get() != null || credential == null
        || callbackCredentials.get(credential.interpreterGroupId) != credential
        || (credential.state != CallbackCredentialState.BOOTSTRAP
            && credential.state != CallbackCredentialState.ACTIVE)
        || (credential.state == CallbackCredentialState.ACTIVE
            && !isProcessCredentialCurrent(credential))) {
      throw new InterpreterRPCException(
          "Interpreter callback credential cannot access interpreter libraries");
    }
  }

  private boolean isProcessCredentialCurrent(CallbackCredential credential) {
    ProcessBinding binding = credential == null ? null : credential.binding;
    return binding != null
        && interpreterSettingManager.getInterpreterGroupById(
            credential.interpreterGroupId) == binding.group
        && binding.group.getInterpreterProcess() == binding.process
        && StringUtils.equals(binding.incarnationId, binding.process.getIncarnationId())
        && StringUtils.isNotBlank(binding.providerIdentity)
        && binding.process.isProviderIdentityCurrent(binding.providerIdentity);
  }

  private final class AuthenticationContextCleaner implements TServerEventHandler {
    @Override
    public void preServe() {
    }

    @Override
    public ServerContext createContext(org.apache.thrift.protocol.TProtocol input,
                                       org.apache.thrift.protocol.TProtocol output) {
      TTransport transport = input.getTransport();
      if (!(transport instanceof TSaslServerTransport)
          || ((TSaslServerTransport) transport).getSaslServer() == null
          || !((TSaslServerTransport) transport).getSaslServer().isComplete()) {
        throw new SecurityException(
            "Interpreter callback connection is not authenticated");
      }
      try {
        InterpreterRpcSasl.requireConfidentiality((TSaslServerTransport) transport);
      } catch (javax.security.sasl.SaslException e) {
        throw new SecurityException(
            "Interpreter callback connection is not confidential", e);
      }
      String authenticationId = ((TSaslServerTransport) transport)
          .getSaslServer().getAuthorizationID();
      CallbackCredential credential =
          callbackCredentialsByAuthenticationId.get(authenticationId);
      ExecutionIdentity execution = executionsByAuthenticationId.get(authenticationId);
      if (credential != null
          && callbackCredentials.get(credential.interpreterGroupId) == credential) {
        credential.connections.add(transport);
        return new AuthenticatedConnectionContext(
            credential.interpreterGroupId, credential, null, transport);
      }
      if (execution == null || !isExecutionValid(execution, false)) {
        throw new SecurityException("Interpreter callback credential is no longer valid");
      }
      execution.connections.add(transport);
      return new AuthenticatedConnectionContext(
          execution.processCredential.interpreterGroupId,
          execution.processCredential, execution, transport);
    }

    @Override
    public void deleteContext(ServerContext serverContext,
                              org.apache.thrift.protocol.TProtocol input,
                              org.apache.thrift.protocol.TProtocol output) {
      AUTHENTICATED_INTERPRETER_GROUP.remove();
      AUTHENTICATED_CREDENTIAL.remove();
      AUTHENTICATED_EXECUTION.remove();
      if (serverContext instanceof AuthenticatedConnectionContext) {
        AuthenticatedConnectionContext context = (AuthenticatedConnectionContext) serverContext;
        if (context.execution == null) {
          context.credential.connections.remove(context.transport);
        } else {
          context.execution.connections.remove(context.transport);
        }
      }
    }

    @Override
    public void processContext(ServerContext serverContext, TTransport input, TTransport output) {
      if (!(serverContext instanceof AuthenticatedConnectionContext)) {
        throw new SecurityException(
            "Interpreter callback connection has no authentication context");
      }
      AuthenticatedConnectionContext context = (AuthenticatedConnectionContext) serverContext;
      if (callbackCredentials.get(context.interpreterGroupId) != context.credential
          || context.credential.state == CallbackCredentialState.ROTATING
          || context.credential.state == CallbackCredentialState.REVOKED
          || (context.execution != null && !isExecutionValid(context.execution, false))) {
        throw new SecurityException("Interpreter callback credential is no longer valid");
      }
      AUTHENTICATED_INTERPRETER_GROUP.set(context.interpreterGroupId);
      AUTHENTICATED_CREDENTIAL.set(context.credential);
      if (context.execution == null) {
        AUTHENTICATED_EXECUTION.remove();
      } else {
        AUTHENTICATED_EXECUTION.set(context.execution);
      }
    }
  }

  private enum CallbackCredentialState {
    BOOTSTRAP,
    ROTATING,
    PENDING_RECOVERY,
    PENDING_RUNTIME,
    ACTIVE,
    REVOKED
  }

  public static final class CallbackRecoveryCredential {
    private final String token;
    private final String registeredHost;
    private final int registeredPort;

    private CallbackRecoveryCredential(String token, String registeredHost, int registeredPort) {
      this.token = token;
      this.registeredHost = registeredHost;
      this.registeredPort = registeredPort;
    }

    public String getToken() {
      return token;
    }

    public String getRegisteredHost() {
      return registeredHost;
    }

    public int getRegisteredPort() {
      return registeredPort;
    }
  }

  public static final class CallbackCredentialRegistration {
    private final CallbackCredential credential;

    private CallbackCredentialRegistration(CallbackCredential credential) {
      this.credential = credential;
    }

    public String getToken() {
      return credential.token;
    }
  }

  public static final class ExecutionRegistration {
    private final ExecutionIdentity identity;

    private ExecutionRegistration(ExecutionIdentity identity) {
      this.identity = identity;
    }

    public String getToken() {
      return identity.token;
    }
  }

  public static final class ExecutionAuthorization {
    private final RemoteInterpreterEventServer server;
    private final ExecutionIdentity identity;

    private ExecutionAuthorization(RemoteInterpreterEventServer server,
                                   ExecutionIdentity identity) {
      this.server = server;
      this.identity = identity;
    }

    public AuthenticationInfo getSubject() {
      return AuthenticationInfo.fromJson(identity.subject.toJson());
    }

    public boolean isValid() {
      return server.isExecutionValid(identity, false);
    }

    public boolean matchesSource(Note note, Paragraph paragraph) {
      return note == identity.note && paragraph == identity.paragraph && isValid();
    }

    public boolean matchesNote(Note note) {
      return note == identity.note && isValid();
    }

    public boolean matchesInterpreterGroup(InterpreterGroup group) {
      ProcessBinding binding = identity.processCredential.binding;
      return binding != null && binding.group == group && isValid();
    }

    public QueuedExecutionAuthorization reserveQueuedAction() {
      return server.reserveQueuedAuthorization(identity);
    }
  }

  /** Server-only authority for asynchronous work accepted during one authenticated callback. */
  public static final class QueuedExecutionAuthorization implements AutoCloseable {
    private final RemoteInterpreterEventServer server;
    private final String id;
    private final ExecutionIdentity identity;
    private volatile boolean active = true;

    private QueuedExecutionAuthorization(RemoteInterpreterEventServer server,
                                         String id,
                                         ExecutionIdentity identity) {
      this.server = server;
      this.id = id;
      this.identity = identity;
    }

    public AuthenticationInfo getSubject() {
      return AuthenticationInfo.fromJson(identity.subject.toJson());
    }

    public boolean isValid() {
      return server.isQueuedAuthorizationValid(this);
    }

    public boolean matchesSource(Note note, Paragraph paragraph) {
      return note == identity.note && paragraph == identity.paragraph && isValid();
    }

    @Override
    public void close() {
      synchronized (identity) {
        if (!active) {
          return;
        }
        active = false;
        identity.queuedActions--;
        server.queuedAuthorizations.remove(id, this);
      }
    }
  }

  private enum ExecutionState {
    ACTIVE,
    ASYNC_ACTIVE,
    DRAINING,
    REVOKED
  }

  private enum ExecutionCallbackClass {
    OUTPUT_MUTATION,
    RUN_PARAGRAPHS,
    ANGULAR_MUTATION,
    RUNTIME_INFO,
    RESOURCE_ACCESS,
    PARAGRAPH_LIST,
    CONFIG_MUTATION
  }

  private static final class ExecutionIdentity {
    private final String executionId;
    private final String token;
    private final String authenticationId;
    private final CallbackCredential processCredential;
    private final RemoteInterpreterProcess process;
    private final String sessionId;
    private final List<Interpreter> session;
    private final String settingId;
    private final String noteId;
    private final String paragraphId;
    private final ExecutionSourceKey sourceKey;
    private final AuthenticationInfo subject;
    private final Note note;
    private final Paragraph paragraph;
    private final String authorizationRevision;
    private final Set<ExecutionCallbackClass> allowedCallbacks;
    private final Map<ResourceId, ResourceTargetLease> issuedResources =
        new ConcurrentHashMap<>();
    private volatile ExecutionState state = ExecutionState.ACTIVE;
    private volatile boolean asyncRetained;
    private volatile boolean asyncRetentionClosed;
    private volatile String asyncLeaseId;
    private volatile String lastReleasedAsyncLeaseId;
    private volatile long asyncLeaseDeadlineNanos;
    private volatile boolean terminalPublished;
    private final Set<TTransport> connections = ConcurrentHashMap.newKeySet();
    private int queuedActions;

    private ExecutionIdentity(String executionId,
                              String token,
                              CallbackCredential processCredential,
                              RemoteInterpreterProcess process,
                              String sessionId,
                              List<Interpreter> session,
                              String settingId,
                              String noteId,
                              String paragraphId,
                              AuthenticationInfo subject,
                              Note note,
                              Paragraph paragraph,
                              String authorizationRevision,
                              Set<ExecutionCallbackClass> allowedCallbacks) {
      this.executionId = executionId;
      this.token = token;
      this.processCredential = processCredential;
      this.process = process;
      this.sessionId = sessionId;
      this.session = session;
      this.settingId = settingId;
      this.noteId = noteId;
      this.paragraphId = paragraphId;
      this.sourceKey = new ExecutionSourceKey(
          processCredential.interpreterGroupId, noteId, paragraphId, subject.getUser());
      this.subject = subject;
      this.note = note;
      this.paragraph = paragraph;
      this.authorizationRevision = authorizationRevision;
      this.allowedCallbacks = Collections.unmodifiableSet(
          EnumSet.copyOf(allowedCallbacks));
      this.authenticationId = RemoteInterpreterEventClient.callbackAuthenticationId(
          processCredential.interpreterGroupId, token);
    }
  }

  /** Exact logical source key; components are never joined into a forgeable delimiter string. */
  private static final class ExecutionSourceKey {
    private final String interpreterGroupId;
    private final String noteId;
    private final String paragraphId;
    private final String principal;

    private ExecutionSourceKey(String interpreterGroupId,
                               String noteId,
                               String paragraphId,
                               String principal) {
      this.interpreterGroupId = interpreterGroupId;
      this.noteId = noteId;
      this.paragraphId = paragraphId;
      this.principal = principal;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof ExecutionSourceKey)) {
        return false;
      }
      ExecutionSourceKey that = (ExecutionSourceKey) other;
      return Objects.equals(interpreterGroupId, that.interpreterGroupId)
          && Objects.equals(noteId, that.noteId)
          && Objects.equals(paragraphId, that.paragraphId)
          && Objects.equals(principal, that.principal);
    }

    @Override
    public int hashCode() {
      return Objects.hash(interpreterGroupId, noteId, paragraphId, principal);
    }
  }

  /** Immutable final-use lease for one exact resource pool/process/resource incarnation. */
  private static final class ResourceTargetLease {
    private final ManagedInterpreterGroup group;
    private final RemoteInterpreterProcess process;
    private final Resource resource;

    private ResourceTargetLease(ManagedInterpreterGroup group,
                                RemoteInterpreterProcess process,
                                Resource resource) {
      this.group = group;
      this.process = process;
      this.resource = resource;
    }
  }

  /** Immutable server-side authority for one exact interpreter process incarnation. */
  private static final class ProcessBinding {
    private final ManagedInterpreterGroup group;
    private final RemoteInterpreterProcess process;
    private final String incarnationId;
    private final String providerIdentity;
    private final String principal;

    private ProcessBinding(ManagedInterpreterGroup group,
                           RemoteInterpreterProcess process,
                           String incarnationId,
                           String providerIdentity,
                           String principal) {
      this.group = group;
      this.process = process;
      this.incarnationId = incarnationId;
      this.providerIdentity = providerIdentity;
      this.principal = principal;
    }
  }

  private static final class CallbackCredential {
    private final String interpreterGroupId;
    private final String token;
    private final String authenticationId;
    private String registeredHost;
    private int registeredPort = -1;
    private volatile CallbackCredentialState state;
    private volatile ProcessBinding binding;
    private final Set<TTransport> connections = ConcurrentHashMap.newKeySet();

    private CallbackCredential(String interpreterGroupId,
                               String token,
                               String registeredHost,
                               int registeredPort,
                               CallbackCredentialState state) {
      this.interpreterGroupId = interpreterGroupId;
      this.token = token;
      this.authenticationId = RemoteInterpreterEventClient.callbackAuthenticationId(
          interpreterGroupId, token);
      this.registeredHost = registeredHost;
      this.registeredPort = registeredPort;
      this.state = state;
    }
  }

  private static final class AuthenticatedConnectionContext implements ServerContext {
    private final String interpreterGroupId;
    private final CallbackCredential credential;
    private final ExecutionIdentity execution;
    private final TTransport transport;

    private AuthenticatedConnectionContext(String interpreterGroupId,
                                           CallbackCredential credential,
                                           ExecutionIdentity execution,
                                           TTransport transport) {
      this.interpreterGroupId = interpreterGroupId;
      this.credential = credential;
      this.execution = execution;
      this.transport = transport;
    }
  }

  @Override
  public void registerInterpreterProcess(RegisterInfo registerInfo) throws InterpreterRPCException, TException {
    if (AUTHENTICATED_EXECUTION.get() != null) {
      throw new InterpreterRPCException(
          "An execution credential cannot register an interpreter process");
    }
    requireAuthenticatedGroup(registerInfo.getInterpreterGroupId());
    String endpointHost = normalizeEndpointHost(registerInfo.getHost());
    if (endpointHost == null
        || registerInfo.getPort() < 1 || registerInfo.getPort() > 65535) {
      throw new InterpreterRPCException("Interpreter process endpoint is invalid");
    }
    CallbackCredential authenticatedCredential = AUTHENTICATED_CREDENTIAL.get();
    if (authenticatedCredential == null) {
      throw new InterpreterRPCException("Interpreter callback credential is unavailable");
    }
    synchronized (this) {
      if (callbackCredentials.get(registerInfo.getInterpreterGroupId())
          != authenticatedCredential
          || authenticatedCredential.state == CallbackCredentialState.REVOKED) {
        throw new InterpreterRPCException(
            "Interpreter callback credential is no longer valid");
      }
      boolean endpointMatches = authenticatedCredential.registeredPort == registerInfo.getPort()
          && StringUtils.equals(
              authenticatedCredential.registeredHost, endpointHost);
      if (authenticatedCredential.state == CallbackCredentialState.PENDING_RECOVERY) {
        throw new InterpreterRPCException(
            "Interpreter recovery requires a coordinated process restart");
      }
      if (authenticatedCredential.state == CallbackCredentialState.PENDING_RUNTIME) {
        if (endpointMatches && isProcessCredentialCurrent(authenticatedCredential)) {
          authenticatedCredential.state = CallbackCredentialState.ACTIVE;
          LOGGER.info("Acknowledged interpreter runtime binding at {}:{} for group {}",
              registerInfo.getHost(), registerInfo.getPort(),
              registerInfo.getInterpreterGroupId());
          return;
        }
        throw new InterpreterRPCException(
            "Interpreter runtime binding proof does not match the pending registration");
      }
      if (authenticatedCredential.state == CallbackCredentialState.ACTIVE) {
        if (endpointMatches && isProcessCredentialCurrent(authenticatedCredential)) {
          LOGGER.debug("Interpreter process is already registered at {}:{} for group {}",
              registerInfo.getHost(), registerInfo.getPort(), registerInfo.getInterpreterGroupId());
          return;
        }
        throw new InterpreterRPCException(
            "Interpreter process endpoint is already registered for this launch credential");
      }
      if (authenticatedCredential.state != CallbackCredentialState.BOOTSTRAP) {
        throw new InterpreterRPCException("Interpreter callback credential cannot register");
      }
      InterpreterGroup interpreterGroup =
          interpreterSettingManager.getInterpreterGroupById(registerInfo.getInterpreterGroupId());
      if (interpreterGroup == null) {
        throw new InterpreterRPCException(
            "No interpreter group exists for callback registration");
      }
      ManagedInterpreterGroup managedGroup = (ManagedInterpreterGroup) interpreterGroup;
      ProcessBinding binding = authenticatedCredential.binding;
      RemoteInterpreterProcess interpreterProcess = managedGroup.getInterpreterProcess();
      if (interpreterProcess == null) {
        throw new InterpreterRPCException(
            "No interpreter process exists for callback registration");
      }
      if (binding == null || binding.group != managedGroup
          || binding.process != interpreterProcess
          || !StringUtils.equals(binding.incarnationId,
              interpreterProcess.getIncarnationId())) {
        throw new InterpreterRPCException(
            "Interpreter callback credential is not bound to this process incarnation");
      }
      String providerIdentity;
      try {
        interpreterProcess.prepareRegistrationEndpoint(
            endpointHost, registerInfo.getPort());
        providerIdentity = interpreterProcess.getProviderIdentity();
        if (StringUtils.isBlank(providerIdentity)
            || !interpreterProcess.isProviderIdentityCurrent(providerIdentity)
            || (binding.providerIdentity != null
                && !StringUtils.equals(binding.providerIdentity,
                    providerIdentity))) {
          throw new InterpreterRPCException(
              "Interpreter provider identity does not match this process incarnation");
        }
      } catch (IOException | RuntimeException e) {
        interpreterProcess.abortRegistrationEndpointPreparation();
        throw new InterpreterRPCException(
            "Unable to authenticate the interpreter command endpoint");
      } catch (InterpreterRPCException e) {
        interpreterProcess.abortRegistrationEndpointPreparation();
        throw e;
      }
      LOGGER.info("Register interpreter process: {}:{}, interpreterGroup: {}",
          endpointHost, registerInfo.getPort(), registerInfo.getInterpreterGroupId());
      try {
        interpreterProcess.processStarted(registerInfo.port, endpointHost);
      } catch (RuntimeException e) {
        interpreterProcess.abortRegistrationEndpointPreparation();
        removeCallbackCredential(registerInfo.getInterpreterGroupId(), authenticatedCredential);
        throw e;
      }
      RegisterInfo normalizedRegistration = new RegisterInfo(
          endpointHost, registerInfo.getPort(), registerInfo.getInterpreterGroupId());
      String runtimeToken = RemoteInterpreterEventClient.deriveRuntimeCallbackToken(
          authenticatedCredential.token, normalizedRegistration);
      rotateBootstrapCredential(authenticatedCredential, runtimeToken,
          endpointHost, registerInfo.getPort(), providerIdentity);
    }
  }

  static String normalizeEndpointHost(String host) {
    return RemoteInterpreterEventClient.normalizeRegistrationHost(host);
  }

  @Override
  public void unRegisterInterpreterProcess(String intpGroupId) throws InterpreterRPCException, TException {
    ManagedInterpreterGroup group;
    RemoteInterpreterProcess process;
    synchronized (this) {
      requireActiveCredential();
      requireAuthenticatedGroup(intpGroupId);
      CallbackCredential credential = AUTHENTICATED_CREDENTIAL.get();
      ProcessBinding binding = credential.binding;
      group = binding == null ? null : binding.group;
      process = binding == null ? null : binding.process;
      if (group == null || process == null
          || interpreterSettingManager.getInterpreterGroupById(intpGroupId) != group
          || group.getInterpreterProcess() != process) {
        throw new InterpreterRPCException(
            "Interpreter process binding is no longer current");
      }
      removeCallbackCredential(intpGroupId, credential);
    }
    LOGGER.info("Unregister interpreter process: {}", intpGroupId);
    group.close();
  }

  @Override
  public void sendWebUrl(WebUrlInfo weburlInfo) throws InterpreterRPCException, TException {
    requireActiveCredential();
    InterpreterGroup interpreterGroup = requireBoundGroup(weburlInfo.getInterpreterGroupId());
    interpreterGroup.setWebUrl(weburlInfo.getWeburl());
  }

  @Override
  public void appendOutput(OutputAppendEvent event) throws InterpreterRPCException, TException {
    withExecution(ExecutionCallbackClass.OUTPUT_MUTATION,
        event.getNoteId(), event.getParagraphId(), execution -> {
      runner.appendBuffer(execution.executionId, execution.noteId, execution.paragraphId,
          event.getIndex(), execution.subject.getUser(), event.getData());
      return null;
    });
  }

  @Override
  public void updateOutput(OutputUpdateEvent event) throws InterpreterRPCException, TException {
    withExecution(ExecutionCallbackClass.OUTPUT_MUTATION,
        event.getNoteId(), event.getParagraphId(), execution -> {
      runner.updateBuffer(execution.executionId, execution.noteId, execution.paragraphId,
          event.getIndex(), execution.subject.getUser(),
          InterpreterResult.Type.valueOf(event.getType()), event.getData());
      // Complete replacements before the interpreter can publish its terminal result.
      runner.run();
      return null;
    });
  }

  @Override
  public void updateAllOutput(OutputUpdateAllEvent event) throws InterpreterRPCException, TException {
    withExecution(ExecutionCallbackClass.OUTPUT_MUTATION,
        event.getNoteId(), event.getParagraphId(), execution -> {
      synchronized (runner) {
        // Finish earlier output before the clear; keep replacements ahead of the next drain.
        runner.run();
        listener.onParagraphOutputClear(
            execution.noteId, execution.paragraphId, execution.subject.getUser());
        for (int i = 0; i < event.getMsg().size(); i++) {
          RemoteInterpreterResultMessage msg = event.getMsg().get(i);
          listener.onParagraphOutputUpdated(execution.noteId, execution.paragraphId, i,
              execution.subject.getUser(), InterpreterResult.Type.valueOf(msg.getType()),
              msg.getData());
        }
      }
      return null;
    });
  }

  @Override
  public void checkpointOutput(String noteId, String paragraphId) throws InterpreterRPCException, TException {
    withExecution(ExecutionCallbackClass.OUTPUT_MUTATION,
        noteId, paragraphId, execution -> {
      runner.run();
      listener.checkpointOutput(execution.noteId, execution.paragraphId);
      return null;
    });
  }

  @Override
  public void runParagraphs(RunParagraphsEvent event) throws InterpreterRPCException, TException {
    withExecution(ExecutionCallbackClass.RUN_PARAGRAPHS,
        event.getNoteId(), event.getCurParagraphId(), execution -> {
      listener.runParagraphs(execution.noteId, event.getParagraphIndices(),
          event.getParagraphIds(), execution.paragraphId);
      if (InterpreterContext.get() != null) {
        LOGGER.info(
            "complete runParagraphs.{} {}", InterpreterContext.get().getParagraphId(), event);
      } else {
        LOGGER.info("complete runParagraphs.{}", event);
      }
      return null;
    });
  }

  @Override
  public void addAngularObject(String intpGroupId, String json) throws InterpreterRPCException, TException {
    requireAuthenticatedGroup(intpGroupId);
    LOGGER.debug("Add AngularObject, interpreterGroupId: {}, json: {}", intpGroupId, json);
    AngularObject<?> angularObject = AngularObject.fromJson(json);
    withExecution(ExecutionCallbackClass.ANGULAR_MUTATION,
        angularObject.getNoteId(), angularObject.getParagraphId(), execution -> {
      requireExecutionScope(execution, angularObject.getNoteId(), angularObject.getParagraphId());
      InterpreterGroup interpreterGroup = requireBoundGroup(intpGroupId);
      interpreterGroup.getAngularObjectRegistry().add(angularObject.getName(),
          angularObject.get(), angularObject.getNoteId(), angularObject.getParagraphId());

      if (angularObject.getNoteId() != null) {
        interpreterSettingManager.getNotebook().processNote(angularObject.getNoteId(),
          note -> {
            if (note == execution.note
                && currentExecutionParagraph(note, execution) == execution.paragraph) {
              note.addOrUpdateAngularObject(intpGroupId, angularObject);
              interpreterSettingManager.getNotebook().saveNote(note, execution.subject);
            }
            return null;
          });
      }
      return null;
    });
  }

  @Override
  public void updateAngularObject(String intpGroupId, String json) throws InterpreterRPCException, TException {
    requireAuthenticatedGroup(intpGroupId);
    AngularObject<?> angularObject = AngularObject.fromJson(json);
    withExecution(ExecutionCallbackClass.ANGULAR_MUTATION,
        angularObject.getNoteId(), angularObject.getParagraphId(), execution -> {
      requireExecutionScope(execution, angularObject.getNoteId(), angularObject.getParagraphId());
      InterpreterGroup interpreterGroup = requireBoundGroup(intpGroupId);
      AngularObject localAngularObject = interpreterGroup.getAngularObjectRegistry().get(
          angularObject.getName(), angularObject.getNoteId(), angularObject.getParagraphId());
      if (localAngularObject == null) {
        throw new InterpreterRPCException("Angular object is unavailable");
      }
      if (localAngularObject instanceof RemoteAngularObject) {
        // to avoid ping-pong loop
        ((RemoteAngularObject) localAngularObject).set(
            angularObject.get(), true, false);
      } else {
        localAngularObject.set(angularObject.get());
      }

      if (angularObject.getNoteId() != null) {
        interpreterSettingManager.getNotebook().processNote(angularObject.getNoteId(),
            note -> {
              if (note == execution.note
                  && currentExecutionParagraph(note, execution) == execution.paragraph) {
                note.addOrUpdateAngularObject(intpGroupId, angularObject);
                interpreterSettingManager.getNotebook().saveNote(note, execution.subject);
              }
              return null;
            });
      }
      return null;
    });
  }

  @Override
  public void removeAngularObject(String intpGroupId,
                                  String noteId,
                                  String paragraphId,
                                  String name) throws InterpreterRPCException, TException {
    requireAuthenticatedGroup(intpGroupId);
    withExecution(ExecutionCallbackClass.ANGULAR_MUTATION,
        noteId, paragraphId, execution -> {
      requireExecutionScope(execution, noteId, paragraphId);
      InterpreterGroup interpreterGroup = requireBoundGroup(intpGroupId);
      interpreterGroup.getAngularObjectRegistry().remove(name, noteId, paragraphId);

      if (noteId != null) {
        interpreterSettingManager.getNotebook().processNote(noteId,
          note -> {
            if (note != execution.note
                || currentExecutionParagraph(note, execution) != execution.paragraph) {
              throw new IOException("Execution paragraph is stale");
            }
            note.deleteAngularObject(intpGroupId, noteId, paragraphId, name);
            return null;
          });
      }
      return null;
    });
  }

  @Override
  public void sendParagraphInfo(String intpGroupId, String json) throws InterpreterRPCException, TException {
    requireAuthenticatedGroup(intpGroupId);
    InterpreterGroup interpreterGroup = requireBoundGroup(intpGroupId);

    Map<String, String> paraInfos = GSON.fromJson(json,
        new TypeToken<Map<String, String>>() {
        }.getType());
    String noteId = paraInfos.get("noteId");
    String paraId = paraInfos.get("paraId");
    String asyncControl = paraInfos.get(RemoteInterpreterEventClient.ASYNC_CALLBACK_CONTROL);
    if (asyncControl != null) {
      String asyncLeaseId = paraInfos.get(RemoteInterpreterEventClient.ASYNC_CALLBACK_LEASE_ID);
      withExecution(ExecutionCallbackClass.RUNTIME_INFO,
          noteId, paraId, execution -> {
            if (RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN.equals(asyncControl)) {
              retainAsyncExecution(execution, asyncLeaseId);
            } else if (RemoteInterpreterEventClient.ASYNC_CALLBACK_RENEW.equals(asyncControl)) {
              renewAsyncExecution(execution, asyncLeaseId);
            } else if (RemoteInterpreterEventClient.ASYNC_CALLBACK_RELEASE.equals(asyncControl)) {
              releaseAsyncExecution(execution, asyncLeaseId);
            } else {
              throw new InterpreterRPCException(
                  "Interpreter asynchronous callback control is invalid");
            }
            return null;
          });
      return;
    }
    withExecution(ExecutionCallbackClass.RUNTIME_INFO,
        noteId, paraId, execution -> {
      String settingId =
          ((ManagedInterpreterGroup) interpreterGroup).getInterpreterSetting().getId();
      if (noteId != null && paraId != null && settingId != null) {
        listener.onParaInfosReceived(
            execution.noteId, execution.paragraphId, settingId, paraInfos);
      }
      return null;
    });
  }

  @Override
  public List<String> getAllResources(String intpGroupId) throws InterpreterRPCException, TException {
    requireAuthenticatedGroup(intpGroupId);
    return withExecution(ExecutionCallbackClass.RESOURCE_ACCESS,
        null, null, execution -> {
      ResourceSet resourceSet = getAllResourcePoolExcept(intpGroupId, execution);
      List<String> resourceList = new LinkedList<>();
      for (Resource r : resourceSet) {
        resourceList.add(r.toJson());
      }
      return resourceList;
    });
  }

  @Override
  public ByteBuffer getResource(String resourceIdJson) throws InterpreterRPCException, TException {
    return withExecution(ExecutionCallbackClass.RESOURCE_ACCESS,
        null, null, execution -> {
      ResourceId resourceId = ResourceId.fromJson(resourceIdJson);
      ResourceTargetLease lease = validateResourceTarget(execution, resourceId);
      return serializeResourceResponse(getResource(resourceId, lease));
    });
  }

  /**
   *
   * @param intpGroupId caller interpreter group id
   * @param invokeMethodJson invoke information
   * @return
   * @throws TException
   */
  @Override
  public ByteBuffer invokeMethod(String intpGroupId, String invokeMethodJson)
          throws InterpreterRPCException, TException {
    requireAuthenticatedGroup(intpGroupId);
    return withExecution(ExecutionCallbackClass.RESOURCE_ACCESS,
        null, null, execution -> {
      InvokeResourceMethodEventMessage invokeMethodMessage =
          InvokeResourceMethodEventMessage.fromJson(invokeMethodJson);
      invokeMethodMessage.validate();
      ResourceTargetLease lease = validateResourceTarget(
          execution, invokeMethodMessage.resourceId);
      Object response = invokeResourceMethod(intpGroupId, invokeMethodMessage, lease);
      if (response instanceof Resource) {
        ResourceId returnedId = ((Resource) response).getResourceId();
        ResourceId targetId = invokeMethodMessage.resourceId;
        if (!isValidResourceDescription(
                returnedId, targetId.getResourcePoolId(), execution.noteId)
            || !StringUtils.equals(targetId.getParagraphId(), returnedId.getParagraphId())) {
          throw new InterpreterRPCException("Remote resource result is outside the live execution");
        }
        issueResourceTarget(execution, returnedId, lease);
      }
      return serializeResourceResponse(response);
    });
  }

  @Override
  public List<ParagraphInfo> getParagraphList(String user, String noteId)
          throws InterpreterRPCException, TException {
    try {
      return withExecution(ExecutionCallbackClass.PARAGRAPH_LIST,
          noteId, null, execution -> {
        if (execution.noteId != null) {
          return listener.getParagraphList(execution.subject.getUser(), execution.noteId);
        }
        throw new InterpreterRPCException("Paragraph list is unavailable");
      });
    } catch (InterpreterRPCException e) {
      throw new InterpreterRPCException("Paragraph list is unavailable");
    }
  }

  private Object invokeResourceMethod(String intpGroupId,
                                      final InvokeResourceMethodEventMessage message,
                                      ResourceTargetLease lease)
      throws InterpreterRPCException {
    final ResourceId resourceId = message.resourceId;
    ManagedInterpreterGroup intpGroup = lease.group;
    RemoteInterpreterProcess remoteInterpreterProcess = lease.process;
    if (remoteInterpreterProcess == null) {
      ResourcePool localPool = intpGroup.getResourcePool();
      Resource res = lease.resource;
      if (localPool != null) {
        if (res != null) {
          try {
            Object target = res.get();
            if (target == null) {
              LOGGER.error("Unable to invoke a method on a null local resource");
              return null;
            }
            Object result = ResourceResponseMethodInvoker.invoke(
                target, message.methodName, message.getParamTypes(),
                message.getValidatedParams());
            if (message.shouldPutResultIntoResourcePool()) {
              localPool.put(
                  resourceId.getNoteId(), resourceId.getParagraphId(),
                  message.returnResourceName, result);
              return localPool.get(
                  resourceId.getNoteId(), resourceId.getParagraphId(),
                  message.returnResourceName);
            }
            return result;
          } catch (Exception e) {
            LOGGER.error("Local resource method invocation failed");
            throw ResourceResponseErrors.unavailable();
          }
        } else {
          // object is null. can't invoke any method
          LOGGER.error("Unable to invoke a method on a null local resource");
          return null;
        }
      } else {
        LOGGER.error("no resource pool");
        return null;
      }
    } else if (remoteInterpreterProcess.isRunning()) {
      try (ResourceResponseLimits.Permit ignored = ResourceResponseLimits.acquire()) {
        ByteBuffer res = remoteInterpreterProcess.callResourceResponseFunction(client ->
                client.resourceInvokeMethod(
                    resourceId.getNoteId(),
                    resourceId.getParagraphId(),
                    resourceId.getName(),
                    message.toJson()));

        return readRemoteResourceResponse(res);
      } catch (IOException e) {
        LOGGER.warn("Remote resource method response slot unavailable");
        throw ResourceResponseErrors.unavailable();
      } catch (RuntimeException e) {
        LOGGER.warn("Remote resource method response failed");
        throw ResourceResponseErrors.unavailable();
      }
    }
    return null;
  }

  private Object getResource(final ResourceId resourceId, ResourceTargetLease lease)
      throws InterpreterRPCException {
    RemoteInterpreterProcess remoteInterpreterProcess = lease.process;
    if (remoteInterpreterProcess == null) {
      return lease.resource == null ? null : lease.resource.get();
    }
    try (ResourceResponseLimits.Permit ignored = ResourceResponseLimits.acquire()) {
      ByteBuffer buffer = remoteInterpreterProcess.callResourceResponseFunction(client ->
              client.resourceGet(
                  resourceId.getNoteId(),
                  resourceId.getParagraphId(),
                  resourceId.getName()));

      return readRemoteResourceResponse(buffer);
    } catch (IOException e) {
      LOGGER.warn("Remote resource response slot unavailable");
      throw ResourceResponseErrors.unavailable();
    } catch (RuntimeException e) {
      LOGGER.warn("Remote resource response failed");
      throw ResourceResponseErrors.unavailable();
    }
  }

  private Object readRemoteResourceResponse(ByteBuffer response) throws InterpreterRPCException {
    try {
      return ResourceResponseDeserializer.deserializeResourceResponse(response);
    } catch (IOException | ClassNotFoundException | RuntimeException e) {
      LOGGER.warn("Remote resource response validation failed");
      throw ResourceResponseErrors.unavailable();
    }
  }

  private ByteBuffer serializeResourceResponse(Object value) throws InterpreterRPCException {
    try {
      return ResourceResponseSerializer.serializeResourceResponse(value);
    } catch (IOException | RuntimeException e) {
      LOGGER.error("Remote resource response serialization failed");
      throw ResourceResponseErrors.unavailable();
    }
  }

  private ResourceSet getAllResourcePoolExcept(String interpreterGroupId,
                                               ExecutionIdentity execution) {
    ResourceSet resourceSet = new ResourceSet();
    for (ManagedInterpreterGroup intpGroup : interpreterSettingManager.getAllInterpreterGroup()) {
      if (intpGroup.getId().equals(interpreterGroupId)) {
        continue;
      }
      if (!intpGroup.getInterpreterSetting().isUserAuthorized(
          new ArrayList<>(execution.subject.getUsersAndRoles()))) {
        continue;
      }

      RemoteInterpreterProcess remoteInterpreterProcess = intpGroup.getRemoteInterpreterProcess();
      if (remoteInterpreterProcess == null) {
        ResourcePool localPool = intpGroup.getResourcePool();
        if (localPool != null) {
          for (Resource resource : localPool.getAll()) {
            ResourceId resourceId = resource.getResourceId();
            if (isValidResourceDescription(resourceId, intpGroup.getId(), execution.noteId)) {
              execution.issuedResources.put(resourceId,
                  new ResourceTargetLease(intpGroup, null, resource));
              resourceSet.add(resource);
            }
          }
        }
      } else if (remoteInterpreterProcess.isRunning()) {
        List<String> resourceList = remoteInterpreterProcess.callRemoteFunction(
                client -> client.resourcePoolGetAll());
        for (String res : resourceList) {
          RemoteResource resource = RemoteResource.fromJson(res);
          ResourceId resourceId = resource.getResourceId();
          if (isValidResourceDescription(resourceId, intpGroup.getId(), execution.noteId)) {
            execution.issuedResources.put(resourceId,
                new ResourceTargetLease(intpGroup, remoteInterpreterProcess, null));
            resourceSet.add(resource);
          }
        }
      }
    }
    return resourceSet;
  }

  private void issueResourceTarget(ExecutionIdentity execution,
                                   ResourceId resourceId,
                                   ResourceTargetLease sourceLease)
      throws InterpreterRPCException {
    ManagedInterpreterGroup group = interpreterSettingManager.getInterpreterGroupById(
        resourceId.getResourcePoolId());
    if (group == null || sourceLease == null || sourceLease.group != group
        || group.getRemoteInterpreterProcess() != sourceLease.process) {
      throw new InterpreterRPCException("Remote resource result group is unavailable");
    }
    RemoteInterpreterProcess process = sourceLease.process;
    Resource resource = null;
    if (process == null) {
      ResourcePool pool = group.getResourcePool();
      resource = pool == null ? null : pool.get(
          resourceId.getNoteId(), resourceId.getParagraphId(), resourceId.getName());
      if (resource == null) {
        throw new InterpreterRPCException("Remote resource result is unavailable");
      }
    }
    execution.issuedResources.put(
        resourceId, new ResourceTargetLease(group, process, resource));
  }

  @Override
  public void updateParagraphConfig(String noteId,
                                    String paragraphId,
                                    Map<String, String> config)
          throws InterpreterRPCException, TException {
    withExecution(ExecutionCallbackClass.CONFIG_MUTATION,
        noteId, paragraphId, execution -> {
      LOGGER.info("Update paragraph config");
      interpreterSettingManager.getNotebook().processNote(execution.noteId,
          note -> {
            if (note != execution.note
                || currentExecutionParagraph(note, execution) != execution.paragraph) {
              throw new IOException("Execution paragraph is stale");
            }
            execution.paragraph.updateConfig(config);
            interpreterSettingManager.getNotebook().saveNote(note, execution.subject);
            return null;
          });
      return null;
    });
  }

  @Override
  public List<LibraryMetadata> getAllLibraryMetadatas(String interpreter) throws TException {
    requireLibraryCredential();
    Optional<Path> interpreterLocalRepo = resolveInterpreterRepository(interpreter);
    if (interpreterLocalRepo.isEmpty()) {
      LOGGER.warn("Unable to resolve local repository for requested interpreter");
      return Collections.emptyList();
    }

    Path repository = interpreterLocalRepo.get();
    List<LibraryMetadata> metaDatas = new ArrayList<>();
    try (DirectoryStream<Path> libraries =
             Files.newDirectoryStream(repository, "*.jar")) {
      for (Path entry : libraries) {
        if (metaDatas.size() >= MAX_LIBRARY_ENTRIES) {
          LOGGER.warn("Interpreter library listing exceeds the entry limit");
          break;
        }
        Optional<Path> library = resolveLibrary(repository, entry.getFileName().toString());
        if (library.isEmpty()) {
          continue;
        }

        Path libraryPath = library.get();
        try {
          metaDatas.add(new LibraryMetadata(
              libraryPath.getFileName().toString(),
              FileUtils.checksumCRC32(libraryPath.toFile())));
        } catch (IOException e) {
          LOGGER.warn("Unable to calculate interpreter library checksum", e);
        }
      }
    } catch (IOException e) {
      LOGGER.warn("Unable to list libraries for requested interpreter", e);
    }
    return metaDatas;
  }


  @Override
  public ByteBuffer getLibrary(String interpreter, String libraryName) throws TException {
    requireLibraryCredential();
    Optional<Path> library = resolveInterpreterRepository(interpreter)
        .flatMap(repository -> resolveLibrary(repository, libraryName));
    if (library.isEmpty()) {
      LOGGER.warn("Unable to resolve requested interpreter library");
      return null;
    }

    if (!libraryReadPermits.tryAcquire()) {
      LOGGER.warn("Interpreter library response slots are exhausted");
      return null;
    }
    try {
      byte[] contents;
      try (InputStream input = Files.newInputStream(library.get())) {
        contents = input.readNBytes(ResourceResponseLimits.MAX_CALLBACK_MESSAGE_BYTES + 1);
      }
      if (contents.length > ResourceResponseLimits.MAX_CALLBACK_MESSAGE_BYTES) {
        LOGGER.warn("Requested interpreter library exceeds the callback response limit");
        return null;
      }
      return ByteBuffer.wrap(contents);
    } catch (IOException e) {
      LOGGER.error("Unable to read requested interpreter library", e);
    } finally {
      libraryReadPermits.release();
    }
    return null;
  }

  private Optional<Path> resolveInterpreterRepository(String interpreter) {
    if (interpreter == null || interpreter.isBlank()) {
      return Optional.empty();
    }

    try {
      InterpreterSetting interpreterSetting =
          interpreterSettingManager.getInterpreterSettingByName(interpreter);
      if (interpreterSetting == null || interpreterSetting.getId() == null) {
        return Optional.empty();
      }

      CallbackCredential credential = AUTHENTICATED_CREDENTIAL.get();
      if (credential != null) {
        ProcessBinding binding = credential.binding;
        ManagedInterpreterGroup group = binding == null ? null : binding.group;
        if (group == null
            || interpreterSettingManager.getInterpreterGroupById(
                credential.interpreterGroupId) != group
            || group.getInterpreterProcess() != binding.process
            || group.getInterpreterSetting() != interpreterSetting) {
          return Optional.empty();
        }
      }
      Path repositoryName = Path.of(interpreterSetting.getId());
      if (repositoryName.isAbsolute() || repositoryName.getNameCount() != 1) {
        return Optional.empty();
      }

      Path repositoryRoot = Path.of(
          zConf.getAbsoluteDir(ZeppelinConfiguration.ConfVars.ZEPPELIN_DEP_LOCALREPO))
          .toRealPath();
      Path interpreterRepository = repositoryRoot.resolve(repositoryName).normalize();
      if (!repositoryRoot.equals(interpreterRepository.getParent())
          || !Files.isDirectory(interpreterRepository, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }

      Path realInterpreterRepository = interpreterRepository.toRealPath();
      if (!repositoryRoot.equals(realInterpreterRepository.getParent())) {
        return Optional.empty();
      }
      return Optional.of(realInterpreterRepository);
    } catch (IOException | InvalidPathException e) {
      LOGGER.debug("Unable to resolve interpreter repository", e);
      return Optional.empty();
    }
  }

  private Optional<Path> resolveLibrary(Path interpreterRepository, String libraryName) {
    if (libraryName == null || !libraryName.endsWith(".jar")) {
      return Optional.empty();
    }

    try {
      Path libraryPath = Path.of(libraryName);
      if (libraryPath.isAbsolute() || libraryPath.getNameCount() != 1) {
        return Optional.empty();
      }

      Path library = interpreterRepository.resolve(libraryPath).normalize();
      if (!interpreterRepository.equals(library.getParent())
          || !Files.isRegularFile(library, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }

      Path realLibrary = library.toRealPath();
      if (!interpreterRepository.equals(realLibrary.getParent())) {
        return Optional.empty();
      }
      return Optional.of(realLibrary);
    } catch (IOException | InvalidPathException e) {
      LOGGER.debug("Unable to resolve interpreter library", e);
      return Optional.empty();
    }
  }

}
