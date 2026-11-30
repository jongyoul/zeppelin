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

import com.google.gson.Gson;
import org.apache.commons.lang3.StringUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.ManagedInterpreterGroup;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessLaunchIdentity;
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessRetirementService;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Versioned, fail-closed interpreter restart metadata. Interpreter credentials and user execution
 * identities are deliberately memory-only. After a server restart an exact surviving local JVM is
 * retired instead of being rebound to a new server incarnation.
 */
public final class RecoveryUtils {
  private static final Logger LOGGER = LoggerFactory.getLogger(RecoveryUtils.class);
  private static final Gson GSON = new Gson();
  private static final int FORMAT_VERSION = 5;

  private RecoveryUtils() {
  }

  public static String getRecoveryData(InterpreterSetting interpreterSetting) {
    RecoveryDocument document = new RecoveryDocument();
    if (interpreterSetting != null) {
      for (ManagedInterpreterGroup group : interpreterSetting.getAllInterpreterGroups()) {
        RemoteInterpreterProcess process = group.getInterpreterProcess();
        if (process == null || !process.isRunning()) {
          continue;
        }
        String providerIdentity = process.getProviderIdentity();
        if (StringUtils.isBlank(providerIdentity) || !providerIdentity.startsWith("local:")) {
          LOGGER.warn("Skip recovery data for interpreter group {} because provider {} cannot "
              + "be re-attested after a server restart; coordinated restart required",
              group.getId(), providerIdentity);
          continue;
        }
        RecoveryRecord record = new RecoveryRecord();
        record.interpreterGroupId = group.getId();
        record.incarnationId = process.getIncarnationId();
        record.providerIdentity = providerIdentity;
        document.records.add(record);
      }
    }
    return GSON.toJson(document);
  }

  public static Map<String, InterpreterClient> restoreFromRecoveryData(
      String recoveryData,
      String interpreterSettingName,
      InterpreterSettingManager interpreterSettingManager,
      ZeppelinConfiguration zConf) {
    InterpreterProcessRetirementService retirementService =
        new InterpreterProcessRetirementService();
    return restoreFromRecoveryData(recoveryData, interpreterSettingName,
        interpreterSettingManager, zConf, retirementService::retire);
  }

  static Map<String, InterpreterClient> restoreFromRecoveryData(
      String recoveryData,
      String interpreterSettingName,
      InterpreterSettingManager interpreterSettingManager,
      ZeppelinConfiguration zConf,
      RecoveryRetirement retirement) {
    Map<String, InterpreterClient> clients = new HashMap<>();
    if (StringUtils.isBlank(recoveryData)) {
      return clients;
    }

    RecoveryDocument document;
    try {
      document = GSON.fromJson(recoveryData, RecoveryDocument.class);
    } catch (RuntimeException e) {
      LOGGER.warn("Ignore malformed interpreter recovery document");
      return clients;
    }
    if (document == null || document.version != FORMAT_VERSION || document.records == null) {
      LOGGER.warn("Ignore unsupported interpreter recovery document; coordinated restart required");
      return clients;
    }

    InterpreterSetting setting = interpreterSettingManager.getByName(interpreterSettingName);
    if (setting == null) {
      LOGGER.warn("Ignore recovery data for unknown interpreter setting {}",
          interpreterSettingName);
      return clients;
    }

    List<RecoveryRecord> validRecords = new ArrayList<>();
    Set<String> groupIds = new HashSet<>();
    for (RecoveryRecord record : document.records) {
      if (isValid(record) && groupIds.add(record.interpreterGroupId)) {
        validRecords.add(record);
      } else {
        LOGGER.warn("Ignore invalid or duplicate interpreter recovery record");
      }
    }

    long timeoutMillis = Math.max(1, zConf.getTime(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT));
    for (RecoveryRecord record : validRecords) {
      try {
        retirement.retire(new InterpreterProcessLaunchIdentity(
            InterpreterProcessLaunchIdentity.LOCAL_PROCESS,
            record.interpreterGroupId, record.incarnationId, record.providerIdentity),
            deadlineAfterMillis(timeoutMillis));
        LOGGER.info("Retired surviving interpreter process for group {} after server restart",
            record.interpreterGroupId);
      } catch (Exception e) {
        LOGGER.warn("Unable to retire one surviving interpreter process", e);
      }
    }
    return clients;
  }

  @FunctionalInterface
  interface RecoveryRetirement {
    void retire(InterpreterProcessLaunchIdentity identity, long deadlineNanos)
        throws IOException;
  }

  private static boolean isValid(RecoveryRecord record) {
    return record != null
        && isIdentifier(record.interpreterGroupId)
        && record.incarnationId != null
        && record.incarnationId.matches("[0-9a-fA-F-]{36}")
        && isProviderIdentity(record.providerIdentity);
  }

  private static boolean isProviderIdentity(String value) {
    if (value == null
        || !value.matches("local:[1-9][0-9]*:[1-9][0-9]*:[0-9]{1,9}")) {
      return false;
    }
    String[] parts = value.split(":", -1);
    if (parts.length != 4) {
      return false;
    }
    try {
      int nano = Integer.parseInt(parts[3]);
      return Long.parseLong(parts[1]) > 0
          && Long.parseLong(parts[2]) > 0 && nano >= 0 && nano <= 999_999_999;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private static boolean isIdentifier(String value) {
    return StringUtils.isNotBlank(value) && value.length() <= 512
        && value.indexOf('\n') < 0 && value.indexOf('\r') < 0 && value.indexOf('\t') < 0;
  }

  private static long deadlineAfterMillis(long timeoutMillis) {
    long now = System.nanoTime();
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    long deadline = now + timeoutNanos;
    return deadline < now ? Long.MAX_VALUE : deadline;
  }

  private static final class RecoveryDocument {
    private int version = FORMAT_VERSION;
    private List<RecoveryRecord> records = new ArrayList<>();
  }

  private static final class RecoveryRecord {
    private String interpreterGroupId;
    private String incarnationId;
    private String providerIdentity;
  }
}
