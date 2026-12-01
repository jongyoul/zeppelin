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

import com.google.gson.Gson;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.protocol.TProtocol;
import org.apache.thrift.transport.TTransport;
import org.apache.thrift.transport.TSocket;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessLaunchIdentity;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterService.Client;
import org.apache.zeppelin.resource.ResourceResponseLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Abstract class for interpreter process
 */
public abstract class RemoteInterpreterProcess implements InterpreterClient, AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterProcess.class);
  private static final Gson GSON = new Gson();
  private static final int MAX_CONNECTION_POOL_SIZE = 32;

  private int connectTimeout;
  protected String intpEventServerHost;
  protected int intpEventServerPort;
  private PooledRemoteClient<Client> remoteClient;
  private PooledRemoteClient<Client> resourceResponseClient;
  private final long startTimeMs;
  private final String startTime;
  private volatile String commandToken;
  private volatile long commandDeadlineNanos;
  private String incarnationId = UUID.randomUUID().toString();
  private String restoredProviderIdentity;
  private String providerAuthority;
  private String observedCommandHost;
  private int observedCommandPort = -1;
  private Runnable terminationListener = () -> { };
  private boolean terminated;
  private volatile ProviderIdentityAdmission providerIdentityAdmission;
  private volatile boolean providerRetirementPending;

  public RemoteInterpreterProcess(int connectTimeout,
                                  int connectionPoolSize,
                                  String intpEventServerHost,
                                  int intpEventServerPort) {
    this.connectTimeout = connectTimeout;
    this.intpEventServerHost = intpEventServerHost;
    this.intpEventServerPort = intpEventServerPort;
    this.startTimeMs = System.currentTimeMillis();
    this.startTime = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(startTimeMs));
    int boundedPoolSize = Math.max(1, Math.min(connectionPoolSize, MAX_CONNECTION_POOL_SIZE));
    this.remoteClient = new PooledRemoteClient<>(() -> createClient(false), boundedPoolSize);
    this.resourceResponseClient = new PooledRemoteClient<>(
        () -> createClient(true),
        Math.max(1, Math.min(boundedPoolSize,
            ResourceResponseLimits.MAX_CONCURRENT_RESPONSES)));
  }

  private Client createClient(boolean boundedResourceResponse) throws IOException {
    String token = commandToken;
    if (token == null || token.isEmpty()) {
      throw new IOException("Interpreter command credential is unavailable");
    }
    TSocket transport = new TSocket(getHost(), getPort());
    int commandTimeout = connectTimeout;
    long deadline = commandDeadlineNanos;
    if (deadline != 0) {
      long remainingNanos = deadline - System.nanoTime();
      if (remainingNanos <= 0) {
        throw new IOException("Interpreter command deadline reached");
      }
      long remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos - 1) + 1;
      commandTimeout = (int) Math.max(1, Math.min(commandTimeout, remainingMillis));
    }
    if (boundedResourceResponse) {
      ResourceResponseLimits.configureSocket(transport);
    } else {
      transport.setConnectTimeout(commandTimeout);
      transport.setSocketTimeout(commandTimeout);
    }
    TTransport authenticatedTransport;
    try {
      authenticatedTransport = InterpreterRpcSasl.clientTransport(
          transport, getInterpreterGroupId(), token);
      authenticatedTransport.open();
      InterpreterRpcSasl.requireConfidentiality(
          (org.apache.thrift.transport.TSaslClientTransport) authenticatedTransport);
    } catch (Exception e) {
      transport.close();
      throw new IOException("Unable to authenticate the interpreter command channel", e);
    }
    TProtocol protocol = boundedResourceResponse
        ? ResourceResponseLimits.newBoundedProtocol(authenticatedTransport)
        : new TBinaryProtocol(authenticatedTransport,
            ResourceResponseLimits.MAX_MESSAGE_BYTES,
            ResourceResponseLimits.MAX_CONTAINER_ELEMENTS, true, true);
    return new Client(protocol);
  }

  /** Installs the per-incarnation command credential before the first RPC client is created. */
  public synchronized void setCommandToken(String commandToken) {
    if (commandToken == null || commandToken.isEmpty()) {
      throw new IllegalArgumentException("Interpreter command credential is required");
    }
    if (this.commandToken != null && !this.commandToken.equals(commandToken)) {
      throw new IllegalStateException("Interpreter command credential cannot be replaced in place");
    }
    this.commandToken = commandToken;
  }

  public String getCommandToken() {
    return commandToken;
  }

  public synchronized String getIncarnationId() {
    return incarnationId;
  }

  public synchronized void restoreIncarnationId(String incarnationId) {
    if (incarnationId == null || !incarnationId.matches("[0-9a-fA-F-]{36}")) {
      throw new IllegalArgumentException("Invalid interpreter incarnation id");
    }
    this.incarnationId = incarnationId;
  }

  /** Provider-observed identity used to reject endpoint replacement for this incarnation. */
  public synchronized String getProviderIdentity() {
    return restoredProviderIdentity;
  }

  public synchronized void restoreProviderIdentity(String providerIdentity) {
    if (providerIdentity == null || providerIdentity.isEmpty()
        || providerIdentity.indexOf('\n') >= 0 || providerIdentity.length() > 4096) {
      throw new IllegalArgumentException("Invalid interpreter provider identity");
    }
    this.restoredProviderIdentity = providerIdentity;
  }

  public synchronized String getProviderAuthority() {
    return providerAuthority;
  }

  /** Installs the immutable non-secret authority of the configured provider before admission. */
  public synchronized void setProviderAuthority(String providerAuthority) {
    String provider = InterpreterProcessLaunchIdentity.providerForLocator(getProviderIdentity());
    if (provider == null
        || !InterpreterProcessLaunchIdentity.isValidProviderAuthority(
            provider, providerAuthority)) {
      throw new IllegalArgumentException("Interpreter provider authority is invalid");
    }
    if (this.providerAuthority != null && !this.providerAuthority.equals(providerAuthority)) {
      throw new IllegalStateException("Interpreter provider authority cannot change in place");
    }
    this.providerAuthority = providerAuthority;
  }

  /** Installs the durable admission step that providers must complete before releasing secrets. */
  public void setProviderIdentityAdmission(ProviderIdentityAdmission admission) {
    if (admission == null) {
      throw new IllegalArgumentException("Provider identity admission is required");
    }
    this.providerIdentityAdmission = admission;
  }

  /** Persists the exact provider incarnation before it can run or authenticate. */
  protected final void admitProviderIdentity() throws IOException {
    String identity = getProviderIdentity();
    String provider = InterpreterProcessLaunchIdentity.providerForLocator(identity);
    if (!InterpreterProcessLaunchIdentity.isValidLocator(provider, identity)) {
      throw new IOException("Interpreter provider identity is unavailable for durable admission");
    }
    if (!InterpreterProcessLaunchIdentity.isValidProviderAuthority(
        provider, getProviderAuthority())) {
      throw new IOException("Interpreter provider authority is unavailable for durable admission");
    }
    ProviderIdentityAdmission admission = providerIdentityAdmission;
    if (admission == null) {
      throw new IOException("Interpreter provider identity admission is not configured");
    }
    providerRetirementPending = true;
    admission.persist(this);
  }

  /** Whether restart reconciliation must drive this provider incarnation to terminal state. */
  public final boolean isProviderRetirementPending() {
    return providerRetirementPending;
  }

  /** Marks a provider-created incarnation pending before its durable admission callback. */
  protected final void markProviderIdentityRetirementPending() {
    providerRetirementPending = true;
  }

  /** Called only after the exact provider incarnation is observed terminal. */
  protected final void markProviderIdentityTerminal() {
    providerRetirementPending = false;
  }

  @FunctionalInterface
  public interface ProviderIdentityAdmission {
    void persist(RemoteInterpreterProcess process) throws IOException;
  }

  public boolean isProviderIdentityCurrent(String expectedIdentity) {
    String restored = restoredProviderIdentity;
    if (restored != null) {
      return expectedIdentity != null && expectedIdentity.equals(restored) && isAlive();
    }
    return expectedIdentity != null && expectedIdentity.equals(getProviderIdentity())
        && isAuthenticatedCommandEndpointCurrent();
  }

  /**
   * Prepares the provider-reachable command endpoint before registration is accepted.
   * Providers that require a tunnel or a provider DNS name must establish it here and record
   * that endpoint with {@link #observeRegistrationEndpoint(String, int)}.
   */
  public void prepareRegistrationEndpoint(String advertisedHost, int advertisedPort)
      throws IOException {
    String identity = getProviderIdentity();
    if (identity == null || identity.isEmpty()) {
      throw new IOException(
          "Interpreter provider does not attest an exact process incarnation");
    }
    observeRegistrationEndpoint(advertisedHost, advertisedPort);
  }

  /** Records the provider-reachable endpoint while the callback transport is authenticated. */
  public synchronized void observeRegistrationEndpoint(String host, int port) {
    if (host == null || host.isEmpty() || port < 1 || port > 65535) {
      throw new IllegalArgumentException("Interpreter command endpoint is invalid");
    }
    if (observedCommandHost != null
        && (!observedCommandHost.equals(host) || observedCommandPort != port)) {
      throw new IllegalStateException("Interpreter command endpoint cannot change in place");
    }
    observedCommandHost = host;
    observedCommandPort = port;
  }

  public synchronized void clearObservedRegistrationEndpoint(String host, int port) {
    if (observedCommandPort == port && java.util.Objects.equals(observedCommandHost, host)) {
      observedCommandHost = null;
      observedCommandPort = -1;
    }
  }

  /** Aborts any provider endpoint preparation after registration authentication fails. */
  public synchronized void abortRegistrationEndpointPreparation() {
    observedCommandHost = null;
    observedCommandPort = -1;
  }

  protected synchronized String getObservedCommandHost() {
    return observedCommandHost;
  }

  protected synchronized int getObservedCommandPort() {
    return observedCommandPort;
  }

  public boolean isAuthenticatedCommandEndpointCurrent() {
    String host;
    int port;
    synchronized (this) {
      host = observedCommandHost;
      port = observedCommandPort;
    }
    String token = commandToken;
    if (host == null || port < 1 || token == null || token.isEmpty()) {
      return false;
    }
    TSocket socket = new TSocket(host, port);
    int timeout = Math.max(1, Math.min(connectTimeout, 10_000));
    socket.setConnectTimeout(timeout);
    socket.setSocketTimeout(timeout);
    TTransport transport = null;
    try {
      transport = InterpreterRpcSasl.clientTransport(
          socket, getInterpreterGroupId(), token);
      transport.open();
      InterpreterRpcSasl.requireConfidentiality(
          (org.apache.thrift.transport.TSaslClientTransport) transport);
      return true;
    } catch (Exception e) {
      return false;
    } finally {
      if (transport != null) {
        transport.close();
      } else {
        socket.close();
      }
    }
  }

  public int getConnectTimeout() {
    return connectTimeout;
  }

  /**
   * When the server created this object, formatted for display. This is not necessarily when the
   * interpreter itself started: {@link RemoteInterpreterRunningProcess} is constructed fresh when
   * the server recovers a process that outlived it, and when it attaches to an interpreter that
   * was already running, so on those paths the stamp is the moment of attachment.
   *
   * @return the creation instant of this object as {@code yyyy-MM-dd HH:mm:ss}
   */
  public String getStartTime() {
    return startTime;
  }
  
  public long getStartTimeMs() {
    return startTimeMs;
  }

  public void setTerminationListener(Runnable terminationListener) {
    Runnable notify = null;
    synchronized (this) {
      this.terminationListener = terminationListener;
      if (terminated) {
        notify = terminationListener;
      }
    }
    if (notify != null) {
      notify.run();
    }
  }

  protected void notifyTermination() {
    Runnable listener = null;
    synchronized (this) {
      if (terminated) {
        return;
      }
      terminated = true;
      commandToken = null;
      close();
      listener = terminationListener;
    }
    // Termination listeners enter the managed-group and callback-server lifecycle locks. Never
    // invoke one while holding the process monitor; registration uses the reverse lock order.
    listener.run();
  }

  /**
   * Revokes live transports while preserving the terminal listener for a later authoritative
   * retirement retry. Pending is not terminal and may be reported more than once.
   */
  protected void notifyRetirementPending() {
    Runnable listener;
    synchronized (this) {
      if (terminated) {
        return;
      }
      providerRetirementPending = true;
      commandToken = null;
      close();
      listener = terminationListener;
    }
    // The listener may take the managed-group lifecycle locks. Do not invoke it while holding the
    // process monitor because a concurrent group close can be waiting to publish the same pending
    // state after acquiring those locks.
    listener.run();
  }

  @Override
  public void close() {
    if (remoteClient != null) {
      remoteClient.close();
      remoteClient = null;
    }
    if (resourceResponseClient != null) {
      resourceResponseClient.close();
      resourceResponseClient = null;
    }
  }

  /**
   * Called when angular object is updated in client side to propagate
   * change to the remote process
   * @param name
   * @param o
   */
  public void updateRemoteAngularObject(String name,
                                        String noteId,
                                        String paragraphId,
                                        Object o) {
    remoteClient.callRemoteFunction(client -> {
       client.angularObjectUpdate(name, noteId, paragraphId, GSON.toJson(o));
       return null;
    });
  }

  public <R> R callRemoteFunction(PooledRemoteClient.RemoteFunction<R, Client> func) {
    return remoteClient.callRemoteFunction(func);
  }

  public <R> R callResourceResponseFunction(
      PooledRemoteClient.RemoteFunction<R, Client> func) {
    return resourceResponseClient.callRemoteFunctionOnce(func);
  }

  /** Binary-compatible bridge retained for external launcher/plugin callers. */
  public void init(ZeppelinConfiguration zConf) {
    init(zConf, getInterpreterGroupId(), Collections.emptyMap());
  }

  /** Binary-compatible bridge retained for external launcher/plugin callers. */
  public void init(ZeppelinConfiguration zConf, Map<String, String> overrides) {
    init(zConf, getInterpreterGroupId(), overrides);
  }

  public void init(ZeppelinConfiguration zConf, String interpreterGroupId,
                   Map<String, String> overrides) {
    callRemoteFunction(client -> {
      client.init(createInitConfiguration(zConf, interpreterGroupId, overrides));
      return null;
    });
  }

  public synchronized void initBeforeDeadline(ZeppelinConfiguration zConf,
                                              String interpreterGroupId,
                                              Map<String, String> overrides,
                                              long absoluteDeadlineNanos) throws IOException {
    if (System.nanoTime() >= absoluteDeadlineNanos) {
      throw new IOException("Interpreter admission deadline reached before initialization");
    }
    commandDeadlineNanos = absoluteDeadlineNanos;
    try {
      init(zConf, interpreterGroupId, overrides);
    } catch (RuntimeException e) {
      throw new IOException("Interpreter initialization failed", e);
    } finally {
      commandDeadlineNanos = 0;
    }
    if (System.nanoTime() >= absoluteDeadlineNanos) {
      throw new IOException("Interpreter admission deadline reached during initialization");
    }
  }

  static Map<String, String> createInitConfiguration(ZeppelinConfiguration zConf,
      String interpreterGroupId, Map<String, String> overrides) {
    Map<String, String> configuration = new HashMap<>(zConf.getCompleteConfiguration());
    configuration.putAll(overrides);
    // The callback credential is bootstrap material supplied by the launcher. Never copy it
    // into the unencrypted interpreter RPC payload, including when an operator accidentally
    // configures the reserved property in zeppelin-site.xml.
    configuration.remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY);
    configuration.put(RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY,
        interpreterGroupId);
    configuration.put(
        InterpreterRpcSasl.PROTOCOL_VERSION_PROPERTY, InterpreterRpcSasl.PROTOCOL_VERSION);
    return configuration;
  }

  @Override
  public boolean recover() {
    try {
      reconnectToEventServer();
      return true;
    } catch (Exception e) {
      LOGGER.error("Fail to recover remote interpreter process: {}" , e.getMessage());
      return false;
    }
  }

  protected void reconnectToEventServer() {
    throw new IllegalStateException("Authenticated reconnect rotation is required");
  }

  /**
   * called by RemoteInterpreterEventServer to notify that RemoteInterpreter Process is started
   */
  public abstract void processStarted(int port, String host);

  public abstract String getErrorMessage();
}
