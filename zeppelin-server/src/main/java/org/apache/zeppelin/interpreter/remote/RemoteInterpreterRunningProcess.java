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

import org.apache.zeppelin.interpreter.RemoteInterpreterEventServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;

/**
 * This class connects to existing process
 */
public class RemoteInterpreterRunningProcess extends RemoteInterpreterProcess {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterRunningProcess.class);

  private final String host;
  private final int port;
  private final String interpreterSettingName;
  private final String interpreterGroupId;
  private final boolean isRecovery;
  private final RemoteInterpreterEventServer interpreterEventServer;
  private RemoteInterpreterEventServer.CallbackCredentialRegistration
      callbackCredentialRegistration;

  public RemoteInterpreterRunningProcess(
      String interpreterSettingName,
      String interpreterGroupId,
      int connectTimeout,
      int connectionPoolSize,
      String intpEventServerHost,
      int intpEventServerPort,
      String host,
      int port,
      boolean isRecovery) {
    this(interpreterSettingName, interpreterGroupId, connectTimeout, connectionPoolSize,
        intpEventServerHost, intpEventServerPort, host, port, isRecovery, null, null);
  }

  public RemoteInterpreterRunningProcess(
      String interpreterSettingName,
      String interpreterGroupId,
      int connectTimeout,
      int connectionPoolSize,
      String intpEventServerHost,
      int intpEventServerPort,
      String host,
      int port,
      boolean isRecovery,
      RemoteInterpreterEventServer interpreterEventServer,
      RemoteInterpreterEventServer.CallbackCredentialRegistration
          callbackCredentialRegistration) {
    super(connectTimeout, connectionPoolSize, intpEventServerHost, intpEventServerPort);
    this.interpreterSettingName = interpreterSettingName;
    this.interpreterGroupId = interpreterGroupId;
    this.host = host;
    this.port = port;
    this.isRecovery = isRecovery;
    this.interpreterEventServer = interpreterEventServer;
    this.callbackCredentialRegistration = callbackCredentialRegistration;
  }

  @Override
  public String getHost() {
    return host;
  }

  @Override
  public int getPort() {
    return port;
  }

  @Override
  public String getInterpreterSettingName() {
    return interpreterSettingName;
  }

  @Override
  public String getInterpreterGroupId() {
    return interpreterGroupId;
  }

  @Override
  public void start(String userName) {
    try {
      // Persist the operator-attested exact process incarnation before init can authenticate it.
      admitProviderIdentity();
    } catch (IOException e) {
      throw new UncheckedIOException("Existing interpreter admission failed", e);
    }
  }

  @Override
  public boolean recover() {
    LOGGER.info("Interpreter recovery is disabled; a surviving process must be retired");
    return false;
  }

  @Override
  public void stop() {
    try {
      // assume process is externally managed. nothing to do. But will kill it
      // when you want to force stop it. ENV ZEPPELIN_FORCE_STOP control that.
      if (System.getenv("ZEPPELIN_FORCE_STOP") != null || isRecovery) {
        if (isRunning()) {
          LOGGER.info("Kill interpreter process of interpreter group: {}", interpreterGroupId);
          try {
            callRemoteFunction(client -> {
              client.shutdown();
              return null;
            });
          } catch (Exception e) {
            LOGGER.warn("ignore the exception when shutting down interpreter process.", e);
          }

          // Shutdown connection
          super.close();
          LOGGER.info("Remote process of interpreter group: {} is terminated.",
              getInterpreterGroupId());
        }
      }
    } finally {
      notifyTermination();
    }
  }

  @Override
  public boolean isAlive() {
    //TODO(ZEPPELIN-5876): Implement it more accurately
    return isRunning();
  }
  @Override
  public boolean isRunning() {
    return RemoteInterpreterUtils.checkIfRemoteEndpointAccessible(getHost(), getPort());
  }

  @Override
  public boolean isProviderIdentityCurrent(String expectedIdentity) {
    if (expectedIdentity == null || !expectedIdentity.equals(getProviderIdentity())) {
      return false;
    }
    if (!expectedIdentity.startsWith("local:")) {
      return super.isProviderIdentityCurrent(expectedIdentity);
    }
    String[] parts = expectedIdentity.split(":", -1);
    try {
      if (parts.length != 4) {
        return false;
      }
      long pid = Long.parseLong(parts[1]);
      Instant startTime = Instant.ofEpochSecond(
          Long.parseLong(parts[2]), Integer.parseInt(parts[3]));
      Optional<ProcessHandle> handle = ProcessHandle.of(pid);
      Optional<Instant> actualStart = handle.flatMap(process -> process.info().startInstant());
      Optional<String[]> arguments = handle.flatMap(process -> process.info().arguments());
      return handle.map(ProcessHandle::isAlive).orElse(false)
          && actualStart.map(startTime::equals).orElse(false)
          && arguments.map(values -> Arrays.asList(values).contains(
              RemoteInterpreterServer.class.getName())
              && Arrays.asList(values).contains(interpreterGroupId)).orElse(false)
          && isRunning() && isAuthenticatedCommandEndpointCurrent();
    } catch (RuntimeException e) {
      return false;
    }
  }

  @Override
  public void processStarted(int port, String host) {
    // assume process is externally managed. nothing to do
  }

  @Override
  public String getErrorMessage() {
    return null;
  }
}
