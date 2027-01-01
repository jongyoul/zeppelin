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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.recovery.NullRecoveryStorage;
import org.apache.zeppelin.interpreter.recovery.RecoveredProcessSupervisor;
import org.apache.zeppelin.interpreter.remote.ExecRemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterManagedProcess;
import org.apache.zeppelin.interpreter.remote.TerminalProcessBootstrap;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemoteInterpreterEventServerRegistrationTest {

  @TempDir
  Path temporaryDirectory;

  @Test
  void eventCallbackAcknowledgesOnlyAfterPendingRecordIsDurable() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        RecoveredProcessSupervisor.currentProviderIdentity() != null);
    ZeppelinConfiguration zConf = mock(ZeppelinConfiguration.class);
    when(zConf.getRecoveryDir()).thenReturn(temporaryDirectory.toString());
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    InterpreterSetting setting = mock(InterpreterSetting.class);
    when(setting.hasTerminalInterpreter()).thenReturn(true);
    when(manager.get()).thenReturn(java.util.List.of(setting));
    NullRecoveryStorage storage = new NullRecoveryStorage(zConf, manager);
    storage.attachInterpreterSettingManager(manager);
    storage.init();
    when(setting.getRecoveryStorage()).thenReturn(storage);

    ManagedInterpreterGroup group = new ManagedInterpreterGroup("group", setting, zConf);
    RegistrationProcess process = new RegistrationProcess();
    String key = "launcher-only-registration-key";
    process.prepare(key);
    process.setProviderHandle(
        RecoveredProcessSupervisor.createLocalHandle(ProcessHandle.current()));
    process.prepareRecoveryReceipts(temporaryDirectory);
    storage.onTerminalLaunchIntent(process);
    Field processField = ManagedInterpreterGroup.class.getDeclaredField("remoteInterpreterProcess");
    processField.setAccessible(true);
    processField.set(group, process);
    when(manager.getInterpreterGroupById("group")).thenReturn(group);
    RemoteInterpreterEventServer server = new RemoteInterpreterEventServer(zConf, manager);
    try {
      String proof = SessionProof.createInterpreterRegistrationProof(
          key, "group", "endpoint-a", 9001);
      server.registerInterpreterProcess(new RegisterInfo(
          "endpoint-a", 9001,
          SessionProof.authenticatedInterpreterGroupId("group", proof)));

      Path record;
      try (java.util.stream.Stream<Path> paths = Files.list(
          temporaryDirectory.resolve("terminal-supervision"))) {
        record = paths.filter(path -> path.getFileName().toString().endsWith(".terminal"))
            .findFirst().orElseThrow();
      }
      assertTrue(Files.readString(record, StandardCharsets.UTF_8).contains("\tPENDING\t"));
      assertTrue(process.isAuthenticatedRegistrationComplete());
    } finally {
      server.stop();
    }
  }

  @Test
  @org.junit.jupiter.api.Timeout(90)
  void standardLauncherScriptCallbackJournalAndShutdownUseOneExactProcessGeneration()
      throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        RecoveredProcessSupervisor.currentProviderIdentity() != null);
    Path zeppelinHome = Path.of("..").toAbsolutePath().normalize();
    Path recoveryDirectory = Files.createDirectory(temporaryDirectory.resolve("recovery"));
    Path interpreterDirectory = Files.createDirectory(temporaryDirectory.resolve("interpreter"));
    Path localRepository = Files.createDirectory(temporaryDirectory.resolve("local-repo"));
    Path confDirectory = Files.createDirectory(temporaryDirectory.resolve("conf"));
    Path logDirectory = Files.createDirectory(temporaryDirectory.resolve("logs"));
    Path pidDirectory = Files.createDirectory(temporaryDirectory.resolve("run"));
    ZeppelinConfiguration zConf = mock(ZeppelinConfiguration.class);
    when(zConf.getRecoveryDir()).thenReturn(recoveryDirectory.toString());
    when(zConf.getZeppelinServerRPCPortRange()).thenReturn(":");
    when(zConf.getZeppelinServerRpcPort()).thenReturn(java.util.OptionalInt.empty());
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    when(manager.getRemoteInterpreterProcessListener()).thenReturn(null);
    InterpreterSetting setting = mock(InterpreterSetting.class);
    when(setting.hasTerminalInterpreter()).thenReturn(true);
    when(manager.get()).thenReturn(java.util.List.of(setting));
    NullRecoveryStorage storage = new NullRecoveryStorage(zConf, manager);
    storage.attachInterpreterSettingManager(manager);
    storage.init();
    when(setting.getRecoveryStorage()).thenReturn(storage);
    RemoteInterpreterEventServer eventServer = new RemoteInterpreterEventServer(zConf, manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    eventServer.start();
    ExecRemoteInterpreterProcess process = null;
    try {
      Map<String, String> environment = new HashMap<>(System.getenv());
      environment.put("JAVA_HOME", System.getProperty("java.home"));
      environment.put("ZEPPELIN_HOME", zeppelinHome.toString());
      environment.put("ZEPPELIN_CONF_DIR", confDirectory.toString());
      environment.put("ZEPPELIN_LOG_DIR", logDirectory.toString());
      environment.put("ZEPPELIN_PID_DIR", pidDirectory.toString());
      environment.put("ZEPPELIN_INTP_CLASSPATH", System.getProperty("java.class.path"));
      environment.put("ZEPPELIN_INTP_CLASSPATH_OVERRIDES", "");
      environment.put("INTERPRETER_GROUP_ID", "group");
      process = new ExecRemoteInterpreterProcess(
          eventServer.getPort(), eventServer.getHost(), ":", interpreterDirectory.toString(),
          localRepository.toString(), environment, 30_000, 2, "terminal", "group", false,
          zeppelinHome.resolve("bin/interpreter.sh").toString());
      assertTrue(process.prepareAuthenticatedRegistration());
      storage.onTerminalLaunchIntent(process);
      ManagedInterpreterGroup group = new ManagedInterpreterGroup("group", setting, zConf);
      Field processField = ManagedInterpreterGroup.class.getDeclaredField(
          "remoteInterpreterProcess");
      processField.setAccessible(true);
      processField.set(group, process);
      when(manager.getInterpreterGroupById("group")).thenReturn(group);

      process.start("anonymous");
      String protocolIdentity = process.queryTerminalProtocolIdentity();
      process.markTerminalProtocolVerified(protocolIdentity);
      assertTrue(group.persistTerminalProtocolCapability(process));
      assertTrue(group.stopInterpreterProcess(process));

      try (java.util.stream.Stream<Path> records = Files.list(
          recoveryDirectory.resolve("terminal-supervision"))) {
        Path record = records.filter(
            path -> path.getFileName().toString().endsWith(".terminal"))
            .findFirst().orElseThrow();
        assertTrue(Files.readString(record).contains("\tSTOPPED\t"));
      }
    } finally {
      if (process != null && process.getRecoveryProcessHandle() != null) {
        RecoveredProcessSupervisor.terminate(process.getRecoveryProcessHandle(), 5_000);
      }
      eventServer.stop();
    }
  }

  @Test
  void registrationIsNotAcknowledgedBeforeDurableCommit() throws Exception {
    RegistrationProcess process = new RegistrationProcess();
    String key = "launcher-only-registration-key";
    process.prepare(key);
    String proof = SessionProof.createInterpreterRegistrationProof(
        key, "group", "endpoint-a", 9001);

    assertFalse(process.registerProcess(9001, "endpoint-a", proof));
    assertFalse(process.isAuthenticatedRegistrationComplete());

    assertThrows(java.io.IOException.class, () -> process.registerProcess(
        9001, "endpoint-a", proof,
        registered -> {
          throw new java.io.IOException("durable write failed");
        }));
    assertFalse(process.isAuthenticatedRegistrationComplete());

    assertTrue(process.registerProcess(
        9001, "endpoint-a", proof, registered -> { }));
    assertTrue(process.isAuthenticatedRegistrationComplete());
  }

  @Test
  void forgedDelayedAndReplacementRegistrationCannotChangeEndpoint() throws Exception {
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    RegistrationProcess process = new RegistrationProcess();
    String key = "launcher-only-registration-key";
    process.prepare(key);
    when(manager.getInterpreterGroupById("group")).thenReturn(group);
    when(group.getInterpreterProcess()).thenReturn(process);
    doAnswer(invocation -> process.registerProcess(
        invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2),
        registered -> { }))
        .when(group).registerInterpreterProcess(anyInt(), anyString(), anyString());
    RemoteInterpreterEventServer server = new RemoteInterpreterEventServer(
        mock(ZeppelinConfiguration.class), manager);
    try {
      assertThrows(InterpreterRPCException.class,
          () -> server.registerInterpreterProcess(new RegisterInfo("forged", 9000, "group")));
      assertNull(process.getHost());

      String proof = SessionProof.createInterpreterRegistrationProof(
          key, "group", "endpoint-a", 9001);
      server.registerInterpreterProcess(new RegisterInfo(
          "endpoint-a", 9001,
          SessionProof.authenticatedInterpreterGroupId("group", proof)));
      assertEquals("endpoint-a", process.getHost());
      assertEquals(9001, process.getPort());

      String replacement = SessionProof.createInterpreterRegistrationProof(
          key, "group", "endpoint-b", 9002);
      assertThrows(InterpreterRPCException.class,
          () -> server.registerInterpreterProcess(new RegisterInfo(
              "endpoint-b", 9002,
              SessionProof.authenticatedInterpreterGroupId("group", replacement))));
      assertEquals("endpoint-a", process.getHost());
    } finally {
      server.stop();
    }
  }

  private static final class RegistrationProcess extends RemoteInterpreterManagedProcess {
    private String providerHandle;
    private String launchNonce;
    private Path launchReceipt;
    private Path launchTransaction;
    private Path launchTransactionLock;
    private Path shutdownReceipt;
    private RegistrationProcess() {
      super(0, "event-host", ":", "interpreter", "repo", Collections.emptyMap(),
          1000, 1, "setting", "group", false);
    }

    private void prepare(String key) {
      setRegistrationKey(key);
    }

    private void setProviderHandle(String providerHandle) {
      this.providerHandle = providerHandle;
    }

    private void prepareRecoveryReceipts(Path directory) throws java.io.IOException {
      launchNonce = "launch-nonce";
      launchReceipt = directory.resolve("launch.receipt");
      launchTransaction = directory.resolve("launch.transaction");
      launchTransactionLock = Files.createFile(directory.resolve("launch.transaction.lock"));
      shutdownReceipt = directory.resolve("shutdown.receipt");
      TerminalProcessBootstrap.prepareLaunchTransaction(
          launchTransaction, launchTransactionLock, getProcessIdentity(), launchNonce);
      Files.writeString(launchReceipt, String.join("\t",
          encoded("terminal-launch-receipt-v1"), encoded(getProcessIdentity()),
          encoded(launchNonce), encoded(providerHandle)) + "\n");
      Files.writeString(launchTransaction, String.join("\t",
          encoded("terminal-launch-transaction-v1"), encoded("CONSUMED"),
          encoded(getProcessIdentity()), encoded(launchNonce)) + "\n");
    }

    private String encoded(String value) {
      return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
          value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String getRecoveryProcessHandle() {
      return providerHandle;
    }

    @Override
    public String getRecoveryLaunchNonce() {
      return launchNonce;
    }

    @Override
    public String getRecoveryProcessHandleSource() {
      return launchReceipt == null ? null : launchReceipt.toString();
    }

    @Override
    public String getRecoveryLaunchTransactionSource() {
      return launchTransaction == null ? null : launchTransaction.toString();
    }

    @Override
    public String getRecoveryLaunchTransactionLockSource() {
      return launchTransactionLock == null ? null : launchTransactionLock.toString();
    }

    @Override
    public String getRecoveryShutdownReceiptSource() {
      return shutdownReceipt == null ? null : shutdownReceipt.toString();
    }

    @Override
    public void start(String userName) {
    }

    @Override
    public boolean isAlive() {
      return true;
    }

    @Override
    public boolean isRunning() {
      return true;
    }
  }
}
