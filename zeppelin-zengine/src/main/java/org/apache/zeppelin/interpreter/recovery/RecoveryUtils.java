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

import org.apache.commons.lang3.StringUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.ManagedInterpreterGroup;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterRunningProcess;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECTION_POOL_SIZE;

public class RecoveryUtils {

  private static final Logger LOGGER = LoggerFactory.getLogger(RecoveryUtils.class);
  static final String TERMINAL_AUTH_CAPABILITY = AuthenticationInfo.TERMINAL_PROTOCOL_VERSION;
  static final String TERMINAL_AUTH_PENDING = "terminal-auth-pending";
  private static final String TERMINAL_INTERPRETER_CLASS =
      "org.apache.zeppelin.shell.TerminalInterpreter";
  private static final long TERMINAL_PROCESS_STOP_TIMEOUT_MILLIS = 10_000;

  /**
   * Get the recovery data of this interpreterSetting.
   * It contains all the metadata of running interpreter processes under this interpreterSetting.
   *
   * @param interpreterSetting
   * @return
   */
  public static String getRecoveryData(InterpreterSetting interpreterSetting) {
    List<String> recoveryData = new ArrayList<>();
    if (interpreterSetting != null) {
      for (ManagedInterpreterGroup interpreterGroup : interpreterSetting.getAllInterpreterGroups()) {
        RemoteInterpreterProcess interpreterProcess = interpreterGroup.getInterpreterProcess();
        if (interpreterProcess != null && interpreterProcess.isRunning()) {
          StringBuilder entry = new StringBuilder()
              .append(interpreterGroup.getId()).append("\t")
              .append(interpreterProcess.getHost()).append(":")
              .append(interpreterProcess.getPort());
          if (requiresTerminalAuthCapability(interpreterSetting)) {
            String protocolIdentity = interpreterProcess.getVerifiedTerminalProtocolIdentity();
            String providerHandle = interpreterProcess.getRecoveryProcessHandle();
            if (StringUtils.isEmpty(providerHandle)) {
              throw new IllegalStateException(
                  "Terminal recovery requires a provider-verifiable process handle");
            }
            entry.append("\t").append(TERMINAL_AUTH_CAPABILITY)
                .append("\t").append(StringUtils.isEmpty(protocolIdentity)
                    ? TERMINAL_AUTH_PENDING : protocolIdentity)
                .append("\t").append(providerHandle);
          }
          recoveryData.add(entry.toString());
        }
      }
    }
    return StringUtils.join(recoveryData, System.lineSeparator());
  }

  /**
   * Return interpreterClient from recoveryData of one interpreterSetting.
   *
   * @param recoveryData
   * @param interpreterSettingName
   * @param interpreterSettingManager
   * @param zConf
   * @return
   */
  public static Map<String, InterpreterClient> restoreFromRecoveryData(
      String recoveryData,
      String interpreterSettingName,
      InterpreterSettingManager interpreterSettingManager,
      ZeppelinConfiguration zConf) {
    try {
      return restoreFromRecoveryData(
          recoveryData, interpreterSettingName, interpreterSettingManager, zConf,
          RemoteInterpreterRunningProcess::new);
    } catch (IOException e) {
      throw new IllegalStateException(
          "Unable to safely restore interpreter processes", e);
    }
  }

  static Map<String, InterpreterClient> restoreFromRecoveryData(
      String recoveryData,
      String interpreterSettingName,
      InterpreterSettingManager interpreterSettingManager,
      ZeppelinConfiguration zConf,
      RecoveredProcessFactory processFactory) throws IOException {
    return restoreFromRecoveryData(
        recoveryData, interpreterSettingName, interpreterSettingManager, zConf,
        processFactory, TERMINAL_PROCESS_STOP_TIMEOUT_MILLIS);
  }

  static Map<String, InterpreterClient> restoreFromRecoveryData(
      String recoveryData,
      String interpreterSettingName,
      InterpreterSettingManager interpreterSettingManager,
      ZeppelinConfiguration zConf,
      RecoveredProcessFactory processFactory,
      long processStopTimeoutMillis) throws IOException {

    int connectTimeout =
            (int) zConf.getTime(ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT);
    InterpreterSetting interpreterSetting =
        interpreterSettingManager.getByName(interpreterSettingName);
    Properties interpreterProperties = interpreterSetting.getJavaProperties();
    int connectionPoolSize = Integer.parseInt(interpreterProperties.getProperty(
            ZEPPELIN_INTERPRETER_CONNECTION_POOL_SIZE.getVarName(),
            ZEPPELIN_INTERPRETER_CONNECTION_POOL_SIZE.getIntValue() + ""));

    Map<String, InterpreterClient> clients = new HashMap<>();

    if (!StringUtils.isBlank(recoveryData)) {
      for (String line : recoveryData.split(System.lineSeparator())) {
        String[] tokens = line.split("\t");
        String interpreterGroupId = tokens[0];
        String[] hostPort = tokens[1].split(":");

        RemoteInterpreterRunningProcess client = processFactory.create(
                interpreterSettingName, interpreterGroupId, connectTimeout, connectionPoolSize,
                interpreterSettingManager.getInterpreterEventServer().getHost(),
                interpreterSettingManager.getInterpreterEventServer().getPort(),
                hostPort[0], Integer.parseInt(hostPort[1]), true);
        if (requiresTerminalAuthCapability(interpreterSetting)) {
          throw unsafeTerminalRecovery(interpreterGroupId, hostPort,
              "terminal recovery requires the per-group durable supervision journal");
        }
        clients.put(interpreterGroupId, client);
        LOGGER.info("Recovering Interpreter Process: " + interpreterGroupId + ", " +
                hostPort[0] + ":" + hostPort[1]);
      }
    }

    return clients;
  }

  static boolean requiresTerminalAuthCapability(InterpreterSetting interpreterSetting) {
    return interpreterSetting.getInterpreterInfos().stream()
        .anyMatch(info -> TERMINAL_INTERPRETER_CLASS.equals(info.getClassName()));
  }

  static boolean isRecoveryCompatible(
      InterpreterSetting interpreterSetting, String[] recoveryTokens) {
    // Capability support is not enough: per-execution identities, Shiro session generations, and
    // control leases intentionally remain transient. No recovered terminal process can therefore
    // be bound safely to the restarted server, even when its protocol marker matches.
    return !requiresTerminalAuthCapability(interpreterSetting);
  }

  private static String terminalProtocolIdentity(String[] recoveryTokens) {
    if (recoveryTokens.length < 4
        || !TERMINAL_AUTH_CAPABILITY.equals(recoveryTokens[2])
        || !recoveryTokens[3].startsWith(TERMINAL_AUTH_CAPABILITY + ":")) {
      return null;
    }
    return recoveryTokens[3];
  }

  private static IOException unsafeTerminalRecovery(
      String interpreterGroupId, String[] hostPort, String reason) {
    return unsafeTerminalRecovery(interpreterGroupId, hostPort, reason, null);
  }

  private static IOException unsafeTerminalRecovery(
      String interpreterGroupId, String[] hostPort, String reason, Throwable cause) {
    String message = "Unable to verify termination of terminal interpreter process "
        + interpreterGroupId + " at " + hostPort[0] + ":" + hostPort[1] + ": " + reason
        + ". Stop the shell interpreter JVM with its launcher or process manager before "
        + "restarting Zeppelin.";
    return cause == null ? new IOException(message) : new IOException(message, cause);
  }

  @FunctionalInterface
  interface RecoveredProcessFactory {
    RemoteInterpreterRunningProcess create(
        String interpreterSettingName, String interpreterGroupId,
        int connectTimeout, int connectionPoolSize,
        String intpEventServerHost, int intpEventServerPort,
        String host, int port, boolean isRecovery);
  }
}
