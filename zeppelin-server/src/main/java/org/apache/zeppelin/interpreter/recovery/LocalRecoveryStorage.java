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

import org.apache.commons.io.FileUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;

/**
 * RecoveryStorage implementation based on an immutable local-file ledger.
 */
public class LocalRecoveryStorage extends RecoveryStorage {

  private static final Logger LOGGER = LoggerFactory.getLogger(LocalRecoveryStorage.class);

  private InterpreterSettingManager interpreterSettingManager;
  private File recoveryDir;
  private VersionedRecoveryLedger ledger;
  private static final int MAX_LEDGER_OBJECT_BYTES = 8 * 1024 * 1024;

  public LocalRecoveryStorage(ZeppelinConfiguration zConf) {
    super(zConf);
  }

  public LocalRecoveryStorage(ZeppelinConfiguration zConf,
                              InterpreterSettingManager interpreterSettingManager)
          throws IOException {
    super(zConf);
    this.recoveryDir = new File(zConf.getRecoveryDir());
    LOGGER.info("Using folder {} to store recovery data", recoveryDir);
    if (!this.recoveryDir.exists()) {
      FileUtils.forceMkdir(this.recoveryDir);
    }
    if (!this.recoveryDir.isDirectory()) {
      throw new IOException("Recovery dir " + this.recoveryDir.getAbsolutePath() + " is not a directory");
    }
    org.apache.zeppelin.util.FileUtils.ensureOwnerOnlyDirectory(
        this.recoveryDir.toPath());
    this.interpreterSettingManager = interpreterSettingManager;
    this.ledger = new VersionedRecoveryLedger(new LocalLedgerStore());
  }

  @Override
  public void onInterpreterClientStart(InterpreterClient client) throws IOException {
    save(client.getInterpreterSettingName());
  }

  @Override
  public void onInterpreterClientStop(InterpreterClient client) throws IOException {
    save(client.getInterpreterSettingName());
  }

  @Override
  public Map<String, InterpreterClient> restore() throws IOException {
    Map<String, InterpreterClient> clients = new HashMap<>();
    for (VersionedRecoveryLedger.Snapshot snapshot : ledger.latest()) {
      try {
        clients.putAll(RecoveryUtils.restoreFromRecoveryData(
            snapshot.getContent(), snapshot.getSettingName(), interpreterSettingManager, zConf));
      } catch (RuntimeException e) {
        throw new IOException(
            "Interpreter recovery reconciliation did not reach terminal state", e);
      }
      ledger.deleteAll(snapshot.getSettingName());
    }

    return clients;
  }

  private synchronized void save(String interpreterSettingName) throws IOException {
    InterpreterSetting interpreterSetting =
            interpreterSettingManager.getInterpreterSettingByName(interpreterSettingName);
    String recoveryData = RecoveryUtils.getRecoveryData(interpreterSetting);
    LOGGER.debug("Updating recovery data of {} with {} bytes",
        interpreterSettingName, recoveryData.length());
    ledger.commit(interpreterSettingName, recoveryData);
  }

  private final class LocalLedgerStore implements VersionedRecoveryLedger.Store {
    @Override
    public java.util.List<String> list() throws IOException {
      File[] files = recoveryDir.listFiles(file -> file.getName().contains(".recovery"));
      if (files == null) {
        throw new IOException("Unable to enumerate interpreter recovery metadata");
      }
      java.util.List<String> names = new ArrayList<>();
      for (File file : files) {
        verify(file);
        names.add(file.getName());
      }
      return names;
    }

    @Override
    public void writeExclusive(String name, String content) throws IOException {
      File file = new File(recoveryDir, name);
      if (file.exists()) {
        throw new IOException("Recovery ledger object already exists");
      }
      org.apache.zeppelin.util.FileUtils.atomicWriteToFile(content, file,
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      try (FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.WRITE)) {
        channel.force(true);
      }
      syncDirectory();
      verify(file);
    }

    @Override
    public String read(String name) throws IOException {
      File file = new File(recoveryDir, name);
      verify(file);
      return java.nio.file.Files.readString(file.toPath(), StandardCharsets.UTF_8);
    }

    @Override
    public void delete(String name) throws IOException {
      File file = new File(recoveryDir, name);
      if (!file.delete() && file.exists()) {
        throw new IOException("Unable to remove superseded recovery metadata");
      }
      syncDirectory();
    }

    private void verify(File file) throws IOException {
      org.apache.zeppelin.util.FileUtils.verifyOwnerOnlyFile(
          file.toPath(),
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      if (file.length() < 0 || file.length() > MAX_LEDGER_OBJECT_BYTES) {
        throw new IOException("Recovery ledger object exceeds its size limit");
      }
    }

    private void syncDirectory() throws IOException {
      try (FileChannel directory = FileChannel.open(
          recoveryDir.toPath(), StandardOpenOption.READ)) {
        directory.force(true);
      }
    }
  }
}
