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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.TerminalProcessBootstrap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecoveryStorageTerminalJournalTest {

  @TempDir
  Path temporaryDirectory;

  @Test
  void configuredTerminalWithoutExistingStateDoesNotInitializePlatformJournal()
      throws Exception {
    ZeppelinConfiguration configuration = configuration();
    InterpreterSetting terminal = mock(InterpreterSetting.class);
    when(terminal.hasTerminalInterpreter()).thenReturn(true);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    when(manager.get()).thenReturn(Collections.singletonList(terminal));
    EmptyRecoveryStorage storage = new EmptyRecoveryStorage(configuration);
    storage.attachInterpreterSettingManager(manager);

    storage.init();

    assertFalse(Files.exists(temporaryDirectory.resolve("terminal-supervision")));
  }

  @Test
  void staleJournalIsProcessedEvenAfterTerminalSettingWasRemoved() throws Exception {
    String providerIdentity = RecoveredProcessSupervisor.currentProviderIdentity();
    org.junit.jupiter.api.Assumptions.assumeTrue(providerIdentity != null);
    ZeppelinConfiguration configuration = configuration();
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    when(manager.get()).thenReturn(Collections.emptyList());
    Path journalDirectory = temporaryDirectory.resolve("terminal-supervision");
    TerminalRecoveryJournal journal = new TerminalRecoveryJournal(
        configuration, manager, journalDirectory, providerIdentity,
        RecoveredProcessSupervisor.createLocalHandle(ProcessHandle.current()), false);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(process.getInterpreterSettingName()).thenReturn("removed-setting");
    when(process.getInterpreterGroupId()).thenReturn("group");
    when(process.getProcessIdentity()).thenReturn("process");
    when(process.getRecoveryLaunchNonce()).thenReturn("nonce");
    Path bootstrap = Files.createDirectory(temporaryDirectory.resolve("bootstrap"));
    Path transaction = bootstrap.resolve("launch.transaction");
    Path transactionLock = Files.createFile(bootstrap.resolve("launch.transaction.lock"));
    TerminalProcessBootstrap.prepareLaunchTransaction(
        transaction, transactionLock, "process", "nonce");
    when(process.getRecoveryProcessHandleSource()).thenReturn(
        bootstrap.resolve("launch.receipt").toString());
    when(process.getRecoveryLaunchTransactionSource()).thenReturn(transaction.toString());
    when(process.getRecoveryLaunchTransactionLockSource()).thenReturn(
        transactionLock.toString());
    when(process.getRecoveryShutdownReceiptSource()).thenReturn(
        bootstrap.resolve("shutdown.receipt").toString());
    journal.recordLaunchIntent(process);
    EmptyRecoveryStorage storage = new EmptyRecoveryStorage(configuration);
    storage.attachInterpreterSettingManager(manager);

    storage.init();

    try (java.util.stream.Stream<Path> files = Files.list(journalDirectory)) {
      Path record = files.filter(path -> path.getFileName().toString().endsWith(".terminal"))
          .findFirst().orElseThrow();
      assertTrue(Files.readString(record).contains("\tSTOPPED\t"));
    }
  }

  private ZeppelinConfiguration configuration() {
    ZeppelinConfiguration configuration = mock(ZeppelinConfiguration.class);
    when(configuration.getRecoveryDir()).thenReturn(temporaryDirectory.toString());
    return configuration;
  }

  private static final class EmptyRecoveryStorage extends RecoveryStorage {
    EmptyRecoveryStorage(ZeppelinConfiguration configuration) {
      super(configuration);
    }

    @Override
    public void onInterpreterClientStart(InterpreterClient client) {
    }

    @Override
    public void onInterpreterClientStop(InterpreterClient client) {
    }

    @Override
    public Map<String, InterpreterClient> restore() {
      return Collections.emptyMap();
    }
  }
}
