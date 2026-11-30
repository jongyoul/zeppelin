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
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Versioned, fail-closed interpreter restart-retirement metadata. Interpreter credentials and user
 * execution identities are deliberately memory-only. After a server restart every exact surviving
 * provider process is retired instead of being rebound to a new server incarnation. This is an
 * explicit coordinated-restart contract, not mixed-version reconnect support.
 */
public final class RecoveryUtils {
  private static final Logger LOGGER = LoggerFactory.getLogger(RecoveryUtils.class);
  private static final Gson GSON = new Gson();
  private static final int FORMAT_VERSION = 8;

  private RecoveryUtils() {
  }

  public static String getRecoveryData(InterpreterSetting interpreterSetting) {
    RecoveryDocument document = new RecoveryDocument();
    if (interpreterSetting != null) {
      for (ManagedInterpreterGroup group : interpreterSetting.getAllInterpreterGroups()) {
        RemoteInterpreterProcess process = group.getInterpreterProcess();
        if (process == null || !process.isProviderRetirementPending()) {
          continue;
        }
        String providerIdentity = process.getProviderIdentity();
        String provider = InterpreterProcessLaunchIdentity.providerForLocator(providerIdentity);
        String providerAuthority = process.getProviderAuthority();
        if (StringUtils.isBlank(providerIdentity) || provider == null
            || (InterpreterProcessLaunchIdentity.LOCAL_PROCESS.equals(provider)
                && !providerIdentity.startsWith("local-group:"))
            || !InterpreterProcessLaunchIdentity.isValidProviderAuthority(
                provider, providerAuthority)) {
          throw new IllegalStateException(
              "Running interpreter lacks a provider retirement authority");
        }
        RecoveryRecord record = new RecoveryRecord();
        record.interpreterGroupId = group.getId();
        record.incarnationId = process.getIncarnationId();
        record.provider = provider;
        record.providerIdentity = providerIdentity;
        record.providerAuthority = providerAuthority;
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
    return restoreFromRecoveryData(recoveryData, interpreterSettingName,
        interpreterSettingManager, zConf, null);
  }

  static Map<String, InterpreterClient> restoreFromRecoveryData(
      String recoveryData,
      String interpreterSettingName,
      InterpreterSettingManager interpreterSettingManager,
      ZeppelinConfiguration zConf,
      RecoveryRetirement retirement) {
    Map<String, InterpreterClient> clients = new HashMap<>();
    if (StringUtils.isBlank(recoveryData)) {
      throw new IllegalStateException("Interpreter recovery document is empty");
    }

    RecoveryDocument document;
    try {
      document = GSON.fromJson(recoveryData, RecoveryDocument.class);
    } catch (RuntimeException e) {
      throw new IllegalStateException("Interpreter recovery document is malformed", e);
    }
    if (document == null || document.version != FORMAT_VERSION || document.records == null) {
      throw new IllegalStateException(
          "Unsupported interpreter recovery document; coordinated restart required");
    }

    InterpreterSetting setting = interpreterSettingManager.getByName(interpreterSettingName);
    if (setting == null) {
      throw new IllegalStateException(
          "Interpreter recovery data refers to an unknown interpreter setting");
    }

    List<RecoveryRecord> validRecords = new ArrayList<>();
    Set<String> groupIds = new HashSet<>();
    for (RecoveryRecord record : document.records) {
      if (!isValid(record) || !groupIds.add(record.interpreterGroupId)) {
        throw new IllegalStateException(
            "Interpreter recovery document contains an invalid or duplicate record");
      }
      validRecords.add(record);
    }

    long timeoutMillis = Math.max(1, zConf.getTime(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT));
    for (RecoveryRecord record : validRecords) {
      try {
        InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
            record.provider, record.interpreterGroupId,
            record.incarnationId, record.providerIdentity, record.providerAuthority);
        long deadline = deadlineAfterMillis(timeoutMillis);
        if (retirement == null) {
          setting.retireRecoveredProcess(identity, deadline);
        } else {
          retirement.retire(identity, deadline);
        }
        LOGGER.info("Retired surviving interpreter process for group {} after server restart",
            record.interpreterGroupId);
      } catch (Exception e) {
        throw new IllegalStateException(
            "Unable to reconcile a surviving interpreter process to terminal state", e);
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
        && isUuid(record.incarnationId)
        && InterpreterProcessLaunchIdentity.isValidLocator(
            record.provider, record.providerIdentity)
        && (!InterpreterProcessLaunchIdentity.LOCAL_PROCESS.equals(record.provider)
            || record.providerIdentity.startsWith("local-group:"))
        && InterpreterProcessLaunchIdentity.isValidProviderAuthority(
            record.provider, record.providerAuthority);
  }

  private static boolean isIdentifier(String value) {
    return StringUtils.isNotBlank(value) && value.length() <= 512
        && value.indexOf('\n') < 0 && value.indexOf('\r') < 0 && value.indexOf('\t') < 0;
  }

  private static boolean isUuid(String value) {
    if (value == null || value.length() != 36) {
      return false;
    }
    try {
      return UUID.fromString(value).toString().equalsIgnoreCase(value);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static long deadlineAfterMillis(long timeoutMillis) {
    long now = System.nanoTime();
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    long deadline = now + timeoutNanos;
    return deadline < now ? Long.MAX_VALUE : deadline;
  }

  public static String emptyRecoveryData() {
    return GSON.toJson(new RecoveryDocument());
  }

  static boolean isEmptyRecoveryData(String recoveryData) {
    return emptyRecoveryData().equals(recoveryData);
  }

  private static final class RecoveryDocument {
    private int version = FORMAT_VERSION;
    private List<RecoveryRecord> records = new ArrayList<>();
  }

  private static final class RecoveryRecord {
    private String interpreterGroupId;
    private String incarnationId;
    private String provider;
    private String providerIdentity;
    private String providerAuthority;
  }
}
