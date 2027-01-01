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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterInfo;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.ManagedInterpreterGroup;
import org.apache.zeppelin.interpreter.RemoteInterpreterEventServer;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterRunningProcess;
import org.junit.jupiter.api.Test;

class RecoveryUtilsTest {
  private static final String TERMINAL_INTERPRETER =
      "org.apache.zeppelin.shell.TerminalInterpreter";
  private static final String PROTOCOL_ID =
      RecoveryUtils.TERMINAL_AUTH_CAPABILITY + ":process-identity";

  @Test
  void terminalRecoveryDataIncludesCapabilityMarker() {
    InterpreterSetting setting = setting(TERMINAL_INTERPRETER);
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(setting.getAllInterpreterGroups()).thenReturn(Collections.singletonList(group));
    when(group.getId()).thenReturn("group");
    when(group.getInterpreterProcess()).thenReturn(process);
    when(process.isRunning()).thenReturn(true);
    when(process.getHost()).thenReturn("host");
    when(process.getPort()).thenReturn(1234);
    when(process.getVerifiedTerminalProtocolIdentity()).thenReturn(PROTOCOL_ID);
    when(process.getRecoveryProcessHandle()).thenReturn(replacedPidHandle());

    assertEquals(
        "group\thost:1234\t" + RecoveryUtils.TERMINAL_AUTH_CAPABILITY
            + "\t" + PROTOCOL_ID + "\t" + replacedPidHandle(),
        RecoveryUtils.getRecoveryData(setting));
    when(process.getVerifiedTerminalProtocolIdentity()).thenReturn(null);
    assertEquals(
        "group\thost:1234\t" + RecoveryUtils.TERMINAL_AUTH_CAPABILITY
            + "\t" + RecoveryUtils.TERMINAL_AUTH_PENDING + "\t" + replacedPidHandle(),
        RecoveryUtils.getRecoveryData(setting));
  }

  @Test
  void legacyTerminalRecoveryBlocksUntilOperatorVerifiesProcessTermination() {
    InterpreterSetting setting = setting(TERMINAL_INTERPRETER);
    RemoteInterpreterRunningProcess process = mock(RemoteInterpreterRunningProcess.class);

    IOException failure = assertThrows(
        IOException.class, () -> restore(setting, "group\thost:1234", process));

    assertTrue(failure.getMessage().contains("per-group durable supervision journal"));
    verify(process, never()).stop();
  }

  @Test
  void matchingTerminalCapabilityCannotBypassDurableJournal() {
    InterpreterSetting setting = setting(TERMINAL_INTERPRETER);
    RemoteInterpreterRunningProcess process = mock(RemoteInterpreterRunningProcess.class);
    when(process.isRunning()).thenReturn(false);

    IOException failure = assertThrows(
        IOException.class, () -> restore(setting, recoveryRecord(), process));

    assertTrue(failure.getMessage().contains("per-group durable supervision journal"));
    verify(process, never()).stop();
  }

  @Test
  void crashBeforeCapabilityPersistenceCannotBypassDurableJournal() {
    InterpreterSetting setting = setting(TERMINAL_INTERPRETER);
    RemoteInterpreterRunningProcess process = mock(RemoteInterpreterRunningProcess.class);
    when(process.isRunning()).thenReturn(false);
    String pendingRecord = "group\thost:1234\t"
        + RecoveryUtils.TERMINAL_AUTH_CAPABILITY + "\t"
        + RecoveryUtils.TERMINAL_AUTH_PENDING + "\t" + replacedPidHandle();

    IOException failure = assertThrows(
        IOException.class, () -> restore(setting, pendingRecord, process));
    assertTrue(failure.getMessage().contains("per-group durable supervision journal"));
    verify(process, never()).stop();
  }

  @Test
  void nonTerminalLegacyRecoveryRemainsCompatible() throws Exception {
    InterpreterSetting setting = setting("org.apache.zeppelin.shell.ShellInterpreter");
    RemoteInterpreterRunningProcess process = mock(RemoteInterpreterRunningProcess.class);

    Map<String, InterpreterClient> restored = restore(
        setting, "group\thost:1234", process);

    assertSame(process, restored.get("group"));
    verify(process, never()).stop();
  }

  @Test
  void thriftEndpointDownIsNotTreatedAsShutdownProof() {
    InterpreterSetting setting = setting(TERMINAL_INTERPRETER);
    RemoteInterpreterRunningProcess process = mock(RemoteInterpreterRunningProcess.class);
    when(process.isRunning()).thenReturn(false);

    IOException failure = assertThrows(
        IOException.class, () -> restore(setting, recoveryRecord(), process));

    assertTrue(failure.getMessage().contains("per-group durable supervision journal"));
    verify(process, never()).stop();
  }

  @Test
  void legacyHelperNeverTerminatesPidReplacement() {
    InterpreterSetting setting = setting(TERMINAL_INTERPRETER);
    RemoteInterpreterRunningProcess process = mock(RemoteInterpreterRunningProcess.class);
    when(process.isRunning()).thenReturn(false);

    assertThrows(IOException.class, () -> restore(setting, recoveryRecord(), process));
    verify(process, never()).stop();
  }

  @Test
  void reachableCapabilityTerminalProcessAlsoFailsRecoveryClosed() {
    InterpreterSetting setting = setting(TERMINAL_INTERPRETER);
    RemoteInterpreterRunningProcess process = mock(RemoteInterpreterRunningProcess.class);
    when(process.isRunning()).thenReturn(true);

    IOException failure = assertThrows(
        IOException.class,
        () -> restore(
            setting,
            recoveryRecord(),
            process));

    verify(process, never()).stop();
    assertTrue(failure.getMessage().contains("per-group durable supervision journal"));
  }

  @Test
  void publicRecoverySignatureDoesNotDeclareCheckedExceptions() throws Exception {
    Method method = RecoveryUtils.class.getMethod(
        "restoreFromRecoveryData",
        String.class,
        String.class,
        InterpreterSettingManager.class,
        ZeppelinConfiguration.class);

    assertEquals(0, method.getExceptionTypes().length);
  }

  private InterpreterSetting setting(String className) {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    when(setting.getInterpreterInfos()).thenReturn(List.of(
        new InterpreterInfo(className, "interpreter", true, null, null)));
    when(setting.getJavaProperties()).thenReturn(new Properties());
    return setting;
  }

  private Map<String, InterpreterClient> restore(
      InterpreterSetting setting, String recoveryData,
      RemoteInterpreterRunningProcess process) throws IOException {
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    ZeppelinConfiguration zConf = mock(ZeppelinConfiguration.class);
    when(manager.getByName("setting")).thenReturn(setting);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    when(eventServer.getHost()).thenReturn("event-host");
    when(eventServer.getPort()).thenReturn(1235);
    when(zConf.getTime(any(ZeppelinConfiguration.ConfVars.class))).thenReturn(1000L);
    RecoveryUtils.RecoveredProcessFactory factory = mock(
        RecoveryUtils.RecoveredProcessFactory.class);
    when(factory.create(
        anyString(), anyString(), anyInt(), anyInt(), anyString(), anyInt(),
        anyString(), anyInt(), anyBoolean())).thenReturn(process);

    return RecoveryUtils.restoreFromRecoveryData(
        recoveryData, "setting", manager, zConf, factory, 0);
  }

  private String recoveryRecord() {
    return "group\thost:1234\t" + RecoveryUtils.TERMINAL_AUTH_CAPABILITY
        + "\t" + PROTOCOL_ID + "\t" + replacedPidHandle();
  }

  private String replacedPidHandle() {
    return RecoveredProcessSupervisor.localHandleForTesting(
        ProcessHandle.current().pid(), 0);
  }
}
