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
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.recovery.RecoveredProcessSupervisor;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterService.Client;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Abstract class for interpreter process
 */
public abstract class RemoteInterpreterProcess implements InterpreterClient, AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterProcess.class);
  private static final Gson GSON = new Gson();

  private int connectTimeout;
  protected String intpEventServerHost;
  protected int intpEventServerPort;
  private PooledRemoteClient<Client> remoteClient;
  private String startTime;
  private final String processIdentity = UUID.randomUUID().toString();
  private volatile String terminalProtocolIdentity;
  private String registrationKey;
  private boolean registrationRequired;
  private boolean registrationInProgress;
  private boolean registrationCompleted;

  public RemoteInterpreterProcess(int connectTimeout,
                                  int connectionPoolSize,
                                  String intpEventServerHost,
                                  int intpEventServerPort) {
    this.connectTimeout = connectTimeout;
    this.intpEventServerHost = intpEventServerHost;
    this.intpEventServerPort = intpEventServerPort;
    this.startTime = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
    this.remoteClient = new PooledRemoteClient<>(() -> {
      TSocket transport = new TSocket(getHost(), getPort());
      try {
        transport.open();
      } catch (TTransportException e) {
        throw new IOException(e);
      }
      TProtocol protocol = new  TBinaryProtocol(transport);
      return new Client(protocol);
    }, connectionPoolSize);
  }

  public int getConnectTimeout() {
    return connectTimeout;
  }

  public String getStartTime() {
    return startTime;
  }

  public String getProcessIdentity() {
    return processIdentity;
  }

  public String queryTerminalProtocolIdentity() {
    return callRemoteFunction(client -> client.getStatus(
        AuthenticationInfo.TERMINAL_PROTOCOL_STATUS_SESSION,
        AuthenticationInfo.TERMINAL_PROTOCOL_STATUS_JOB));
  }

  public void markTerminalProtocolVerified(String protocolIdentity) {
    if (protocolIdentity == null
        || !protocolIdentity.startsWith(AuthenticationInfo.TERMINAL_PROTOCOL_VERSION + ":")) {
      throw new IllegalArgumentException("Invalid terminal protocol identity");
    }
    this.terminalProtocolIdentity = protocolIdentity;
  }

  public String getVerifiedTerminalProtocolIdentity() {
    return terminalProtocolIdentity;
  }

  public boolean prepareAuthenticatedRegistration() throws IOException {
    registrationRequired = true;
    return false;
  }

  protected synchronized void setRegistrationKey(String registrationKey) {
    if (registrationRequired && this.registrationKey != null) {
      throw new IllegalStateException("Interpreter registration is already prepared");
    }
    this.registrationRequired = true;
    this.registrationKey = registrationKey;
  }

  public boolean registerProcess(
      int port, String host, String proof, RegistrationCommitter committer) throws IOException {
    synchronized (this) {
      if (registrationCompleted || registrationInProgress) {
        return false;
      }
      if (registrationRequired
          && !SessionProof.verifiesInterpreterRegistrationProof(
              proof, registrationKey, getInterpreterGroupId(), host, port)) {
        return false;
      }
      registrationInProgress = true;
    }
    try {
      processStarted(port, host);
      if (registrationRequired) {
        committer.commit(this);
      }
      synchronized (this) {
        registrationCompleted = true;
        registrationInProgress = false;
        registrationKey = null;
      }
      processRegistrationCommitted();
      return true;
    } catch (IOException | RuntimeException e) {
      synchronized (this) {
        registrationInProgress = false;
      }
      processRegistrationFailed();
      throw e;
    }
  }

  /** @deprecated use the durable registration-commit overload for terminal processes */
  @Deprecated
  public boolean registerProcess(int port, String host, String proof) {
    if (requiresAuthenticatedRegistration()) {
      return false;
    }
    try {
      return registerProcess(port, host, proof, process -> { });
    } catch (IOException e) {
      throw new IllegalStateException("Unexpected registration persistence failure", e);
    }
  }

  protected void processRegistrationCommitted() {
  }

  protected void processRegistrationFailed() {
  }

  public synchronized boolean isAuthenticatedRegistrationComplete() {
    return registrationRequired && registrationCompleted;
  }

  public synchronized boolean requiresAuthenticatedRegistration() {
    return registrationRequired;
  }

  public String getRecoveryProcessHandle() {
    return null;
  }

  public String getRecoveryProcessHandleSource() {
    return null;
  }

  /** Durable ACTIVE/CONSUMED/REVOKED transaction for the pre-registration launch boundary. */
  public String getRecoveryLaunchTransactionSource() {
    return null;
  }

  /** Owner-only lock shared by the launcher helper and crash recovery. */
  public String getRecoveryLaunchTransactionLockSource() {
    return null;
  }

  /** Non-secret nonce binding launch and shutdown receipts to this exact process generation. */
  public String getRecoveryLaunchNonce() {
    return null;
  }

  /** Durable child-written receipt produced only after its terminal listeners are closed. */
  public String getRecoveryShutdownReceiptSource() {
    return null;
  }

  /** Process identity expected in durable receipts; recovered attachments override this value. */
  protected String getRecoveryRecordProcessIdentity() {
    return getProcessIdentity();
  }

  public boolean hasValidTerminalShutdownReceipt() {
    String source = getRecoveryShutdownReceiptSource();
    if (source == null) {
      return false;
    }
    try {
      return TerminalProcessBootstrap.isValidShutdownReceipt(
          Path.of(source), getRecoveryRecordProcessIdentity(), getRecoveryLaunchNonce(),
          getRecoveryProcessHandle(), getVerifiedTerminalProtocolIdentity());
    } catch (IOException | RuntimeException e) {
      LOGGER.warn("Unable to verify durable terminal shutdown receipt");
      return false;
    }
  }

  public TerminalTerminationResult terminateTerminalProcess(
      boolean shutdownAlreadyJournaled,
      TerminalShutdownJournal shutdownJournal,
      long timeoutMillis) {
    return terminateTerminalProcess(
        shutdownAlreadyJournaled, shutdownAlreadyJournaled, shutdownJournal, timeoutMillis);
  }

  public TerminalTerminationResult terminateTerminalProcess(
      boolean shutdownAlreadyJournaled,
      boolean listenerCloseAlreadyJournaled,
      TerminalShutdownJournal shutdownJournal,
      long timeoutMillis) {
    boolean shutdownAcknowledged = shutdownAlreadyJournaled;
    boolean listenerClosed = listenerCloseAlreadyJournaled;
    boolean shutdownJournaled = shutdownAlreadyJournaled;
    if (!shutdownAlreadyJournaled) {
      try {
        shutdownExactTerminalEndpoint();
        shutdownAcknowledged = hasValidTerminalShutdownReceipt();
        listenerClosed = shutdownAcknowledged;
        if (!shutdownAcknowledged) {
          throw new IllegalStateException(
              "Interpreter shutdown returned without a durable listener-close receipt");
        }
        try {
          shutdownJournal.recordAcknowledgedShutdown();
          shutdownJournaled = true;
        } catch (IOException e) {
          LOGGER.error("Unable to journal terminal shutdown acknowledgment", e);
        }
      } catch (RuntimeException e) {
        LOGGER.warn("Terminal shutdown was not acknowledged", e);
      } finally {
        close();
      }
    } else {
      close();
    }

    boolean providerTerminated = false;
    try {
      providerTerminated = RecoveredProcessSupervisor.terminate(
          getRecoveryProcessHandle(), timeoutMillis);
    } catch (IOException e) {
      LOGGER.error("Unable to verify terminal provider termination", e);
    }
    listenerClosed |= providerTerminated;
    boolean endpointTerminated = awaitEndpointTermination(timeoutMillis);
    TerminalTerminationResult result = new TerminalTerminationResult(
        shutdownAcknowledged, listenerClosed, shutdownJournaled,
        providerTerminated, endpointTerminated);
    if (result.isConfirmed()) {
      onTerminalTerminationConfirmed();
    }
    return result;
  }

  protected void onTerminalTerminationConfirmed() {
  }

  protected void shutdownExactTerminalEndpoint() {
    String expected = terminalProtocolIdentity;
    if (expected == null) {
      throw new IllegalStateException("Terminal process identity was not verified");
    }
    // Identity proof and shutdown share one Thrift client/transport. A process that disappears
    // after the check cannot have its port reused underneath a second shutdown connection.
    callRemoteFunction(client -> {
      String actual = client.getStatus(
          AuthenticationInfo.TERMINAL_PROTOCOL_STATUS_SESSION,
          AuthenticationInfo.TERMINAL_PROTOCOL_STATUS_JOB);
      if (actual == null || !MessageDigest.isEqual(
          expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8))) {
        throw new IllegalStateException(
            "Interpreter endpoint did not prove the recorded terminal process identity");
      }
      client.shutdown();
      return null;
    });
  }

  private boolean awaitEndpointTermination(long timeoutMillis) {
    if (getHost() == null || getPort() <= 0) {
      return false;
    }
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    do {
      if (!RemoteInterpreterUtils.checkIfRemoteEndpointAccessible(getHost(), getPort())) {
        return true;
      }
      try {
        Thread.sleep(Math.min(100, Math.max(1, timeoutMillis)));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    } while (System.nanoTime() < deadline);
    return !RemoteInterpreterUtils.checkIfRemoteEndpointAccessible(getHost(), getPort());
  }

  @FunctionalInterface
  public interface RegistrationCommitter {
    void commit(RemoteInterpreterProcess process) throws IOException;
  }

  @FunctionalInterface
  public interface TerminalShutdownJournal {
    void recordAcknowledgedShutdown() throws IOException;
  }

  public static final class TerminalTerminationResult {
    private final boolean shutdownAcknowledged;
    private final boolean listenerClosed;
    private final boolean shutdownJournaled;
    private final boolean providerTerminated;
    private final boolean endpointTerminated;

    public TerminalTerminationResult(
        boolean shutdownAcknowledged, boolean listenerClosed, boolean shutdownJournaled,
        boolean providerTerminated, boolean endpointTerminated) {
      this.shutdownAcknowledged = shutdownAcknowledged;
      this.listenerClosed = listenerClosed;
      this.shutdownJournaled = shutdownJournaled;
      this.providerTerminated = providerTerminated;
      this.endpointTerminated = endpointTerminated;
    }

    public boolean isShutdownAcknowledged() {
      return shutdownAcknowledged;
    }

    public boolean isListenerClosed() {
      return listenerClosed;
    }

    public boolean isShutdownJournaled() {
      return shutdownJournaled;
    }

    public boolean isProviderTerminated() {
      return providerTerminated;
    }

    public boolean isEndpointTerminated() {
      return endpointTerminated;
    }

    /**
     * Crash path used when the child cannot produce a clean receipt. Exact provider death plus
     * endpoint death proves that neither its PTY nor listener can survive.
     */
    public boolean isCrashDeathConfirmed() {
      return providerTerminated && endpointTerminated;
    }

    public boolean isConfirmed() {
      return isCrashDeathConfirmed()
          || (shutdownAcknowledged && listenerClosed && shutdownJournaled
              && providerTerminated && endpointTerminated);
    }
  }

  @Override
  public void close() {
    if (remoteClient != null) {
      remoteClient.close();
      remoteClient = null;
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

  public void init(ZeppelinConfiguration zConf) {
    callRemoteFunction(client -> {
      client.init(zConf.getCompleteConfiguration());
      return null;
    });
  }

  @Override
  public boolean recover() {
    try {
      remoteClient.callRemoteFunction(client -> {
        client.reconnect(intpEventServerHost, intpEventServerPort);
        return null;
      });
      return true;
    } catch (Exception e) {
      LOGGER.error("Fail to recover remote interpreter process: {}" , e.getMessage());
      return false;
    }
  }


  /**
   * called by RemoteInterpreterEventServer to notify that RemoteInterpreter Process is started
   */
  public abstract void processStarted(int port, String host);

  public abstract String getErrorMessage();
}
