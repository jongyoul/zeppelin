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
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hadoop compatible FileSystem based RecoveryStorage implementation.
 * All the running interpreter process info will be save into files on hdfs.
 * Each interpreter setting will have one file.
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
  }

  @Override
  public void onInterpreterClientStart(InterpreterClient client) throws IOException {
    save(client.getInterpreterSettingName());
  }

  @Override
  public void onInterpreterClientStop(InterpreterClient client) throws IOException {
    save(client.getInterpreterSettingName());
  }

  private void save(String interpreterSettingName) throws IOException {
    InterpreterSetting interpreterSetting =
        interpreterSettingManager.getInterpreterSettingByName(interpreterSettingName);
    String recoveryData = RecoveryUtils.getRecoveryData(interpreterSetting);
    LOGGER.debug("Updating recovery data of {} with {} bytes",
        interpreterSettingName, recoveryData.length());
    Path recoveryFile = new Path(recoveryDir, interpreterSettingName + ".recovery");
    if (RecoveryUtils.isEmptyRecoveryData(recoveryData)) {
      if (!fs.getFs().delete(recoveryFile, false) && fs.getFs().exists(recoveryFile)) {
        throw new IOException("Unable to remove terminal interpreter recovery metadata");
      }
      return;
    }
    fs.writeFile(recoveryData, recoveryFile, true,
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    FsPermission actual = fs.getFs().getFileStatus(recoveryFile).getPermission();
    FsPermission expected = FsPermission.createImmutable((short) 0600);
    if (!expected.equals(actual)) {
      throw new IOException("Recovery storage did not preserve owner-only permissions");
    }
  }

  @Override
  public Map<String, InterpreterClient> restore() throws IOException {
    Map<String, InterpreterClient> clients = new HashMap<>();
    List<Path> paths = fs.list(new Path(recoveryDir + "/*.recovery"));

    for (Path path : paths) {
      org.apache.hadoop.fs.FileStatus status = fs.getFs().getFileStatus(path);
      FsPermission actual = status.getPermission();
      if (!status.isFile() || status.isSymlink()
          || !UserGroupInformation.getCurrentUser().getShortUserName().equals(status.getOwner())
          || !FsPermission.createImmutable((short) 0600).equals(actual)) {
        throw new IOException("Refusing recovery metadata without owner-only permissions");
      }
      String fileName = path.getName();
      String interpreterSettingName = fileName.substring(0,
          fileName.length() - ".recovery".length());
      String recoveryContent = fs.readFile(path);
      try {
        clients.putAll(RecoveryUtils.restoreFromRecoveryData(
                recoveryContent, interpreterSettingName, interpreterSettingManager, zConf));
      } catch (RuntimeException e) {
        throw new IOException(
            "Interpreter recovery reconciliation did not reach terminal state", e);
      }
      if (!fs.getFs().delete(path, false) && fs.getFs().exists(path)) {
        throw new IOException("Unable to remove reconciled interpreter recovery metadata");
      }
    }

    return clients;
  }
}
