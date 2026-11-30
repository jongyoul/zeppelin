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

import org.apache.hadoop.fs.FSDataInputStream;
import org.apache.hadoop.fs.FSDataOutputStream;
import org.apache.hadoop.fs.FileStatus;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.fs.permission.FsPermission;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.notebook.FileSystemStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hadoop compatible FileSystem based RecoveryStorage implementation.
 * Running interpreter process info is stored as immutable, versioned data and commit objects.
 *
 * Recovery records contain only a provider-observed local process locator. Surviving interpreter
 * JVMs are retired after restart rather than rebound to the new server incarnation. Files remain
 * owner-readable and owner-writable so older credential-bearing records are never accepted from
 * a less restrictive path during a rolling upgrade.
 */
public class FileSystemRecoveryStorage extends RecoveryStorage {

  private static final Logger LOGGER = LoggerFactory.getLogger(FileSystemRecoveryStorage.class);

  private FileSystemStorage fs;
  private Path recoveryDir;
  private InterpreterSettingManager interpreterSettingManager;
  private VersionedRecoveryLedger ledger;
  private static final int MAX_LEDGER_OBJECT_BYTES = 8 * 1024 * 1024;

  public FileSystemRecoveryStorage(ZeppelinConfiguration zConf,
                                   InterpreterSettingManager interpreterSettingManager)
      throws IOException {
    super(zConf);
    this.interpreterSettingManager = interpreterSettingManager;
    String recoveryDirProperty = zConf.getString(ZeppelinConfiguration.ConfVars.ZEPPELIN_RECOVERY_DIR);
    this.fs = new FileSystemStorage(zConf, recoveryDirProperty);
    LOGGER.info("Creating FileSystem: " + this.fs.getFs().getClass().getName() +
        " for Zeppelin Recovery.");
    this.recoveryDir = this.fs.makeQualified(new Path(recoveryDirProperty));
    LOGGER.info("Using folder {} to store recovery data", recoveryDir);
    this.fs.tryMkDir(recoveryDir);
    FsPermission directoryPermission = FsPermission.createImmutable((short) 0700);
    this.fs.getFs().setPermission(recoveryDir, directoryPermission);
    org.apache.hadoop.fs.FileStatus directoryStatus = this.fs.getFs().getFileStatus(recoveryDir);
    if (!directoryStatus.isDirectory() || directoryStatus.isSymlink()
        || !directoryPermission.equals(directoryStatus.getPermission())
        || !UserGroupInformation.getCurrentUser().getShortUserName().equals(
            directoryStatus.getOwner())) {
      throw new IOException("Recovery directory is not an owner-only filesystem object");
    }
    this.ledger = new VersionedRecoveryLedger(new HadoopLedgerStore());
  }

  @Override
  public void onInterpreterClientStart(InterpreterClient client) throws IOException {
    save(client.getInterpreterSettingName());
  }

  @Override
  public void onInterpreterClientStop(InterpreterClient client) throws IOException {
    save(client.getInterpreterSettingName());
  }

  private synchronized void save(String interpreterSettingName) throws IOException {
    InterpreterSetting interpreterSetting =
        interpreterSettingManager.getInterpreterSettingByName(interpreterSettingName);
    String recoveryData = RecoveryUtils.getRecoveryData(interpreterSetting);
    LOGGER.debug("Updating recovery data of {} with {} bytes",
        interpreterSettingName, recoveryData.length());
    ledger.commit(interpreterSettingName, recoveryData);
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

  private void verifyLedgerObject(Path path) throws IOException {
    FileStatus status = fs.getFs().getFileStatus(path);
    if (!status.isFile() || status.isSymlink()
        || status.getLen() < 0 || status.getLen() > MAX_LEDGER_OBJECT_BYTES
        || !UserGroupInformation.getCurrentUser().getShortUserName().equals(status.getOwner())
        || !FsPermission.createImmutable((short) 0600).equals(status.getPermission())) {
      throw new IOException("Refusing recovery metadata without owner-only bounded storage");
    }
  }

  private final class HadoopLedgerStore implements VersionedRecoveryLedger.Store {
    @Override
    public List<String> list() throws IOException {
      List<String> names = new ArrayList<>();
      for (Path path : fs.list(new Path(recoveryDir + "/*.recovery*"))) {
        verifyLedgerObject(path);
        names.add(path.getName());
      }
      return names;
    }

    @Override
    public void writeExclusive(String name, String content) throws IOException {
      byte[] data = content.getBytes(StandardCharsets.UTF_8);
      if (data.length > MAX_LEDGER_OBJECT_BYTES) {
        throw new IOException("Recovery ledger object exceeds its size limit");
      }
      Path path = new Path(recoveryDir, name);
      try (FSDataOutputStream output = fs.getFs().create(
          path,
          FsPermission.createImmutable((short) 0600),
          false,
          4096,
          fs.getFs().getDefaultReplication(path),
          fs.getFs().getDefaultBlockSize(path),
          null)) {
        output.write(data);
        output.hsync();
      }
      verifyLedgerObject(path);
    }

    @Override
    public String read(String name) throws IOException {
      Path path = new Path(recoveryDir, name);
      verifyLedgerObject(path);
      int length = (int) fs.getFs().getFileStatus(path).getLen();
      byte[] data = new byte[length];
      try (FSDataInputStream input = fs.getFs().open(path)) {
        input.readFully(0, data);
      }
      return new String(data, StandardCharsets.UTF_8);
    }

    @Override
    public void delete(String name) throws IOException {
      Path path = new Path(recoveryDir, name);
      if (!fs.getFs().delete(path, false) && fs.getFs().exists(path)) {
        throw new IOException("Unable to remove superseded recovery metadata");
      }
    }
  }
}
