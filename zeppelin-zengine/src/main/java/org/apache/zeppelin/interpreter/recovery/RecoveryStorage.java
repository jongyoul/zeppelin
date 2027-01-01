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

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;


/**
 * Interface for storing interpreter process recovery metadata.
 * Just store mapping between interpreterGroupId to interpreter process host:ip
 *
 */
public abstract class RecoveryStorage {

  protected ZeppelinConfiguration zConf;
  protected Map<String, InterpreterClient> restoredClients;
  private InterpreterSettingManager interpreterSettingManager;
  private TerminalRecoveryJournal terminalRecoveryJournal;

  // TODO(zjffdu) The constructor is inconsistent between base class and its implementation.
  //  The implementation actually use InterpreterSettingManager, the interface should also use it.
  public RecoveryStorage(ZeppelinConfiguration zConf) {
    this.zConf = zConf;
  }

  /**
   * Attaches the fully constructed setting manager. This separate step preserves the constructor
   * signature used by external RecoveryStorage implementations while ensuring that terminal
   * supervision does not depend on those implementations opting in.
   */
  public final void attachInterpreterSettingManager(
      InterpreterSettingManager interpreterSettingManager) {
    if (this.interpreterSettingManager != null
        && this.interpreterSettingManager != interpreterSettingManager) {
      throw new IllegalStateException("RecoveryStorage is already attached to another manager");
    }
    this.interpreterSettingManager = interpreterSettingManager;
  }

  /**
   * Update RecoveryStorage when new InterpreterClient is started
   *
   * @param client
   * @throws IOException
   */
  public abstract void onInterpreterClientStart(InterpreterClient client) throws IOException;

  /**
   * Update RecoveryStorage when InterpreterClient is stopped
   *
   * @param client
   * @throws IOException
   */
  public abstract void onInterpreterClientStop(InterpreterClient client) throws IOException;

  /**
   *
   * It is only called when Zeppelin Server is started.
   *
   * @return Map between interpreterGroupId to InterpreterClient
   * @throws IOException
   */
  public abstract Map<String, InterpreterClient> restore() throws IOException;


  /**
   * It is called after constructor
   *
   * @throws IOException
   */
  public void init() throws IOException {
    if (interpreterSettingManager == null) {
      throw new IOException("RecoveryStorage is not attached to InterpreterSettingManager");
    }
    if (TerminalRecoveryJournal.hasExistingState(zConf)) {
      // Existing state is authoritative even when the terminal setting was removed. Conversely,
      // merely defining a terminal setting must not make an otherwise supported server fail at
      // startup on a platform where no terminal process has ever been launched.
      ensureTerminalJournal().recoverAll();
    }
    Map<String, InterpreterClient> restoredClientsInStorage= restore();
    this.restoredClients = new HashMap<String, InterpreterClient>();
    for (Map.Entry<String, InterpreterClient> entry : restoredClientsInStorage.entrySet()) {
      if (entry.getValue().recover()) {
        this.restoredClients.put(entry.getKey(), entry.getValue());
      } else {
        onInterpreterClientStop(entry.getValue());
      }
    }
  }

  public final synchronized boolean supportsTerminalProcessSupervision() {
    try {
      ensureTerminalJournal();
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  public final void onTerminalLaunchIntent(RemoteInterpreterProcess process) throws IOException {
    requireTerminalJournal().recordLaunchIntent(process);
  }

  public final void onTerminalProcessRegistered(RemoteInterpreterProcess process)
      throws IOException {
    requireTerminalJournal().recordRegistration(process);
  }

  public final void onTerminalProtocolCapability(RemoteInterpreterProcess process)
      throws IOException {
    requireTerminalJournal().recordCapability(process);
  }

  public final void onTerminalShutdownAcknowledged(RemoteInterpreterProcess process)
      throws IOException {
    requireTerminalJournal().recordShutdownAcknowledged(process);
  }

  public final void onTerminalProcessStopped(RemoteInterpreterProcess process)
      throws IOException {
    requireTerminalJournal().recordStopped(process);
  }

  protected final void recoverLegacyTerminalData(
      String interpreterSettingName, String recoveryData) throws IOException {
    requireTerminalJournal().importLegacyAndRecover(interpreterSettingName, recoveryData);
  }

  private TerminalRecoveryJournal requireTerminalJournal() throws IOException {
    return ensureTerminalJournal();
  }

  private synchronized TerminalRecoveryJournal ensureTerminalJournal() throws IOException {
    if (terminalRecoveryJournal == null) {
      // Terminal recovery is deliberately independent of the configured general-purpose
      // RecoveryStorage. In particular, NullRecoveryStorage must not silently lose a live PTY.
      terminalRecoveryJournal = new TerminalRecoveryJournal(zConf, interpreterSettingManager);
    }
    return terminalRecoveryJournal;
  }

  void setTerminalRecoveryJournalForTesting(TerminalRecoveryJournal terminalRecoveryJournal) {
    this.terminalRecoveryJournal = terminalRecoveryJournal;
  }

  /**
   * Get InterpreterClient that is associated with this interpreterGroupId, return null when there's
   * no such InterpreterClient.
   *
   * @param interpreterGroupId
   * @return InterpreterClient
   */
  public InterpreterClient getInterpreterClient(String interpreterGroupId) {
    if (restoredClients.containsKey(interpreterGroupId)) {
      return restoredClients.get(interpreterGroupId);
    } else {
      return null;
    }
  }

  public void removeInterpreterClient(String interpreterGroupId) {
    this.restoredClients.remove(interpreterGroupId);
  }
}
