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

package org.apache.zeppelin.interpreter.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.RemoteInterpreterEventServer;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.TerminalProcessBootstrap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TerminalRecoveryJournalTest {
  private static final String PROVIDER =
      RecoveredProcessSupervisor.providerIdentityForTesting("node-a", "boot-a", "scope-a");
  private static final String CONTROLLER =
      RecoveredProcessSupervisor.localHandleForTesting(PROVIDER, 7, 11);

  @TempDir
  Path temporaryDirectory;

  @Test
  void atomicIntentRecordPrecedesSpawnAndBlocksReplacement() throws Exception {
    TerminalRecoveryJournal journal = journal(PROVIDER, CONTROLLER);
    RemoteInterpreterProcess first = process("setting", "group", "process-a");
    RemoteInterpreterProcess replacement = process("setting", "group", "process-b");

    journal.recordLaunchIntent(first);

    assertEquals(1, records().size());
    assertTrue(read(records().get(0)).contains("\tLAUNCHING\t"));
    assertTrue(filesEndingIn(".terminal.lock").isEmpty());
    IOException failure = assertThrows(
        IOException.class, () -> journal.recordLaunchIntent(replacement));
    assertTrue(failure.getMessage().contains("unresolved terminal process"));
  }

  @Test
  void recordBeforeSpawnIsRevokedAndTombstonedWithoutPermanentQuarantine() throws Exception {
    TerminalRecoveryJournal journal = journal(PROVIDER, CONTROLLER);
    RemoteInterpreterProcess process = process("setting", "group", "process-a");
    journal.recordLaunchIntent(process);

    journal.recoverAll();

    assertTrue(read(records().get(0)).contains("\tSTOPPED\t"));
    assertFalse(Files.exists(Path.of(process.getRecoveryLaunchTransactionSource())));
    assertFalse(Files.exists(Path.of(process.getRecoveryProcessHandleSource())));
  }

  @Test
  void callbackCommitRequiresConsumedTransactionAndExactProviderHandle() throws Exception {
    TerminalRecoveryJournal journal = journal(PROVIDER, CONTROLLER);
    RemoteInterpreterProcess process = process("setting", "group", "process-a");
    String providerHandle =
        RecoveredProcessSupervisor.localHandleForTesting(PROVIDER, 101, 202);
    when(process.getHost()).thenReturn("127.0.0.1");
    when(process.getPort()).thenReturn(12345);
    when(process.getRecoveryProcessHandle()).thenReturn(providerHandle);
    consumeLaunch(process, providerHandle);

    journal.recordLaunchIntent(process);
    journal.recordRegistration(process);

    String committed = read(records().get(0));
    assertTrue(committed.contains("\tPENDING\t"));
    assertTrue(committed.contains(encoded(providerHandle)));
  }

  @Test
  void forgedCallbackCannotTurnActiveIntentIntoAcceptedEndpoint() throws Exception {
    TerminalRecoveryJournal journal = journal(PROVIDER, CONTROLLER);
    RemoteInterpreterProcess process = process("setting", "group", "process-a");
    when(process.getHost()).thenReturn("127.0.0.1");
    when(process.getPort()).thenReturn(12345);
    when(process.getRecoveryProcessHandle()).thenReturn(
        RecoveredProcessSupervisor.localHandleForTesting(PROVIDER, 101, 202));
    journal.recordLaunchIntent(process);

    assertThrows(IOException.class, () -> journal.recordRegistration(process));
    assertTrue(read(records().get(0)).contains("\tLAUNCHING\t"));
  }

  @Test
  void concurrentGroupsUseIndependentAtomicRecords() throws Exception {
    TerminalRecoveryJournal journal = journal(PROVIDER, CONTROLLER);
    RemoteInterpreterProcess first = process("setting", "group-a", "process-a");
    RemoteInterpreterProcess second = process("setting", "group-b", "process-b");
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> a = executor.submit(() -> {
        start.await();
        journal.recordLaunchIntent(first);
        return null;
      });
      Future<?> b = executor.submit(() -> {
        start.await();
        journal.recordLaunchIntent(second);
        return null;
      });
      start.countDown();
      a.get();
      b.get();
    } finally {
      executor.shutdownNow();
    }

    assertEquals(2, records().size());
  }

  @Test
  void sameNodeRebootReclaimsControllerAndTombstonesOldBootRecord() throws Exception {
    String oldProvider = RecoveredProcessSupervisor.providerIdentityForTesting(
        "node-a", "boot-before", "scope-before");
    String newProvider = RecoveredProcessSupervisor.providerIdentityForTesting(
        "node-a", "boot-after", "scope-after");
    TerminalRecoveryJournal oldJournal = journal(
        oldProvider, RecoveredProcessSupervisor.localHandleForTesting(oldProvider, 7, 11));
    oldJournal.recordLaunchIntent(process("setting", "group", "process-a"));

    TerminalRecoveryJournal newJournal = journal(
        newProvider, RecoveredProcessSupervisor.localHandleForTesting(newProvider, 8, 12));
    newJournal.recoverAll();

    assertTrue(read(records().get(0)).contains("\tSTOPPED\t"));
  }

  @Test
  void differentNodeOrSameBootDifferentScopeCannotTakeControllerOwnership() throws Exception {
    journal(PROVIDER, CONTROLLER);
    String otherNode = RecoveredProcessSupervisor.providerIdentityForTesting(
        "node-b", "boot-a", "scope-a");
    String otherScope = RecoveredProcessSupervisor.providerIdentityForTesting(
        "node-a", "boot-a", "scope-b");

    assertThrows(IOException.class, () -> journal(
        otherNode, RecoveredProcessSupervisor.localHandleForTesting(otherNode, 8, 12)));
    assertThrows(IOException.class, () -> journal(
        otherScope, RecoveredProcessSupervisor.localHandleForTesting(otherScope, 8, 12)));
  }

  @Test
  void crashAfterHelperReceiptTerminatesExactProvider() throws Exception {
    String providerIdentity = RecoveredProcessSupervisor.currentProviderIdentity();
    org.junit.jupiter.api.Assumptions.assumeTrue(providerIdentity != null);
    TerminalRecoveryJournal journal = journal(
        providerIdentity, RecoveredProcessSupervisor.createLocalHandle(ProcessHandle.current()));
    Process launched = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    RemoteInterpreterProcess process = process("setting", "group", "process-a");
    String providerHandle = RecoveredProcessSupervisor.createLocalHandle(launched.toHandle());
    consumeLaunch(process, providerHandle);
    try {
      journal.recordLaunchIntent(process);

      journal.recoverAll();

      assertFalse(launched.isAlive());
      assertTrue(read(records().get(0)).contains("\tSTOPPED\t"));
    } finally {
      launched.destroyForcibly();
    }
  }

  @Test
  void staleReceiptNeverKillsReusedPidOccupant() throws Exception {
    String providerIdentity = RecoveredProcessSupervisor.currentProviderIdentity();
    org.junit.jupiter.api.Assumptions.assumeTrue(providerIdentity != null);
    TerminalRecoveryJournal journal = journal(
        providerIdentity, RecoveredProcessSupervisor.createLocalHandle(ProcessHandle.current()));
    Process replacement = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    RemoteInterpreterProcess process = process("setting", "group", "process-a");
    String staleHandle = RecoveredProcessSupervisor.localHandleForTesting(
        providerIdentity, replacement.pid(), 0);
    consumeLaunch(process, staleHandle);
    try {
      journal.recordLaunchIntent(process);

      journal.recoverAll();

      assertTrue(replacement.isAlive());
      assertTrue(read(records().get(0)).contains("\tSTOPPED\t"));
    } finally {
      replacement.destroyForcibly();
    }
  }

  @Test
  void receiptlessCrashDeathClearsRegisteredRecordAfterProviderAndEndpointDeath()
      throws Exception {
    String providerIdentity = RecoveredProcessSupervisor.currentProviderIdentity();
    org.junit.jupiter.api.Assumptions.assumeTrue(providerIdentity != null);
    ZeppelinConfiguration configuration = mock(ZeppelinConfiguration.class);
    when(configuration.getTime(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT))
        .thenReturn(50L);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    when(eventServer.getHost()).thenReturn("127.0.0.1");
    when(eventServer.getPort()).thenReturn(1);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    TerminalRecoveryJournal journal = new TerminalRecoveryJournal(
        configuration, manager, temporaryDirectory, providerIdentity,
        RecoveredProcessSupervisor.createLocalHandle(ProcessHandle.current()), false);
    Process launched = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    RemoteInterpreterProcess process = process("setting", "group", "process-a");
    String providerHandle = RecoveredProcessSupervisor.createLocalHandle(launched.toHandle());
    String protocolIdentity = "terminal-auth-v2:process-a";
    consumeLaunch(process, providerHandle);
    when(process.getRecoveryProcessHandle()).thenReturn(providerHandle);
    when(process.getHost()).thenReturn("127.0.0.1");
    when(process.getPort()).thenReturn(1);
    when(process.getVerifiedTerminalProtocolIdentity()).thenReturn(protocolIdentity);
    journal.recordLaunchIntent(process);
    journal.recordRegistration(process);
    journal.recordCapability(process);
    launched.destroyForcibly();
    launched.waitFor();

    journal.recoverAll();

    assertTrue(read(records().get(0)).contains("\tSTOPPED\t"));
  }

  @Test
  void stoppedTombstoneAllowsNextGenerationWithoutSeparateLockArtifact() throws Exception {
    TerminalRecoveryJournal journal = journal(PROVIDER, CONTROLLER);
    RemoteInterpreterProcess first = process("setting", "group", "process-a");
    journal.recordLaunchIntent(first);
    journal.recordStopped(first);
    RemoteInterpreterProcess second = process("setting", "group", "process-b");

    journal.recordLaunchIntent(second);

    assertTrue(read(records().get(0)).contains("\tLAUNCHING\t"));
    assertTrue(read(records().get(0)).contains(encoded("process-b")));
  }

  private TerminalRecoveryJournal journal(String provider, String controller) throws IOException {
    return new TerminalRecoveryJournal(
        mock(ZeppelinConfiguration.class), mock(InterpreterSettingManager.class),
        temporaryDirectory, provider, controller, false);
  }

  private RemoteInterpreterProcess process(
      String setting, String group, String processIdentity) throws IOException {
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    Path bootstrap = Files.createTempDirectory(temporaryDirectory, "bootstrap-");
    Path transaction = bootstrap.resolve("launch.transaction");
    Path transactionLock = Files.createFile(bootstrap.resolve("launch.transaction.lock"));
    Path launchReceipt = bootstrap.resolve("launch.receipt");
    String nonce = "nonce-" + processIdentity;
    TerminalProcessBootstrap.prepareLaunchTransaction(
        transaction, transactionLock, processIdentity, nonce);
    when(process.getInterpreterSettingName()).thenReturn(setting);
    when(process.getInterpreterGroupId()).thenReturn(group);
    when(process.getProcessIdentity()).thenReturn(processIdentity);
    when(process.getRecoveryLaunchNonce()).thenReturn(nonce);
    when(process.getRecoveryProcessHandleSource()).thenReturn(launchReceipt.toString());
    when(process.getRecoveryLaunchTransactionSource()).thenReturn(transaction.toString());
    when(process.getRecoveryLaunchTransactionLockSource()).thenReturn(transactionLock.toString());
    when(process.getRecoveryShutdownReceiptSource()).thenReturn(
        bootstrap.resolve("shutdown.receipt").toString());
    return process;
  }

  private void consumeLaunch(RemoteInterpreterProcess process, String providerHandle)
      throws IOException {
    Files.writeString(
        Path.of(process.getRecoveryProcessHandleSource()),
        fields("terminal-launch-receipt-v1", process.getProcessIdentity(),
            process.getRecoveryLaunchNonce(), providerHandle));
    Files.writeString(
        Path.of(process.getRecoveryLaunchTransactionSource()),
        fields("terminal-launch-transaction-v1", "CONSUMED", process.getProcessIdentity(),
            process.getRecoveryLaunchNonce()));
  }

  private List<Path> records() throws IOException {
    return filesEndingIn(".terminal");
  }

  private List<Path> filesEndingIn(String suffix) throws IOException {
    try (java.util.stream.Stream<Path> paths = Files.list(temporaryDirectory)) {
      return paths.filter(path -> path.getFileName().toString().endsWith(suffix))
          .sorted().collect(Collectors.toList());
    }
  }

  private String read(Path path) throws IOException {
    return Files.readString(path, StandardCharsets.UTF_8);
  }

  private String encoded(String value) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(
        value.getBytes(StandardCharsets.UTF_8));
  }

  private String fields(String... values) {
    String[] encoded = new String[values.length];
    for (int i = 0; i < values.length; i++) {
      encoded[i] = encoded(values[i]);
    }
    return String.join("\t", encoded) + "\n";
  }
}
